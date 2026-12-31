# -*- coding: utf-8 -*-
"""DTS 三维纯动画回放只读网关适配器（契约二 4.1）。

安全与边界红线：
1. 全部对外服务（浏览器→DTS 网关）仅通过 HTTP GET 提供；回放任务索引与时间轴读取调 SYS 汇聚服务也严格使用 HTTP GET，绝不触发任何设备控制写请求；仅 DTS 网关后台异步上报自身页面点击审计埋点至 SYS 日志底座走受控机器 POST；
2. 不在 Python 进程里直连 openGauss；只通过内网 HTTP + X-SSO-Service-Token 调 Java SYS 接口
   （`GET /api/v1/sys/logs/task-events/tasks`、`GET /api/v1/sys/logs/task-events/tasks/{taskId}/timeline`、`POST /api/v1/sys/logs/task-events`）；
3. SYS 不可达 / 鉴权失败 / 超时：如实返回 `sysReachable=false` 或 502/503，绝不拿样例数据冒充真实任务的时间轴；
4. 契约标准样例回放包（`sourceKind = SAMPLE_REPLAY`）只按显式样例 taskId 提供，并在字段与 UI 明确标注“标准契约样例数据”，
   用于各业务方尚未上报任务日志前演示三维纯动画回放闭环；
5. 鉴权由 `dts_readonly_server.py` 的 `do_GET` 调 `_verify_dts_session` 完成（本模块不绕过会话校验）。
"""
from __future__ import annotations

import datetime as _dt
import json
import re
import threading
import time as _time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Callable, Optional

_TASK_ID_RE = re.compile(r"^[A-Za-z0-9_.:\-]{1,128}$")

# DTS 页面关键点击与回放控制埋点动作白名单（契约二第 3 节）
# 浏览器只通过 GET 把动作类型告诉网关，网关用已验签的会话用户名组装 CLICK 事件异步上报 SYS
UI_ACTION_MAP = {
    "play": "DTS_REPLAY_PLAY",
    "pause": "DTS_REPLAY_PAUSE",
    "seek": "DTS_REPLAY_SEEK",
    "rate_change": "DTS_REPLAY_RATE_CHANGE",
    "prev_step": "DTS_REPLAY_PREV_STEP",
    "next_step": "DTS_REPLAY_NEXT_STEP",
    "jump_step": "DTS_REPLAY_JUMP_STEP",
    "exception_locate": "DTS_REPLAY_EXCEPTION_LOCATE",
    "open_panel": "DTS_REPLAY_OPEN_PANEL",
    "close_panel": "DTS_REPLAY_CLOSE_PANEL",
    "exit_replay": "DTS_REPLAY_EXIT",
    # DTS 自身日常联查、外跳与多路视频监控交互埋点（26 次组会 P50 全系统操作日志覆盖）
    "select_device": "DTS_SELECT_DEVICE",
    "select_task": "DTS_SELECT_TASK",
    "jump_wms": "DTS_JUMP_WMS",
    "jump_scs": "DTS_JUMP_SCS",
    "jump_psms": "DTS_JUMP_PSMS",
    "jump_ehms": "DTS_JUMP_EHMS",
    "open_video": "DTS_OPEN_VIDEO",
    "video_grid": "DTS_VIDEO_GRID_CHANGE",
    "video_zoom": "DTS_VIDEO_ZOOM",
    "video_playback": "DTS_VIDEO_PLAYBACK_QUERY",
    "video_extract": "DTS_REPLAY_VIDEO_EXTRACT",
}
_UI_DETAIL_BAD_KEY_RE = re.compile(r"(?:password|token|ticket|secret|session|authorization|cookie)", re.I)

SAMPLE_STEEL_TASK_ID = "SAMPLE-STEEL-TL-GY000001"
SAMPLE_BULK_TASK_ID = "SAMPLE-BULK-FY-GY000002"
SAMPLE_SOURCE_LABEL = "标准契约样例数据（SAMPLE_REPLAY，非现场真实记录）"
SYS_SOURCE_LABEL = "SYS 任务日志汇聚库（sys.sys_task_event_log 真实审计事件）"


def _default_opener():
    """构建禁用自动重定向的 HTTP opener，保持与网关其余外部调用一致的收敛行为。"""
    class _NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            return None

    return urllib.request.build_opener(_NoRedirect())


