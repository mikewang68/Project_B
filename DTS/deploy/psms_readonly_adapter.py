#!/usr/bin/env python3
"""
DTS ↔ PSMS (S1 工艺管理系统) 标准只读适配器（SYS-I-10/14 · GYE053/GYE073）。

严格遵守《04-DTS-数字孪生.md》对接红线：
1. 仅限定两条 GET 只读路径：/api/v1/process/plans 与 /api/v1/process/executions（支持 ?taskId=）。
2. 服务端独立读取环境变量配置（地址、开关、超时、刷新间隔、工艺页面基址、GY_DTS_READ_TOKEN），
   通过 Authorization: Bearer <GY_DTS_READ_TOKEN> 访问 S1；绝不向浏览器下发凭据，绝不将令牌写入日志、URL 或错误文案。
3. 严禁写操作（禁止调用 POST /process-data 或直连工艺库），非 GET 一律 405。
4. 仅当 plans 与 executions 外层 revision 一致时才按 taskId 合并产出新快照；不一致时自动重读，仍不一致或超时/403/不可达时
   保留上次完整快照并标记 stale=True 与 lastSuccessAt，绝不自动切回模拟值，空字段诚实置 None。
"""
import concurrent.futures
import copy
import datetime
import json
import os
import re
import socket
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Dict, List, Optional, Tuple


_SCOPE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")


ARCHIVED_STATUS_SET = {
    "已归档",
    "已关闭",
    "已取消",
    "ARCHIVED",
    "CLOSED",
    "CANCELLED",
    "CANCELED",
}

WMS_OWNER_KEYWORDS = ("WMS", "S2", "S2-WMS", "WAREHOUSE", "STORAGE", "仓储", "库位", "筒仓")

SENSITIVE_KEYS = ("token", "password", "secret", "authorization", "jwt", "credential")


def _env(name: str, default: str = "") -> str:
    return os.environ.get(name, default).strip()


def _parse_bool(raw: str, default: bool = True) -> bool:
    val = (raw or "").strip().lower()
    if not val:
        return default
    return val in ("1", "true", "yes", "on")


def _parse_float(raw: str, default: float, min_v: float, max_v: float) -> float:
    try:
        v = float(raw)
        if min_v <= v <= max_v:
            return v
    except Exception:
        pass
    return default


def _parse_int(raw: str, default: int, min_v: int, max_v: int) -> int:
    try:
        v = int(raw)
        if min_v <= v <= max_v:
            return v
    except Exception:
        pass
    return default


def _now_iso() -> str:
    tz_cn = datetime.timezone(datetime.timedelta(hours=8))
    return datetime.datetime.now(tz_cn).isoformat(timespec="seconds")


def _clean_str(val: Any) -> Optional[str]:
    if val is None:
        return None
    s = str(val).strip()
    return s if s else None


def _clean_number(val: Any) -> Optional[float]:
    if val is None or isinstance(val, bool):
        return None
    if isinstance(val, (int, float)):
        return val
    try:
        s = str(val).strip()
        if not s:
            return None
        num = float(s)
        return int(num) if num.is_integer() else num
    except Exception:
        return None


def _is_valid_revision(val: Any) -> bool:
    return isinstance(val, int) and not isinstance(val, bool)


def _is_archived_status(status: Optional[str]) -> bool:
    if not status:
        return False
    norm = status.strip()
    return norm in ARCHIVED_STATUS_SET or norm.upper() in ARCHIVED_STATUS_SET


def _sanitize_error_message(msg: str, secret_token: str) -> str:
    cleaned = msg or ""
    if secret_token:
        cleaned = cleaned.replace(secret_token, "[REDACTED]")
    return cleaned


def _normalize_psms_path(path: str, fallback: str) -> str:
    raw = (path or fallback).strip()
    if not raw.startswith("/"):
        raw = "/" + raw
    # Strip query/fragment if misconfigured
    parsed = urllib.parse.urlsplit(raw)
    return parsed.path or fallback


def _is_forbidden_twin_copy_port(base_url: str) -> bool:
    try:
        u = urllib.parse.urlsplit(base_url)
        host = (u.hostname or "").lower()
        return host in ("127.0.0.1", "localhost", "::1") and u.port == 5193
    except Exception:
        return False


def _normalize_owner_value(val: Any) -> Optional[str]:
    s = _clean_str(val)
    if not s:
        return None
    up = s.upper()
    if up in ("WMS", "S2", "S2-WMS", "WAREHOUSE", "STORAGE") or "仓储" in s:
        return "WMS"
    if up in ("PSMS", "S1", "S1-PSMS") or "工艺" in s:
        return "PSMS"
    return None


