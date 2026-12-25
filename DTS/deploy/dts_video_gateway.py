# -*- coding: utf-8 -*-
"""DTS 多路视频监控公共只读接口适配器（契约三 / SYS-E-12）。

设计边界与红线：
1. 全部对外与对 SYS 接口均为纯 HTTP GET 只读查询（绝不封装 PTZ 云台转动、变焦或设备控制指令）；
2. 从 SYS `/api/v1/sys/configs/business-params?subsystemCode=DTS` 读取 `video.*` 参数（30s 本地缓存 + 安全默认兜底）；
3. 摄像头列表动态保留 8 路 CAD 锚点及 SCS 返回的任意扩展机位，绝不截断为 6 路；
4. 绝不向浏览器暴露裸 `rtsp://` 地址或 URL 中的账号密码；未绑定现场流/未接入现场 NVR 时诚实返回 `UNBOUND` / `UNBOUND_NVR`，绝不伪造现场录像。
"""
from __future__ import annotations

import json
import re
import threading
import time as _time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Optional

from dts_replay_gateway import parse_iso_to_ms

_CAM_CODE_RE = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")
_VALID_PROFILES = {"MAIN", "SUB"}
_VALID_PROTOCOLS = {"WEBRTC", "HTTP_FLV", "HLS", "MP4", "MJPEG", "SNAPSHOT", "IFRAME"}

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