def parse_iso_to_ms(value: Any) -> int:
    """把 ISO-8601 时间字符串解析为 epoch 毫秒；无法解析返回 0。"""
    if value is None:
        return 0
    s = str(value).strip()
    if not s:
        return 0
    # openGauss Timestamp 可能返回 '2026-12-25 10:00:00.123' 或带时区 '2026-12-25T02:00:00Z'
    norm = s.replace(" ", "T", 1)
    if norm.endswith("Z"):
        norm = norm[:-1] + "+00:00"
    # 兼容 "+0800" 形式时区
    if len(norm) >= 5 and (norm[-5] in "+-") and norm[-4:].isdigit() and ":" not in norm[-5:]:
        norm = norm[:-5] + norm[-5:-2] + ":" + norm[-2:]
    try:
        dt = _dt.datetime.fromisoformat(norm)
        if dt.tzinfo is None:
            # SYS Java formatTs 默认按本地时区格式化，无时区时按北京时间理解，避免服务器 UTC 时差 8h
            dt = dt.replace(tzinfo=_dt.timezone(_dt.timedelta(hours=8)))
        return int(dt.timestamp() * 1000)
    except Exception:
        return 0


def _ms_to_iso(ms: int) -> str:
    dt = _dt.datetime.fromtimestamp(ms / 1000.0, tz=_dt.timezone.utc)
    return dt.strftime("%Y-%m-%dT%H:%M:%S.") + f"{dt.microsecond // 1000:03d}Z"


# ---------------------------------------------------------------------------
# 契约标准样例回放包（SAMPLE_REPLAY）：严格遵循 PSMS/WMS/SCS 动作码与工序命名，
# 供各业务方尚未埋点接入前演示“任务下发 → 各工序 → 异常暂停 → 人工确认恢复 → 入库完成”闭环。
# ---------------------------------------------------------------------------

def _build_sample_events(
    task_id: str,
    subsystem_seq: list[tuple[str, str, str, str, str, str, str, str | None, str | None, int, str]],
) -> list[dict[str, Any]]:
    """subsystem_seq 元素:
    (subsystem, actionType, actionCode, actionTitle, deviceCode, locationCode, cargoInfo, targetLocation, statusOverride, offsetSec, stageHint)
    """
    base_ms = 1798160400000  # 2026-12-25 09:00:00+08:00 (2026-12-25T01:00:00Z) 固定基准（对齐 2026 年项目周期，可重复测试）
    out: list[dict[str, Any]] = []
    for idx, (sub, atype, acode, summary, dev, loc, cargo, tloc, st_override, off_sec, hint) in enumerate(subsystem_seq, start=1):
        status = st_override or ("EXCEPTION" if atype == "EXCEPTION" else "SUCCESS")
        out.append({
            "id": f"sample-{task_id}-{idx:03d}",
            "clientEventId": f"{sub}-{task_id}-step{idx:03d}",
            "taskId": task_id,
            "eventTime": _ms_to_iso(base_ms + off_sec * 1000),
            "eventTimeMs": base_ms + off_sec * 1000,
            "subsystemCode": sub,
            "actionType": atype,
            "actionCode": acode,
            "stepSeq": idx,
            "deviceCode": dev or None,
            "locationCode": loc or None,
            "targetLocationCode": tloc or None,
            "cargoInfo": cargo or None,
            "statusCode": status,
            "outcomeSummary": summary,
            "durationMs": None,
            "sourceKind": "SAMPLE_REPLAY",
            "username": "contract-sample" if atype == "BIZ_STEP" else "sca-duty-operator",
            "params": {"stageHint": hint},
        })
    return out