def classify_exception(
    raw_exception_id: Any,
    raw_exception: Any,
    raw_exception_owner: Any = None,
) -> Tuple[Optional[str], Optional[str], Optional[str], List[Dict[str, Any]]]:
    """
    解析工艺/仓储异常信息并严格区分归属（对齐 2026-12-22 工艺侧确认单）：
    - 优先采信 S1 顶层 exceptionOwner（PSMS / WMS / null）；
    - 仅采信正式 exceptionId / exception_id，绝不把仓储 eventId / countId 错当成 exceptionId；
    - 保留 locationCode、countId、eventId 供前端仅展示（无正式 exceptionId 时前端不生成跳转链接）。
    返回: (exception_id, exception_summary, exception_owner['PSMS'|'WMS'|None], normalized_exceptions_list)
    """
    top_owner = _normalize_owner_value(raw_exception_owner)
    exc_id = _clean_str(raw_exception_id)
    summary: Optional[str] = None
    exc_list: List[Dict[str, Any]] = []

    def _detect_owner(explicit_owner: Optional[str], eid: Optional[str], hint: str, text: str) -> Optional[str]:
        norm_exp = _normalize_owner_value(explicit_owner)
        if norm_exp:
            return norm_exp
        h_up = (hint or "").strip().upper()
        id_up = (eid or "").strip().upper()
        t_all = f"{h_up} {text or ''}"
        if any(kw in h_up for kw in ("WMS", "S2", "WAREHOUSE", "STORAGE")) or any(
            kw in t_all for kw in ("仓储异常", "归属仓储", "WMS异常", "S2-WMS")
        ):
            return "WMS"
        if id_up.startswith(("WMS-", "WMS_", "CC-", "KC-")):
            return "WMS"
        if top_owner:
            return top_owner
        if eid or text:
            return "PSMS"
        return None

    def _extract_dict_item(item: Dict[str, Any]) -> Dict[str, Any]:
        # 严禁拿 eventId 或 countId 充当正式 exceptionId
        item_eid = _clean_str(item.get("exceptionId") if "exceptionId" in item else item.get("exception_id"))
        item_event_id = _clean_str(item.get("eventId") or item.get("event_id"))
        item_loc = _clean_str(item.get("locationCode") or item.get("location_code") or item.get("location"))
        item_count_id = _clean_str(item.get("countId") or item.get("count_id"))
        item_sum = _clean_str(
            item.get("message")
            or item.get("summary")
            or item.get("title")
            or item.get("reason")
            or item.get("description")
        )
        item_hint = " ".join(
            filter(
                None,
                [
                    _clean_str(item.get("owner")),
                    _clean_str(item.get("sourceSystem")),
                    _clean_str(item.get("source_system")),
                    _clean_str(item.get("system")),
                    _clean_str(item.get("domain")),
                    _clean_str(item.get("category")),
                    _clean_str(item.get("type")),
                ],
            )
        )
        item_owner = _detect_owner(
            item.get("owner") or item.get("exceptionOwner"),
            item_eid,
            item_hint,
            item_sum or "",
        )
        return {
            "exceptionId": item_eid,
            "summary": item_sum,
            "owner": item_owner,
            "status": _clean_str(item.get("status")),
            "locationCode": item_loc,
            "countId": item_count_id,
            "eventId": item_event_id,
        }

    if isinstance(raw_exception, dict):
        norm = _extract_dict_item(raw_exception)
        if not exc_id:
            exc_id = norm["exceptionId"]
        eff_owner = top_owner or norm["owner"]
        norm["exceptionId"] = exc_id
        norm["owner"] = eff_owner
        if exc_id or norm["summary"] or norm["locationCode"] or norm["eventId"]:
            exc_list.append(norm)
        return exc_id, norm["summary"], eff_owner, exc_list

    if isinstance(raw_exception, list):
        for item in raw_exception:
            if isinstance(item, dict):
                norm = _extract_dict_item(item)
                if norm["exceptionId"] or norm["summary"] or norm["locationCode"] or norm["eventId"]:
                    exc_list.append(norm)
            else:
                txt = _clean_str(item)
                if txt:
                    exc_list.append({
                        "exceptionId": None,
                        "summary": txt,
                        "owner": _detect_owner(None, None, "", txt),
                        "status": None,
                        "locationCode": None,
                        "countId": None,
                        "eventId": None,
                    })
        primary = exc_list[0] if exc_list else None
        if primary:
            eff_id = exc_id or primary["exceptionId"]
            eff_sum = primary["summary"]
            eff_owner = top_owner or primary["owner"]
            return eff_id, eff_sum, eff_owner, exc_list
        eff_owner = _detect_owner(top_owner, exc_id, "", "")
        return exc_id, None, eff_owner, exc_list

    summary = _clean_str(raw_exception)
    owner = _detect_owner(top_owner, exc_id, "", summary or "")
    if exc_id or summary:
        exc_list.append({
            "exceptionId": exc_id,
            "summary": summary,
            "owner": owner,
            "status": None,
            "locationCode": None,
            "countId": None,
            "eventId": None,
        })
    return exc_id, summary, owner, exc_list


