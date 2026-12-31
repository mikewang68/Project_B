# -*- coding: utf-8 -*-
"""DTS 多路视频监控公共只读接口适配器（契约三 / SYS-E-12 & 第27次组会动态视频扩展）。

设计边界与红线：
1. 全部对外与对 SYS 接口均为纯 HTTP GET 只读查询（绝不封装 PTZ 云台转动、变焦或设备控制指令）；
2. 从 SYS `/api/v1/sys/configs/business-params?subsystemCode=DTS` 读取 `video.*` 参数（30s 本地缓存 + 安全默认兜底），
   包含动态路数 `video.camera.totalCount`（1~64）、中英文映射 `video.camera.mappingsJson`、切片周期 `video.record.segmentDurationSec` 与东八区命名规范 `video.record.namingPattern`；
3. 摄像头列表遵循“SYS 动态清单优先、SCS / CAD-ZSB-V1.1 兜底补齐”，新增扩展路数如 `CAM-09~25` 自动展示并标 `PENDING_CALIBRATION`（待标定）；
4. 绝不向浏览器暴露裸 `rtsp://` 地址或 URL 中的账号密码；未绑定现场流/无切片时段诚实返回 `UNBOUND` / `RECORDING_GAP` / `UNBOUND_NVR`，绝不伪造现场录像；
5. 方案 A：硬盘 MP4 切片只读扫描与 HTTP Range (206) 回放网关，兼容契约三及 SCS `VideoSegmentService.buildGatewayPlaybackUrl()` 路径格式 `/api/v1/dts/video/media/playback/{cameraCode}?clipId=...`。
"""
from __future__ import annotations

import datetime as _dt
import json
import os
import re
import threading
import time as _time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Optional

from dts_replay_gateway import parse_iso_to_ms

_CAM_CODE_RE = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")
_CLIP_FILENAME_RE = re.compile(
    r"^(?P<cam>[A-Za-z0-9_.\-]{1,64})_(?P<start>\d{8}T\d{6})_(?P<end>\d{8}T\d{6})\.mp4$",
    re.IGNORECASE,
)
_CLIP_ID_SAFE_RE = re.compile(r"^[A-Za-z0-9_.\-/]{1,220}\.mp4$", re.IGNORECASE)
_CST_TZ = _dt.timezone(_dt.timedelta(hours=8))
_VALID_PROFILES = {"MAIN", "SUB"}
_VALID_PROTOCOLS = {"WEBRTC", "HTTP_FLV", "HLS", "MP4", "MJPEG", "SNAPSHOT", "IFRAME"}
_VALID_GRIDS = (1, 4, 8, 9, 16)

DEFAULT_VIDEO_CONFIG: dict[str, Any] = {
    "defaultGrid": 8,
    "defaultProfile": "SUB",
    "preferProtocol": "WEBRTC",
    "subBitrateMbps": 2.0,
    "mainBitrateMbps": 4.0,
    "gopSec": 2,
    "recordMode": "SUB_CONT_MAIN_EVENT",
    "retentionDays": 15,
    "preEventSec": 15,
    "postEventSec": 30,
    "totalCount": 8,
    "segmentDurationSec": 180,
    "namingPattern": "{cameraCode}_{startCST}_{endCST}.mp4",
    "cameraMappings": [],
    "source": "FALLBACK_DEFAULT",
    "configVersion": None,
}


def _default_opener():
    class _NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            return None

    return urllib.request.build_opener(_NoRedirect())


def _safe_float(val: Any, default: float) -> float:
    try:
        v = float(val)
        return v if v > 0 else default
    except Exception:
        return default


def _safe_int(val: Any, default: int, min_v: int = 1, max_v: int = 10_000_000) -> int:
    try:
        v = int(float(val))
        return v if min_v <= v <= max_v else default
    except Exception:
        return default


def _parse_cst_compact_ts(raw: str) -> int:
    """解析东八区紧凑时间戳 yyyyMMddTHHmmss -> epoch 毫秒。"""
    try:
        dt = _dt.datetime.strptime(raw, "%Y%m%dT%H%M%S").replace(tzinfo=_CST_TZ)
        return int(dt.timestamp() * 1000)
    except Exception:
        return 0


def _ms_to_cst_iso(ms: int) -> str:
    dt = _dt.datetime.fromtimestamp(ms / 1000.0, tz=_CST_TZ)
    return dt.isoformat(timespec="seconds")