_STEEL_SAMPLE_SPEC = [
    ("PSMS", "BIZ_STEP", "TASK_CREATE", "PSMS 生成钢材卸车入库作业任务 TL-GY000001（螺纹钢 HRB400E Φ25 32.4t）", None, None, "螺纹钢 32.4t", None, None, 0, "task_create"),
    ("PSMS", "BIZ_STEP", "DISPATCH_ORDER", "工艺任务下发：指令门吊 CR-02 准备货4股道专列卸车", "CR-02", "TRACK-H4", "螺纹钢 32.4t", None, None, 12, "dispatch"),
    ("WMS", "BIZ_STEP", "RECEIVE_TASK", "WMS 接收作业委托并锁定 07 钢材跨库位 REBAR-BAY-07", None, "REBAR-BAY-07", "07 跨库位已锁定", None, None, 25, "dispatch"),
    ("SCS", "BIZ_STEP", "PERMIT_ISSUE", "SCS 签发作业安全许可：电子围栏布防、跨间防撞激光在线", "CR-02", "FENCE-BAY07", None, None, None, 40, "arrival"),
    ("DTS", "BIZ_STEP", "TRAIN_ARRIVED", "数字孪生确认东风4D专列沿货4进站停稳并自动对位", "LOCO-STEEL-01", "TRACK-H4", "7节露天平车", None, None, 90, "arrival"),
    ("WMS", "BIZ_STEP", "CRANE_HOOK_LOCK", "WMS 回执吊具闭锁确认：门吊磁力吊具对准第4节平车钢材", "CR-02", "REBAR-BAY-07", "钢材32.4t", None, None, 150, "gantry"),
    ("PSMS", "BIZ_STEP", "GANTRY_LIFT", "门吊高位起升 19.4m 越过 13m 桥吊横梁向月台吊运", "CR-02", "REBAR-BAY-07", "钢材32.4t", "APRON-BAY07", None, 240, "gantry"),
    ("SCS", "EXCEPTION", "ANTI_COLLISION_WARN", "SCS 防撞预警：月台交接区临时障碍物侵入安全包络，触发联锁暂停（急停保持）", "CR-02", "FENCE-BAY07", None, None, "EXCEPTION", 330, "gantry"),
    ("SCS", "BIZ_STEP", "MANUAL_CONFIRM_RECOVER", "现场安全员人工确认清障完成并复核授权，解除暂停恢复作业（★1.3.3）", "CR-02", "FENCE-BAY07", None, None, None, 390, "gantry"),
    ("WMS", "BIZ_STEP", "GANTRY_PLACE_APRON", "门吊将钢材平稳落放至月台交接位 ±0.000 并解锁", "CR-02", "APRON-BAY07", "钢材32.4t", "REBAR-BAY-07", None, 480, "bridge"),
    ("WMS", "BIZ_STEP", "BRIDGE_TRANSFER", "室内桥吊 BC-07 外伸接驳月台钢材并转运入 07 跨专用库位", "BC-07", "REBAR-BAY-07", "钢材32.4t", "REBAR-BAY-07", None, 600, "bridge"),
    ("WMS", "BIZ_STEP", "TRUCK_LOAD_BIND", "出库配载：平板车入场装车加固，完成 07 跨出库绑定", "BC-07", "REBAR-BAY-07", "钢材22.0t", "WB-TRUCK-01", None, 750, "truck"),
    ("WMS", "BIZ_STEP", "STOCK_IN_POST", "钢材入库过账完成：库存台账入账 32.4t，生成正式入库单号 RK-20261225-001", None, "REBAR-BAY-07", "入库32.4t", None, None, 840, "weigh_exit"),
    ("SCS", "BIZ_STEP", "PERMIT_CLOSE", "SCS 撤除作业临时联锁并归档作业安全许可", "CR-02", "FENCE-BAY07", None, None, None, 900, "weigh_exit"),
    ("PSMS", "BIZ_STEP", "TASK_COMPLETE", "PSMS 归档作业任务完成：回执单闭环，TaskID 全流程结束", None, "REBAR-BAY-07", "全流程完成", None, None, 960, "weigh_exit"),
]

_BULK_SAMPLE_SPEC = [
    ("PSMS", "BIZ_STEP", "TASK_CREATE", "PSMS 生成粉煤灰铁路散装卸车入仓任务 FY-GY000002（粉煤灰 35t）", None, None, "粉煤灰 35t", None, None, 0, "task_create"),
    ("PSMS", "BIZ_STEP", "DISPATCH_ORDER", "工艺任务下发：翻箱机 TIPPER-02 与筒仓 SILO-09 准备接料", "TIPPER-02", "TRACK-H2", "粉煤灰 35t", None, None, 15, "dispatch"),
    ("WMS", "BIZ_STEP", "SILO_RESERVE", "WMS 锁定 09 号筒仓 SILO-09 接料容量 3000t 余量", None, "SILO-09", "容量已预留", None, None, 30, "dispatch"),
    ("SCS", "BIZ_STEP", "PERMIT_ISSUE", "SCS 签发散料卸车联锁许可：仓顶除尘与负压风机联锁启动", "TIPPER-02", "SILO-09", None, None, None, 50, "arrival"),
    ("DTS", "BIZ_STEP", "TRAIN_ARRIVED", "散料专列 8 车 16 箱进站停稳，门吊准备抓取东锁位集装箱", "CR-BULK-02", "TRACK-H2", "20ft 散货箱", None, None, 110, "arrival"),
    ("WMS", "BIZ_STEP", "CONTAINER_LIFT", "门吊抓起集装箱落放至剪叉轨行翻箱机托架并锁销", "CR-BULK-02", "TRACK-H2", "35t 粉煤灰", None, None, 210, "gantry"),
    ("PSMS", "BIZ_STEP", "TIPPER_RAIL_IN", "翻箱机重载驶入卸料工位并对位抱夹", "TIPPER-02", "BULK-IN-SHED", "35t 粉煤灰", None, None, 320, "tipper"),
    ("SCS", "EXCEPTION", "BELLOWS_SEAL_FAULT", "SCS/设备异常：卸料橡胶密封套压紧反馈超时，触发防撒料联锁暂停", "TIPPER-02", "BULK-IN-SHED", None, None, "EXCEPTION", 420, "tipper"),
    ("PSMS", "BIZ_STEP", "MANUAL_CONFIRM_RECOVER", "现场班组复位密封压紧机构并人工确认恢复卸料", "TIPPER-02", "BULK-IN-SHED", None, None, None, 480, "tipper"),
    ("PSMS", "BIZ_STEP", "TIP_75_DEG", "翻箱机 75° 顺轨前倾卸料，经通廊→7° 斜槽输送入 SILO-09", "TIPPER-02", "SILO-09", "粉煤灰 35t", "SILO-09", None, 600, "tipper"),
    ("WMS", "BIZ_STEP", "CONTAINER_RETURN", "翻箱机回落 0° 拔销关门、东退露天位，门吊将空箱吊回平车", "CR-BULK-02", "TRACK-H2", "空箱复位", None, None, 760, "return"),
    ("WMS", "BIZ_STEP", "TRUCK_BULK_LOAD", "仓底装载机 LOADER-02 定量装车 32t 入粉煤灰罐车并封口", "LOADER-02", "SILO-09", "罐车装32t", None, None, 880, "loading"),
    ("WMS", "BIZ_STEP", "WEIGH_OUT_POST", "重车复磅计量完成 46.2t（净重 32.0t）并更新筒仓出库台账", "WB-TRUCK-01", "WB-TRUCK-01", "净重32t", None, None, 980, "weigh_exit"),
    ("PSMS", "BIZ_STEP", "TASK_COMPLETE", "PSMS 确认散料作业任务归档完成", None, "SILO-09", "任务闭环", None, None, 1040, "weigh_exit"),
]