def merge_plans_and_executions(
    plans_payload: Dict[str, Any],
    executions_payload: Dict[str, Any],
) -> Tuple[bool, Optional[int], List[Dict[str, Any]], str]:
    """
    严格按外层 revision 一致性校验，并仅按 taskId 合并计划与执行记录。
    - 严禁按 planId、数组下标或 plan.version == execution.version 匹配；
    - 工艺实际完成量 (completedQty)、仓储收货量 (receivedQty) 与工序百分比 (progress) 分别保留；
    - 空字段保持 None，绝不自行推断设备位置或伪造进度。
    """
    if not isinstance(plans_payload, dict) or not isinstance(executions_payload, dict):
        return False, None, [], "INVALID_PAYLOAD"

    rev_p = plans_payload.get("revision")
    rev_e = executions_payload.get("revision")
    if not (_is_valid_revision(rev_p) and _is_valid_revision(rev_e)):
        return False, None, [], "INVALID_REVISION"
    if rev_p != rev_e:
        return False, None, [], "REVISION_MISMATCH"

    plans_data = plans_payload.get("data")
    execs_data = executions_payload.get("data")
    if not isinstance(plans_data, list) or not isinstance(execs_data, list):
        return False, None, [], "INVALID_DATA_ARRAY"

    plans_by_task: Dict[str, Dict[str, Any]] = {}
    plan_order: List[str] = []
    for row in plans_data:
        if not isinstance(row, dict):
            continue
        tid = _clean_str(row.get("taskId"))
        if not tid:
            continue
        if tid not in plans_by_task:
            plan_order.append(tid)
        plans_by_task[tid] = row

    execs_by_task: Dict[str, Dict[str, Any]] = {}
    exec_order: List[str] = []
    for row in execs_data:
        if not isinstance(row, dict):
            continue
        tid = _clean_str(row.get("taskId"))
        if not tid:
            continue
        if tid not in execs_by_task:
            exec_order.append(tid)
        execs_by_task[tid] = row

    ordered_task_ids: List[str] = []
    seen = set()
    for tid in exec_order + plan_order:
        if tid not in seen:
            seen.add(tid)
            ordered_task_ids.append(tid)

    merged: List[Dict[str, Any]] = []
    for tid in ordered_task_ids:
        p = plans_by_task.get(tid)
        e = execs_by_task.get(tid)

        plan_version = _clean_str(p.get("version")) if p else None
        exec_version_raw = e.get("version") if e else None
        exec_version = exec_version_raw if isinstance(exec_version_raw, int) and not isinstance(exec_version_raw, bool) else _clean_number(exec_version_raw)

        status = _clean_str(e.get("status")) if e else None
        is_archived = _is_archived_status(status)

        exc_id, exc_summary, exc_owner, exc_list = classify_exception(
            e.get("exceptionId") if e else None,
            e.get("exception") if e else None,
            e.get("exceptionOwner") if e else None,
        )

        raw_blocked = e.get("blocked") if e else None
        blocked = bool(raw_blocked) if isinstance(raw_blocked, bool) else None

        unit = (_clean_str(e.get("unit")) if e else None) or (_clean_str(p.get("unit")) if p else None)
        route = (_clean_str(p.get("route")) if p else None) or (_clean_str(e.get("route")) if e else None)
        cargo = (_clean_str(p.get("cargo")) if p else None) or (_clean_str(e.get("cargo")) if e else None)
        spec = (_clean_str(p.get("spec")) if p else None) or (_clean_str(e.get("spec")) if e else None)

        merged.append({
            "taskId": tid,
            "hasPlan": p is not None,
            "hasExecution": e is not None,
            # 计划侧字段（仅作参考，version 为原单版本字符串）
            "planId": _clean_str(p.get("planId")) if p else None,
            "planVersion": plan_version,
            "lineId": _clean_str(p.get("lineId")) if p else None,
            "route": route,
            "cargo": cargo,
            "spec": spec,
            "plannedQty": _clean_number(p.get("plannedQty")) if p else None,
            "area": _clean_str(p.get("area")) if p else None,
            "startAt": _clean_str(p.get("startAt")) if p else None,
            "endAt": _clean_str(p.get("endAt")) if p else None,
            # 执行侧字段（version 为工序记录数；三大数量/百分比严格分列；缺失置 None 不与 0 混用）
            "executionVersion": exec_version,
            "stage": _clean_str(e.get("stage")) if e else None,
            "step": _clean_number(e.get("step")) if e else None,
            "node": _clean_str(e.get("node")) if e else None,
            "status": status,
            "isArchived": is_archived,
            "closeReason": _clean_str(e.get("closeReason")) if e else None,
            "progress": _clean_number(e.get("progress")) if e else None,
            "completedQty": _clean_number(e.get("completedQty")) if e else None,
            "receivedQty": _clean_number(e.get("receivedQty")) if e else None,
            "unit": unit,
            "device": _clean_str(e.get("device")) if e else None,
            "workPosition": _clean_str(e.get("workPosition")) if e else None,
            "location": _clean_str(e.get("location")) if e else None,
            "track": _clean_str(e.get("track")) if e else None,
            "storage": _clean_str(e.get("storage")) if e else None,
            "waitReason": _clean_str(e.get("waitReason")) if e else None,
            "blocked": blocked,
            "exceptionId": exc_id,
            "exception": exc_summary,
            "exceptionOwner": exc_owner,
            "exceptions": exc_list,
            "updatedAt": _clean_str(e.get("updatedAt")) if e else None,
        })

    return True, rev_p, merged, "OK"