def _parse_camera_mappings_json(raw: Any) -> list[dict[str, Any]]:
    if not raw:
        return []
    parsed: Any = raw
    if isinstance(raw, str):
        text = raw.strip()
        if not text:
            return []
        try:
            parsed = json.loads(text)
        except Exception:
            return []
    if not isinstance(parsed, list):
        return []
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    for item in parsed[:64]:
        if not isinstance(item, dict):
            continue
        code = str(item.get("cameraCode") or item.get("cameraId") or "").strip().upper()
        if not code or not _CAM_CODE_RE.fullmatch(code) or code in seen:
            continue
        seen.add(code)
        devs_raw = item.get("deviceCodes")
        devs = [str(d).strip().upper() for d in devs_raw if str(d or "").strip()] if isinstance(devs_raw, list) else []
        entry: dict[str, Any] = {
            "cameraCode": code,
            "nameZh": str(item.get("nameZh") or item.get("name") or code).strip(),
            "nameEn": str(item.get("nameEn") or code).strip(),
            "areaCode": str(item.get("areaCode") or item.get("zoneCode") or "GENERAL").strip().upper(),
            "deviceCodes": devs,
            "enabled": item.get("enabled") is not False,
        }
        for ck in ("cadX", "cadY", "cadZ"):
            if isinstance(item.get(ck), (int, float)):
                entry[ck] = float(item[ck])
        out.append(entry)
    return out


def _sanitize_play_url(raw_url: Any, raw_proto: Any) -> tuple[Optional[str], str, str]:
    """校验浏览器可播流地址：
    - 裸 rtsp:// 或含 user:pass@ 凭据的 URL 一律禁止下发浏览器，返回 UNBOUND_RAW_RTSP；
    - 合法 https:// / http:// / 相对路径原样透传并返回 READY。
    """
    if not raw_url or not str(raw_url).strip():
        return None, "UNBOUND", "UNBOUND"
    url_str = str(raw_url).strip()
    parsed = urllib.parse.urlsplit(url_str)
    scheme = (parsed.scheme or "").lower()
    if scheme == "rtsp" or parsed.username or parsed.password or "@" in (parsed.netloc or ""):
        return None, "UNBOUND", "UNBOUND_RAW_RTSP"
    if scheme and scheme not in ("http", "https"):
        return None, "UNBOUND", "UNBOUND"
    proto = str(raw_proto or "").strip().upper()
    if proto not in _VALID_PROTOCOLS:
        if ".m3u8" in url_str.lower():
            proto = "HLS"
        elif ".mp4" in url_str.lower():
            proto = "MP4"
        else:
            proto = "HLS"
    return url_str, proto, "READY"