def _sample_bundle(kind: str) -> dict[str, Any]:
    task_id = SAMPLE_STEEL_TASK_ID if kind == "steel" else SAMPLE_BULK_TASK_ID
    spec = _STEEL_SAMPLE_SPEC if kind == "steel" else _BULK_SAMPLE_SPEC
    steps = _build_sample_events(task_id, spec)
    return {"taskId": task_id, "processKind": kind, "steps": steps}


_SAMPLE_BUNDLES = {
    SAMPLE_STEEL_TASK_ID: _sample_bundle("steel"),
    SAMPLE_BULK_TASK_ID: _sample_bundle("bulk"),
}


def _sample_index_items() -> list[dict[str, Any]]:
    items = []
    titles = {
        SAMPLE_STEEL_TASK_ID: "钢材铁路卸车→异常暂停→人工恢复→入库完成（契约标准样例）",
        SAMPLE_BULK_TASK_ID: "粉煤灰散料卸车→密封联锁暂停→恢复入仓（契约标准样例）",
    }
    for tid, b in _SAMPLE_BUNDLES.items():
        steps = b["steps"]
        items.append({
            "taskId": tid,
            "stepCount": len(steps),
            "startedAt": steps[0]["eventTime"],
            "lastEventAt": steps[-1]["eventTime"],
            "hasException": True,
            "processKind": b["processKind"],
            "sampleSubsystem": "PSMS",
            "sourceKind": "SAMPLE_REPLAY",
            "dataSourceLabel": SAMPLE_SOURCE_LABEL,
            "title": titles[tid],
        })
    return items


def _infer_process_kind_from_steps(steps: list[dict[str, Any]]) -> str:
    """根据真实步骤中的动作码/摘要/货物品类推断应复用哪条三维工艺骨架（steel 或 bulk）。"""
    blob_parts: list[str] = []
    for s in steps:
        for key in ("actionCode", "outcomeSummary", "cargoInfo", "objectType"):
            v = s.get(key)
            if v:
                blob_parts.append(str(v))
    blob = " ".join(blob_parts).lower()
    bulk_kw = ("粉煤灰", "散装", "散料", "水泥", "tipper", "fy-gy", "bulk", "silo_load", "flip")
    for kw in bulk_kw:
        if kw in blob:
            return "bulk"
    return "steel"