class PsmsAdapterConfig:
    def __init__(
        self,
        enabled: bool = False,
        base_url: str = "",
        plans_path: str = "/api/v1/process/plans",
        executions_path: str = "/api/v1/process/executions",
        read_token: str = "",
        timeout_sec: float = 4.0,
        refresh_interval_ms: int = 3000,
        page_base_url: str = "",
        snapshot_max_retries: int = 2,
        project_id: str = "PROJECT_B",
        allowed_projects: Optional[Tuple[str, ...]] = None,
        allowed_regions: Tuple[str, ...] = ("SHEN_TIE", "XIZANG_TIE", "WUHAN_TIE"),
        active_region: str = "SHEN_TIE",
        require_client_auth: bool = False,
    ):
        self.enabled = enabled
        self.base_url = (base_url or "").rstrip("/")
        self.plans_path = _normalize_psms_path(plans_path, "/api/v1/process/plans")
        self.executions_path = _normalize_psms_path(executions_path, "/api/v1/process/executions")
        self.read_token = read_token or ""
        self.timeout_sec = timeout_sec
        self.refresh_interval_ms = refresh_interval_ms
        self.page_base_url = (page_base_url or "").rstrip("/")
        self.snapshot_max_retries = snapshot_max_retries
        self.project_id = (project_id or "PROJECT_B").strip()
        self.allowed_projects = tuple(p.strip() for p in (allowed_projects or ()) if p and p.strip())
        self.allowed_regions = tuple(r.strip().upper() for r in allowed_regions if r.strip()) or ("SHEN_TIE",)
        self.active_region = (active_region or "SHEN_TIE").strip().upper()
        self.require_client_auth = require_client_auth

    @classmethod
    def from_env(cls) -> "PsmsAdapterConfig":
        # 对齐 2026-12-22 确认单：获准前默认保持 DTS_PSMS_ENABLED=0，仅在网关、来源与凭据均就绪后开启
        base_url = (
            _env("DTS_PSMS_BASE_URL")
            or _env("DTS_UPSTREAM_PSMS")
            or _env("PSMS_BASE_URL")
            or ""
        )
        regions_raw = _env("DTS_ALLOWED_REGIONS", "SHEN_TIE,XIZANG_TIE,WUHAN_TIE")
        regions = tuple(x.strip().upper() for x in regions_raw.split(",") if x.strip())
        projects_raw = _env("DTS_ALLOWED_PROJECTS", "")
        projects = tuple(x.strip() for x in projects_raw.split(",") if x.strip()) if projects_raw else ()
        return cls(
            enabled=_parse_bool(_env("DTS_PSMS_ENABLED", "0"), False),
            base_url=base_url,
            plans_path=_env("DTS_PSMS_PLANS_PATH", "/api/v1/process/plans"),
            executions_path=_env("DTS_PSMS_EXECUTIONS_PATH", "/api/v1/process/executions"),
            read_token=_env("GY_DTS_READ_TOKEN") or _env("DTS_PSMS_READ_TOKEN", ""),
            timeout_sec=_parse_float(_env("DTS_PSMS_TIMEOUT_SEC", "4.0"), 4.0, 0.2, 30.0),
            refresh_interval_ms=_parse_int(_env("DTS_PSMS_REFRESH_MS", "3000"), 3000, 1000, 60000),
            page_base_url=_env("DTS_PSMS_PAGE_BASE_URL", ""),
            snapshot_max_retries=_parse_int(_env("DTS_PSMS_SNAPSHOT_MAX_RETRIES", "2"), 2, 0, 5),
            project_id=_env("DTS_PROJECT_ID", "PROJECT_B"),
            allowed_projects=projects or None,
            allowed_regions=regions or ("SHEN_TIE",),
            active_region=_env("DTS_ACTIVE_REGION", "SHEN_TIE"),
            require_client_auth=_parse_bool(_env("DTS_REQUIRE_CLIENT_AUTH", "0"), False),
        )


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class PsmsReadonlyAdapter:
    """
    S1 工艺管理系统专用只读适配器：
    - 仅允许 GET 到 plans_path / executions_path；
    - 服务端携带 Authorization: Bearer <GY_DTS_READ_TOKEN>，不暴露给浏览器；
    - 维护按 (region_id, task_id) 隔离的最近一致完整快照，不可达/403/超时/revision 不一致时保留旧快照并显式标 stale。
    """

    def __init__(self, config: Optional[PsmsAdapterConfig] = None):
        self.config = config or PsmsAdapterConfig.from_env()
        self._lock = threading.Lock()
        self._last_good_progress: Dict[Tuple[str, str], Dict[str, Any]] = {}
        self._last_good_raw: Dict[Tuple[str, str, str], Dict[str, Any]] = {}
        # 会话内观察到的工艺异常登记簿（按 region 隔离，仅来自真实轮询到的正式 exceptionId 且归属 PSMS）：
        # 支撑 2026-12-23 李润泽首轮联调要求“同一工单两次挂起保留各自 exceptionId、恢复后分别点开复核”；
        # 纯内存只读观察记录，不调用任何 S1 历史写/读额外接口，上游恢复后当前异常清空也不丢失已观察编号。
        self._observed_psms_exceptions: Dict[str, Dict[Tuple[str, str], Dict[str, Any]]] = {}
        self._last_status_summary: Dict[str, Any] = {
            "enabled": self.config.enabled,
            "configured": bool(self.config.base_url),
            "tokenConfigured": bool(self.config.read_token),
            "lastRevision": None,
            "lastSuccessAt": None,
            "lastErrorCode": None,
        }

    def check_scope(
        self,
        region_id: Optional[str],
        project_id: Optional[str] = None,
        headers: Optional[Dict[str, str]] = None,
    ) -> Tuple[bool, int, str, str, str]:
        """
        按项目、区域及业务权限校验客户端请求（兼容动态新建项目 PROJECT_C / PROJECT_D 等，不再写死拒绝非 PROJECT_B）。
        返回: (allowed, http_status, error_code, error_message, normalized_region)
        """
        if self.config.require_client_auth:
            hdrs = {k.lower(): v for k, v in (headers or {}).items()}
            has_identity = bool(
                hdrs.get("x-dts-auth-user")
                or hdrs.get("x-auth-user")
                or hdrs.get("cookie")
                or hdrs.get("authorization")
            )
            if not has_identity:
                return False, 401, "DTS_AUTH_REQUIRED", "缺少 DTS 门户/网关身份认证上下文", ""

        req_proj = (project_id or "").strip()
        if req_proj and not _SCOPE_ID_RE.match(req_proj):
            return False, 400, "INVALID_PROJECT_ID", f"非法项目编码格式: {req_proj}", ""
        norm_proj = req_proj or self.config.project_id
        if self.config.allowed_projects and "*" not in self.config.allowed_projects:
            if norm_proj not in self.config.allowed_projects:
                return False, 403, "PROJECT_SCOPE_FORBIDDEN", f"未授权的项目范围: {norm_proj}", ""

        raw_reg = (region_id or "").strip()
        if raw_reg and not _SCOPE_ID_RE.match(raw_reg):
            return False, 400, "INVALID_REGION_ID", f"非法区域编码格式: {raw_reg}", ""
        norm_region = (raw_reg or self.config.active_region).upper()
        # 仅当请求落在默认活跃项目且未放开全区域时，校验该项目的区域白名单；
        # 动态新项目（如 PROJECT_C / PROJECT_D）允许携带自有区域编码并在下游严格空数据隔离。
        if norm_proj == self.config.project_id and "*" not in self.config.allowed_regions:
            if norm_region not in self.config.allowed_regions:
                return False, 403, "REGION_SCOPE_FORBIDDEN", f"未授权的区域范围: {norm_region}", ""

        return True, 200, "", "", norm_region

    def _build_upstream_url(self, endpoint_kind: str, task_id: Optional[str] = None) -> str:
        # 严格限定只允许两条预配置 GET 路径
        if endpoint_kind == "plans":
            path = self.config.plans_path
        elif endpoint_kind == "executions":
            path = self.config.executions_path
        else:
            raise ValueError(f"Unsupported PSMS endpoint kind: {endpoint_kind}")

        url = f"{self.config.base_url}{path}"
        tid = _clean_str(task_id)
        if tid:
            url = f"{url}?{urllib.parse.urlencode({'taskId': tid})}"
        return url

    def _fetch_get_json(
        self,
        endpoint_kind: str,
        region_id: str,
        task_id: Optional[str] = None,
    ) -> Tuple[bool, int, Optional[Dict[str, Any]], str, str]:
        """
        执行单次受控 GET 请求。
        返回: (ok, upstream_http_status, payload_dict, error_code, error_message)
        """
        if not self.config.base_url:
            return (
                False,
                0,
                None,
                "UPSTREAM_NOT_CONFIGURED",
                "尚未配置获准的 S1 工艺只读服务地址（DTS_PSMS_BASE_URL）",
            )
        if _is_forbidden_twin_copy_port(self.config.base_url):
            return (
                False,
                0,
                None,
                "INVALID_UPSTREAM_PORT",
                "配置错误：端口 5193 为孪生副本端口，禁止作为 S1 工艺源",
            )

        url = self._build_upstream_url(endpoint_kind, task_id=task_id)
        req_headers = {
            "Accept": "application/json",
            "X-DTS-Project-Id": self.config.project_id,
            "X-DTS-Region-Id": region_id,
        }
        if self.config.read_token:
            req_headers["Authorization"] = f"Bearer {self.config.read_token}"

        # 强约束 method="GET"，绝不发任何写方法
        req = urllib.request.Request(url, data=None, method="GET", headers=req_headers)
        opener = urllib.request.build_opener(_NoRedirect())
        try:
            resp = opener.open(req, timeout=self.config.timeout_sec)
            raw = resp.read().decode("utf-8", "replace")
            st = resp.status
        except urllib.error.HTTPError as err:
            st = err.code
            if st == 400:
                return False, 400, None, "UPSTREAM_BAD_REQUEST", "S1 工艺只读接口拒绝非法查询参数（HTTP 400）"
            if st == 403:
                return False, 403, None, "UPSTREAM_FORBIDDEN", "S1 工艺只读接口鉴权失败（HTTP 403，请核查服务端 GY_DTS_READ_TOKEN 凭据）"
            if st == 401:
                return False, 401, None, "UPSTREAM_UNAUTHORIZED", "S1 工艺只读接口未通过认证（HTTP 401）"
            if st == 405:
                return False, 405, None, "UPSTREAM_METHOD_NOT_ALLOWED", "S1 工艺接口拒绝非 GET 方法（HTTP 405）"
            return False, st, None, f"UPSTREAM_HTTP_{st}", f"S1 工艺只读接口返回异常状态码 HTTP {st}"
        except (socket.timeout, TimeoutError):
            return False, 0, None, "UPSTREAM_TIMEOUT", f"S1 工艺只读接口请求超时（>{self.config.timeout_sec:.1f}s）"
        except urllib.error.URLError as err:
            if isinstance(err.reason, (socket.timeout, TimeoutError)):
                return False, 0, None, "UPSTREAM_TIMEOUT", f"S1 工艺只读接口请求超时（>{self.config.timeout_sec:.1f}s）"
            reason_txt = _sanitize_error_message(str(err.reason), self.config.read_token)
            return False, 0, None, "UPSTREAM_UNREACHABLE", f"S1 工艺只读接口不可达（{reason_txt[:80]}）"
        except Exception as err:
            reason_txt = _sanitize_error_message(f"{type(err).__name__}: {err}", self.config.read_token)
            return False, 0, None, "UPSTREAM_ERROR", f"S1 工艺只读接口读取异常（{reason_txt[:80]}）"

        if st != 200:
            return False, st, None, f"UPSTREAM_HTTP_{st}", f"S1 工艺只读接口返回非 200 状态码（HTTP {st}）"

        try:
            payload = json.loads(raw)
        except Exception:
            return False, st, None, "INVALID_JSON", "S1 工艺只读接口响应非合法 JSON"

        if not isinstance(payload, dict) or not _is_valid_revision(payload.get("revision")) or not isinstance(payload.get("data"), list):
            return False, st, None, "INVALID_PAYLOAD", "S1 工艺只读接口响应不符合 {revision, data: [...]} 契约"

        return True, st, payload, "", ""

    def get_raw_proxy(
        self,
        endpoint_kind: str,
        region_id: str,
        task_id: Optional[str] = None,
        project_id: Optional[str] = None,
    ) -> Tuple[int, Dict[str, Any]]:
        """
        单路受控只读代理（/api/v1/dts/process/plans 或 /api/v1/dts/process/executions）。
        不暴露 GY_DTS_READ_TOKEN，空列表诚实返回，失败返回结构化错误（HTTP 502）且绝不切回模拟值。
        """
        norm_proj = (project_id or "").strip() or self.config.project_id
        is_proj_isolated = norm_proj != self.config.project_id
        norm_region = (region_id or self.config.active_region).strip().upper()
        tid = _clean_str(task_id)

        if not self.config.enabled:
            return 200, {
                "ok": False,
                "enabled": False,
                "projectId": norm_proj,
                "projectIsolated": is_proj_isolated,
                "regionId": norm_region,
                "regionIsolated": is_proj_isolated or norm_region != self.config.active_region,
                "revision": None,
                "data": [],
                "stale": False,
                "lastSuccessAt": None,
                "refreshIntervalMs": self.config.refresh_interval_ms,
                "psmsPageBaseUrl": self.config.page_base_url,
                "errorCode": "PSMS_DISABLED",
                "errorMessage": "S1 工艺只读适配器已通过开关 DTS_PSMS_ENABLED=0 关闭",
            }

        if is_proj_isolated or norm_region != self.config.active_region:
            return 200, {
                "ok": True,
                "enabled": True,
                "projectId": norm_proj,
                "projectIsolated": is_proj_isolated,
                "regionId": norm_region,
                "regionIsolated": is_proj_isolated or norm_region != self.config.active_region,
                "revision": 0,
                "data": [],
                "stale": False,
                "lastSuccessAt": _now_iso(),
                "refreshIntervalMs": self.config.refresh_interval_ms,
                "psmsPageBaseUrl": self.config.page_base_url,
                "errorCode": "",
                "errorMessage": "",
            }

        ok, up_st, payload, err_code, err_msg = self._fetch_get_json(endpoint_kind, norm_region, task_id=tid)
        cache_key = (endpoint_kind, norm_proj, norm_region, tid or "*")
        if ok and payload is not None:
            now_iso = _now_iso()
            with self._lock:
                self._last_good_raw[cache_key] = {
                    "revision": payload["revision"],
                    "data": copy.deepcopy(payload["data"]),
                    "lastSuccessAt": now_iso,
                }
            return 200, {
                "ok": True,
                "enabled": True,
                "projectId": norm_proj,
                "projectIsolated": False,
                "regionId": norm_region,
                "regionIsolated": False,
                "upstreamStatus": up_st,
                "revision": payload["revision"],
                "data": payload["data"],
                "stale": False,
                "lastSuccessAt": now_iso,
                "refreshIntervalMs": self.config.refresh_interval_ms,
                "psmsPageBaseUrl": self.config.page_base_url,
                "errorCode": "",
                "errorMessage": "",
            }

        with self._lock:
            prev = copy.deepcopy(self._last_good_raw.get(cache_key))
        return 502, {
            "ok": False,
            "enabled": True,
            "projectId": norm_proj,
            "projectIsolated": False,
            "regionId": norm_region,
            "regionIsolated": False,
            "upstreamStatus": up_st,
            "revision": prev["revision"] if prev else None,
            "data": prev["data"] if prev else [],
            "stale": True,
            "lastSuccessAt": prev["lastSuccessAt"] if prev else None,
            "refreshIntervalMs": self.config.refresh_interval_ms,
            "psmsPageBaseUrl": self.config.page_base_url,
            "errorCode": err_code,
            "errorMessage": err_msg,
        }

    def _record_and_list_observed_psms(self, region_id: str, items: Optional[List[Dict[str, Any]]] = None) -> List[Dict[str, Any]]:
        """在锁内更新并返回当前区域已观察到的工艺异常列表（按 taskId + exceptionId 去重，最新观察在前）。"""
        with self._lock:
            if region_id != self.config.active_region:
                return []
            bucket = self._observed_psms_exceptions.setdefault(region_id, {})
            if items:
                now_iso = _now_iso()
                for it in items:
                    tid = _clean_str(it.get("taskId"))
                    if not tid:
                        continue
                    for ex in (it.get("exceptions") or []):
                        if not isinstance(ex, dict):
                            continue
                        ex_id = _clean_str(ex.get("exceptionId"))
                        ex_owner = ex.get("owner")
                        # 严格只登记正式工艺异常（owner=='PSMS' 且有正式 exceptionId）；绝不登记 WMS 异常或空编号原因
                        if ex_id and ex_owner == "PSMS":
                            key = (tid, ex_id)
                            prev = bucket.get(key)
                            entry = {
                                "taskId": tid,
                                "exceptionId": ex_id,
                                "summary": _clean_str(ex.get("summary")) or _clean_str(it.get("exception")),
                                "owner": "PSMS",
                                "isCurrent": bool(it.get("exceptionId") == ex_id and not it.get("isArchived")),
                                "status": _clean_str(it.get("status")),
                                "firstObservedAt": prev["firstObservedAt"] if prev else now_iso,
                                "lastObservedAt": now_iso,
                                "lastRevision": it.get("observedRevision"),
                            }
                            bucket[key] = entry
            # 精确重算每条观察记录的 isCurrent（仅覆盖本批次真实拉到的工单；未拉到的工单保持原标志）
            if items is not None:
                current_by_task = {}
                for it in (items or []):
                    tid = _clean_str(it.get("taskId"))
                    if tid:
                        current_by_task[tid] = (None if it.get("isArchived") else _clean_str(it.get("exceptionId")))
                for key in list(bucket.keys()):
                    if key[0] in current_by_task:
                        cur_id = current_by_task[key[0]]
                        bucket[key]["isCurrent"] = bool(cur_id and cur_id == key[1])
            result = list(bucket.values())
            # 最新观察时间倒序，同时间按 taskId/exceptionId 稳定排序
            result.sort(key=lambda x: (x.get("lastObservedAt") or "", x.get("taskId") or "", x.get("exceptionId") or ""), reverse=True)
            return [dict(x) for x in result]

    def get_progress_snapshot(
        self,
        region_id: str,
        task_id: Optional[str] = None,
        project_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        """
        核心一致性合并接口：并发读取 plans + executions，仅当外层 revision 一致时按 taskId 组合展示；
        不一致自动重读；持续不一致或上游故障/超时/403 时保留上次完整快照并标注 stale 与 lastSuccessAt，
        严禁自动切回模拟值。支持跨项目参数化隔离（非默认活跃项目直接返回空隔离视图，不串出 PROJECT_B 数据）。
        """
        norm_proj = (project_id or "").strip() or self.config.project_id
        is_proj_isolated = norm_proj != self.config.project_id
        norm_region = (region_id or self.config.active_region).strip().upper()
        tid = _clean_str(task_id)

        if not self.config.enabled:
            return {
                "ok": False,
                "enabled": False,
                "source": "S1_PSMS_DISABLED",
                "projectId": norm_proj,
                "projectIsolated": is_proj_isolated,
                "regionId": norm_region,
                "regionIsolated": is_proj_isolated or norm_region != self.config.active_region,
                "revision": None,
                "stale": False,
                "lastSuccessAt": None,
                "refreshIntervalMs": self.config.refresh_interval_ms,
                "psmsPageBaseUrl": self.config.page_base_url,
                "upstreamStatus": 0,
                "attempts": 0,
                "errorCode": "PSMS_DISABLED",
                "errorMessage": "S1 工艺只读适配器已关闭（DTS_PSMS_ENABLED=0）",
                "items": [],
                "activeItems": [],
                "archivedItems": [],
                "observedExceptions": [],
                "counts": {"total": 0, "active": 0, "archived": 0, "blocked": 0, "withException": 0},
            }

        if is_proj_isolated:
            now_iso = _now_iso()
            return {
                "ok": True,
                "enabled": True,
                "source": "PROJECT_ISOLATED",
                "projectId": norm_proj,
                "projectIsolated": True,
                "regionId": norm_region,
                "regionIsolated": True,
                "revision": 0,
                "stale": False,
                "lastSuccessAt": now_iso,
                "refreshIntervalMs": self.config.refresh_interval_ms,
                "psmsPageBaseUrl": self.config.page_base_url,
                "upstreamStatus": 200,
                "attempts": 0,
                "errorCode": "",
                "errorMessage": "",
                "items": [],
                "activeItems": [],
                "archivedItems": [],
                "observedExceptions": [],
                "counts": {"total": 0, "active": 0, "archived": 0, "blocked": 0, "withException": 0},
            }

        if norm_region != self.config.active_region:
            now_iso = _now_iso()
            return {
                "ok": True,
                "enabled": True,
                "source": "REGION_ISOLATED",
                "projectId": norm_proj,
                "projectIsolated": False,
                "regionId": norm_region,
                "regionIsolated": True,
                "revision": 0,
                "stale": False,
                "lastSuccessAt": now_iso,
                "refreshIntervalMs": self.config.refresh_interval_ms,
                "psmsPageBaseUrl": self.config.page_base_url,
                "upstreamStatus": 200,
                "attempts": 0,
                "errorCode": "",
                "errorMessage": "",
                "items": [],
                "activeItems": [],
                "archivedItems": [],
                "observedExceptions": [],
                "counts": {"total": 0, "active": 0, "archived": 0, "blocked": 0, "withException": 0},
            }

        cache_key = (norm_proj, norm_region, tid or "*")
        max_attempts = 1 + self.config.snapshot_max_retries
        last_err_code = ""
        last_err_msg = ""
        last_up_status = 0
        attempts_used = 0

        for attempt in range(1, max_attempts + 1):
            attempts_used = attempt
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                f_plans = pool.submit(self._fetch_get_json, "plans", norm_region, tid)
                f_execs = pool.submit(self._fetch_get_json, "executions", norm_region, tid)
                ok_p, st_p, pay_p, ec_p, em_p = f_plans.result()
                ok_e, st_e, pay_e, ec_e, em_e = f_execs.result()

            if not ok_p or not ok_e:
                last_err_code = ec_p if not ok_p else ec_e
                last_err_msg = em_p if not ok_p else em_e
                last_up_status = st_p if not ok_p else st_e
                # 400/401/403/405 或配置错误不盲目重试
                if last_err_code in (
                    "UPSTREAM_BAD_REQUEST",
                    "UPSTREAM_FORBIDDEN",
                    "UPSTREAM_UNAUTHORIZED",
                    "UPSTREAM_METHOD_NOT_ALLOWED",
                    "INVALID_UPSTREAM_PORT",
                    "UPSTREAM_NOT_CONFIGURED",
                ):
                    break
                if attempt < max_attempts:
                    time.sleep(0.05)
                continue

            matched, rev, items, merge_reason = merge_plans_and_executions(pay_p or {}, pay_e or {})
            if matched and rev is not None:
                now_iso = _now_iso()
                active_items = [x for x in items if not x["isArchived"]]
                archived_items = [x for x in items if x["isArchived"]]
                counts = {
                    "total": len(items),
                    "active": len(active_items),
                    "archived": len(archived_items),
                    "blocked": sum(1 for x in active_items if x.get("blocked") is True),
                    "withException": sum(1 for x in items if x.get("exceptionId") or x.get("exception")),
                }
                for it in items:
                    it["observedRevision"] = rev
                observed = self._record_and_list_observed_psms(norm_region, items)
                result = {
                    "ok": True,
                    "enabled": True,
                    "source": "LIVE_S1_PSMS",
                    "projectId": norm_proj,
                    "projectIsolated": False,
                    "regionId": norm_region,
                    "regionIsolated": False,
                    "revision": rev,
                    "stale": False,
                    "lastSuccessAt": now_iso,
                    "refreshIntervalMs": self.config.refresh_interval_ms,
                    "psmsPageBaseUrl": self.config.page_base_url,
                    "upstreamStatus": 200,
                    "attempts": attempts_used,
                    "errorCode": "",
                    "errorMessage": "",
                    "items": items,
                    "activeItems": active_items,
                    "archivedItems": archived_items,
                    "observedExceptions": observed,
                    "counts": counts,
                }
                with self._lock:
                    self._last_good_progress[cache_key] = copy.deepcopy(result)
                    self._last_status_summary = {
                        "enabled": True,
                        "configured": True,
                        "tokenConfigured": bool(self.config.read_token),
                        "lastRevision": rev,
                        "lastSuccessAt": now_iso,
                        "lastErrorCode": None,
                        "activeCount": counts["active"],
                        "archivedCount": counts["archived"],
                    }
                return result

            # revision 不一致：继续重读，直到达到最大重试次数
            last_err_code = merge_reason
            last_up_status = 200
            p_rev = (pay_p or {}).get("revision")
            e_rev = (pay_e or {}).get("revision")
            last_err_msg = f"计划与执行快照版本不一致（plans.revision={p_rev}, executions.revision={e_rev}），已保留上次完整快照"
            if attempt < max_attempts:
                time.sleep(0.04)

        # 失败或持续 revision 不一致：严格保留上次完整快照，禁止切回模拟值
        with self._lock:
            prev = copy.deepcopy(self._last_good_progress.get(cache_key))
            self._last_status_summary = {
                "enabled": True,
                "configured": True,
                "tokenConfigured": bool(self.config.read_token),
                "lastRevision": prev["revision"] if prev else None,
                "lastSuccessAt": prev["lastSuccessAt"] if prev else None,
                "lastErrorCode": last_err_code,
            }

        observed_now = self._record_and_list_observed_psms(norm_region, None)
        if prev:
            prev["ok"] = False
            prev["stale"] = True
            prev["upstreamStatus"] = last_up_status
            prev["attempts"] = attempts_used
            prev["errorCode"] = last_err_code
            prev["errorMessage"] = last_err_msg
            prev["observedExceptions"] = observed_now
            return prev

        return {
            "ok": False,
            "enabled": True,
            "source": "LIVE_S1_PSMS",
            "projectId": norm_proj,
            "projectIsolated": False,
            "regionId": norm_region,
            "regionIsolated": False,
            "revision": None,
            "stale": True,
            "lastSuccessAt": None,
            "refreshIntervalMs": self.config.refresh_interval_ms,
            "psmsPageBaseUrl": self.config.page_base_url,
            "upstreamStatus": last_up_status,
            "attempts": attempts_used,
            "errorCode": last_err_code or "UPSTREAM_UNAVAILABLE",
            "errorMessage": last_err_msg or "S1 工艺只读接口暂不可达，暂无历史快照",
            "items": [],
            "activeItems": [],
            "archivedItems": [],
            "observedExceptions": observed_now,
            "counts": {"total": 0, "active": 0, "archived": 0, "blocked": 0, "withException": 0},
        }

    def get_health_summary(self) -> Dict[str, Any]:
        with self._lock:
            summary = dict(self._last_status_summary)
        summary["plansPath"] = self.config.plans_path
        summary["executionsPath"] = self.config.executions_path
        summary["timeoutSec"] = self.config.timeout_sec
        summary["refreshIntervalMs"] = self.config.refresh_interval_ms
        summary["psmsPageBaseUrl"] = self.config.page_base_url
        summary["projectId"] = self.config.project_id
        summary["allowedProjects"] = list(self.config.allowed_projects)
        summary["dynamicProjectIsolation"] = not bool(self.config.allowed_projects and "*" not in self.config.allowed_projects)
        summary["allowedRegions"] = list(self.config.allowed_regions)
        # 严格不输出任何 token 或密码内容
        return summary