class VideoGatewayService:
    """SYS-E-12 多路监控视频公共只读接口与本地 MP4 切片索引服务（方案 A）。"""

    def __init__(
        self,
        sys_base_url: str,
        sys_token: str,
        opener: Any = None,
        timeout_sec: float = 3.0,
        cache_ttl_sec: float = 30.0,
        clips_root: str = "",
        media_gateway_base_path: str = "/api/v1/dts/video/media/playback",
    ) -> None:
        self.sys_base_url = (sys_base_url or "").rstrip("/")
        self.sys_token = sys_token or ""
        self.opener = opener if opener is not None else _default_opener()
        self.timeout_sec = timeout_sec
        self.cache_ttl_sec = cache_ttl_sec
        self.clips_root = (clips_root or "").strip()
        self.media_gateway_base_path = (media_gateway_base_path or "/api/v1/dts/video/media/playback").rstrip("/")
        self._lock = threading.Lock()
        self._cfg_cache: dict[str, tuple[float, dict[str, Any]]] = {}

    def get_video_config(self, project_id: str = "", region_id: str = "") -> dict[str, Any]:
        cache_key = f"{project_id or ''}|{region_id or ''}"
        now = _time.monotonic()
        with self._lock:
            cached = self._cfg_cache.get(cache_key)
            if cached and (now - cached[0]) < self.cache_ttl_sec:
                return dict(cached[1])

        cfg = dict(DEFAULT_VIDEO_CONFIG)
        cfg["cameraMappings"] = []
        if self.sys_base_url and self.sys_token:
            params: dict[str, str] = {"subsystemCode": "DTS"}
            if project_id:
                params["projectId"] = project_id
            if region_id:
                params["regionId"] = region_id
            url = self.sys_base_url + "/api/v1/sys/configs/business-params?" + urllib.parse.urlencode(params)
            req = urllib.request.Request(
                url,
                headers={"Accept": "application/json", "X-SSO-Service-Token": self.sys_token},
                method="GET",
            )
            try:
                with self.opener.open(req, timeout=self.timeout_sec) as resp:
                    st = int(getattr(resp, "status", 200))
                    body = json.loads(resp.read().decode("utf-8", "replace") or "{}")
                if st == 200 and isinstance(body, dict) and body.get("code") == 0 and isinstance(body.get("data"), dict):
                    vals = body["data"].get("values") or {}
                    if isinstance(vals, dict):
                        grid = _safe_int(vals.get("video.live.defaultGrid"), 8, 1, 16)
                        cfg["defaultGrid"] = grid if grid in _VALID_GRIDS else 8
                        prof = str(vals.get("video.live.profile") or "SUB").upper()
                        cfg["defaultProfile"] = prof if prof in _VALID_PROFILES else "SUB"
                        proto = str(vals.get("video.stream.preferProtocol") or "WEBRTC").upper()
                        cfg["preferProtocol"] = proto if proto in _VALID_PROTOCOLS else "WEBRTC"
                        cfg["subBitrateMbps"] = _safe_float(vals.get("video.stream.subBitrateMbps"), 2.0)
                        cfg["mainBitrateMbps"] = _safe_float(vals.get("video.stream.mainBitrateMbps"), 4.0)
                        cfg["gopSec"] = _safe_int(vals.get("video.stream.gopSec"), 2, 1, 30)
                        cfg["recordMode"] = str(vals.get("video.record.mode") or "SUB_CONT_MAIN_EVENT")
                        cfg["retentionDays"] = _safe_int(vals.get("video.record.retentionDays"), 15, 1, 365)
                        cfg["preEventSec"] = _safe_int(vals.get("video.record.preEventSec"), 15, 0, 600)
                        cfg["postEventSec"] = _safe_int(vals.get("video.record.postEventSec"), 30, 0, 600)
                        cfg["totalCount"] = _safe_int(vals.get("video.camera.totalCount"), 8, 1, 64)
                        cfg["segmentDurationSec"] = _safe_int(vals.get("video.record.segmentDurationSec"), 180, 60, 600)
                        naming = str(vals.get("video.record.namingPattern") or "").strip()
                        if naming and "{cameraCode}" in naming and ".." not in naming:
                            cfg["namingPattern"] = naming
                        cfg["cameraMappings"] = _parse_camera_mappings_json(vals.get("video.camera.mappingsJson"))
                        cfg["source"] = "SYS_CONFIG"
                        cfg["configVersion"] = body["data"].get("configVersion")
            except Exception:
                # fail-safe: SYS 短暂抖动回退默认中等码流策略，绝不阻塞监控展示
                pass

        with self._lock:
            self._cfg_cache[cache_key] = (now, dict(cfg))
        return cfg

    @staticmethod
    def _normalize_camera(cam: dict[str, Any], mapping: Optional[dict[str, Any]] = None) -> dict[str, Any]:
        cid = str((mapping or {}).get("cameraCode") or cam.get("cameraId") or cam.get("cameraCode") or "").strip().upper()
        play_url, proto, bind_state = _sanitize_play_url(cam.get("streamUrl"), cam.get("streamProtocol"))
        status = str(cam.get("status") or "ONLINE").upper()
        name_zh = str((mapping or {}).get("nameZh") or cam.get("nameZh") or cam.get("name") or cid)
        name_en = str((mapping or {}).get("nameEn") or cam.get("nameEn") or cid)
        area_code = str((mapping or {}).get("areaCode") or cam.get("zoneCode") or cam.get("areaCode") or "GENERAL").upper()
        device_codes = list((mapping or {}).get("deviceCodes") or cam.get("deviceCodes") or [])
        cad_x = (mapping or {}).get("cadX") if (mapping or {}).get("cadX") is not None else cam.get("cadX")
        cad_y = (mapping or {}).get("cadY") if (mapping or {}).get("cadY") is not None else cam.get("cadY")
        cad_z = (mapping or {}).get("cadZ") if (mapping or {}).get("cadZ") is not None else cam.get("cadZ")
        calibrated = cad_x is not None and cad_y is not None
        if mapping:
            source_sys = "SYS-DYNAMIC+S4-SCS" if str(cam.get("dataSource") or "").startswith("LIVE_") else "SYS-DYNAMIC-CONFIG"
        else:
            source_sys = "S4-SCS" if str(cam.get("dataSource") or "").startswith("LIVE_") else "DTS-CAD-ANCHOR"
        return {
            "cameraId": cid,
            "cameraCode": cid,
            "name": name_zh,
            "nameZh": name_zh,
            "nameEn": name_en,
            "sourceSystem": source_sys,
            "areaCode": area_code,
            "locationName": name_zh,
            "deviceCodes": device_codes,
            "enabled": (mapping or {}).get("enabled", True) is not False,
            "calibrationStatus": "CALIBRATED" if calibrated else "PENDING_CALIBRATION",
            "online": status not in ("OFFLINE", "FAULT"),
            "status": status,
            "supportedProfiles": ["SUB", "MAIN"],
            "supportedProtocols": ["WEBRTC", "HLS", "MP4", "MJPEG"],
            "codec": "H264",
            "streamProtocol": proto,
            "streamUrl": play_url,
            "bindingStatus": bind_state,
            "dataSource": str(cam.get("dataSource") or ("SYS_CONFIG" if mapping else "FALLBACK_SIM")),
            "cadX": cad_x,
            "cadY": cad_y,
            "cadZ": cad_z,
            "latestAiEvent": cam.get("latestAiEvent"),
        }

    def _merge_cameras(self, safety_cameras: list[dict[str, Any]], cfg: dict[str, Any]) -> list[dict[str, Any]]:
        """合并摄像头台账：SYS `mappingsJson` 优先 -> SCS/CAD 兜底 -> 按 `totalCount` 补齐扩展机位。"""
        base_by_code: dict[str, dict[str, Any]] = {}
        base_order: list[str] = []
        for raw in safety_cameras or []:
            if not isinstance(raw, dict):
                continue
            cid = str(raw.get("cameraId") or raw.get("cameraCode") or "").strip().upper()
            if cid and cid not in base_by_code:
                base_by_code[cid] = raw
                base_order.append(cid)

        mappings: list[dict[str, Any]] = list(cfg.get("cameraMappings") or [])
        total_count = _safe_int(cfg.get("totalCount"), max(8, len(base_order)), 1, 64)

        merged: list[dict[str, Any]] = []
        seen: set[str] = set()

        # 1. SYS 动态映射优先
        for mp in mappings:
            code = mp["cameraCode"]
            if not mp.get("enabled", True):
                seen.add(code)
                continue
            seen.add(code)
            base_raw = base_by_code.get(code, {})
            merged.append(self._normalize_camera(base_raw, mapping=mp))

        # 2. 补入 SCS / CAD 既有机位（未被 SYS 映射覆盖或禁用的）
        for cid in base_order:
            if cid in seen:
                continue
            seen.add(cid)
            merged.append(self._normalize_camera(base_by_code[cid], mapping=None))

        # 3. 若配置了更高的 totalCount（例如 25 路），自动补齐占位扩展通道并标「待标定」
        idx = 1
        while len(merged) < total_count and idx <= 64:
            code = f"CAM-{idx:02d}"
            idx += 1
            if code in seen:
                continue
            seen.add(code)
            merged.append(
                self._normalize_camera(
                    {"cameraId": code, "status": "ONLINE", "dataSource": "SYS_DYNAMIC_SLOT"},
                    mapping={
                        "cameraCode": code,
                        "nameZh": f"扩展监控点位 #{code.split('-')[-1]}（待标定）",
                        "nameEn": f"Extended Camera {code} (Pending Calibration)",
                        "areaCode": "GENERAL",
                        "deviceCodes": [],
                        "enabled": True,
                    },
                )
            )
        return merged

    @staticmethod
    def _infer_area_from_device(device_code: str) -> str:
        d = (device_code or "").strip().upper()
        if not d:
            return ""
        if d.startswith(("TIPPER", "CR-BULK", "BULK-")):
            return "TIPPER_WORKZONE"
        if d.startswith(("SILO", "LOADER", "ELEV", "ELV")):
            return "SILO_LOADING"
        if d.startswith(("CR-", "CRANE", "BC-", "REBAR", "LOCO-STEEL")):
            return "REBAR_HANDOVER"
        if d.startswith(("WB-", "GATE")):
            return "EAST_GATE"
        return ""

    def list_cameras(
        self,
        safety_cameras: list[dict[str, Any]],
        system_code: str = "DTS",
        project_id: str = "",
        region_id: str = "",
        area_code: str = "",
        device_code: str = "",
    ) -> dict[str, Any]:
        cfg = self.get_video_config(project_id=project_id, region_id=region_id)
        area_filter = (area_code or "").strip().upper()
        dev_filter = (device_code or "").strip().upper()[:64]
        all_items = self._merge_cameras(safety_cameras, cfg)

        items = [it for it in all_items if (not area_filter or it["areaCode"].upper() == area_filter)]
        matched_area = area_filter

        if dev_filter:
            # 1) 优先精确匹配 SYS mappingsJson 中的 deviceCodes[]
            exact_dev = [it for it in items if dev_filter in [d.upper() for d in (it.get("deviceCodes") or [])]]
            if exact_dev:
                items = exact_dev
                matched_area = exact_dev[0]["areaCode"]
            elif not area_filter:
                inferred_area = self._infer_area_from_device(dev_filter)
                if inferred_area:
                    matched_area = inferred_area
                    by_area = [it for it in items if it["areaCode"].upper() == inferred_area]
                    if by_area:
                        items = by_area

        public_cfg = {k: v for k, v in cfg.items() if k != "cameraMappings"}
        public_cfg["configuredMappingsCount"] = len(cfg.get("cameraMappings") or [])
        return {
            "ok": True,
            "contract": "SYS-E-12:CAM_META",
            "systemCode": (system_code or "DTS").strip().upper()[:32],
            "projectId": project_id or None,
            "regionId": region_id or None,
            "deviceCode": dev_filter or None,
            "matchedAreaCode": matched_area or None,
            "totalConfiguredCount": cfg.get("totalCount", len(all_items)),
            "count": len(items),
            "cameras": items,
            "videoConfig": public_cfg,
            "storageEstimateNote": (
                f"中等清晰度策略：单路 720p H.264 15fps ({cfg['subBitrateMbps']}Mbps / GOP={cfg['gopSec']}s / {cfg['segmentDurationSec']}s 切片)，"
                f"当前配置 {cfg['totalCount']} 路连续留存 {cfg['retentionDays']} 天落本地/NVR 监控盘（不进 openGauss 关系库）"
            ),
        }

    def get_live_url(
        self,
        safety_cameras: list[dict[str, Any]],
        system_code: str = "DTS",
        camera_code: str = "",
        profile: str = "SUB",
        protocol: str = "",
        task_id: str = "",
        project_id: str = "",
        region_id: str = "",
    ) -> tuple[int, dict[str, Any]]:
        code = (camera_code or "").strip().upper()
        if not code or not _CAM_CODE_RE.fullmatch(code):
            return 400, {"ok": False, "code": "INVALID_CAMERA_CODE", "message": "cameraCode 格式无效"}

        cfg = self.get_video_config(project_id=project_id, region_id=region_id)
        merged = self._merge_cameras(safety_cameras, cfg)
        matched = next((c for c in merged if c["cameraCode"] == code), None)
        if matched is None:
            return 404, {"ok": False, "code": "CAMERA_NOT_FOUND", "message": f"未找到摄像头点位 {code}"}

        prof = (profile or cfg["defaultProfile"]).strip().upper()
        if prof not in _VALID_PROFILES:
            prof = "SUB"
        want_proto = (protocol or cfg["preferProtocol"]).strip().upper()
        if want_proto not in _VALID_PROTOCOLS:
            want_proto = cfg["preferProtocol"]

        play_url = matched.get("streamUrl")
        actual_proto = matched.get("streamProtocol")
        bind_state = matched.get("bindingStatus") or "UNBOUND"
        bitrate_mbps = cfg["mainBitrateMbps"] if prof == "MAIN" else cfg["subBitrateMbps"]
        width, height = (1920, 1080) if prof == "MAIN" else (1280, 720)
        return 200, {
            "ok": True,
            "contract": "SYS-E-12:CAM_LINK",
            "systemCode": (system_code or "DTS").strip().upper()[:32],
            "cameraCode": code,
            "cameraName": matched["nameZh"],
            "cameraNameEn": matched["nameEn"],
            "taskId": (task_id or "").strip() or None,
            "status": bind_state,
            "playUrl": play_url,
            "protocol": actual_proto if play_url else want_proto,
            "requestedProtocol": want_proto,
            "profile": prof,
            "codec": "H264",
            "width": width,
            "height": height,
            "bitrateKbps": int(round(bitrate_mbps * 1000)),
            "gopSec": cfg["gopSec"],
            "readOnlyNotice": "仅实时预览，不开放云台 PTZ 或设备控制指令",
            "unboundReason": (
                None if bind_state == "READY" else
                "上游返回裸 RTSP 或含凭据地址，须由现场流媒体网关转封装为 WebRTC(WHEP)/HLS 后下发"
                if bind_state == "UNBOUND_RAW_RTSP" else
                "现场流媒体网关/SCS 尚未绑定该机位浏览器可播流地址（UNBOUND），待上游返回有效流地址后自动点亮"
            ),
        }

    # ------------------------------------------------------------------
    # 方案 A：硬盘只读 MP4 切片扫描索引器与防路径穿越文件解析
    # 目录结构：<clips_root>/<YYYY-MM-DD>/<cameraCode>/<cameraCode>_<yyyyMMddTHHmmss>_<yyyyMMddTHHmmss>.mp4
    # ------------------------------------------------------------------

    def _has_clip_store(self) -> bool:
        return bool(self.clips_root and os.path.isdir(self.clips_root))

    def _scan_camera_clips(self, camera_code: str) -> list[dict[str, Any]]:
        """只读扫描指定机位的所有符合东八区命名规范的 MP4 切片，按起始时间升序返回。"""
        if not self._has_clip_store():
            return []
        root_real = os.path.realpath(self.clips_root)
        target_cam = camera_code.upper()
        clips: list[dict[str, Any]] = []
        for dirpath, _dirnames, filenames in os.walk(root_real):
            for fname in filenames:
                m = _CLIP_FILENAME_RE.match(fname)
                if not m:
                    continue
                if m.group("cam").upper() != target_cam:
                    continue
                st_ms = _parse_cst_compact_ts(m.group("start"))
                et_ms = _parse_cst_compact_ts(m.group("end"))
                if st_ms <= 0 or et_ms <= st_ms:
                    continue
                full_path = os.path.realpath(os.path.join(dirpath, fname))
                if not (full_path == root_real or full_path.startswith(root_real + os.sep)):
                    continue
                try:
                    size_bytes = os.path.getsize(full_path)
                except OSError:
                    continue
                rel_id = os.path.relpath(full_path, root_real).replace("\\", "/")
                dur_sec = max(1, int(round((et_ms - st_ms) / 1000.0)))
                clips.append({
                    "cameraId": target_cam,
                    "cameraCode": target_cam,
                    "clipId": rel_id,
                    "fileName": fname,
                    "startTime": _ms_to_cst_iso(st_ms),
                    "endTime": _ms_to_cst_iso(et_ms),
                    "startTimeMs": st_ms,
                    "endTimeMs": et_ms,
                    "durationSec": dur_sec,
                    "sizeBytes": size_bytes,
                    "profile": "SUB",
                    "codec": "H264",
                    "type": "TIMED",
                })
        clips.sort(key=lambda c: (c["startTimeMs"], c["clipId"]))
        return clips

    def resolve_clip_file(self, camera_code: str, clip_id: str) -> tuple[int, Optional[str], Optional[str]]:
        """严格防路径穿越解析切片物理路径：
        - 校验 cameraCode、clipId 字符白名单，拒绝 `..`、前导 `/`、反斜杠及符号链接逃逸；
        - 校验文件属于目标 cameraCode 且以 `.mp4` 结尾。
        """
        code = (camera_code or "").strip().upper()
        cid = (clip_id or "").strip()
        if not code or not _CAM_CODE_RE.fullmatch(code):
            return 400, None, "cameraCode 格式无效"
        if not cid or not _CLIP_ID_SAFE_RE.fullmatch(cid) or ".." in cid or cid.startswith("/") or "\\" in cid:
            return 400, None, "clipId 格式非法或包含禁止的路径字符"
        if not self._has_clip_store():
            return 404, None, "录像切片只读目录未挂载"
        root_real = os.path.realpath(self.clips_root)
        candidate = os.path.realpath(os.path.join(root_real, *cid.split("/")))
        if not candidate.startswith(root_real + os.sep):
            return 403, None, "禁止路径穿越访问切片根目录之外的文件"
        if not os.path.isfile(candidate):
            return 404, None, f"切片文件不存在：{cid}"
        fname = os.path.basename(candidate)
        m = _CLIP_FILENAME_RE.match(fname)
        if not m or m.group("cam").upper() != code:
            return 403, None, f"切片文件 {fname} 与目标机位 {code} 不匹配"
        return 200, candidate, None

    def _build_media_playback_url(self, camera_code: str, clip_id: str) -> str:
        return f"{self.media_gateway_base_path}/{urllib.parse.quote(camera_code, safe='')}?clipId={urllib.parse.quote(clip_id, safe='')}"

    def search_recordings(
        self,
        safety_cameras: list[dict[str, Any]],
        system_code: str = "DTS",
        camera_code: str = "",
        start_time: str = "",
        end_time: str = "",
        stream_type: str = "ALL",
        project_id: str = "",
        region_id: str = "",
    ) -> tuple[int, dict[str, Any]]:
        code = (camera_code or "").strip().upper()
        if not code or not _CAM_CODE_RE.fullmatch(code):
            return 400, {"ok": False, "code": "INVALID_CAMERA_CODE", "message": "cameraCode 格式无效"}
        st_ms = parse_iso_to_ms(start_time)
        et_ms = parse_iso_to_ms(end_time)
        if st_ms <= 0 or et_ms <= 0 or et_ms <= st_ms:
            return 400, {"ok": False, "code": "INVALID_TIME_RANGE", "message": "起止时间格式无效或结束时间早于开始时间"}
        if (et_ms - st_ms) > 31 * 86400 * 1000:
            return 400, {"ok": False, "code": "RANGE_TOO_LARGE", "message": "单次检索时间跨度不能超过 31 天"}

        cfg = self.get_video_config(project_id=project_id, region_id=region_id)
        merged = self._merge_cameras(safety_cameras, cfg)
        matched = next((c for c in merged if c["cameraCode"] == code), None)
        if matched is None:
            return 404, {"ok": False, "code": "CAMERA_NOT_FOUND", "message": f"未找到摄像头点位 {code}"}

        if not self._has_clip_store():
            return 200, {
                "ok": True,
                "contract": "SYS-E-12:VIDEO_CLIP",
                "systemCode": (system_code or "DTS").strip().upper()[:32],
                "cameraCode": code,
                "cameraName": matched["nameZh"],
                "startTime": start_time,
                "endTime": end_time,
                "startTimeMs": st_ms,
                "endTimeMs": et_ms,
                "streamType": (stream_type or "ALL").strip().upper(),
                "upstreamStatus": "UNBOUND_NVR",
                "segments": [],
                "retentionDays": cfg["retentionDays"],
                "recordMode": cfg["recordMode"],
                "segmentDurationSec": cfg["segmentDurationSec"],
                "namingPattern": cfg["namingPattern"],
                "note": "现场 NVR / 切片存储目录尚未挂载（UNBOUND_NVR），空缺段不伪造现场录像。",
            }

        all_clips = self._scan_camera_clips(code)
        hit_segments = []
        for c in all_clips:
            if c["endTimeMs"] > st_ms and c["startTimeMs"] < et_ms:
                seg = dict(c)
                seg["playUrl"] = self._build_media_playback_url(code, c["clipId"])
                hit_segments.append(seg)

        up_status = "READY" if hit_segments else "RECORDING_GAP"
        note = (
            f"已从只读 MP4 切片目录命中 {len(hit_segments)} 段录像（东八区 +08:00，支持 HTTP Range 206 拖动秒开）"
            if hit_segments
            else f"检索窗口内机位 {code} 无录像切片（RECORDING_GAP，绝不伪造录像）"
        )
        return 200, {
            "ok": True,
            "contract": "SYS-E-12:VIDEO_CLIP",
            "systemCode": (system_code or "DTS").strip().upper()[:32],
            "cameraCode": code,
            "cameraName": matched["nameZh"],
            "startTime": start_time,
            "endTime": end_time,
            "startTimeMs": st_ms,
            "endTimeMs": et_ms,
            "streamType": (stream_type or "ALL").strip().upper(),
            "upstreamStatus": up_status,
            "segments": hit_segments,
            "retentionDays": cfg["retentionDays"],
            "recordMode": cfg["recordMode"],
            "segmentDurationSec": cfg["segmentDurationSec"],
            "namingPattern": cfg["namingPattern"],
            "note": note,
        }

    def get_playback_url(
        self,
        safety_cameras: list[dict[str, Any]],
        system_code: str = "DTS",
        camera_code: str = "",
        start_time: str = "",
        end_time: str = "",
        target_time: str = "",
        clip_id: str = "",
        task_id: str = "",
        pre_sec: Optional[int] = None,
        post_sec: Optional[int] = None,
        project_id: str = "",
        region_id: str = "",
    ) -> tuple[int, dict[str, Any]]:
        code = (camera_code or "").strip().upper()
        if not code or not _CAM_CODE_RE.fullmatch(code):
            return 400, {"ok": False, "code": "INVALID_CAMERA_CODE", "message": "cameraCode 格式无效"}

        cfg = self.get_video_config(project_id=project_id, region_id=region_id)
        eff_pre = _safe_int(pre_sec, cfg["preEventSec"], 0, 600) if pre_sec is not None else cfg["preEventSec"]
        eff_post = _safe_int(post_sec, cfg["postEventSec"], 0, 600) if post_sec is not None else cfg["postEventSec"]

        target_ms = parse_iso_to_ms(target_time) if target_time else 0
        eff_start = start_time
        eff_end = end_time
        if target_ms > 0 and (not eff_start or not eff_end):
            eff_start = _ms_to_cst_iso(target_ms - eff_pre * 1000)
            eff_end = _ms_to_cst_iso(target_ms + eff_post * 1000)

        # 若直接指定 clipId 且未传时间窗，校验切片本身
        if clip_id and (not eff_start or not eff_end):
            merged = self._merge_cameras(safety_cameras, cfg)
            matched = next((c for c in merged if c["cameraCode"] == code), None)
            if matched is None:
                return 404, {"ok": False, "code": "CAMERA_NOT_FOUND", "message": f"未找到摄像头点位 {code}"}
            f_st, f_path, f_err = self.resolve_clip_file(code, clip_id)
            if f_st != 200 or not f_path:
                return f_st, {"ok": False, "code": "CLIP_NOT_FOUND", "message": f_err or "切片不存在"}
            all_clips = self._scan_camera_clips(code)
            hit = next((c for c in all_clips if c["clipId"] == clip_id.strip()), None)
            if not hit:
                return 404, {"ok": False, "code": "CLIP_NOT_FOUND", "message": "切片元数据未索引"}
            offset_sec = 0
            if target_ms > 0:
                offset_sec = max(0, min(hit["durationSec"] - 1, int((target_ms - hit["startTimeMs"]) // 1000)))
            return 200, {
                "ok": True,
                "contract": "SYS-E-12:VIDEO_CLIP",
                "systemCode": (system_code or "DTS").strip().upper()[:32],
                "cameraCode": code,
                "cameraName": matched["nameZh"],
                "clipId": hit["clipId"],
                "taskId": (task_id or "").strip() or None,
                "targetTime": target_time or None,
                "startTime": hit["startTime"],
                "endTime": hit["endTime"],
                "clipStartTime": hit["startTime"],
                "clipEndTime": hit["endTime"],
                "durationSec": hit["durationSec"],
                "sizeBytes": hit["sizeBytes"],
                "startOffsetSec": offset_sec,
                "preEventSec": eff_pre,
                "postEventSec": eff_post,
                "status": "READY",
                "playUrl": self._build_media_playback_url(code, hit["clipId"]),
                "format": "MP4",
                "seekable": True,
                "rangeSupported": True,
                "speedSupported": [0.5, 1, 2, 4],
                "message": f"命中只读 MP4 切片 {hit['fileName']}，建议从第 {offset_sec}s 起播（HTTP Range 206 秒开）",
            }

        st, rec = self.search_recordings(
            safety_cameras,
            system_code=system_code,
            camera_code=code,
            start_time=eff_start,
            end_time=eff_end,
            project_id=project_id,
            region_id=region_id,
        )
        if st != 200:
            return st, rec

        segments = rec.get("segments") or []
        if not segments:
            gap_status = "RECORDING_GAP" if self._has_clip_store() else "UNBOUND_NVR"
            return 200, {
                "ok": True,
                "contract": "SYS-E-12:VIDEO_CLIP",
                "systemCode": rec["systemCode"],
                "cameraCode": rec["cameraCode"],
                "cameraName": rec["cameraName"],
                "clipId": (clip_id or "").strip() or None,
                "taskId": (task_id or "").strip() or None,
                "targetTime": target_time or None,
                "startTime": eff_start,
                "endTime": eff_end,
                "durationSec": max(0, int((rec["endTimeMs"] - rec["startTimeMs"]) / 1000)),
                "startOffsetSec": 0,
                "preEventSec": eff_pre,
                "postEventSec": eff_post,
                "status": gap_status,
                "playUrl": None,
                "format": "MP4" if self._has_clip_store() else "HLS",
                "seekable": False,
                "rangeSupported": self._has_clip_store(),
                "speedSupported": [0.5, 1, 2, 4],
                "message": rec["note"],
            }

        chosen = None
        if clip_id:
            chosen = next((s for s in segments if s["clipId"] == clip_id.strip()), None)
        if chosen is None and target_ms > 0:
            # 优先精确覆盖 target_ms 的切片，其次覆盖 [target_ms - eff_pre] 的切片，最后取时间距最近的切片
            chosen = next((s for s in segments if s["startTimeMs"] <= target_ms < s["endTimeMs"]), None)
        if chosen is None:
            chosen = segments[0]

        # 计算精确片内起播偏移 startOffsetSec：
        # 传入 targetTime 时以 targetTime（减去前溯秒数若在片内，或直接按 targetTime 对齐？敬昌隆来函明确：
        # 按 targetTime 计算片内精确偏移秒数 startOffsetSec，若同时传 preSec 则以 targetTime 对齐并附 windowStartOffsetSec）
        anchor_ms = target_ms if target_ms > 0 else rec["startTimeMs"]
        raw_offset = int((anchor_ms - chosen["startTimeMs"]) // 1000)
        start_offset_sec = max(0, min(chosen["durationSec"] - 1, raw_offset))
        window_start_offset_sec = max(0, min(chosen["durationSec"] - 1, int((rec["startTimeMs"] - chosen["startTimeMs"]) // 1000)))

        return 200, {
            "ok": True,
            "contract": "SYS-E-12:VIDEO_CLIP",
            "systemCode": rec["systemCode"],
            "cameraCode": rec["cameraCode"],
            "cameraName": rec["cameraName"],
            "clipId": chosen["clipId"],
            "taskId": (task_id or "").strip() or None,
            "targetTime": target_time or None,
            "startTime": eff_start,
            "endTime": eff_end,
            "clipStartTime": chosen["startTime"],
            "clipEndTime": chosen["endTime"],
            "durationSec": chosen["durationSec"],
            "sizeBytes": chosen["sizeBytes"],
            "startOffsetSec": start_offset_sec,
            "windowStartOffsetSec": window_start_offset_sec,
            "preEventSec": eff_pre,
            "postEventSec": eff_post,
            "matchedSegmentsCount": len(segments),
            "status": "READY",
            "playUrl": chosen["playUrl"],
            "format": "MP4",
            "seekable": True,
            "rangeSupported": True,
            "speedSupported": [0.5, 1, 2, 4],
            "message": f"已定位只读 MP4 切片 {chosen['fileName']}，起播偏移 startOffsetSec={start_offset_sec}s（HTTP Range 206 秒开）",
        }