def _safe_int(val: Any, default: int) -> int:
    try:
        v = int(float(val))
        return v if v > 0 else default
    except Exception:
        return default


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
    """SYS-E-12 多路监控视频公共只读接口服务。"""

    def __init__(
        self,
        sys_base_url: str,
        sys_token: str,
        opener: Any = None,
        timeout_sec: float = 3.0,
        cache_ttl_sec: float = 30.0,
    ) -> None:
        self.sys_base_url = (sys_base_url or "").rstrip("/")
        self.sys_token = sys_token or ""
        self.opener = opener if opener is not None else _default_opener()
        self.timeout_sec = timeout_sec
        self.cache_ttl_sec = cache_ttl_sec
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
                        grid = _safe_int(vals.get("video.live.defaultGrid"), 8)
                        cfg["defaultGrid"] = grid if grid in (1, 4, 8, 9) else 8
                        prof = str(vals.get("video.live.profile") or "SUB").upper()
                        cfg["defaultProfile"] = prof if prof in _VALID_PROFILES else "SUB"
                        proto = str(vals.get("video.stream.preferProtocol") or "WEBRTC").upper()
                        cfg["preferProtocol"] = proto if proto in _VALID_PROTOCOLS else "WEBRTC"
                        cfg["subBitrateMbps"] = _safe_float(vals.get("video.stream.subBitrateMbps"), 2.0)
                        cfg["mainBitrateMbps"] = _safe_float(vals.get("video.stream.mainBitrateMbps"), 4.0)
                        cfg["gopSec"] = _safe_int(vals.get("video.stream.gopSec"), 2)
                        cfg["recordMode"] = str(vals.get("video.record.mode") or "SUB_CONT_MAIN_EVENT")
                        cfg["retentionDays"] = _safe_int(vals.get("video.record.retentionDays"), 15)
                        cfg["preEventSec"] = _safe_int(vals.get("video.record.preEventSec"), 15)
                        cfg["postEventSec"] = _safe_int(vals.get("video.record.postEventSec"), 30)
                        cfg["source"] = "SYS_CONFIG"
                        cfg["configVersion"] = body["data"].get("configVersion")
            except Exception:
                # fail-safe: SYS 短暂抖动回退默认中等码流策略，绝不阻塞监控展示
                pass

        with self._lock:
            self._cfg_cache[cache_key] = (now, dict(cfg))
        return cfg

    @staticmethod
    def _normalize_camera(cam: dict[str, Any]) -> dict[str, Any]:
        cid = str(cam.get("cameraId") or cam.get("cameraCode") or "").strip().upper()
        play_url, proto, bind_state = _sanitize_play_url(cam.get("streamUrl"), cam.get("streamProtocol"))
        status = str(cam.get("status") or "ONLINE").upper()
        return {
            "cameraId": cid,
            "cameraCode": cid,
            "name": str(cam.get("name") or cid),
            "sourceSystem": "S4-SCS" if str(cam.get("dataSource") or "").startswith("LIVE_") else "DTS-CAD-ANCHOR",
            "areaCode": str(cam.get("zoneCode") or cam.get("areaCode") or "GENERAL"),
            "locationName": str(cam.get("name") or cid),
            "online": status not in ("OFFLINE", "FAULT"),
            "status": status,
            "supportedProfiles": ["SUB", "MAIN"],
            "supportedProtocols": ["WEBRTC", "HLS", "MP4", "MJPEG"],
            "codec": "H264",
            "streamProtocol": proto,
            "streamUrl": play_url,
            "bindingStatus": bind_state,
            "dataSource": str(cam.get("dataSource") or "FALLBACK_SIM"),
            "cadX": cam.get("cadX"),
            "cadY": cam.get("cadY"),
            "cadZ": cam.get("cadZ"),
            "latestAiEvent": cam.get("latestAiEvent"),
        }

    @staticmethod
    def _infer_area_from_device(device_code: str) -> str:
        d = (device_code or "").strip().upper()
        if not d:
            return ""
        if d.startswith(("TIPPER", "CR-BULK", "BULK-")):
            return "TIPPER_WORKZONE"
        if d.startswith(("SILO", "LOADER", "ELEV")):
            return "SILO_LOADING"
        if d.startswith(("CR-", "BC-", "REBAR", "LOCO-STEEL")):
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
        inferred_area = self._infer_area_from_device(dev_filter) if (dev_filter and not area_filter) else ""
        items: list[dict[str, Any]] = []
        for raw in safety_cameras or []:
            if not isinstance(raw, dict):
                continue
            item = self._normalize_camera(raw)
            if not item["cameraCode"]:
                continue
            if area_filter and item["areaCode"].upper() != area_filter:
                continue
            items.append(item)
        if inferred_area:
            matched = [it for it in items if it["areaCode"].upper() == inferred_area]
            if matched:
                items = matched
        return {
            "ok": True,
            "contract": "SYS-E-12:CAM_META",
            "systemCode": (system_code or "DTS").strip().upper()[:32],
            "projectId": project_id or None,
            "regionId": region_id or None,
            "deviceCode": dev_filter or None,
            "matchedAreaCode": inferred_area or area_filter or None,
            "count": len(items),
            "cameras": items,
            "videoConfig": cfg,
            "storageEstimateNote": (
                f"推荐中等清晰度策略：8路宫格拉720p子码流({cfg['subBitrateMbps']}Mbps/路，总带宽约{round(cfg['subBitrateMbps']*8*1.15, 1)}Mbps)，"
                f"双击放大单路切1080p主码流({cfg['mainBitrateMbps']}Mbps)；连续录像落现场NVR硬盘，默认留存{cfg['retentionDays']}天（不压云底座Ceph三副本）"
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

        matched = None
        for raw in safety_cameras or []:
            if isinstance(raw, dict) and str(raw.get("cameraId") or raw.get("cameraCode") or "").strip().upper() == code:
                matched = raw
                break
        if matched is None:
            return 404, {"ok": False, "code": "CAMERA_NOT_FOUND", "message": f"未找到摄像头点位 {code}"}

        cfg = self.get_video_config(project_id=project_id, region_id=region_id)
        prof = (profile or cfg["defaultProfile"]).strip().upper()
        if prof not in _VALID_PROFILES:
            prof = "SUB"
        want_proto = (protocol or cfg["preferProtocol"]).strip().upper()
        if want_proto not in _VALID_PROTOCOLS:
            want_proto = cfg["preferProtocol"]

        play_url, actual_proto, bind_state = _sanitize_play_url(matched.get("streamUrl"), matched.get("streamProtocol"))
        bitrate_mbps = cfg["mainBitrateMbps"] if prof == "MAIN" else cfg["subBitrateMbps"]
        width, height = (1920, 1080) if prof == "MAIN" else (1280, 720)
        return 200, {
            "ok": True,
            "contract": "SYS-E-12:CAM_LINK",
            "systemCode": (system_code or "DTS").strip().upper()[:32],
            "cameraCode": code,
            "cameraName": str(matched.get("name") or code),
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

        matched = None
        for raw in safety_cameras or []:
            if isinstance(raw, dict) and str(raw.get("cameraId") or raw.get("cameraCode") or "").strip().upper() == code:
                matched = raw
                break
        if matched is None:
            return 404, {"ok": False, "code": "CAMERA_NOT_FOUND", "message": f"未找到摄像头点位 {code}"}

        cfg = self.get_video_config(project_id=project_id, region_id=region_id)
        return 200, {
            "ok": True,
            "contract": "SYS-E-12:VIDEO_CLIP",
            "systemCode": (system_code or "DTS").strip().upper()[:32],
            "cameraCode": code,
            "cameraName": str(matched.get("name") or code),
            "startTime": start_time,
            "endTime": end_time,
            "startTimeMs": st_ms,
            "endTimeMs": et_ms,
            "streamType": (stream_type or "ALL").strip().upper(),
            "upstreamStatus": "UNBOUND_NVR",
            "segments": [],
            "retentionDays": cfg["retentionDays"],
            "recordMode": cfg["recordMode"],
            "note": "现场 NVR / SCS 录像分段检索接口尚未接入（UNBOUND_NVR），空缺段不伪造现场录像；待现场 GB/T 28181 或 NVR 网关开放检索口后自动呈现分段色带。",
        }

    def get_playback_url(
        self,
        safety_cameras: list[dict[str, Any]],
        system_code: str = "DTS",
        camera_code: str = "",
        start_time: str = "",
        end_time: str = "",
        clip_id: str = "",
        task_id: str = "",
        project_id: str = "",
        region_id: str = "",
    ) -> tuple[int, dict[str, Any]]:
        st, rec = self.search_recordings(
            safety_cameras,
            system_code=system_code,
            camera_code=camera_code,
            start_time=start_time,
            end_time=end_time,
            project_id=project_id,
            region_id=region_id,
        )
        if st != 200:
            return st, rec
        return 200, {
            "ok": True,
            "contract": "SYS-E-12:VIDEO_CLIP",
            "systemCode": rec["systemCode"],
            "cameraCode": rec["cameraCode"],
            "cameraName": rec["cameraName"],
            "clipId": (clip_id or "").strip() or None,
            "taskId": (task_id or "").strip() or None,
            "startTime": start_time,
            "endTime": end_time,
            "durationSec": max(0, int((rec["endTimeMs"] - rec["startTimeMs"]) / 1000)),
            "status": "UNBOUND_NVR",
            "playUrl": None,
            "format": "HLS",
            "seekable": False,
            "speedSupported": [0.5, 1, 2, 4],
            "message": rec["note"],
        }