class ReplayGatewayService:
    """SYS 汇聚库只读客户端 + 契约样例库，提供纯查询函数供 Handler 调用。"""

    def __init__(
        self,
        sys_base_url: str,
        sys_token: str,
        opener: Any = None,
        timeout_sec: float = 4.0,
        clock: Optional[Callable[[], float]] = None,
        scs_base_url: str = "",
        scs_token: str = "",
        scs_token_header: str = "Authorization",
    ) -> None:
        self.sys_base_url = (sys_base_url or "").rstrip("/")
        self.sys_token = sys_token or ""
        self.scs_base_url = (scs_base_url or "").rstrip("/")
        self.scs_token = scs_token or ""
        self.scs_token_header = scs_token_header or "Authorization"
        self.opener = opener if opener is not None else _default_opener()
        self.timeout_sec = timeout_sec
        self._clock = clock
        self._ui_lock = threading.Lock()
        self._ui_queue: list[dict[str, Any]] = []
        self._dropped_ui_events = 0
        self._flush_thread: Optional[threading.Thread] = None
        self._flush_stop = threading.Event()
        # 测试时可设为 True 关闭后台自动上报线程（仅手动调 flush_ui_events_once），默认 False 生产开启后台上报
        self.disable_background_flush = False

    def _http_get_json(self, path: str, params: Optional[dict[str, Any]] = None) -> tuple[int, Any]:
        if not self.sys_base_url:
            return 503, {"message": "未配置 SYS_BASE_URL"}
        url = self.sys_base_url + path
        if params:
            clean = {k: v for k, v in params.items() if v is not None and str(v) != ""}
            if clean:
                url += "?" + urllib.parse.urlencode(clean)
        hdrs = {"Accept": "application/json"}
        if self.sys_token:
            hdrs["X-SSO-Service-Token"] = self.sys_token
        req = urllib.request.Request(url, headers=hdrs, method="GET")
        try:
            with self.opener.open(req, timeout=self.timeout_sec) as resp:
                raw = resp.read().decode("utf-8", "replace")
                try:
                    return int(getattr(resp, "status", 200)), json.loads(raw or "null")
                except Exception:
                    return 502, {"message": "SYS 返回非 JSON 响应"}
        except urllib.error.HTTPError as e:
            # SYS 4xx/5xx：原样保留状态码供上层转换，不抛未处理异常
            try:
                e.read()
            except Exception:
                pass
            return int(e.code), {"message": f"SYS 返回 HTTP {e.code}"}
        except Exception as e:
            return 503, {"message": f"SYS 不可达或超时: {type(e).__name__}"}

    def list_tasks(
        self,
        project_id: str = "",
        region_id: str = "",
        keyword: str = "",
        limit: int = 50,
        include_samples: bool = True,
    ) -> dict[str, Any]:
        lim = max(1, min(int(limit or 50), 200))
        sys_reachable = False
        sys_error = ""
        real_tasks: list[dict[str, Any]] = []

        if self.sys_base_url:
            st, body = self._http_get_json(
                "/api/v1/sys/logs/task-events/tasks",
                {"projectId": project_id or None, "regionId": region_id or None, "keyword": keyword or None, "limit": lim},
            )
            if st == 200 and isinstance(body, dict) and body.get("code") == 0 and isinstance(body.get("data"), list):
                sys_reachable = True
                for t in body["data"]:
                    if not isinstance(t, dict) or not t.get("taskId"):
                        continue
                    sub = str(t.get("sampleSubsystem") or "").upper()
                    tid_u = str(t.get("taskId") or "").upper()
                    pk = "bulk" if ("BULK" in tid_u or "FY-GY" in tid_u) else None
                    real_tasks.append({
                        "taskId": str(t.get("taskId")),
                        "stepCount": int(t.get("stepCount") or 0),
                        "startedAt": t.get("startedAt"),
                        "lastEventAt": t.get("lastEventAt"),
                        "hasException": bool(t.get("hasException")),
                        "processKind": pk,  # None 表示按时间轴内容动态推断，前端加载时间轴后以 timeline.processKind 为准
                        "sampleSubsystem": sub or "UNKNOWN",
                        "sourceKind": t.get("sourceKind") or "SYS_TASK_LOG",
                        "dataSourceLabel": SYS_SOURCE_LABEL,
                    })
            else:
                msg = body.get("message") if isinstance(body, dict) else str(body)
                sys_error = f"SYS 任务索引查询失败 HTTP {st}" + (f"（{msg}）" if msg else "")

        kw_l = (keyword or "").strip().lower()
        samples = []
        if include_samples:
            samples = [
                s for s in _sample_index_items()
                if not kw_l or kw_l in s["taskId"].lower() or kw_l in (s.get("title") or "").lower()
            ]

        all_tasks = real_tasks + samples
        return {
            "ok": True,
            "sysReachable": sys_reachable,
            "sysConfigured": bool(self.sys_base_url),
            "sysError": sys_error or None,
            "count": len(all_tasks),
            "tasks": all_tasks,
        }

    def _fetch_scs_review_pack_optional(self, task_id: str) -> Optional[dict[str, Any]]:
        """按需只读拉取 SCS `/api/v1/review/tasks/{taskId}/review-pack` 叠加围栏/坐标信息（失败优雅降级，不阻塞纯动画回放）。"""
        if not self.scs_base_url or not self.scs_token or not task_id:
            return None
        url = self.scs_base_url + "/api/v1/review/tasks/" + urllib.parse.quote(task_id, safe="") + "/review-pack"
        hdrs = {"Accept": "application/json"}
        if self.scs_token_header.lower() == "authorization":
            hdrs["Authorization"] = f"Bearer {self.scs_token}"
        else:
            hdrs[self.scs_token_header] = self.scs_token
        req = urllib.request.Request(url, headers=hdrs, method="GET")
        try:
            with self.opener.open(req, timeout=min(self.timeout_sec, 2.5)) as resp:
                if int(getattr(resp, "status", 200)) != 200:
                    return None
                raw = json.loads(resp.read().decode("utf-8", "replace") or "null")
            if isinstance(raw, dict):
                data = raw.get("data") if isinstance(raw.get("data"), dict) else raw
                if isinstance(data, dict):
                    return data
        except Exception:
            return None
        return None

    def get_timeline(self, task_id: str, project_id: str = "", region_id: str = "") -> tuple[int, dict[str, Any]]:
        tid = (task_id or "").strip()
        if not tid or not _TASK_ID_RE.fullmatch(tid):
            return 400, {"ok": False, "code": "INVALID_TASK_ID", "message": "taskId 格式无效（仅限字母数字_.:-，1~128字符）"}

        # 1. 显式样例任务号：直接返回明确标注的 SAMPLE_REPLAY 数据（不查 SYS，不冒充真实）
        if tid in _SAMPLE_BUNDLES:
            b = _SAMPLE_BUNDLES[tid]
            return 200, self._build_timeline_payload(tid, b["steps"], source_kind="SAMPLE_REPLAY", process_kind=b["processKind"], project_id=project_id, region_id=region_id)

        # 2. 真实任务号：必须查 SYS 汇聚表，绝不回退伪造样例！
        encoded_tid = urllib.parse.quote(tid, safe="")
        st, body = self._http_get_json(
            f"/api/v1/sys/logs/task-events/tasks/{encoded_tid}/timeline",
            {"projectId": project_id or None, "regionId": region_id or None},
        )
        if st != 200 or not isinstance(body, dict) or body.get("code") != 0 or not isinstance(body.get("data"), list):
            msg = body.get("message") if isinstance(body, dict) else str(body)
            http_st = 503 if st in (0, 503, 502) or st >= 500 else 502
            if st in (401, 403):
                http_st = 502
            return http_st, {
                "ok": False,
                "code": "SYS_TIMELINE_UNAVAILABLE",
                "message": f"无法从 SYS 汇聚库读取任务 {tid} 的时间轴（HTTP {st} {msg or ''}）".strip(),
                "upstreamStatus": st,
            }

        all_norm = self._normalize_sys_steps(body["data"], tid)
        # 三维回放驱动序列只取后端落库业务步骤（BIZ_STEP）与异常事件（EXCEPTION）；
        # 前端 CLICK / AUTH 放到 auditEvents 供时间轴侧栏查看，防止“点击事件被当成工序”或“回放自埋点套娃”。
        replay_events = [s for s in all_norm if s.get("actionType") in ("BIZ_STEP", "EXCEPTION")]
        audit_events = [s for s in all_norm if s.get("actionType") not in ("BIZ_STEP", "EXCEPTION")]
        replay_ctrl_count = sum(1 for s in all_norm if str(s.get("actionCode") or "").startswith("DTS_REPLAY_"))
        pk = _infer_process_kind_from_steps(replay_events if replay_events else all_norm)
        payload = self._build_timeline_payload(tid, replay_events, source_kind="SYS_TASK_LOG", process_kind=pk, project_id=project_id, region_id=region_id)
        payload["auditEvents"] = audit_events
        payload["replayControlCount"] = replay_ctrl_count
        payload["totalRawEventCount"] = len(all_norm)
        has_scs_or_exc = any(
            (s.get("subsystemCode") == "SCS") or (s.get("actionType") == "EXCEPTION")
            for s in replay_events
        )
        scs_pack = self._fetch_scs_review_pack_optional(tid) if has_scs_or_exc else None
        payload["scsReviewPack"] = scs_pack
        if scs_pack and payload.get("exceptionPoints"):
            fences = scs_pack.get("fences") or scs_pack.get("fenceEvents") or []
            if isinstance(fences, list) and fences:
                first_fence = fences[0] if isinstance(fences[0], dict) else {}
                for ep in payload["exceptionPoints"]:
                    if not ep.get("fenceCode") and (first_fence.get("fenceCode") or first_fence.get("fenceId")):
                        ep["fenceCode"] = first_fence.get("fenceCode") or first_fence.get("fenceId")
                    if ep.get("cadX") is None and isinstance(first_fence.get("cadX"), (int, float)):
                        ep["cadX"] = first_fence.get("cadX")
                    if ep.get("cadY") is None and isinstance(first_fence.get("cadY"), (int, float)):
                        ep["cadY"] = first_fence.get("cadY")
        return 200, payload

    def record_ui_event(
        self,
        username: str,
        action: str,
        task_id: str,
        project_id: str = "",
        region_id: str = "",
        detail: str = "",
    ) -> bool:
        uname = (username or "").strip()[:64]
        act = (action or "").strip().lower()
        if not uname or act not in UI_ACTION_MAP:
            return False
        tid = (task_id or "").strip()
        if tid and not _TASK_ID_RE.fullmatch(tid):
            return False
        # 摘要中绝不允许出现密码/token/密钥字样，防意外写入敏感参数
        det = (detail or "").strip()[:160]
        if det and _UI_DETAIL_BAD_KEY_RE.search(det):
            det = "[已按脱敏规则隐藏摘要]"
        if act in ("open_video", "video_grid", "video_zoom", "video_playback"):
            action_category = "视频监控交互"
        elif act in ("select_device", "select_task", "jump_wms", "jump_scs", "jump_psms", "jump_ehms"):
            action_category = "数字孪生交互"
        else:
            action_category = "三维回放控制"
        ev = {
            "clientEventId": f"DTS-UI-{int(_time.time() * 1000)}-{threading.get_ident()}-{abs(hash((uname, tid, act, det))) % 1000000:06d}",
            "taskId": tid or None,
            "eventTime": _ms_to_iso(int(_time.time() * 1000)),
            "subsystemCode": "DTS",
            "actionType": "CLICK",
            "actionCode": UI_ACTION_MAP[act],
            "statusCode": "SUCCESS",
            "outcomeSummary": (f"{action_category}[{act}]" + (f"：{det}" if det else ""))[:480],
            "username": uname,
            "projectId": (project_id or "").strip()[:64] or None,
            "regionId": (region_id or "").strip()[:64] or None,
            "sourceKind": "UI_REPORT",
            "params": {"uiAction": act},
        }
        with self._ui_lock:
            if len(self._ui_queue) >= 2000:
                self._ui_queue.pop(0)
            self._ui_queue.append(ev)
        if not self.disable_background_flush:
            self._ensure_flush_worker()
        return True

    def pending_ui_event_count(self) -> int:
        with self._ui_lock:
            return len(self._ui_queue)

    def flush_ui_events_once(self) -> int:
        with self._ui_lock:
            if not self._ui_queue or not self.sys_base_url or not self.sys_token:
                return 0
            batch = self._ui_queue[:50]
            # 发送期间先在队列头部标记为 inflight（通过从队列摘除并失败回填方式）避免并发 worker 重复发送
            self._ui_queue = self._ui_queue[50:]
        url = self.sys_base_url + "/api/v1/sys/logs/task-events"
        raw = json.dumps({"events": batch}, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            url,
            data=raw,
            method="POST",
            headers={
                "Content-Type": "application/json",
                "Accept": "application/json",
                "X-SSO-Service-Token": self.sys_token,
            },
        )
        try:
            with self.opener.open(req, timeout=self.timeout_sec) as resp:
                st = int(getattr(resp, "status", 200))
                body = json.loads(resp.read().decode("utf-8", "replace") or "{}")
        except urllib.error.HTTPError as e:
            st = int(getattr(e, "code", 500))
            try:
                e.read()
            except Exception:
                pass
            # 400/422 为客户端载荷格式错误：丢弃坏批次避免队头死锁堵死后续全部合法埋点；
            # 401/403/429/5xx 为鉴权或服务端瞬时故障：按上限保留队列等待后续重试
            if st in (400, 422):
                with self._ui_lock:
                    self._dropped_ui_events += len(batch)
                return 0
            with self._ui_lock:
                self._ui_queue = (batch + self._ui_queue)[:2000]
            return 0
        except Exception:
            with self._ui_lock:
                self._ui_queue = (batch + self._ui_queue)[:2000]
            return 0
        if st in (400, 422):
            with self._ui_lock:
                self._dropped_ui_events += len(batch)
            return 0
        if st != 200 or not isinstance(body, dict) or body.get("code") != 0:
            with self._ui_lock:
                self._ui_queue = (batch + self._ui_queue)[:2000]
            return 0
        return len(batch)

    def _ensure_flush_worker(self) -> None:
        with self._ui_lock:
            if self._flush_thread is not None and self._flush_thread.is_alive():
                return
            self._flush_stop.clear()
            t = threading.Thread(target=self._flush_loop, name="dts-replay-ui-flush", daemon=True)
            self._flush_thread = t
            t.start()

    def _flush_loop(self) -> None:
        # 小批即时发送 + 周期兜底，最多每 2 秒一轮；空闲自动退出，下一次埋点再唤醒
        idle_rounds = 0
        for _ in range(60):
            if self._flush_stop.is_set():
                return
            sent = self.flush_ui_events_once()
            if sent == 0 and self.pending_ui_event_count() == 0:
                idle_rounds += 1
                if idle_rounds >= 2:
                    return
            else:
                idle_rounds = 0
            self._flush_stop.wait(2.0)

    @staticmethod
    def _normalize_sys_steps(rows: list[Any], task_id: str) -> list[dict[str, Any]]:
        normalized: list[dict[str, Any]] = []
        for idx, r in enumerate(rows):
            if not isinstance(r, dict):
                continue
            ms = parse_iso_to_ms(r.get("eventTime") or r.get("event_time"))
            step_seq = r.get("stepSeq")
            if step_seq is None:
                step_seq = r.get("step_seq")
            try:
                seq_int = int(step_seq) if step_seq is not None else (idx + 1)
            except Exception:
                seq_int = idx + 1
            atype = str(r.get("actionType") or r.get("action_type") or "BIZ_STEP").upper()
            st_code = str(r.get("statusCode") or r.get("status_code") or ("EXCEPTION" if atype == "EXCEPTION" else "SUCCESS")).upper()
            params = r.get("params")
            if isinstance(params, str) and params:
                try:
                    params = json.loads(params)
                except Exception:
                    params = {"raw": params[:500]}
            if not isinstance(params, dict):
                params = {}
            normalized.append({
                "id": r.get("id") or r.get("clientEventId") or f"sys-{idx+1}",
                "clientEventId": r.get("clientEventId") or r.get("client_event_id"),
                "taskId": str(r.get("taskId") or task_id),
                "rootTaskId": r.get("rootTaskId") or r.get("root_task_id"),
                "traceId": r.get("traceId") or r.get("trace_id"),
                "eventTime": r.get("eventTime") or r.get("event_time") or _ms_to_iso(ms),
                "eventTimeMs": ms,
                "subsystemCode": str(r.get("subsystemCode") or r.get("subsystem_code") or "SYS").upper(),
                "actionType": atype,
                "actionCode": str(r.get("actionCode") or r.get("action_code") or "BIZ_STEP"),
                "stepSeq": seq_int,
                "objectType": r.get("objectType") or r.get("object_type"),
                "objectId": r.get("objectId") or r.get("object_id"),
                "deviceCode": r.get("deviceCode") or r.get("device_code"),
                "locationCode": r.get("locationCode") or r.get("location_code"),
                "targetLocationCode": r.get("targetLocationCode") or r.get("target_location_code"),
                "cargoInfo": r.get("cargoInfo") or r.get("cargo_info"),
                "statusCode": st_code,
                "outcomeSummary": r.get("outcomeSummary") or r.get("outcome_summary") or r.get("actionCode"),
                "durationMs": r.get("durationMs") if r.get("durationMs") is not None else r.get("duration_ms"),
                "username": r.get("username"),
                "sourceKind": r.get("sourceKind") or "SYS_TASK_LOG",
                "params": params,
            })
        # 契约 3.3：按 (eventTime, stepSeq, receivedAt/id) 稳定升序
        normalized.sort(key=lambda s: (s["eventTimeMs"], s["stepSeq"], str(s.get("id") or "")))
        return normalized

    @staticmethod
    def _build_timeline_payload(
        task_id: str,
        steps: list[dict[str, Any]],
        source_kind: str,
        process_kind: str,
        project_id: str = "",
        region_id: str = "",
    ) -> dict[str, Any]:
        t0_ms = steps[0]["eventTimeMs"] if steps else 0
        last_ms = steps[-1]["eventTimeMs"] if steps else 0
        out_steps = []
        exception_points = []
        for idx, s in enumerate(steps):
            item = dict(s)
            item["index"] = idx
            item["relativeMs"] = max(0, (s["eventTimeMs"] or t0_ms) - t0_ms) if t0_ms else idx * 15000
            item.setdefault("stageHint", item.get("params", {}).get("stageHint"))
            out_steps.append(item)
            if s.get("actionType") == "EXCEPTION" or str(s.get("statusCode") or "").upper() in ("EXCEPTION", "ERROR", "FAULT"):
                exception_points.append({
                    "eventId": str(s.get("id") or f"exc-{idx+1}"),
                    "stepIndex": idx,
                    "triggeredAt": s.get("eventTime"),
                    "relativeMs": item["relativeMs"],
                    "deviceCode": s.get("deviceCode"),
                    "locationCode": s.get("locationCode"),
                    "severity": "HIGH",
                    "message": s.get("outcomeSummary") or s.get("actionCode"),
                    "actionCode": s.get("actionCode"),
                })
        return {
            "ok": True,
            "taskId": task_id,
            "sourceKind": source_kind,
            "dataSourceLabel": SAMPLE_SOURCE_LABEL if source_kind == "SAMPLE_REPLAY" else SYS_SOURCE_LABEL,
            "processKind": process_kind,
            "projectId": project_id or None,
            "projectFilterUsed": (project_id or "").strip(),
            "regionId": region_id or None,
            "t0Ms": t0_ms,
            "totalSpanMs": max(0, last_ms - t0_ms) if t0_ms else 0,
            "stepCount": len(out_steps),
            "hasException": len(exception_points) > 0,
            "steps": out_steps,
            "exceptionPoints": exception_points,
            "auditEvents": [],
            "replayControlCount": 0,
            "totalRawEventCount": len(out_steps),
            "reconstructedNote": "基于记录节点的轨迹重建（非毫秒级物理采样），纯三维动画复现，不控任何现场设备",
        }
