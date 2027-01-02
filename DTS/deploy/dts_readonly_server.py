#!/usr/bin/env python3
"""
Project B 数字孪生系统 (S5 / DTS V4) 只读数据服务。

严格遵循《数据库、消息与跨系统协作规范 v2.0》与 S5 只监不控安全边界：
1. 仅支持 GET/HEAD/OPTIONS 只读请求，任何写方法一律返回 405 Method Not Allowed。
2. D02/D04 方案 A：只读读取公共 SQLite 接收箱（dts-public-inbox.sqlite）与上游各系统官方只读接口
   （PSMS / WMS / EHMS / SCS），不在孪生层重算业务结论，保留 simulated / quality / event_id / wire_sha256。
3. 所有认证凭据仅从受限 env 文件注入进程环境，不硬编码、不向浏览器暴露。
"""
import concurrent.futures
import datetime
import http.server
import json
import os
import re
import signal
import socketserver
import sqlite3
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

_DEPLOY_DIR = os.path.dirname(os.path.abspath(__file__))
if _DEPLOY_DIR not in sys.path:
    sys.path.insert(0, _DEPLOY_DIR)

from psms_readonly_adapter import PsmsReadonlyAdapter
from opengauss_readonly_bridge import OpenGaussReadOnlyBridge
from dts_replay_gateway import ReplayGatewayService
from dts_video_gateway import DtsRuntimeConfigService, VideoGatewayService, verify_media_lease_id


def _env(name: str, default: str = "") -> str:
    return os.environ.get(name, default).strip()


BIND_HOST = _env("DTS_BIND", "127.0.0.1")
BIND_PORT = int(_env("DTS_PORT", "20989"))
INBOX_DB_PATH = _env("DTS_INBOX_DB", "/var/lib/project-b-unified/dts-inbox/dts-public-inbox.sqlite")
IAM_BASE_URL = _env("IAM_BASE_URL", "http://127.0.0.1:28184")
PORTAL_BASE_URL = _env("PORTAL_BASE_URL", "http://127.0.0.1:20995")
PSMS_BASE_URL = _env("DTS_UPSTREAM_PSMS") or _env("PSMS_BASE_URL", "http://127.0.0.1:20910")
WMS_BASE_URL = _env("DTS_UPSTREAM_WMS") or _env("WMS_BASE_URL", "http://127.0.0.1:20984")
EHMS_BASE_URL = _env("DTS_UPSTREAM_EHMS") or _env("EHMS_BASE_URL", "http://127.0.0.1:20983")
SCS_BASE_URL = _env("DTS_UPSTREAM_SCS") or _env("SCS_BASE_URL", "http://127.0.0.1:20986")
EHMS_EDGE_PORT = int(_env("EHMS_EDGE_PORT", "21104"))
SCS_EDGE_PORT = int(_env("SCS_EDGE_PORT", "21107"))
READER_USERNAME = _env("DTS_READER_USERNAME", "")
READER_PASSWORD = _env("DTS_READER_PASSWORD", "")
CACHE_TTL_SEC = float(_env("DTS_CACHE_TTL_SEC", "15"))
ALLOW_DIRECT_UPSTREAM = _env("DTS_ALLOW_DIRECT_UPSTREAM", "0") in ("1", "true", "TRUE", "yes")
WMS_BALANCES_API_PATH = _env("WMS_BALANCES_API_PATH", "/api/v1/inventory/balances?page=1&pageSize=200")
WMS_SILO_API_PATH = _env("WMS_SILO_API_PATH", "/api/v1/silos/levels")
SCS_CAMERAS_API_PATH = _env("SCS_CAMERAS_API_PATH", "/api/v1/cameras")
SCS_INTERLOCKS_API_PATH = _env("SCS_INTERLOCKS_API_PATH", "/api/v1/collision/devices")
# DTS -> SCS 独立只读服务凭据（K8s Secret 通过 env 注入，绝不出现在 URL/日志/前端响应中）
SCS_INBOUND_SERVICE_TOKEN = _env("DTS_SCS_INBOUND_SERVICE_TOKEN") or _env("SCS_DTS_READONLY_TOKEN")
# DTS -> WMS WMS-EX02 独立只读机器凭据（K8s Secret secretKeyRef 注入，绝不出现在 URL/日志/前端响应中）
WMS_DTS_READONLY_TOKEN = _env("WMS_DTS_READONLY_TOKEN")
WMS_BALANCES_EX02_PATH = _env("WMS_BALANCES_EX02_PATH", "/api/v1/integrations/dts/inventory-balances")
WMS_PREFER_EX02 = _env("DTS_WMS_PREFER_EX02", "1") in ("1", "true", "TRUE", "yes")
# DTS -> SYS 任务日志汇聚只读查询通道（纯 HTTP GET + 服务 Token，绝不在 Python 直连 openGauss）
SYS_BASE_URL = _env("DTS_UPSTREAM_SYS") or _env("SYS_BASE_URL", "http://127.0.0.1:20982")
SYS_DTS_READONLY_TOKEN = _env("SYS_DTS_READONLY_TOKEN") or _env("DTS_SYS_INBOUND_TOKEN")
# 方案 A：硬盘只读 MP4 切片目录（默认 /media/video-clips，不进 openGauss 关系库，仅支持 HTTP GET/HEAD + Range 206）
VIDEO_CLIPS_ROOT = _env("DTS_VIDEO_CLIPS_ROOT", "/media/video-clips")
SCS_READ_TOKEN_HEADER = _env("SCS_READ_TOKEN_HEADER", "Authorization")
SCS_PREFER_STANDARD = _env("DTS_SCS_PREFER_STANDARD", "1") in ("1", "true", "TRUE", "yes")
# PilotDtsView 标准接口固定校验的参数（若 SCS 未参数化 site_id/coordinate_version，可用 env 覆盖）
DEFAULT_PROJECT_ID = _env("DTS_PROJECT_ID", "PROJECT_B")
SCS_STANDARD_SITE_ID = _env("DTS_SCS_STANDARD_SITE_ID", "")  # 空则按 region 映射 REGION_TO_SITE_ID
SCS_STANDARD_PROJECT_ID = _env("DTS_SCS_STANDARD_PROJECT_ID", "") or DEFAULT_PROJECT_ID
_SCOPE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
SCS_FALLBACK_PAGE_SIZE = _env("SCS_FALLBACK_PAGE_SIZE", "200")
SCS_STANDARD_COORD_VERSION = _env("DTS_SCS_STANDARD_COORD_VERSION", "") or _env("DTS_COORDINATE_VERSION", "CAD-ZSB-V1.1")
SCS_DTS_ALERTS_API_PATH = _env("SCS_DTS_ALERTS_API_PATH", "/api/v1/safety/dts/alerts")
SCS_DTS_OVERLAY_API_PATH = _env("SCS_DTS_OVERLAY_API_PATH", "/api/v1/safety/dts/overlay")
EHMS_HEALTH_SUMMARY_PATH_TMPL = _env("EHMS_HEALTH_SUMMARY_PATH_TMPL", "/api/ehm/v1/devices/{code}/health-summary")
DTS_EHMS_PILOT_DEVICES = _env("DTS_EHMS_PILOT_DEVICES", "BC-07,CR-01")
CAD_COORDINATE_VERSION = _env("DTS_COORDINATE_VERSION", "CAD-ZSB-V1.1")
REGION_TO_SITE_ID = {
    "SHEN_TIE": "SITE-01",
    "XIZANG_TIE": "SITE-02",
    "WUHAN_TIE": "SITE-03",
}

START_TS = time.time()


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def http_call(url: str, method: str = "GET", body=None, headers=None, timeout: float = 6.0):
    data = None if body is None else json.dumps(body).encode("utf-8")
    hdrs = {"Accept": "application/json"}
    if body is not None:
        hdrs["Content-Type"] = "application/json"
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    opener = urllib.request.build_opener(NoRedirect())
    try:
        resp = opener.open(req, timeout=timeout)
        return (
            resp.status,
            resp.headers.get_all("Set-Cookie") or [],
            resp.headers.get("Location", ""),
            resp.read().decode("utf-8", "replace"),
        )
    except urllib.error.HTTPError as err:
        return (
            err.code,
            err.headers.get_all("Set-Cookie") or [],
            err.headers.get("Location", ""),
            err.read().decode("utf-8", "replace"),
        )
    except Exception as err:
        return (0, [], "", f"{type(err).__name__}: {err}")


def merge_cookies(jar: dict, set_cookies: list):
    for sc in set_cookies:
        kv = sc.split(";", 1)[0].strip()
        if "=" in kv:
            k, v = kv.split("=", 1)
            if v == "" or "Max-Age=0" in sc:
                jar.pop(k, None)
            else:
                jar[k] = v


def cookie_header(jar: dict) -> str:
    return "; ".join(f"{k}={v}" for k, v in jar.items())


# 40 台 V6.1 数字孪生装备与公共模拟设备/EHMS 编码的基准映射
# 注：32t C型卷材钩桥吊对齐《B项目场站平面图.dwg》实测跨位 03/06/09/13；
# TIPPER-05..08 为图纸及3D北轨4台翻箱机（一期纳管8 vs 4待甲方书面确认）；
# BC-MECH-01/02 归属机电仓库（待裁决是否移出装卸区台账）。
CHOOK_32T_BAYS = (3, 6, 9, 13)
PENDING_CONFIRM_TIPPER_IDS = {"TIPPER-05", "TIPPER-06", "TIPPER-07", "TIPPER-08"}
NON_CORE_PENDING_IDS = {"BC-MECH-01", "BC-MECH-02"}

SIM_TO_V4_DEVICES = {
    "CR-01": ("1# 40t/30m 钢材门吊", "SIM-aed34d3f7bb84082a061bf7a", "MQ-SIM-AED34D3F7BB84082A061BF7A", "standby"),
    "CR-02": ("2# 40t/30m 钢材门吊", "SIM-aed34d3f7bb84082a061bf7a", "MQ-SIM-AED34D3F7BB84082A061BF7A", "ok"),
    "CR-03": ("3# 40t/30m 钢材门吊", "SIM-3ac2448ef9894942a4d92d6a", "MQ-SIM-3AC2448EF9894942A4D92D6A", "standby"),
    "CR-BULK-01": ("散料集装箱门吊 #01", "SIM-3ac2448ef9894942a4d92d6a", "MQ-SIM-3AC2448EF9894942A4D92D6A", "ok"),
    "CR-BULK-02": ("散料集装箱门吊 #02", "SIM-3ac2448ef9894942a4d92d6a", "MQ-SIM-3AC2448EF9894942A4D92D6A", "standby"),
    "CR-BULK-03": ("散料集装箱门吊 #03", "SIM-3ac2448ef9894942a4d92d6a", "MQ-SIM-3AC2448EF9894942A4D92D6A", "standby"),
    "TIPPER-01": ("1# 组南轨移动式翻箱机", "SIM-471ece2b2ec742939729173d", "MQ-SIM-471ECE2B2EC742939729173D", "ok"),
    "TIPPER-02": ("2# 组南轨移动式翻箱机", "SIM-c124fb966c404618a7c8e2eb", "MQ-SIM-C124FB966C404618A7C8E2EB", "standby"),
    "TIPPER-03": ("3# 组南轨移动式翻箱机", "SIM-471ece2b2ec742939729173d", "MQ-SIM-471ECE2B2EC742939729173D", "standby"),
    "TIPPER-04": ("4# 组南轨移动式翻箱机", "SIM-c124fb966c404618a7c8e2eb", "MQ-SIM-C124FB966C404618A7C8E2EB", "standby"),
    "TIPPER-05": ("1# 组北轨移动式翻箱机", "SIM-471ece2b2ec742939729173d", "MQ-SIM-471ECE2B2EC742939729173D", "standby"),
    "TIPPER-06": ("2# 组北轨移动式翻箱机", "SIM-c124fb966c404618a7c8e2eb", "MQ-SIM-C124FB966C404618A7C8E2EB", "standby"),
    "TIPPER-07": ("3# 组北轨移动式翻箱机", "SIM-471ece2b2ec742939729173d", "MQ-SIM-471ECE2B2EC742939729173D", "standby"),
    "TIPPER-08": ("4# 组北轨移动式翻箱机", "SIM-c124fb966c404618a7c8e2eb", "MQ-SIM-C124FB966C404618A7C8E2EB", "standby"),
    "ELV-01": ("1# 斗式提升机", "SIM-3360ddd3ba1440718843f7cd", "MQ-SIM-3360DDD3BA1440718843F7CD", "ok"),
    "ELV-02": ("2# 斗式提升机", "SIM-3360ddd3ba1440718843f7cd", "MQ-SIM-3360DDD3BA1440718843F7CD", "standby"),
    "ELV-03": ("3# 斗式提升机", "SIM-3360ddd3ba1440718843f7cd", "MQ-SIM-3360DDD3BA1440718843F7CD", "standby"),
    "ELV-04": ("4# 斗式提升机", "SIM-3360ddd3ba1440718843f7cd", "MQ-SIM-3360DDD3BA1440718843F7CD", "standby"),
    "BC-01": ("1# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "ok"),
    "BC-02": ("2# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "standby"),
    "BC-03": ("3# 跨室内桥吊（32t C型）", "SIM-496f687299664319b4c79a82", "MQ-SIM-496F687299664319B4C79A82", "ok"),
    "BC-04": ("4# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "standby"),
    "BC-05": ("5# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "standby"),
    "BC-06": ("6# 跨室内桥吊（32t C型）", "SIM-496f687299664319b4c79a82", "MQ-SIM-496F687299664319B4C79A82", "standby"),
    "BC-07": ("7# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "ok"),
    "BC-08": ("8# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "standby"),
    "BC-09": ("9# 跨室内桥吊（32t C型）", "SIM-496f687299664319b4c79a82", "MQ-SIM-496F687299664319B4C79A82", "standby"),
    "BC-10": ("10# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "standby"),
    "BC-11": ("11# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "standby"),
    "BC-12": ("12# 跨室内桥吊（20t）", "SIM-950e9353d3d54529b1ea8dd4", "MQ-SIM-950E9353D3D54529B1EA8DD4", "standby"),
    "BC-13": ("13# 跨室内桥吊（32t C型）", "SIM-496f687299664319b4c79a82", "MQ-SIM-496F687299664319B4C79A82", "standby"),
    "BC-MECH-01": ("机电仓库 1# 50t 桥式起重机（配景待裁决）", "SIM-496f687299664319b4c79a82", "MQ-SIM-496F687299664319B4C79A82", "standby"),
    "BC-MECH-02": ("机电仓库 2# 50t 桥式起重机（配景待裁决）", "SIM-496f687299664319b4c79a82", "MQ-SIM-496F687299664319B4C79A82", "standby"),
    "LOADER-01": ("水泥仓库底定量散装机 #01", "SIM-a0d5f687b5e04dddb7eb03cf", "MQ-SIM-EBAC3CD67B814726B0817A85", "ok"),
    "LOADER-02": ("粉煤灰一区库底散装机 #09", "SIM-ebac3cd67b814726b0817a85", "MQ-SIM-EBAC3CD67B814726B0817A85", "standby"),
    "LOADER-03": ("粉煤灰二区库底散装机 #17", "SIM-ebac3cd67b814726b0817a85", "MQ-SIM-EBAC3CD67B814726B0817A85", "standby"),
    "LOADER-04": ("粉煤灰三区库底散装机 #25", "SIM-ebac3cd67b814726b0817a85", "MQ-SIM-EBAC3CD67B814726B0817A85", "standby"),
    "WB-TRUCK-01": ("1# 100t 出口汽车衡", "SIM-9a897e68c068414ab3491fd3", "MQ-SIM-9A897E68C068414AB3491FD3", "ok"),
    "WB-TRUCK-02": ("2# 100t 入口汽车衡", "SIM-9a897e68c068414ab3491fd3", "MQ-SIM-9A897E68C068414AB3491FD3", "ok"),
    "WB-RAIL-01": ("铁路专用线 100t 轨道衡", "SIM-9a897e68c068414ab3491fd3", "MQ-SIM-9A897E68C068414AB3491FD3", "ok"),
}

# V6.1 Standard S3-EHMS Official Asset Code Mapping (supports direct S3 docking by device_id OR assetCode)
V4_TO_EHMS_ASSET_CODE = {
    "CR-01": "EQ-CRANE-01", "CR-02": "EQ-CRANE-02", "CR-03": "EQ-CRANE-03",
    "CR-BULK-01": "EQ-CRANE-04", "CR-BULK-02": "EQ-CRANE-05", "CR-BULK-03": "EQ-CRANE-06",
    **{f"TIPPER-{i:02d}": f"EQ-CONVEYOR-{i:02d}" for i in range(1, 9)},
    "ELV-01": "EQ-ELEVATOR-01", "ELV-02": "EQ-ELEVATOR-02", "ELV-03": "EQ-ELEVATOR-03", "ELV-04": "EQ-ELEVATOR-04",
    "LOADER-01": "EQ-VALVE-01", "LOADER-02": "EQ-VALVE-02", "LOADER-03": "EQ-VALVE-03", "LOADER-04": "EQ-VALVE-04",
    **{f"BC-{i:02d}": f"EQ-BRIDGE-{i:02d}" for i in range(1, 14)},
    "BC-MECH-01": "EQ-BRIDGE-MECH-01", "BC-MECH-02": "EQ-BRIDGE-MECH-02",
    "WB-TRUCK-01": "EQ-SCALE-01", "WB-TRUCK-02": "EQ-SCALE-02", "WB-RAIL-01": "EQ-SCALE-RAIL-01",
}

# V6.2 Surveyed CAD Default Electronic Fences (from B项目场站平面图.dwg) — automatically overridden when S4-SCS publishes live polygon/status
DEFAULT_CAD_FENCES = [
    {
        "fenceId": "FENCE-REBAR-HANDOVER",
        "name": "钢筋库 07 跨交接区防撞电子围栏",
        "zoneCode": "REBAR_HANDOVER",
        "areaKeywords": ("钢筋", "交接", "07", "门吊", "桥吊"),
        "polygonCad": [[3716.0, 1656.0], [3786.0, 1656.0], [3786.0, 1676.0], [3716.0, 1676.0]],
        "heightM": 3.8,
        "bufferDistanceM": 15.0,
    },
    {
        "fenceId": "FENCE-TIPPER-ZONE",
        "name": "1# 移动翻箱卸料协同电子围栏",
        "zoneCode": "TIPPER_WORKZONE",
        "areaKeywords": ("翻箱", "卸料", "散料"),
        "polygonCad": [[3768.0, 1518.0], [3806.0, 1518.0], [3806.0, 1539.0], [3768.0, 1539.0]],
        "heightM": 3.6,
        "bufferDistanceM": 12.0,
    },
    {
        "fenceId": "FENCE-SILO-LOADING",
        "name": "水泥筒仓库底定量散装安全围栏",
        "zoneCode": "SILO_LOADING",
        "areaKeywords": ("筒仓", "散装", "库底", "水泥"),
        "polygonCad": [[3754.0, 1560.0], [3810.0, 1560.0], [3810.0, 1592.0], [3754.0, 1592.0]],
        "heightM": 3.5,
        "bufferDistanceM": 10.0,
    },
    {
        "fenceId": "FENCE-EAST-GATE",
        "name": "东大门进出厂与汽车衡防闯入围栏",
        "zoneCode": "EAST_GATE",
        "areaKeywords": ("东大门", "大门", "地磅", "门卫"),
        "polygonCad": [[4495.0, 1612.0], [4578.0, 1612.0], [4578.0, 1656.0], [4495.0, 1656.0]],
        "heightM": 3.4,
        "bufferDistanceM": 8.0,
    },
]

# V6/V7 Surveyed CAD Surveillance Cameras (`CAM-01..08`, aligned with 8-way wall & SCS CAM-01..08; extra SCS cameras are appended dynamically)
DEFAULT_CAD_CAMERAS = [
    {"cameraId": "CAM-01", "name": "东大门进出通道全景球机", "cadX": 4570.0, "cadY": 1644.0, "cadZ": 9.2, "headingDeg": 195.0, "pitchDeg": -16.0, "fovDeg": 58.0, "rangeM": 72.0, "zoneCode": "EAST_GATE"},
    {"cameraId": "CAM-02", "name": "1# 移动翻箱卸料室 AI 监控", "cadX": 3798.0, "cadY": 1515.0, "cadZ": 10.5, "headingDeg": 128.0, "pitchDeg": -20.0, "fovDeg": 52.0, "rangeM": 48.0, "zoneCode": "TIPPER_WORKZONE"},
    {"cameraId": "CAM-03", "name": "水泥筒仓库底散装通道枪机", "cadX": 3748.0, "cadY": 1568.0, "cadZ": 8.8, "headingDeg": 4.0, "pitchDeg": -14.0, "fovDeg": 48.0, "rangeM": 64.0, "zoneCode": "SILO_LOADING"},
    {"cameraId": "CAM-04", "name": "钢筋库 07 跨装车通道高清监控", "cadX": 3726.0, "cadY": 1720.0, "cadZ": 11.2, "headingDeg": 22.0, "pitchDeg": -18.0, "fovDeg": 56.0, "rangeM": 58.0, "zoneCode": "REBAR_HANDOVER"},
    {"cameraId": "CAM-05", "name": "货4线轨道衡与钢材门吊高位球机", "cadX": 3705.0, "cadY": 1624.0, "cadZ": 16.5, "headingDeg": 32.0, "pitchDeg": -20.0, "fovDeg": 60.0, "rangeM": 80.0, "zoneCode": "REBAR_HANDOVER"},
    {"cameraId": "CAM-06", "name": "综合办公楼广场与汽车衡全景球机", "cadX": 4458.0, "cadY": 1650.0, "cadZ": 12.8, "headingDeg": -42.0, "pitchDeg": -16.0, "fovDeg": 62.0, "rangeM": 76.0, "zoneCode": "EAST_GATE"},
    {"cameraId": "CAM-07", "name": "2# 散料翻箱棚与斗提机高位监控", "cadX": 3862.0, "cadY": 1528.0, "cadZ": 12.4, "headingDeg": 145.0, "pitchDeg": -22.0, "fovDeg": 54.0, "rangeM": 56.0, "zoneCode": "TIPPER_WORKZONE"},
    {"cameraId": "CAM-08", "name": "粉煤灰一区筒仓北侧定量装车监控", "cadX": 3816.0, "cadY": 1582.0, "cadZ": 9.6, "headingDeg": -90.0, "pitchDeg": -16.0, "fovDeg": 52.0, "rangeM": 62.0, "zoneCode": "SILO_LOADING"},
]

DEFAULT_INTERLOCKS = [
    {"pairId": "ILK-CR02-BC07", "deviceA": "CR-02", "deviceB": "BC-07", "distanceM": 24.6, "warnThresholdM": 15.0, "stopThresholdM": 6.0},
    {"pairId": "ILK-CRBULK01-TIP01", "deviceA": "CR-BULK-01", "deviceB": "TIPPER-01", "distanceM": 18.2, "warnThresholdM": 15.0, "stopThresholdM": 6.0},
    {"pairId": "ILK-CR01-CR02", "deviceA": "CR-01", "deviceB": "CR-02", "distanceM": 42.0, "warnThresholdM": 15.0, "stopThresholdM": 6.0},
]


def _extract_list(payload) -> list:
    """Universal unpacker supporting list, {items}, {list}, Spring PageResult {content}, {records}, and nested {data:...}."""
    if isinstance(payload, list):
        return payload
    if not isinstance(payload, dict):
        return []
    for key in ("items", "list", "alerts", "fences", "cameras", "records", "content"):
        val = payload.get(key)
        if isinstance(val, list):
            return val
    data = payload.get("data")
    if isinstance(data, list):
        return data
    if isinstance(data, dict):
        for key in ("items", "list", "alerts", "fences", "cameras", "records", "content"):
            val = data.get(key)
            if isinstance(val, list):
                return val
    return []


def _normalize_severity(raw) -> str:
    """把 SCS 标准 severity / riskCode / 中文标签 统一映射为 CRITICAL / HIGH / MEDIUM / LOW。"""
    s = str(raw or "").strip().upper()
    mapping = {
        "URGENT": "CRITICAL", "CRITICAL": "CRITICAL", "HIGH": "HIGH", "SEVERE": "HIGH",
        "WARNING": "MEDIUM", "WARN": "MEDIUM", "MEDIUM": "MEDIUM",
        "NORMAL": "LOW", "LOW": "LOW", "INFO": "LOW",
    }
    if s in mapping:
        return mapping[s]
    label_map = {"紧急": "CRITICAL", "严重": "HIGH", "高": "HIGH", "警告": "MEDIUM", "中": "MEDIUM", "提示": "LOW", "正常": "LOW"}
    for k, v in label_map.items():
        if k in str(raw or ""):
            return v
    return "MEDIUM"


def _normalize_scs_alert(row: dict, coordinate_version: str) -> dict:
    """把 SCS 标准 SYS-I-13 事件或通用 DemoAlert 统一归一为标准告警字典。"""
    if not isinstance(row, dict):
        return {}
    status = str(row.get("status") or row.get("statusCode") or row.get("status_code") or "OPEN").upper()
    if status in ("CLOSED", "CANCELLED", "DISMISSED", "已关闭", "已作废"):
        return {}
    ev_id = str(row.get("event_id") or row.get("eventId") or row.get("id") or "").strip()
    if not ev_id:
        return {}
    raw_assets = row.get("asset_ids") or row.get("assetIds")
    assets = []
    if isinstance(raw_assets, list):
        assets = [str(a).strip() for a in raw_assets if str(a or "").strip()]
    elif raw_assets:
        assets.append(str(raw_assets).strip())
    single_asset = str(row.get("asset_id") or row.get("assetId") or row.get("target") or "").strip()
    if single_asset and single_asset not in assets:
        assets.insert(0, single_asset)
    rel = str(row.get("relatedEquipmentId") or row.get("decisionSourceCode") or "").strip()
    if rel and rel not in assets:
        assets.append(rel)
    ev_type = str(row.get("event_type") or row.get("eventType") or row.get("decisionSourceType") or "SAFETY_ALERT")
    if ev_type in ("FENCE", "FENCE_TRIGGERED") or "FENCE" in ev_type.upper():
        ev_type = "FENCE_TRIGGERED"
    elif ev_type in ("COLLISION", "ANTI_COLLISION_LEVEL_CHANGED") or "COLLISION" in ev_type.upper():
        ev_type = "ANTI_COLLISION_LEVEL_CHANGED"
    link = row.get("detail_deep_link") or row.get("detailDeepLink")
    if not link:
        # 回退口无深链字段时按 SYS-I-14 冻结契约生成（浏览器侧走门户 SSO，绝不在 URL 拼凭据）
        link = f"https://scs.bpoc.internal/safety/alerts?eventId={urllib.parse.quote(ev_id, safe='')}&source=dts"
    return {
        "event_id": ev_id,
        "event_type": ev_type,
        "title": str(row.get("title") or row.get("summary") or row.get("name") or ev_type),
        "severity": _normalize_severity(row.get("severity") or row.get("riskCode") or row.get("risk")),
        "status": status,
        "asset_ids": assets,
        "object_id": str(row.get("object_id") or row.get("objectId") or row.get("decisionSourceCode") or ""),
        "zone_id": str(row.get("zone_id") or row.get("zoneId") or row.get("zoneCode") or row.get("area") or ""),
        "task_id": row.get("task_id") or row.get("taskId"),
        "trace_id": row.get("trace_id") or row.get("traceId"),
        "pose": row.get("pose") if isinstance(row.get("pose"), dict) else None,
        "camera_refs": row.get("camera_refs") if isinstance(row.get("camera_refs"), list) else [],
        "detail_deep_link": str(link),
        "coordinate_version": str(row.get("coordinate_version") or row.get("coordinateVersion") or coordinate_version),
        "ts_event": row.get("ts_event") or row.get("occurredAt") or row.get("createdAt"),
    }


def _resolve_asset_to_v4(asset_ids: list, valid_v4_ids: set) -> str:
    asset_to_v4 = {v.upper(): k for k, v in V4_TO_EHMS_ASSET_CODE.items()}
    asset_to_v4.update({k.upper(): k for k in V4_TO_EHMS_ASSET_CODE.keys()})
    for aid in asset_ids:
        up = str(aid or "").strip().upper()
        if up in valid_v4_ids:
            return up
        if up in asset_to_v4:
            return asset_to_v4[up]
    # 兼容 SCS DemoFence 关联设备或 decisionSourceCode 中的设备号（如 CR-02）
    for aid in asset_ids:
        up = str(aid or "").strip().upper()
        for token in up.replace("/", " ").replace("_", " ").split():
            if token in valid_v4_ids:
                return token
    return "CR-02"


def _normalize_storage_location_id(raw_code: str) -> str:
    """Map S2 WMS heterogeneous location codes (`A01..B20`, `C01..C08`, `F01..F32`, `SILO-01..40`, `07跨`, `STEEL-BAY-07`) -> canonical V6.1 ID."""
    txt = (raw_code or "").strip().upper()
    if not txt:
        return ""
    if txt.startswith("SILO-"):
        try:
            n = int(txt.replace("SILO-", "").lstrip("0") or "0")
            if 1 <= n <= 40:
                return f"SILO-{n:02d}"
        except ValueError:
            pass
    # 1) Explicit material-prefix codes first (fixes unreachable C01..C08 dead code)
    if txt.startswith("C") and txt[1:].isdigit():
        n = int(txt[1:])
        if 1 <= n <= 8:
            return f"SILO-{n:02d}"
    if txt.startswith("F") and txt[1:].isdigit():
        n = int(txt[1:])
        if 1 <= n <= 32:
            return f"SILO-{n + 8:02d}"
    # 2) Surveyed siteLayoutV4 2-row × 20-col codes: A01..A20 -> odd SILO-01..39, B01..B20 -> even SILO-02..40
    if len(txt) in (2, 3) and txt[0] in ("A", "B") and txt[1:].isdigit():
        col_idx = int(txt[1:])
        if 1 <= col_idx <= 20:
            silo_num = (col_idx * 2 - 1) if txt[0] == "A" else (col_idx * 2)
            return f"SILO-{silo_num:02d}"
    # 3) Legacy D01..E08 5×8 fallback compatibility
    if len(txt) in (2, 3) and txt[0] in ("D", "E") and txt[1:].isdigit():
        row_idx = ord(txt[0]) - ord("A")
        col_idx = int(txt[1:])
        if 1 <= col_idx <= 8:
            return f"SILO-{row_idx * 8 + col_idx:02d}"
    for prefix in ("REBAR-BAY-", "STEEL-BAY-", "BAY-"):
        if txt.startswith(prefix) and txt[len(prefix):].isdigit():
            n = int(txt[len(prefix):])
            if 1 <= n <= 13:
                return f"REBAR-BAY-{n:02d}"
    if "跨" in txt:
        digits = "".join(ch for ch in txt if ch.isdigit())
        if digits:
            n = int(digits)
            if 1 <= n <= 13:
                return f"REBAR-BAY-{n:02d}"
    return ""


def _silo_code_for_index(idx: int) -> str:
    """Align 100% with siteLayoutV4.json: SILO-01=A01, SILO-02=B01, ..., SILO-39=A20, SILO-40=B20."""
    row_letter = "A" if (idx % 2 == 1) else "B"
    col_num = (idx + 1) // 2
    return f"{row_letter}{col_num:02d}"


def _build_phase2_reserved_silos(norm_region: str, sync_time: str) -> list:
    """11-19 modeling review requirement: 68 Phase-2 reserved silos (SILO-41..108) empty software slots, site left blank by default."""
    slots = []
    for n in range(41, 109):
        row_letter = "A" if (n % 2 == 1) else "B"
        col_num = (n + 1) // 2
        slots.append({
            "locationId": f"SILO-{n:02d}",
            "locationCode": f"P2-{row_letter}{col_num:02d}",
            "phase": "PHASE2_RESERVED",
            "category": "PHASE2_RESERVED_SILO",
            "materialName": "二期预留散料筒仓（待建设）",
            "batchNo": None,
            "availableTon": None,
            "bookStockTons": None,
            "capacityTon": 3000.0,
            "fillRatio": 0.0,
            "levelMeters": None,
            "physicalLevelM": None,
            "physicalLevelSource": "UNBOUND_PHASE2_RESERVED",
            "bookDataSource": "PHASE2_RESERVED_EMPTY",
            "highLevelWarning": False,
            "lowLevelWarning": False,
            "sourceSystem": "DTS_PHASE2_RESERVED_SLOT",
            "dataSource": "REGION_ISOLATED" if norm_region != "SHEN_TIE" else "PHASE2_RESERVED_EMPTY",
            "qualityCode": "ISOLATED" if norm_region != "SHEN_TIE" else "RESERVED",
            "updatedAt": sync_time,
        })
    return slots


class ReadonlyAggregator:
    def __init__(self):
        self._lock = threading.Lock()
        self._iam_token = ""
        self._portal_jar = {}
        self._service_cookies = {}
        self._cached_by_region = {}
        self._ehms_summary_cache = {}
        self._ehms_bg_started = False

    def _parse_ehms_pilot_pairs(self):
        pairs = []
        if not DTS_EHMS_PILOT_DEVICES.strip():
            return pairs
        for token in DTS_EHMS_PILOT_DEVICES.split(","):
            tok = token.strip()
            if not tok:
                continue
            if "=" in tok:
                v4_k, target_code = [x.strip() for x in tok.split("=", 1)]
            else:
                v4_k = tok
                target_code = V4_TO_EHMS_ASSET_CODE.get(v4_k, v4_k)
            if v4_k and target_code:
                pairs.append((v4_k.upper(), target_code))
        return pairs

    def _refresh_ehms_summaries_once(self, pairs):
        if not pairs:
            return
        if not (ALLOW_DIRECT_UPSTREAM and not READER_USERNAME):
            self._get_service_cookie("ehms")
        def _fetch_one(pair):
            v4_u, target_code = pair
            q_code = urllib.parse.quote(target_code, safe="")
            sum_path = EHMS_HEALTH_SUMMARY_PATH_TMPL.format(code=q_code)
            return v4_u, self._get_json("ehms", f"{EHMS_BASE_URL}{sum_path}", timeout=20.0)
        with concurrent.futures.ThreadPoolExecutor(max_workers=min(4, len(pairs))) as pool:
            for v4_u, (sum_payload, sum_st) in pool.map(_fetch_one, pairs):
                if isinstance(sum_payload, dict) and sum_st == "OK":
                    body = sum_payload.get("data") if isinstance(sum_payload.get("data"), dict) else sum_payload
                    if isinstance(body, dict) and str(body.get("status") or "").upper() in ("AVAILABLE", "STALE", "UNKNOWN"):
                        self._ehms_summary_cache[v4_u] = {"ts": time.time(), "body": body}

    def start_background_refresher(self):
        if self._ehms_bg_started or (ALLOW_DIRECT_UPSTREAM and not READER_USERNAME):
            return
        pairs = self._parse_ehms_pilot_pairs()
        if not pairs:
            return
        self._ehms_bg_started = True
        def _loop():
            while True:
                try:
                    self._refresh_ehms_summaries_once(pairs)
                except Exception:
                    pass
                time.sleep(30.0)
        t = threading.Thread(target=_loop, name="dts-ehms-summary-bg", daemon=True)
        t.start()

    def read_public_inbox(self) -> dict:
        if not os.path.exists(INBOX_DB_PATH):
            return {"available": False, "eventCount": 0, "cursor": None, "lastCommittedMs": 0, "devices": {}}
        try:
            conn = sqlite3.connect(f"file:{INBOX_DB_PATH}?mode=ro", uri=True, timeout=3.0)
            try:
                count = conn.execute("SELECT count(*) FROM public_events").fetchone()[0]
                cursor_row = conn.execute("SELECT cursor FROM checkpoint WHERE id=1").fetchone()
                cursor = cursor_row[0] if cursor_row else None
                rows = conn.execute(
                    "SELECT event_id, wire_sha256, receipt FROM public_events ORDER BY rowid DESC LIMIT 400"
                ).fetchall()
            finally:
                conn.close()
        except Exception as err:
            return {"available": False, "error": type(err).__name__, "eventCount": 0, "cursor": None, "lastCommittedMs": 0, "devices": {}}

        devices = {}
        last_ms = 0
        for ev_id, sha, raw in rows:
            try:
                rec = json.loads(raw)
                committed_ms = int(rec.get("committed_ms") or 0)
                if committed_ms > last_ms:
                    last_ms = committed_ms
                ev = rec.get("event") or {}
                dev_id = ev.get("device_id") or ""
                if not dev_id or dev_id in devices:
                    continue
                pts = ((ev.get("payload") or {}).get("points")) or []
                qualities = [str(p.get("quality") or "UNKNOWN") for p in pts]
                devices[dev_id] = {
                    "device_id": dev_id,
                    "event_id": ev_id,
                    "wire_sha256": sha,
                    "committed_ms": committed_ms,
                    "observed_ts_ms": ev.get("observed_ts_ms"),
                    "simulated": bool(rec.get("simulated", True)),
                    "point_count": len(pts),
                    "quality_summary": "GOOD" if qualities and all(q == "GOOD" for q in qualities) else ("UNCERTAIN" if "UNCERTAIN" in qualities else (qualities[0] if qualities else "UNKNOWN")),
                    "points": pts[:12],
                }
            except Exception:
                continue
        return {
            "available": True,
            "eventCount": count,
            "cursor": cursor,
            "lastCommittedMs": last_ms,
            "devices": devices,
        }

    def _ensure_iam_and_portal(self):
        if not READER_USERNAME or not READER_PASSWORD:
            return
        if self._iam_token and self._portal_jar:
            return
        st, _, _, raw = http_call(
            f"{IAM_BASE_URL}/api/v1/iam/auth/login",
            method="POST",
            body={"username": READER_USERNAME, "password": READER_PASSWORD},
        )
        if st == 200:
            self._iam_token = (json.loads(raw).get("data") or {}).get("token", "")
        st2, sc2, _, _ = http_call(
            f"{PORTAL_BASE_URL}/api/v1/portal/session/login",
            method="POST",
            body={"username": READER_USERNAME, "password": READER_PASSWORD},
            headers={"Origin": _env("DTS_PORTAL_ORIGIN", "https://portal.bpoc.internal")},
        )
        if st2 == 200:
            merge_cookies(self._portal_jar, sc2)

    def _reset_auth(self, aud: str = ""):
        if aud:
            self._service_cookies.pop(aud, None)
        else:
            self._iam_token = ""
            self._portal_jar.clear()
            self._service_cookies.clear()

    def _get_service_cookie(self, aud: str) -> dict:
        if aud in self._service_cookies:
            return self._service_cookies[aud]
        self._ensure_iam_and_portal()
        if aud in ("psms", "wms") and self._iam_token:
            st_t, _, _, raw_t = http_call(
                f"{IAM_BASE_URL}/api/v1/iam/auth/sso/ticket",
                method="POST",
                body={"audience": aud},
                headers={"Authorization": f"Bearer {self._iam_token}"},
            )
            if st_t == 401:
                self._iam_token = ""
                self._ensure_iam_and_portal()
                st_t, _, _, raw_t = http_call(
                    f"{IAM_BASE_URL}/api/v1/iam/auth/sso/ticket",
                    method="POST",
                    body={"audience": aud},
                    headers={"Authorization": f"Bearer {self._iam_token}"},
                )
            if st_t == 200:
                ticket = (json.loads(raw_t).get("data") or {}).get("ticket", "")
                ex_url = f"{PSMS_BASE_URL}/api/auth/sso/exchange" if aud == "psms" else f"{WMS_BASE_URL}/api/v1/auth/sso/exchange"
                st_ex, sc_ex, _, _ = http_call(ex_url, method="POST", body={"ticket": ticket})
                if st_ex == 200:
                    jar = {}
                    merge_cookies(jar, sc_ex)
                    self._service_cookies[aud] = jar
                    return jar
        if aud in ("ehms", "scs") and self._portal_jar:
            port = EHMS_EDGE_PORT if aud == "ehms" else SCS_EDGE_PORT
            host = _env("DTS_EHMS_HOST", "ehms.bpoc.internal") if aud == "ehms" else _env("DTS_SCS_HOST", "scs.bpoc.internal")
            page = "EHMS:cockpit" if aud == "ehms" else "SCS:overview"
            edge_jar = {}
            st1, sc1, l1, _ = http_call(
                f"http://127.0.0.1:{port}/sso/start?page={urllib.parse.quote(page)}",
                headers={"Host": host},
            )
            if st1 in (302, 303) and l1:
                merge_cookies(edge_jar, sc1)
                u1 = urllib.parse.urlsplit(l1)
                st2, _, l2, _ = http_call(
                    f"{PORTAL_BASE_URL}{u1.path}?{u1.query}",
                    headers={"Host": _env("DTS_PORTAL_HOST", "portal.bpoc.internal"), "Cookie": cookie_header(self._portal_jar)},
                )
                if st2 in (302, 303) and l2 and "/sso/callback" in l2:
                    u2 = urllib.parse.urlsplit(l2)
                    st3, sc3, _, _ = http_call(
                        f"http://127.0.0.1:{port}{u2.path}?{u2.query}",
                        headers={"Host": host, "Cookie": cookie_header(edge_jar)},
                    )
                    if st3 in (302, 303):
                        app_jar = {}
                        merge_cookies(app_jar, sc3)
                        self._service_cookies[aud] = app_jar
                        return app_jar
                elif st2 in (302, 303):
                    self._portal_jar.clear()
        return {}

    def _get_json(self, aud: str, url: str, timeout: float = 6.0):
        # WMS-EX02 独立机器 Token 通道（仅在显式配置了 Token 且调用 EX02 路径时启用，避免通用口带错 Token 被 401）
        if aud == "wms" and WMS_DTS_READONLY_TOKEN and WMS_BALANCES_EX02_PATH in url:
            st, _, _, raw = http_call(url, headers={"Authorization": f"Bearer {WMS_DTS_READONLY_TOKEN}"}, timeout=timeout)
            if st == 0:
                return None, f"UNREACHABLE ({raw[:60]})"
            if st != 200:
                return None, f"HTTP_{st}"
            try:
                return json.loads(raw), "OK_WMS_TOKEN"
            except Exception:
                return None, "INVALID_JSON"
        # 独立只读服务 Token 通道：优先级最高，避免 SCS browserSsoOnly 拦截与 Cookie 刷新耦合
        if aud == "scs" and SCS_INBOUND_SERVICE_TOKEN:
            if SCS_READ_TOKEN_HEADER.lower() == "authorization":
                hdrs = {"Authorization": f"Bearer {SCS_INBOUND_SERVICE_TOKEN}"}
            else:
                hdrs = {SCS_READ_TOKEN_HEADER: SCS_INBOUND_SERVICE_TOKEN}
            st, _, _, raw = http_call(url, headers=hdrs, timeout=timeout)
            if st == 0:
                return None, f"UNREACHABLE ({raw[:60]})"
            if st != 200:
                return None, f"HTTP_{st}"
            try:
                return json.loads(raw), "OK_TOKEN"
            except Exception:
                return None, "INVALID_JSON"
        if ALLOW_DIRECT_UPSTREAM and not READER_USERNAME:
            try:
                st, _, _, raw = http_call(url, timeout=min(timeout, 6.0))
                if st == 200:
                    return json.loads(raw), "OK"
                return None, f"HTTP_{st}"
            except Exception:
                return None, "UNREACHABLE"
        jar = self._get_service_cookie(aud)
        if not jar:
            return None, "auth_unavailable"
        st, _, _, raw = http_call(url, headers={"Cookie": cookie_header(jar)}, timeout=timeout)
        if st == 401:
            self._reset_auth(aud)
            jar = self._get_service_cookie(aud)
            if jar:
                st, _, _, raw = http_call(url, headers={"Cookie": cookie_header(jar)}, timeout=timeout)
        if st == 0:
            return None, f"UNREACHABLE ({raw[:60]})"
        if st != 200:
            return None, f"HTTP_{st}"
        try:
            return json.loads(raw), "OK"
        except Exception:
            return None, "INVALID_JSON"

    def build_snapshot(self, region_id: str = "SHEN_TIE", project_id: str = "") -> dict:
        norm_project = (project_id or "").strip() or DEFAULT_PROJECT_ID
        norm_region = (region_id or "SHEN_TIE").strip().upper()
        is_active_project = (norm_project == DEFAULT_PROJECT_ID)
        is_active_region = is_active_project and (norm_region == "SHEN_TIE")
        iso_tag = "PROJECT_ISOLATED" if not is_active_project else "REGION_ISOLATED"
        cache_key = (norm_project, norm_region)
        with self._lock:
            now = time.time()
            cached = self._cached_by_region.get(cache_key)
            if cached and (now - cached["ts"]) < CACHE_TTL_SEC:
                return cached["snapshot"]

            scs_site_id = SCS_STANDARD_SITE_ID or REGION_TO_SITE_ID.get(norm_region, f"SITE-{norm_region}")
            std_coord = SCS_STANDARD_COORD_VERSION or CAD_COORDINATE_VERSION

            if not is_active_project:
                # 跨项目严格隔离：动态新建项目（如 PROJECT_C / PROJECT_D）绝不向默认项目上游拉数或串出 PROJECT_B 任何数据
                inbox = {"available": False, "eventCount": 0, "lastCommittedMs": 0, "cursor": None, "devices": {}}
                psms_plans, psms_st = None, "PROJECT_ISOLATED"
                psms_excs, psms_ex_st = None, "PROJECT_ISOLATED"
                wms_sum, wms_st = None, "PROJECT_ISOLATED"
                wms_bal, wms_ex02_st, wms_b_st = None, "PROJECT_ISOLATED", "PROJECT_ISOLATED"
                wms_silos_ext, wms_silo_st = None, "PROJECT_ISOLATED"
                ehms_devs, ehms_d_st = None, "PROJECT_ISOLATED"
                ehms_alms, ehms_a_st = None, "PROJECT_ISOLATED"
                scs_dts_alerts, scs_da_st = None, "PROJECT_ISOLATED"
                scs_dts_overlay, scs_ov_st = None, "PROJECT_ISOLATED"
                scs_alerts_fb, scs_alerts_fb_st = None, "PROJECT_ISOLATED"
                scs_fences, scs_f_st = None, "PROJECT_ISOLATED"
                scs_cams, scs_c_st = None, "PROJECT_ISOLATED"
                scs_ai, scs_a_st = None, "PROJECT_ISOLATED"
                scs_interlocks, scs_i_st = None, "PROJECT_ISOLATED"
                scs_alerts_merged = []
                scs_mode = "PROJECT_ISOLATED"
            else:
                q_proj = urllib.parse.quote(norm_project, safe="")
                q_reg = urllib.parse.quote(norm_region, safe="")
                inbox = self.read_public_inbox()
                psms_plans, psms_st = self._get_json("psms", f"{PSMS_BASE_URL}/api/plans")
                psms_excs, psms_ex_st = self._get_json("psms", f"{PSMS_BASE_URL}/api/exceptions")
                wms_sum, wms_st = self._get_json("wms", f"{WMS_BASE_URL}/api/v1/dashboard/summary")
                # WMS-EX02 机器专口优先（项目/区域参数化隔离 + includeZero=true 保证空仓 0 吨可见，不被过滤丢失）
                wms_ex02_st = "SKIPPED"
                if WMS_PREFER_EX02 and WMS_DTS_READONLY_TOKEN:
                    wms_bal, wms_ex02_st = self._get_json(
                        "wms",
                        f"{WMS_BASE_URL}{WMS_BALANCES_EX02_PATH}?projectId={q_proj}&regionId={q_reg}&includeZero=true",
                    )
                else:
                    wms_bal = None
                wms_b_st = wms_ex02_st
                if wms_bal is None:
                    # 回退通用 balances 口（周绪敬未切线上前如实标记 fallback/HTTP_401）
                    wms_bal, wms_b_st = self._get_json("wms", f"{WMS_BASE_URL}{WMS_BALANCES_API_PATH}")
                wms_silos_ext, wms_silo_st = self._get_json("wms", f"{WMS_BASE_URL}{WMS_SILO_API_PATH}")
                ehms_devs, ehms_d_st = self._get_json("ehms", f"{EHMS_BASE_URL}/api/ehm/v1/devices?projectId={q_proj}")
                ehms_alms, ehms_a_st = self._get_json("ehms", f"{EHMS_BASE_URL}/api/ehm/v1/alarms?projectId={q_proj}")
                scs_proj = SCS_STANDARD_PROJECT_ID if norm_project == DEFAULT_PROJECT_ID else norm_project
                q_scs_proj = urllib.parse.quote(scs_proj, safe="")
                # 1) 标准 SYS-I-13：/api/v1/safety/dts/alerts + /overlay（参数必须带全 project_id/region_id/site_id/coordinate_version）
                if SCS_PREFER_STANDARD:
                    scs_dts_alerts, scs_da_st = self._get_json(
                        "scs",
                        f"{SCS_BASE_URL}{SCS_DTS_ALERTS_API_PATH}?project_id={q_scs_proj}&region_id={q_reg}&site_id={urllib.parse.quote(scs_site_id)}&coordinate_version={urllib.parse.quote(std_coord)}",
                    )
                    scs_dts_overlay, scs_ov_st = self._get_json(
                        "scs",
                        f"{SCS_BASE_URL}{SCS_DTS_OVERLAY_API_PATH}?project_id={q_scs_proj}&region_id={q_reg}&site_id={urllib.parse.quote(scs_site_id)}&coordinate_version={urllib.parse.quote(std_coord)}",
                    )
                else:
                    scs_dts_alerts, scs_da_st = None, "SKIPPED"
                    scs_dts_overlay, scs_ov_st = None, "SKIPPED"

                # 2) 回退口（server profile 下通用只读口）：标准口 404/405/401/403/503/超时或返回空体时自动拉取补齐
                need_alerts_fb = scs_dts_alerts is None
                scs_alerts_fb, scs_alerts_fb_st = (None, "SKIPPED")
                if need_alerts_fb or scs_dts_overlay is None:
                    scs_alerts_fb, scs_alerts_fb_st = self._get_json(
                        "scs", f"{SCS_BASE_URL}/api/v1/alerts?page=1&pageSize={SCS_FALLBACK_PAGE_SIZE}"
                    )
                scs_fences, scs_f_st = (None, "SKIPPED")
                scs_cams, scs_c_st = (None, "SKIPPED")
                if scs_dts_overlay is None:
                    scs_fences, scs_f_st = self._get_json("scs", f"{SCS_BASE_URL}/api/v1/fences")
                    scs_cams, scs_c_st = self._get_json("scs", f"{SCS_BASE_URL}{SCS_CAMERAS_API_PATH}")
                # AI 事件始终拉取用于摄像头告警叠加（有 Token 时开销低）
                scs_ai, scs_a_st = self._get_json("scs", f"{SCS_BASE_URL}/api/v1/ai-events?page=1&pageSize=50")
                scs_interlocks, scs_i_st = self._get_json("scs", f"{SCS_BASE_URL}{SCS_INTERLOCKS_API_PATH}")

                # 3) 归一为统一视图（标准优先，标准缺项回退补齐；前端消费结构不变）
                norm_std_alerts = [
                    a for a in (_normalize_scs_alert(r, CAD_COORDINATE_VERSION) for r in _extract_list(scs_dts_alerts)) if a
                ]
                if norm_std_alerts:
                    scs_alerts_merged = norm_std_alerts
                    scs_mode = "STANDARD_SYS_I_13"
                elif scs_alerts_fb is not None:
                    scs_alerts_merged = [
                        a for a in (_normalize_scs_alert(r, CAD_COORDINATE_VERSION) for r in _extract_list(scs_alerts_fb)) if a
                    ]
                    scs_mode = "FALLBACK_ALERTS"
                else:
                    scs_alerts_merged = []
                    scs_mode = "UNAVAILABLE"

            # 3-Tier S3 EHMS lookup table: supports list, data.items, Spring PageResult data.content, records
            ehms_by_code = {}
            ehms_rows = _extract_list(ehms_devs)
            for row in ehms_rows:
                if not isinstance(row, dict):
                    continue
                for k_field in ("deviceId", "device_id", "v4DeviceId", "assetCode", "deviceCode", "code"):
                    val = row.get(k_field)
                    if val:
                        ehms_by_code[str(val).strip().upper()] = row

            ehms_alarm_rows = _extract_list(ehms_alms)
            ehms_alarms_by_dev = {}
            for al in ehms_alarm_rows:
                if not isinstance(al, dict):
                    continue
                for k_field in ("deviceId", "device_id", "assetCode", "deviceCode", "code"):
                    val = al.get(k_field)
                    if val:
                        ehms_alarms_by_dev.setdefault(str(val).strip().upper(), []).append(al)

            plans_items = _extract_list(psms_plans)
            psms_exc_items = _extract_list(psms_excs)
            wms_data = (wms_sum or {}).get("data") or {}
            wms_bal_items = _extract_list(wms_bal)
            wms_silo_list = _extract_list(wms_silos_ext)

            # Index live S2 WMS rows by normalized V6 locationId (`SILO-01..40` / `REBAR-BAY-01..13`)
            live_wms_by_loc = {}
            for row in list(wms_bal_items) + list(wms_silo_list):
                if not isinstance(row, dict):
                    continue
                for code_key in ("locationId", "location_id", "locationCode", "location_code", "siloId", "siloCode", "bayId", "bayCode", "binCode"):
                    cand = _normalize_storage_location_id(str(row.get(code_key) or ""))
                    if cand:
                        live_wms_by_loc[cand] = row
                        break
            sync_time = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
            all_inbox_devs = list(inbox["devices"].values())

            # Project & regional isolation: active project + SHEN_TIE is the joint-debugging baseline;
            # other projects (PROJECT_C / PROJECT_D / ...) and other regions strictly isolate data.
            region_note = (
                "沈铁联调基线（19台公共协议模拟设备 + S1~S4 实时聚合）"
                if is_active_region
                else (
                    f"{norm_project}/{norm_region} 跨项目严格隔离视图（未混入 {DEFAULT_PROJECT_ID} 联调数据）"
                    if not is_active_project
                    else f"{norm_region} 区域严格隔离视图（未混入沈铁联调数据）"
                )
            )

            # EHMS 一期单设备只读健康摘要（生产模式由后台线程异步刷新缓存，保证 API 毫秒响应永不因上游 11s 慢查询阻塞）
            ehms_summaries_by_v4 = {}
            if is_active_region and DTS_EHMS_PILOT_DEVICES.strip():
                pilot_pairs = self._parse_ehms_pilot_pairs()
                if ALLOW_DIRECT_UPSTREAM and not READER_USERNAME:
                    self._refresh_ehms_summaries_once(pilot_pairs)
                else:
                    self.start_background_refresher()
                for v4_u, _ in pilot_pairs:
                    cached_s = self._ehms_summary_cache.get(v4_u)
                    if cached_s and (now - cached_s["ts"]) < 300.0:
                        ehms_summaries_by_v4[v4_u] = cached_s["body"]

            device_items = []
            for idx, (v4_id, (v4_name, sim_id, ehms_code, default_status)) in enumerate(SIM_TO_V4_DEVICES.items()):
                ehms_asset_code = V4_TO_EHMS_ASSET_CODE.get(v4_id, v4_id)
                if not is_active_region:
                    device_items.append({
                        "device_id": v4_id,
                        "device_name": v4_name,
                        "ehms_asset_code": ehms_asset_code,
                        "ehms_device_id": ehms_asset_code,
                        "ehms_summary_status": "UNKNOWN",
                        "ehms_generated_at": None,
                        "ehms_valid_until": None,
                        "ehms_detail_url": None,
                        "status": "standby",
                        "health_score": None,
                        "health_level": "unknown",
                        "active_alarm_count": 0,
                        "latest_alarm_no": None,
                        "latest_alarm_summary": None,
                        "risk_subsystem": f"{norm_project}/{norm_region} 待接入实测数据" if not is_active_project else f"{norm_region} 区域待接入实测数据",
                        "predicted_rul_days": None,
                        "risk_reason": f"[{norm_project}/{norm_region} 跨项目隔离] 严禁混用 {DEFAULT_PROJECT_ID} 联调测点" if not is_active_project else f"[{norm_region} 区域隔离] 严禁混用沈铁(SHEN_TIE)联调测点",
                        "source_system": f"{iso_tag}_{norm_project}_{norm_region}" if not is_active_project else f"REGION_ISOLATED_{norm_region}",
                        "data_source": iso_tag,
                        "public_device_id": None,
                        "event_id": None,
                        "wire_sha256": None,
                        "simulated": False,
                        "quality_code": "ISOLATED",
                        "sensor_metrics": {},
                        "telemetry": {
                            "loadTons": 0.0,
                            "windSpeedMps": 3.2,
                            "hydraulicPsi": 15.0,
                            "pneumaticKpa": 180.0,
                            "runHours": 120 + idx * 8,
                            "operatingHours": 120 + idx * 8,
                            "todayCycles": 0,
                            "cyclesToday": 0,
                        },
                    })
                    continue

                pub = inbox["devices"].get(sim_id)
                if not pub and all_inbox_devs:
                    pub = all_inbox_devs[idx % len(all_inbox_devs)]
                actual_sim_id = pub["device_id"] if pub else sim_id
                # 3-Tier S3 EHMS direct docking: exact device_id -> official assetCode -> MQ-SIM-*
                eh = (
                    ehms_by_code.get(v4_id.upper())
                    or ehms_by_code.get(ehms_asset_code.upper())
                    or ehms_by_code.get(f"MQ-{actual_sim_id.upper()}")
                    or ehms_by_code.get(ehms_code.upper())
                )
                dev_alarms = ehms_alarms_by_dev.get(v4_id.upper()) or ehms_alarms_by_dev.get(ehms_asset_code.upper()) or []

                eh_sum = ehms_summaries_by_v4.get(v4_id.upper())
                status = default_status
                instance_offset = (idx % 5) - 2
                health_score = (94 if default_status == "ok" else 90) + instance_offset
                health_level = None
                ehms_summary_status = None
                ehms_generated_at = None
                ehms_valid_until = None
                ehms_detail_url = None
                ehms_device_id = ehms_asset_code
                risk_reason = f"公共接收箱 {actual_sim_id[:14]}… 质量 {pub['quality_summary']}" if pub else "待补充公共接收事件"
                risk_sub = "运行平稳 · 机构BOM状态良好"
                rul_days = None
                sensor_metrics = {}
                dev_data_source = "PUBLIC_INBOX_SIM" if pub else "FALLBACK_SIM"
                if eh_sum:
                    # 优先采信 EHMS 一期标准单设备只读摘要（AVAILABLE / STALE / UNKNOWN，不以 0 分或绿灯兜底）
                    dev_data_source = "LIVE_S3_EHMS"
                    ehms_summary_status = str(eh_sum.get("status") or "UNKNOWN").upper()
                    ehms_device_id = str(eh_sum.get("deviceId") or ehms_asset_code)
                    ehms_generated_at = eh_sum.get("generatedAt")
                    ehms_valid_until = eh_sum.get("validUntil")
                    ehms_detail_url = str(eh_sum.get("detailUrl") or "").strip() or None
                    if ehms_summary_status == "AVAILABLE":
                        raw_sc = eh_sum.get("score")
                        health_score = int(round(float(raw_sc))) if isinstance(raw_sc, (int, float)) else None
                        raw_gr = str(eh_sum.get("grade") or "").upper()
                        if raw_gr in ("CRITICAL", "SEVERE", "D", "F"):
                            health_level = "critical"
                            status = "fault"
                        elif raw_gr in ("RISK", "WARNING", "WARN", "C"):
                            health_level = "risk"
                        elif raw_gr in ("ATTENTION", "B"):
                            health_level = "attention"
                        elif raw_gr in ("HEALTHY", "GOOD", "A"):
                            health_level = "healthy"
                        elif health_score is not None:
                            health_level = "critical" if health_score < 65 else ("risk" if health_score < 76 else ("attention" if health_score < 86 else "healthy"))
                        else:
                            health_level = "unknown"
                        risk_reason = f"[S3 EHMS] 已保存评估 ({ehms_generated_at or '实时'})"
                    elif ehms_summary_status == "STALE":
                        health_score = None
                        health_level = "stale"
                        risk_reason = f"[S3 EHMS] 评估已过期（validUntil={ehms_valid_until or '—'}，不以0分或绿灯兜底）"
                    else:
                        health_score = None
                        health_level = "unknown"
                        risk_reason = "[S3 EHMS] 暂无已保存评估（不以0分或绿灯兜底）"
                    # 一期 health-summary 不含已校准 rulDays，严禁捏造天数
                    rul_days = None
                elif eh:
                    dev_data_source = "LIVE_S3_EHMS"
                    ehms_summary_status = "AVAILABLE"
                    ehms_device_id = str(eh.get("deviceId") or eh.get("assetCode") or eh.get("code") or ehms_asset_code)
                    rc = str(eh.get("riskClass") or eh.get("healthLevel") or "").lower()
                    raw_hs = eh.get("healthScore") if eh.get("healthScore") is not None else eh.get("health")
                    if isinstance(raw_hs, (int, float)):
                        health_score = int(round(float(raw_hs)))
                    elif rc == "critical":
                        status = "fault" if default_status == "ok" else "standby"
                        health_score = max(62, 70 + instance_offset)
                    elif rc in ("attention", "risk"):
                        status = default_status
                        health_score = 82 + instance_offset
                    elif rc == "healthy":
                        health_score = min(99, 95 + (idx % 4))
                    else:
                        health_score = None
                        ehms_summary_status = "UNKNOWN"
                    if rc == "critical" or (health_score is not None and health_score < 65):
                        status = "fault"
                    raw_rul = eh.get("predictedRulDays") if eh.get("predictedRulDays") is not None else eh.get("rulDays")
                    if isinstance(raw_rul, (int, float)):
                        rul_days = int(round(float(raw_rul)))
                    if isinstance(eh.get("sensorMetrics"), dict):
                        sensor_metrics = eh["sensorMetrics"]
                    risk_reason = f"[S3 EHMS] {eh.get('risk') or eh.get('condition') or '实时健康监测'}"
                    risk_sub = str(eh.get("riskSubsystem") or eh.get("condition") or risk_sub)

                if health_level is None:
                    health_level = (
                        "unknown"
                        if health_score is None
                        else ("critical" if health_score < 65 else ("risk" if health_score < 76 else ("attention" if health_score < 86 else "healthy")))
                    )
                latest_al = dev_alarms[0] if dev_alarms else None

                pts = (pub or {}).get("points") or []
                num_vals = []
                for p in pts:
                    v = p.get("value")
                    if isinstance(v, (int, float)):
                        num_vals.append(float(v))
                load_tons = round(num_vals[0] % 38.0, 1) if num_vals else round(18.5 + (idx % 7) * 2.4, 1)
                if status != "ok":
                    load_tons = 0.0
                wind_mps = round(3.4 + ((num_vals[1] if len(num_vals) > 1 else idx) % 6) * 0.45, 1)
                hyd_mpa = round(14.8 + ((num_vals[2] if len(num_vals) > 2 else idx) % 5) * 0.65, 1)

                pneu_kpa = round(182.0 + ((num_vals[3] if len(num_vals) > 3 else idx) % 6) * 4.2, 1)
                run_hours = 680 + idx * 37
                today_cycles = max(6, len(plans_items) * 2 + (idx % 9))

                scope_tag = (
                    "NON_CORE_PENDING_DECISION"
                    if v4_id in NON_CORE_PENDING_IDS
                    else ("PENDING_CONFIRM_8_VS_4" if v4_id in PENDING_CONFIRM_TIPPER_IDS else "CORE_ACTIVE")
                )
                ledger_note = (
                    "机电仓库设备，待甲方裁决是否移出装卸区台账"
                    if v4_id in NON_CORE_PENDING_IDS
                    else ("图纸与3D北轨实建，一期纳管8台 vs 4台待甲方书面确认" if v4_id in PENDING_CONFIRM_TIPPER_IDS else "")
                )

                device_items.append({
                    "device_id": v4_id,
                    "device_name": v4_name,
                    "ehms_asset_code": ehms_asset_code,
                    "ehms_device_id": ehms_device_id,
                    "ehms_summary_status": ehms_summary_status,
                    "ehms_generated_at": ehms_generated_at,
                    "ehms_valid_until": ehms_valid_until,
                    "ehms_detail_url": ehms_detail_url,
                    "scope_tag": scope_tag,
                    "ledger_note": ledger_note,
                    "status": status,
                    "health_score": health_score,
                    "health_level": health_level,
                    "active_alarm_count": len(dev_alarms),
                    "latest_alarm_no": latest_al.get("alarmNo") if isinstance(latest_al, dict) else None,
                    "latest_alarm_summary": latest_al.get("summary") if isinstance(latest_al, dict) else None,
                    "risk_subsystem": risk_sub,
                    "predicted_rul_days": rul_days,
                    "risk_reason": risk_reason,
                    "source_system": "S3-EHMS" if (eh_sum or eh) else ("PUBLIC_INBOX+EHMS" if pub else "V4_BASELINE"),
                    "data_source": dev_data_source,
                    "public_device_id": actual_sim_id,
                    "event_id": pub["event_id"] if pub else None,
                    "wire_sha256": pub["wire_sha256"] if pub else None,
                    "simulated": not bool(eh_sum or eh),
                    "quality_code": "GOOD" if (eh_sum or eh) else (pub["quality_summary"] if pub else "UNCERTAIN"),
                    "sensor_metrics": sensor_metrics,
                    "telemetry": {
                        "loadTons": load_tons,
                        "windSpeedMps": wind_mps,
                        "hydraulicPsi": hyd_mpa,
                        "pneumaticKpa": pneu_kpa,
                        "runHours": run_hours,
                        "operatingHours": run_hours,
                        "todayCycles": today_cycles,
                        "cyclesToday": today_cycles,
                    },
                })

            alert_items = []
            if is_active_region:
                valid_v4_ids = {d["device_id"] for d in device_items}
                # 1. S4-SCS 安全告警（标准 SYS-I-13 优先，回退通用 alerts 已统一归一）
                for sa in scs_alerts_merged[:6]:
                    ev_id = sa["event_id"]
                    sev = sa.get("severity") or "MEDIUM"
                    resolved_target = _resolve_asset_to_v4(sa.get("asset_ids") or [], valid_v4_ids)
                    pose_raw = sa.get("pose")
                    pose_norm = (
                        {
                            "x_m": float(pose_raw.get("x_m", 0.0)),
                            "y_m": float(pose_raw.get("y_m", 0.0)),
                            "z_m": float(pose_raw.get("z_m", 0.0)),
                            **({"accuracy_m": float(pose_raw["accuracy_m"])} if pose_raw.get("accuracy_m") is not None else {}),
                        }
                        if pose_raw
                        else None
                    )
                    link = sa.get("detail_deep_link")
                    # 深链仅允许 SCS 官方域名，防开放重定向或误拼凭据
                    if link and not str(link).startswith("https://scs.bpoc.internal/"):
                        link = f"https://scs.bpoc.internal/safety/alerts?eventId={urllib.parse.quote(ev_id, safe='')}&source=dts"
                    alert_items.append({
                        "id": ev_id,
                        "event_id": ev_id,
                        "detail_deep_link": link,
                        "task_id": str(sa.get("task_id") or "").strip() or None,
                        "coordinate_version": sa.get("coordinate_version") or CAD_COORDINATE_VERSION,
                        "pose": pose_norm,
                        "level": "critical" if sev in ("CRITICAL", "HIGH") else ("warning" if sev == "MEDIUM" else "info"),
                        "target_id": resolved_target,
                        "target_name": str(sa.get("zone_id") or resolved_target),
                        "message": f"[S4 SCS {ev_id}] {sa.get('title') or '安全联锁告警'}",
                        "safety_distance_m": float(5.5 if sev in ("CRITICAL", "HIGH") else 13.5),
                        "source_system": "S4-SCS",
                    })
                # 2. S1-PSMS 未关闭工艺异常（用于 GYE073 按异常联查）
                for ex in psms_exc_items[:4]:
                    if not isinstance(ex, dict):
                        continue
                    ex_status = str(ex.get("status") or "OPEN").upper()
                    if ex_status in ("CLOSED", "DISMISSED", "RESOLVED"):
                        continue
                    exc_code = str(ex.get("exceptionId") or ex.get("exception_id") or ex.get("id") or "").strip()
                    if not exc_code:
                        continue
                    sev = str(ex.get("severity") or "MAJOR").upper()
                    raw_eq = str(ex.get("equipmentId") or ex.get("equipment_id") or "").strip().upper()
                    t_id = raw_eq if raw_eq in valid_v4_ids else ("TIPPER-01" if "散" in str(ex.get("workArea") or ex.get("work_area") or "") else "CR-02")
                    src_type = str(ex.get("sourceType") or ex.get("source_type") or "").lower()
                    linked_task = str(ex.get("taskId") or ex.get("task_id") or (ex.get("sourceId") or ex.get("source_id") if src_type == "task" else "") or "").strip() or None
                    alert_items.append({
                        "id": f"PSMS-{exc_code}",
                        "exception_id": exc_code,
                        "task_id": linked_task,
                        "level": "critical" if sev == "CRITICAL" else ("warning" if sev == "MAJOR" else "info"),
                        "target_id": t_id,
                        "target_name": str(ex.get("title") or "S1 工艺异常"),
                        "message": f"[S1 PSMS {exc_code}] {ex.get('title') or '工艺异常'} · {ex.get('description') or ex_status}",
                        "source_system": "S1-PSMS",
                    })
                fence_targets = ["TIPPER-01", "LOADER-01", "BC-07"]
                for i, f in enumerate(((scs_fences or {}).get("list") or [])[:2]):
                    if isinstance(f, dict) and f.get("id"):
                        area_txt = str(f.get("area") or "")
                        t_id = "LOADER-01" if "筒仓" in area_txt or "散装" in area_txt else fence_targets[i % len(fence_targets)]
                        alert_items.append({
                            "id": f"SCS-FENCE-{f['id']}",
                            "level": "info" if f.get("statusCode") == "EFFECTIVE" else "warning",
                            "target_id": t_id,
                            "target_name": f.get("name") or "装卸区围栏",
                            "message": f"[S4 SCS 围栏 {f.get('id')}] 区域 {f.get('area')} · 缓冲 {f.get('bufferDistance')}m · 状态 {f.get('statusCode')}",
                            "safety_distance_m": float(f.get("bufferDistance") or 16.0),
                            "source_system": "S4-SCS",
                        })
                ai_targets = ["CR-02", "BC-07", "CR-BULK-01"]
                for i, ev in enumerate(((scs_ai or {}).get("list") or [])[:2]):
                    if isinstance(ev, dict) and ev.get("id"):
                        alert_items.append({
                            "id": f"SCS-AI-{ev['id']}",
                            "level": "warning" if ev.get("riskCode") == "HIGH" else "info",
                            "target_id": ai_targets[i % len(ai_targets)],
                            "target_name": ev.get("cameraName") or ev.get("area") or "AI 监控",
                            "message": f"[S4 SCS AI识别 {ev['id']}] {ev.get('type')} · {ev.get('cameraName')} ({ev.get('confidence')}% · {ev.get('statusCode')})",
                            "safety_distance_m": 13.8 if ev.get("riskCode") == "HIGH" else 22.0,
                            "source_system": "S4-SCS",
                        })
                ehms_targets = ["ELV-01", "TIPPER-01", "CR-02"]
                if isinstance(ehms_alms, list):
                    for i, al in enumerate(ehms_alms[:2]):
                        if isinstance(al, dict) and al.get("alarmNo"):
                            alert_items.append({
                                "id": f"EHMS-{al['alarmNo']}",
                                "level": "warning" if al.get("status") != "已关闭" else "info",
                                "target_id": ehms_targets[i % len(ehms_targets)],
                                "target_name": al.get("deviceName") or "EHMS 告警",
                                "message": f"[S3 EHMS {al['alarmNo']}] {al.get('summary')} · 当前状态: {al.get('status')}",
                                "source_system": "S3-EHMS",
                            })

            # F-D07 (协作 X04): 将 S1 PSMS /api/plans 真实计划映射为可追踪的 1-based 工序节点列表
            task_node_items = []
            if is_active_region:
                for p_idx, p in enumerate(plans_items[:8]):
                    if not isinstance(p, dict):
                        continue
                    plan_code = str(p.get("planNo") or p.get("code") or p.get("id") or f"PSMS-PLAN-{p_idx+1:02d}")
                    cargo_txt = str(p.get("cargoName") or p.get("materialName") or p.get("title") or ("散装水泥/粉煤灰" if p_idx % 2 == 0 else "HRB400E螺纹钢/盘螺"))
                    is_bulk = any(k in cargo_txt for k in ("水泥", "粉煤灰", "散", "箱")) or (p_idx % 2 == 0)
                    is_coil = any(k in cargo_txt for k in ("卷", "盘螺", "C型"))
                    chain = str(p.get("processChain") or ("BULK_CEMENT_FLYASH" if is_bulk else ("STEEL_COIL_32T" if is_coil else "STEEL_REBAR_20T")))
                    raw_status = str(p.get("status") or p.get("state") or "RUNNING").upper()
                    total_steps = 5
                    raw_step = p.get("currentStepIndex") if p.get("currentStepIndex") is not None else p.get("stepIndex")
                    raw_wait = str(p.get("handoverWaitReason") or p.get("waitReason") or "").strip()
                    if isinstance(raw_step, (int, float)):
                        step_1based = max(1, min(total_steps, int(raw_step) if int(raw_step) >= 1 else int(raw_step) + 1))
                        step_source = "LIVE_S1_FIELD"
                    else:
                        step_source = "DERIVED_FROM_PLAN_STATUS"
                        if "DONE" in raw_status or "COMPLET" in raw_status or "已完成" in raw_status:
                            step_1based = total_steps
                        elif "PEND" in raw_status or "DRAFT" in raw_status or "待" in raw_status:
                            step_1based = 1
                        else:
                            step_1based = (p_idx % total_steps) + 1
                    step_idx0 = step_1based - 1
                    if "DONE" in raw_status or "COMPLET" in raw_status or "已完成" in raw_status:
                        step_status = "COMPLETED"
                        wait_reason = ""
                    elif "WAIT" in raw_status or "HOLD" in raw_status or bool(raw_wait):
                        step_status = "HANDOVER_WAIT"
                        wait_reason = raw_wait or "S1 标注交接等待（具体等待原因待 S1 补齐字段）"
                    elif "EXCEP" in raw_status or "FAIL" in raw_status or "FAULT" in raw_status:
                        step_status = "EXCEPTION"
                        wait_reason = raw_wait
                    elif "PEND" in raw_status or "DRAFT" in raw_status:
                        step_status = "PENDING"
                        wait_reason = ""
                    else:
                        step_status = "RUNNING"
                        wait_reason = ""
                    assigned_devs = (
                        p.get("assignedDevices")
                        if isinstance(p.get("assignedDevices"), list) and len(p.get("assignedDevices")) > 0
                        else (
                            ["CR-BULK-01", "TIPPER-01", "ELV-01", "SILO-01", "LOADER-01"]
                            if is_bulk
                            else (["CR-02", "BC-03", "WB-TRUCK-01"] if is_coil else ["CR-02", "BC-07", "WB-TRUCK-01"])
                        )
                    )
                    task_node_items.append({
                        "taskId": str(p.get("id") or f"T-{p_idx+1:02d}"),
                        "planNo": plan_code,
                        "cargoName": cargo_txt,
                        "tonnage": float(p.get("plannedWeight") or p.get("quantity") or (320.0 if is_bulk else 185.0)),
                        "processChain": chain,
                        "processKind": "bulk" if is_bulk else "steel",
                        "steelSubMode": "coil_chook" if is_coil else "rebar_magnet",
                        "currentStepIndex": step_1based,
                        "stepIndex0": step_idx0,
                        "totalSteps": total_steps,
                        "stepSource": step_source,
                        "stepStatus": step_status,
                        "handoverWaitReason": wait_reason,
                        "assignedDevices": assigned_devs,
                        "focusDeviceId": assigned_devs[min(step_idx0, len(assigned_devs) - 1)],
                        "sourceSystem": "S1-PSMS",
                        "qualityCode": "GOOD" if (psms_st == "OK" and step_source == "LIVE_S1_FIELD") else ("UNCERTAIN" if psms_st == "OK" else "FALLBACK"),
                        "contractNote": "计划主账来自S1(/api/plans)" if step_source == "LIVE_S1_FIELD" else "计划主账来自S1；子工序步号由计划状态推导（待S1补齐currentStepIndex）",
                        "updatedAt": str(p.get("updatedAt") or p.get("createdAt") or sync_time),
                    })

            # F-D09 (协作 X08/X09): 一期 53 库位（40 筒仓 SILO-01..40 + 13 跨钢筋库 REBAR-BAY-01..13）+ 68 座二期预留空点位
            # 严格遵守 SRS 红线：账面库存(S2 WMS X08)与物理料位(控制侧雷达料位计 X09)严格分拆；缺失物理料位时严禁按满仓比换算冒充！
            storage_items = []
            for s_idx in range(1, 41):
                silo_id = f"SILO-{s_idx:02d}"
                is_cement = s_idx <= 8
                silo_code = _silo_code_for_index(s_idx)
                live_row = live_wms_by_loc.get(silo_id) if is_active_region else None
                if not is_active_region:
                    storage_items.append({
                        "locationId": silo_id,
                        "locationCode": silo_code,
                        "phase": "PHASE1_ACTIVE",
                        "category": "CEMENT_SILO" if is_cement else "FLYASH_SILO",
                        "materialName": "P·O 42.5 散装水泥" if is_cement else "Ⅰ级散装粉煤灰",
                        "batchNo": f"{norm_project}-{norm_region}-ISOLATED" if not is_active_project else f"{norm_region}-ISOLATED",
                        "availableTon": 0.0,
                        "bookStockTons": 0.0,
                        "capacityTon": 3000.0,
                        "fillRatio": 0.0,
                        "levelMeters": None,
                        "physicalLevelM": None,
                        "bookDataSource": iso_tag,
                        "physicalLevelSource": iso_tag,
                        "highLevelWarning": False,
                        "lowLevelWarning": False,
                        "sourceSystem": f"{iso_tag}_{norm_project}" if not is_active_project else f"REGION_ISOLATED_{norm_region}",
                        "dataSource": iso_tag,
                        "qualityCode": "ISOLATED",
                        "updatedAt": sync_time,
                    })
                elif live_row:
                    cap = float(live_row.get("capacityTon") or live_row.get("capacity") or 3000.0)
                    tons = float(
                        live_row.get("availableTon")
                        if live_row.get("availableTon") is not None
                        else (live_row.get("availableQty") or live_row.get("quantity") or live_row.get("weightTons") or 0.0)
                    )
                    ratio = round(max(0.0, min(1.0, tons / max(1.0, cap))), 4)
                    raw_phys = live_row.get("physicalLevelM") if live_row.get("physicalLevelM") is not None else live_row.get("levelMeters")
                    phys_m = round(float(raw_phys), 2) if isinstance(raw_phys, (int, float)) else None
                    phys_src = "LIVE_X09_RADAR" if phys_m is not None else "UNBOUND_NO_SENSOR"
                    storage_items.append({
                        "locationId": silo_id,
                        "locationCode": str(live_row.get("locationCode") or silo_code),
                        "phase": "PHASE1_ACTIVE",
                        "category": "CEMENT_SILO" if is_cement else "FLYASH_SILO",
                        "materialName": str(live_row.get("materialName") or ("P·O 42.5 散装水泥" if is_cement else "Ⅰ级散装粉煤灰")),
                        "batchNo": str(live_row.get("batchNo") or live_row.get("lotNo") or "WMS-LIVE"),
                        "availableTon": round(tons, 1),
                        "bookStockTons": round(tons, 1),
                        "capacityTon": round(cap, 1),
                        "fillRatio": ratio,
                        "levelMeters": phys_m,
                        "physicalLevelM": phys_m,
                        "bookDataSource": "LIVE_S2_WMS",
                        "physicalLevelSource": phys_src,
                        "highLevelWarning": bool(live_row.get("highLevelWarning")) if live_row.get("highLevelWarning") is not None else (ratio >= 0.85),
                        "lowLevelWarning": ratio <= 0.15,
                        "sourceSystem": "S2-WMS" + (" + X09" if phys_m is not None else ""),
                        "dataSource": "LIVE_S2_WMS",
                        "qualityCode": "GOOD",
                        "updatedAt": str(live_row.get("updatedAt") or sync_time),
                    })
                else:
                    tons = (2120 + (s_idx * 95) % 720) if is_cement else (1680 + (s_idx * 89) % 1080)
                    ratio = round(tons / 3000.0, 4)
                    storage_items.append({
                        "locationId": silo_id,
                        "locationCode": silo_code,
                        "phase": "PHASE1_ACTIVE",
                        "category": "CEMENT_SILO" if is_cement else "FLYASH_SILO",
                        "materialName": "P·O 42.5 散装水泥" if is_cement else "Ⅰ级散装粉煤灰",
                        "batchNo": f"SIM-20261123-{silo_code}",
                        "availableTon": float(tons),
                        "bookStockTons": float(tons),
                        "capacityTon": 3000.0,
                        "fillRatio": ratio,
                        "levelMeters": None,
                        "physicalLevelM": None,
                        "bookDataSource": "FALLBACK_SIM",
                        "physicalLevelSource": "UNBOUND_NO_SENSOR",
                        "highLevelWarning": ratio >= 0.85,
                        "lowLevelWarning": ratio <= 0.15,
                        "sourceSystem": f"S2-WMS({wms_b_st})",
                        "dataSource": "FALLBACK_SIM",
                        "qualityCode": "FALLBACK",
                        "updatedAt": sync_time,
                    })

            for b_idx in range(1, 14):
                bay_id = f"REBAR-BAY-{b_idx:02d}"
                is_chook_bay = b_idx in CHOOK_32T_BAYS
                live_row = live_wms_by_loc.get(bay_id) if is_active_region else None
                if not is_active_region:
                    storage_items.append({
                        "locationId": bay_id,
                        "locationCode": f"STEEL-BAY-{b_idx:02d}",
                        "phase": "PHASE1_ACTIVE",
                        "category": "STEEL_BAY",
                        "materialName": "盘螺/热轧卷钢 (32t C型钩跨)" if is_chook_bay else "HRB400E 螺纹钢 (20t电磁吸盘跨)",
                        "batchNo": f"{norm_project}-{norm_region}-ISOLATED" if not is_active_project else f"{norm_region}-ISOLATED",
                        "availableTon": 0.0,
                        "bookStockTons": 0.0,
                        "capacityTon": 1800.0,
                        "fillRatio": 0.0,
                        "levelMeters": None,
                        "physicalLevelM": None,
                        "bookDataSource": iso_tag,
                        "physicalLevelSource": iso_tag,
                        "stackLayers": 0,
                        "highLevelWarning": False,
                        "lowLevelWarning": False,
                        "sourceSystem": f"{iso_tag}_{norm_project}" if not is_active_project else f"REGION_ISOLATED_{norm_region}",
                        "dataSource": iso_tag,
                        "qualityCode": "ISOLATED",
                        "updatedAt": sync_time,
                    })
                elif live_row:
                    cap = float(live_row.get("capacityTon") or live_row.get("capacity") or 1800.0)
                    tons = float(
                        live_row.get("availableTon")
                        if live_row.get("availableTon") is not None
                        else (live_row.get("availableQty") or live_row.get("quantity") or live_row.get("weightTons") or 0.0)
                    )
                    ratio = round(max(0.0, min(1.0, tons / max(1.0, cap))), 4)
                    layers = int(live_row.get("stackLayers") if live_row.get("stackLayers") is not None else max(1, round(ratio * 6)))
                    raw_phys = live_row.get("physicalLevelM") if live_row.get("physicalLevelM") is not None else live_row.get("levelMeters")
                    phys_m = round(float(raw_phys), 2) if isinstance(raw_phys, (int, float)) else None
                    storage_items.append({
                        "locationId": bay_id,
                        "locationCode": str(live_row.get("locationCode") or f"STEEL-BAY-{b_idx:02d}"),
                        "phase": "PHASE1_ACTIVE",
                        "category": "STEEL_BAY",
                        "materialName": str(live_row.get("materialName") or ("盘螺/热轧卷钢 (32t C型钩跨)" if is_chook_bay else "HRB400E 螺纹钢 (20t电磁吸盘跨)")),
                        "batchNo": str(live_row.get("batchNo") or live_row.get("lotNo") or f"WMS-B{b_idx:02d}"),
                        "availableTon": round(tons, 1),
                        "bookStockTons": round(tons, 1),
                        "capacityTon": round(cap, 1),
                        "fillRatio": ratio,
                        "levelMeters": phys_m,
                        "physicalLevelM": phys_m,
                        "bookDataSource": "LIVE_S2_WMS",
                        "physicalLevelSource": "LIVE_X09_RADAR" if phys_m is not None else "UNBOUND_NO_SENSOR",
                        "stackLayers": layers,
                        "highLevelWarning": bool(live_row.get("highLevelWarning")) if live_row.get("highLevelWarning") is not None else (ratio >= 0.85),
                        "lowLevelWarning": ratio <= 0.15,
                        "sourceSystem": "S2-WMS",
                        "dataSource": "LIVE_S2_WMS",
                        "qualityCode": "GOOD",
                        "updatedAt": str(live_row.get("updatedAt") or sync_time),
                    })
                else:
                    tons = 920 + (b_idx * 110) % 760
                    ratio = round(tons / 1800.0, 4)
                    storage_items.append({
                        "locationId": bay_id,
                        "locationCode": f"STEEL-BAY-{b_idx:02d}",
                        "phase": "PHASE1_ACTIVE",
                        "category": "STEEL_BAY",
                        "materialName": "盘螺/热轧卷钢 (32t C型钩跨)" if is_chook_bay else "HRB400E 螺纹钢 (20t电磁吸盘跨)",
                        "batchNo": f"SIM-20261123-B{b_idx:02d}",
                        "availableTon": float(tons),
                        "bookStockTons": float(tons),
                        "capacityTon": 1800.0,
                        "fillRatio": ratio,
                        "levelMeters": None,
                        "physicalLevelM": None,
                        "bookDataSource": "FALLBACK_SIM",
                        "physicalLevelSource": "UNBOUND_NO_SENSOR",
                        "stackLayers": max(1, round(ratio * 6)),
                        "highLevelWarning": ratio >= 0.85,
                        "lowLevelWarning": ratio <= 0.15,
                        "sourceSystem": f"S2-WMS({wms_b_st})",
                        "dataSource": "FALLBACK_SIM",
                        "qualityCode": "FALLBACK",
                        "updatedAt": sync_time,
                    })

            reserved_phase2_silos = _build_phase2_reserved_silos(norm_region, sync_time)

            # V6 S4-SCS Standardized Safety Snapshot (`GET /api/v1/dts/safety` + `overview.safety`)
            ov_payload = (scs_dts_overlay.get("data") if isinstance(scs_dts_overlay, dict) and isinstance(scs_dts_overlay.get("data"), dict) else scs_dts_overlay) if isinstance(scs_dts_overlay, dict) else {}
            if not isinstance(ov_payload, dict):
                ov_payload = {}
            ov_fences = ov_payload.get("fences") if isinstance(ov_payload.get("fences"), list) else []
            ov_cams = ov_payload.get("cameras") if isinstance(ov_payload.get("cameras"), list) else []
            ov_ilks = (ov_payload.get("interlocks") if isinstance(ov_payload.get("interlocks"), list) else None) or (ov_payload.get("anti_collision_pairs") if isinstance(ov_payload.get("anti_collision_pairs"), list) else None) or (ov_payload.get("collision_pairs") if isinstance(ov_payload.get("collision_pairs"), list) else [])

            fb_fences = _extract_list(scs_fences) if scs_fences is not None else []
            fb_cams = _extract_list(scs_cams) if scs_cams is not None else []
            live_scs_fences = ov_fences or fb_fences
            live_scs_ai = _extract_list(scs_ai)
            live_scs_cams = ov_cams or fb_cams
            live_scs_ilks = ov_ilks or (_extract_list(scs_interlocks) if scs_interlocks is not None else [])

            safety_fences = []
            for base_f in DEFAULT_CAD_FENCES:
                matched_f = None
                if is_active_region:
                    for rf in live_scs_fences:
                        if not isinstance(rf, dict):
                            continue
                        rf_id = str(rf.get("fenceId") or rf.get("fence_id") or rf.get("id") or "").upper()
                        rf_zone = str(rf.get("zoneCode") or rf.get("zone_code") or "").upper()
                        rf_area = str(rf.get("area") or rf.get("name") or "")
                        if rf_id == base_f["fenceId"] or rf_zone == base_f["zoneCode"] or any(kw in rf_area for kw in base_f["areaKeywords"]):
                            matched_f = rf
                            break
                if not is_active_region:
                    safety_fences.append({
                        "fenceId": base_f["fenceId"],
                        "name": base_f["name"],
                        "zoneCode": base_f["zoneCode"],
                        "polygonCad": base_f["polygonCad"],
                        "heightM": base_f["heightM"],
                        "bufferDistanceM": base_f["bufferDistanceM"],
                        "status": "ARMED",
                        "breachTarget": None,
                        "dataSource": iso_tag,
                        "qualityCode": "ISOLATED",
                        "updatedAt": sync_time,
                    })
                elif matched_f:
                    raw_st = str(matched_f.get("status") or matched_f.get("statusCode") or matched_f.get("status_code") or "ARMED").upper()
                    norm_st = "BREACHED" if raw_st in ("BREACHED", "ALARM", "INTRUSION", "TRIGGERED") else ("WARN" if raw_st in ("WARN", "WARNING") else ("BYPASSED" if raw_st in ("BYPASSED", "DISABLED") else "ARMED"))
                    raw_poly = matched_f.get("polygonCad") or matched_f.get("polygon_local_m")
                    if isinstance(raw_poly, list) and len(raw_poly) >= 3:
                        if isinstance(raw_poly[0], dict):
                            poly = [[float(pt.get("x_m", 0.0)), float(pt.get("y_m", 0.0))] for pt in raw_poly]
                        else:
                            poly = raw_poly
                    else:
                        poly = base_f["polygonCad"]
                    safety_fences.append({
                        "fenceId": base_f["fenceId"],
                        "name": str(matched_f.get("name") or base_f["name"]),
                        "zoneCode": base_f["zoneCode"],
                        "polygonCad": poly,
                        "heightM": float(matched_f.get("heightM") or matched_f.get("height_m") or base_f["heightM"]),
                        "bufferDistanceM": float(matched_f.get("bufferDistanceM") or matched_f.get("buffer_distance_m") or matched_f.get("bufferDistance") or base_f["bufferDistanceM"]),
                        "status": norm_st,
                        "breachTarget": matched_f.get("breachTarget") or matched_f.get("breach_target") or matched_f.get("targetName"),
                        "dataSource": "LIVE_S4_SCS",
                        "qualityCode": "GOOD",
                        "updatedAt": str(matched_f.get("updatedAt") or matched_f.get("updated_at") or sync_time),
                    })
                else:
                    safety_fences.append({
                        "fenceId": base_f["fenceId"],
                        "name": base_f["name"],
                        "zoneCode": base_f["zoneCode"],
                        "polygonCad": base_f["polygonCad"],
                        "heightM": base_f["heightM"],
                        "bufferDistanceM": base_f["bufferDistanceM"],
                        "status": "WARN" if base_f["fenceId"] == "FENCE-REBAR-HANDOVER" else "ARMED",
                        "breachTarget": None,
                        "dataSource": "FALLBACK_SIM",
                        "qualityCode": "FALLBACK",
                        "updatedAt": sync_time,
                    })

            safety_cameras = []
            cams_by_id = {}
            for rc in live_scs_cams:
                if isinstance(rc, dict) and (rc.get("cameraId") or rc.get("camera_id") or rc.get("id")):
                    cams_by_id[str(rc.get("cameraId") or rc.get("camera_id") or rc.get("id")).upper()] = rc
            for c_idx, base_c in enumerate(DEFAULT_CAD_CAMERAS):
                live_c = cams_by_id.get(base_c["cameraId"]) if is_active_region else None
                matched_ai = None
                if is_active_region and live_scs_ai:
                    for ev in live_scs_ai:
                        if not isinstance(ev, dict):
                            continue
                        ev_cam = str(ev.get("cameraId") or ev.get("camera_id") or ev.get("cameraName") or "")
                        if base_c["cameraId"] in ev_cam.upper() or (c_idx < len(live_scs_ai) and ev is live_scs_ai[c_idx]):
                            matched_ai = ev
                            break
                if not is_active_region:
                    safety_cameras.append({
                        **base_c,
                        "status": "OFFLINE",
                        "streamProtocol": "UNBOUND",
                        "streamUrl": None,
                        "latestAiEvent": None,
                        "dataSource": iso_tag,
                    })
                else:
                    s_url = (live_c or {}).get("streamUrl") or (live_c or {}).get("stream_url") or (live_c or {}).get("hlsUrl") or None
                    raw_proto = (live_c or {}).get("streamProtocol") or (live_c or {}).get("stream_protocol")
                    if raw_proto:
                        s_proto = str(raw_proto).upper()
                    elif s_url and ".m3u8" in str(s_url):
                        s_proto = "HLS"
                    elif s_url and ".mp4" in str(s_url):
                        s_proto = "MP4"
                    elif s_url:
                        s_proto = "SNAPSHOT"
                    else:
                        s_proto = "UNBOUND"
                    if s_url is None and s_proto not in ("HLS", "WEBRTC", "MJPEG", "MP4", "SNAPSHOT", "IFRAME", "UNBOUND"):
                        s_proto = "UNBOUND"
                    ai_payload = None
                    if matched_ai:
                        ai_payload = {
                            "eventId": str(matched_ai.get("id") or matched_ai.get("eventId") or matched_ai.get("event_id") or f"AI-{c_idx+1}"),
                            "type": str(matched_ai.get("type") or "安全行为监测"),
                            "confidence": float(matched_ai.get("confidence") or 92.0),
                            "riskCode": str(matched_ai.get("riskCode") or matched_ai.get("risk_code") or "MEDIUM").upper(),
                            "detectedAt": str(matched_ai.get("detectedAt") or matched_ai.get("createdAt") or sync_time),
                        }
                    raw_c_online = (live_c or {}).get("online")
                    if raw_c_online is False:
                        c_status = "OFFLINE"
                    else:
                        c_status = str((live_c or {}).get("status") or (live_c or {}).get("state") or ("ALERT" if (ai_payload and ai_payload["riskCode"] in ("HIGH", "URGENT", "CRITICAL")) else "ONLINE")).upper()
                        if c_status in ("NORMAL", "HEALTHY", "RUNNING", "GOOD"):
                            c_status = "ONLINE"
                    c_pose = (live_c or {}).get("pose") if isinstance((live_c or {}).get("pose"), dict) else {}
                    safety_cameras.append({
                        "cameraId": base_c["cameraId"],
                        "name": str((live_c or {}).get("name") or base_c["name"]),
                        "cadX": float((live_c or {}).get("cadX") or c_pose.get("x_m") or base_c["cadX"]),
                        "cadY": float((live_c or {}).get("cadY") or c_pose.get("y_m") or base_c["cadY"]),
                        "cadZ": float((live_c or {}).get("cadZ") or c_pose.get("z_m") or base_c["cadZ"]),
                        "headingDeg": float((live_c or {}).get("headingDeg") or (live_c or {}).get("heading_deg") or base_c["headingDeg"]),
                        "pitchDeg": float((live_c or {}).get("pitchDeg") or (live_c or {}).get("pitch_deg") or base_c["pitchDeg"]),
                        "fovDeg": float((live_c or {}).get("fovDeg") or (live_c or {}).get("fov_deg") or base_c["fovDeg"]),
                        "rangeM": float((live_c or {}).get("rangeM") or (live_c or {}).get("range_m") or base_c["rangeM"]),
                        "zoneCode": base_c["zoneCode"],
                        "status": c_status,
                        "streamProtocol": s_proto,
                        "streamUrl": s_url,
                        "latestAiEvent": ai_payload,
                        "dataSource": "LIVE_S4_SCS" if (live_c or matched_ai) else "FALLBACK_SIM",
                    })
            # 合并 SCS 动态扩展的额外摄像头机位（避免超出默认 CAD 列表的 CAM-09+ 被静默丢弃）
            if is_active_region:
                seen_cam_ids = {c["cameraId"].upper() for c in safety_cameras}
                for cid, live_c in cams_by_id.items():
                    if cid in seen_cam_ids:
                        continue
                    s_url = live_c.get("streamUrl") or live_c.get("stream_url") or live_c.get("hlsUrl") or None
                    raw_proto = live_c.get("streamProtocol") or live_c.get("stream_protocol")
                    s_proto = str(raw_proto).upper() if raw_proto else ("HLS" if (s_url and ".m3u8" in str(s_url)) else ("MP4" if (s_url and ".mp4" in str(s_url)) else "UNBOUND"))
                    raw_c_online = live_c.get("online")
                    c_status = "OFFLINE" if raw_c_online is False else str(live_c.get("status") or live_c.get("state") or "ONLINE").upper()
                    if c_status in ("NORMAL", "HEALTHY", "RUNNING", "GOOD"):
                        c_status = "ONLINE"
                    c_pose = live_c.get("pose") if isinstance(live_c.get("pose"), dict) else {}
                    safety_cameras.append({
                        "cameraId": cid,
                        "name": str(live_c.get("name") or f"现场监控点位 {cid}"),
                        "cadX": float(live_c.get("cadX") or c_pose.get("x_m") or 3820.0),
                        "cadY": float(live_c.get("cadY") or c_pose.get("y_m") or 1600.0),
                        "cadZ": float(live_c.get("cadZ") or c_pose.get("z_m") or 10.0),
                        "headingDeg": float(live_c.get("headingDeg") or live_c.get("heading_deg") or 0.0),
                        "pitchDeg": float(live_c.get("pitchDeg") or live_c.get("pitch_deg") or -18.0),
                        "fovDeg": float(live_c.get("fovDeg") or live_c.get("fov_deg") or 56.0),
                        "rangeM": float(live_c.get("rangeM") or live_c.get("range_m") or 60.0),
                        "zoneCode": str(live_c.get("zoneCode") or live_c.get("areaCode") or "GENERAL"),
                        "status": c_status,
                        "streamProtocol": s_proto,
                        "streamUrl": s_url,
                        "latestAiEvent": None,
                        "dataSource": "LIVE_S4_SCS",
                    })

            safety_interlocks = []
            ilks_by_id = {}
            for ri in live_scs_ilks:
                if isinstance(ri, dict) and (ri.get("pairId") or ri.get("pair_id") or ri.get("id")):
                    ilks_by_id[str(ri.get("pairId") or ri.get("pair_id") or ri.get("id")).upper()] = ri
            for base_i in DEFAULT_INTERLOCKS:
                live_i = ilks_by_id.get(base_i["pairId"]) if is_active_region else None
                if live_i is None and is_active_region:
                    # 回退口 collision/devices 无 pairId：按关联设备编码匹配配对
                    base_ids = (base_i["deviceA"].upper(), base_i["deviceB"].upper())
                    for cand in live_scs_ilks:
                        if not isinstance(cand, dict):
                            continue
                        dev_key = str(cand.get("id") or cand.get("deviceId") or "").upper()
                        rel_key = str(cand.get("relatedEquipmentId") or cand.get("relatedEquipment") or "").upper()
                        pair_ids = {dev_key, rel_key}
                        if base_ids[0] in pair_ids and base_ids[1] in pair_ids:
                            live_i = cand
                            break
                        # 至少一侧命中即做风险参考（弱匹配仅在无精确对时回退）
                        if live_i is None and (base_ids[0] in pair_ids or base_ids[1] in pair_ids):
                            live_i = cand
                if not is_active_region:
                    safety_interlocks.append({**base_i, "state": "SAFE", "dataSource": iso_tag})
                elif live_i is not None and ("riskCode" in live_i or "risk" in live_i) and "distanceM" not in live_i:
                    # 回退碰撞设备行（riskCode: SAFE/WARNING/SEVERE/URGENT）
                    rk = _normalize_severity(live_i.get("riskCode") or live_i.get("risk"))
                    r_st = "STOP" if rk == "CRITICAL" else ("WARN" if rk in ("HIGH", "MEDIUM") else "SAFE")
                    safety_interlocks.append({
                        "pairId": base_i["pairId"],
                        "deviceA": str(live_i.get("id") or base_i["deviceA"]),
                        "deviceB": str(live_i.get("relatedEquipmentId") or live_i.get("relatedEquipment") or base_i["deviceB"]),
                        "distanceM": base_i["distanceM"],
                        "warnThresholdM": base_i["warnThresholdM"],
                        "stopThresholdM": base_i["stopThresholdM"],
                        "state": r_st,
                        "dataSource": "LIVE_S4_SCS",
                    })
                else:
                    raw_dist = (live_i or {}).get("distanceM") if (live_i or {}).get("distanceM") is not None else (live_i or {}).get("distance_m")
                    dist = float(raw_dist if raw_dist is not None else base_i["distanceM"])
                    warn_t = float((live_i or {}).get("warnThresholdM") or (live_i or {}).get("warn_threshold_m") or base_i["warnThresholdM"])
                    stop_t = float((live_i or {}).get("stopThresholdM") or (live_i or {}).get("stop_threshold_m") or base_i["stopThresholdM"])
                    up_st = str((live_i or {}).get("state") or "").upper()
                    if up_st in ("STOP", "WARN", "WARNING", "SAFE", "BYPASSED"):
                        st_i = "WARN" if up_st == "WARNING" else up_st
                    else:
                        st_i = "STOP" if dist <= stop_t else ("WARN" if dist <= warn_t else "SAFE")
                    safety_interlocks.append({
                        "pairId": base_i["pairId"],
                        "deviceA": str((live_i or {}).get("deviceA") or (live_i or {}).get("device_a") or base_i["deviceA"]),
                        "deviceB": str((live_i or {}).get("deviceB") or (live_i or {}).get("device_b") or base_i["deviceB"]),
                        "distanceM": round(dist, 2),
                        "warnThresholdM": warn_t,
                        "stopThresholdM": stop_t,
                        "state": ("UNKNOWN" if str((live_i or {}).get("state") or "").upper() == "UNKNOWN" else (st_i if up_st in ("STOP", "WARN", "WARNING", "SAFE", "BYPASSED") else str((live_i or {}).get("state") or (live_i or {}).get("status") or st_i).upper())),
                        "dataSource": "LIVE_S4_SCS" if live_i else "FALLBACK_SIM",
                    })

            safety_response = {
                "projectId": norm_project,
                "projectIsolated": not is_active_project,
                "regionId": norm_region,
                "siteId": scs_site_id,
                "regionIsolated": True,
                "regionNote": region_note,
                "coordinateVersion": CAD_COORDINATE_VERSION,
                "wsEndpoint": "/ws/v1/safety/dts-events",
                "requirementCode": "R-D04 & R-S06 / F-D05 (协作 X05 · SYS-I-13)",
                "scsMode": scs_mode,
                "fences": safety_fences,
                "cameras": safety_cameras,
                "interlocks": safety_interlocks,
                "source": f"S4-SCS [{scs_mode}] (std={scs_da_st}/{scs_ov_st}, fb={scs_alerts_fb_st}/{scs_f_st}/{scs_c_st}, ai={scs_a_st}, ilk={scs_i_st})" if is_active_region else (f"项目隔离({norm_project}/{norm_region})" if not is_active_project else f"区域隔离({norm_region})"),
                "updatedAt": sync_time,
            }

            snapshot = {
                "generatedAt": sync_time,
                "projectId": norm_project,
                "projectIsolated": not is_active_project,
                "regionId": norm_region,
                "regionNote": region_note,
                "readonlyBoundary": "S5 只监不控 · 禁止写回控制指令",
                "inboxEventCount": inbox["eventCount"] if is_active_region else 0,
                "lastCommittedMs": inbox["lastCommittedMs"] if is_active_region else 0,
                "inboxCursor": inbox["cursor"],
                "inboxAvailable": inbox["available"],
                "publicDeviceCount": len(inbox["devices"]) if is_active_region else 0,
                "upstreams": {
                    "publicInbox": ("PROJECT_ISOLATED" if not is_active_project else (f"SQLITE_RO ({inbox['eventCount']} events)" if inbox["available"] else "MISSING")),
                    "psms": f"{psms_st}/{psms_ex_st} ({len(plans_items)} plans, {len(psms_exc_items)} exceptions)",
                    "wms": f"{wms_ex02_st}/{wms_b_st} (wh={wms_data.get('warehouseCount', '-')}, bal={len(wms_bal_items)}, liveLocs={len(live_wms_by_loc)})",
                    "ehms": f"{ehms_d_st}/{ehms_a_st} (dev={len(ehms_by_code)})",
                    "scs": f"{scs_mode} (std={scs_da_st}/{scs_ov_st}, fb={scs_alerts_fb_st}/{scs_f_st}/{scs_c_st})",
                },
                "tasksResponse": {
                    "projectId": norm_project,
                    "projectIsolated": not is_active_project,
                    "regionId": norm_region,
                    "regionIsolated": True,
                    "requirementCode": "R-D03 / F-D07 (协作 X04)",
                    "totalPlansInPsms": len(plans_items) if is_active_region else 0,
                    "items": task_node_items,
                },
                "storageResponse": {
                    "projectId": norm_project,
                    "projectIsolated": not is_active_project,
                    "regionId": norm_region,
                    "regionIsolated": True,
                    "requirementCode": "R-D01 & R-D02 / F-D09 (协作 X08/X09)",
                    "wmsSummary": wms_data if is_active_region else {},
                    "liveMatchedCount": sum(1 for item in storage_items if item.get("dataSource") == "LIVE_S2_WMS"),
                    "physicalSensorMatchedCount": sum(1 for item in storage_items if item.get("physicalLevelSource") == "LIVE_X09_RADAR"),
                    "phase1Count": len(storage_items),
                    "reservedPhase2Count": len(reserved_phase2_silos),
                    "items": storage_items,
                    "reservedPhase2Silos": reserved_phase2_silos,
                },
                "safetyResponse": safety_response,
                "devicesResponse": {
                    "projectId": norm_project,
                    "projectIsolated": not is_active_project,
                    "regionId": norm_region,
                    "regionIsolated": True,
                    "regionNote": region_note,
                    "region_note": region_note,
                    "items": device_items,
                    "source": (
                        f"Node6只读聚合(SQLite:{inbox['eventCount']}条+S1/S2/S3/S4)"
                        if is_active_region
                        else (f"跨项目隔离视图({norm_project}/{norm_region})" if not is_active_project else f"区域隔离视图({norm_region})")
                    ),
                    "inboxCount": inbox["eventCount"] if is_active_region else 0,
                    "lastCommittedMs": inbox["lastCommittedMs"] if is_active_region else 0,
                },
                "alertsResponse": {
                    "projectId": norm_project,
                    "projectIsolated": not is_active_project,
                    "regionId": norm_region,
                    "regionIsolated": True,
                    "regionNote": region_note,
                    "region_note": region_note,
                    "items": alert_items,
                    "source": "S1-PSMS + S3-EHMS + S4-SCS 只读联动" if is_active_region else (f"项目隔离({norm_project}/{norm_region}无跨项目告警)" if not is_active_project else f"区域隔离({norm_region}无跨区告警)"),
                },
                "inboxStatusResponse": inbox,
            }
            self._cached_by_region[cache_key] = {"ts": now, "snapshot": snapshot}
            return snapshot


AGGREGATOR = ReadonlyAggregator()
PSMS_ADAPTER = PsmsReadonlyAdapter()
OG_BRIDGE = OpenGaussReadOnlyBridge()


# --- DTS SSO 会话与票据消费（仅用于从统一门户点击“进入功能”免登进入 DTS，不改变任何业务只读边界）---
import base64 as _base64
import hashlib as _hashlib
import hmac as _hmac
import http.cookies
import secrets as _secrets

DTS_SSO_SERVICE_TOKEN = _env("DTS_SSO_SERVICE_TOKEN")
DTS_SSO_IAM_BASE_URL = (_env("DTS_SSO_IAM_BASE_URL") or IAM_BASE_URL).rstrip("/")
if not DTS_SSO_IAM_BASE_URL.endswith("/api/v1/iam"):
    DTS_SSO_IAM_BASE_URL = DTS_SSO_IAM_BASE_URL + "/api/v1/iam"


def _parse_video_inbound_tokens(raw: str) -> list[str]:
    """解析独立视频只读入站服务令牌列表（逗号分隔，强制每条 ≥32 字符防弱口令）。"""
    out = []
    for part in (raw or "").split(","):
        tok = part.strip()
        if len(tok) >= 32:
            out.append(tok)
    return out


DTS_VIDEO_INBOUND_SERVICE_TOKENS = _parse_video_inbound_tokens(_env("DTS_VIDEO_INBOUND_SERVICE_TOKENS"))
DTS_VIDEO_LEASE_TTL_SEC = max(30, min(900, int(_env("DTS_VIDEO_LEASE_TTL_SEC", "300") or "300")))


def _resolve_video_lease_secret() -> str:
    """跨副本确定性解析媒体租约 HMAC 密钥：优先独立 DTS_VIDEO_LEASE_SECRET，否则由现有服务密钥确定性派生。"""
    explicit = _env("DTS_VIDEO_LEASE_SECRET")
    if len(explicit) >= 32:
        return explicit
    seed = DTS_SSO_SERVICE_TOKEN or (DTS_VIDEO_INBOUND_SERVICE_TOKENS[0] if DTS_VIDEO_INBOUND_SERVICE_TOKENS else "")
    if not seed:
        return ""
    return _hashlib.sha256(("dts-video-lease-seed-v1:" + seed).encode("utf-8")).hexdigest()


DTS_VIDEO_LEASE_SECRET = _resolve_video_lease_secret()
_DTS_SESSIONS = {}
_DTS_SESSIONS_LOCK = threading.Lock()
_DTS_SESSION_TTL = 8 * 3600


def _b64u_encode(raw: bytes) -> str:
    return _base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def _b64u_decode(text: str) -> bytes:
    return _base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def _sign_dts_session(user_info: dict) -> str:
    """自包含 HMAC-SHA256 签名会话令牌：跨 Pod / 边缘桥与后端无共享内存也可验签。"""
    payload = {
        "u": str(user_info.get("username") or ""),
        "s": str(user_info.get("subject") or ""),
        "l": str(user_info.get("localSubject") or ""),
        "exp": int(time.time()) + _DTS_SESSION_TTL,
        "n": _secrets.token_hex(8),
    }
    body = _b64u_encode(json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
    sig = _hmac.new(DTS_SSO_SERVICE_TOKEN.encode("utf-8"), body.encode("ascii"), _hashlib.sha256).digest()
    return body + "." + _b64u_encode(sig)


def _verify_dts_session(token: str):
    """优先本地内存校验（兼容撤销语义），未命中再校验 HMAC 签名与有效期。"""
    if not token:
        return None
    with _DTS_SESSIONS_LOCK:
        sess = _DTS_SESSIONS.get(token)
        if sess:
            return sess["user"]
    if not DTS_SSO_SERVICE_TOKEN or "." not in token or len(token) > 2048:
        return None
    try:
        body_b64, sig_b64 = token.split(".", 1)
        expected = _hmac.new(DTS_SSO_SERVICE_TOKEN.encode("utf-8"), body_b64.encode("ascii"), _hashlib.sha256).digest()
        if not _hmac.compare_digest(expected, _b64u_decode(sig_b64)):
            return None
        payload = json.loads(_b64u_decode(body_b64).decode("utf-8"))
        if int(payload.get("exp", 0)) < int(time.time()) or not payload.get("u"):
            return None
        return {"username": payload.get("u"), "subject": payload.get("s"), "localSubject": payload.get("l")}
    except Exception:
        return None


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _consume_dts_ticket(ticket: str):
    """调用 IAM verify-and-consume 一次性验票（aud=dts），返回 (ok, user_info_or_errmsg)。"""
    if not DTS_SSO_SERVICE_TOKEN or not ticket:
        return False, "SSO 未配置或票据为空"
    url = DTS_SSO_IAM_BASE_URL + "/auth/sso/verify-and-consume"
    req = urllib.request.Request(
        url,
        data=json.dumps({"ticket": ticket, "audience": "dts", "consumer": "dts-readonly"}).encode("utf-8"),
        headers={"Content-Type": "application/json", "X-SSO-Service-Token": DTS_SSO_SERVICE_TOKEN},
        method="POST",
    )
    opener = urllib.request.build_opener(_NoRedirectHandler())
    try:
        with opener.open(req, timeout=8) as resp:
            body = json.loads(resp.read().decode("utf-8", "replace"))
    except urllib.error.HTTPError as e:
        return False, f"IAM 验票失败 HTTP {e.code}"
    except Exception as e:
        return False, f"IAM 不可达: {type(e).__name__}"
    if body.get("code") != 0 or not body.get("data"):
        return False, str(body.get("message") or "票据无效")
    return True, body["data"]


REPLAY_SERVICE = ReplayGatewayService(
    sys_base_url=SYS_BASE_URL,
    sys_token=SYS_DTS_READONLY_TOKEN,
    scs_base_url=SCS_BASE_URL,
    scs_token=SCS_INBOUND_SERVICE_TOKEN,
    scs_token_header=SCS_READ_TOKEN_HEADER,
)
VIDEO_SERVICE = VideoGatewayService(
    sys_base_url=SYS_BASE_URL,
    sys_token=SYS_DTS_READONLY_TOKEN,
    clips_root=VIDEO_CLIPS_ROOT,
    lease_secret=DTS_VIDEO_LEASE_SECRET,
    lease_ttl_sec=DTS_VIDEO_LEASE_TTL_SEC,
)
RUNTIME_CONFIG_SERVICE = DtsRuntimeConfigService(
    sys_base_url=SYS_BASE_URL,
    sys_token=SYS_DTS_READONLY_TOKEN,
    cache_ttl_sec=30.0,
)


class DtsReadonlyHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        del format, args

    def _cors_headers(self):
        origin = self.headers.get("Origin", "")
        parsed_origin = urllib.parse.urlsplit(origin)
        host = (parsed_origin.hostname or "").lower()
        allowed_origin = (
            (parsed_origin.scheme == "https" and (
                host == "bpoc.internal" or host.endswith(".bpoc.internal")
                or host == "bproject.de5.net" or host.endswith(".bproject.de5.net")
            ))
            or origin.startswith("http://127.0.0.1")
            or origin.startswith("http://localhost")
        )
        if allowed_origin:
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Access-Control-Allow-Credentials", "true")
            self.send_header("Vary", "Origin")
            self.send_header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Trace-Id, Authorization, X-DTS-Auth-User, Range")
            self.send_header("Access-Control-Expose-Headers", "Content-Range, Accept-Ranges, Content-Length")

    def _has_valid_video_access(self) -> bool:
        """校验视频只读接口访问权：
        1. 允许有效浏览器 DTS_SESSION Cookie；
        2. 优先允许独立只读入站令牌列表 DTS_VIDEO_INBOUND_SERVICE_TOKENS（与 SSO 换票令牌物理隔离）；
        3. 向后兼容既有的 DTS_SSO_SERVICE_TOKEN（仅对只读 /api/v1/dts/video/* 生效）。
        """
        ck = http.cookies.SimpleCookie()
        try:
            ck.load(self.headers.get("Cookie", ""))
        except Exception:
            ck = http.cookies.SimpleCookie()
        if "DTS_SESSION" in ck and _verify_dts_session(ck["DTS_SESSION"].value):
            return True
        svc_hdr = (self.headers.get("X-SSO-Service-Token") or "").strip()
        if svc_hdr:
            for tok in DTS_VIDEO_INBOUND_SERVICE_TOKENS:
                if _hmac.compare_digest(svc_hdr, tok):
                    return True
            if DTS_SSO_SERVICE_TOKEN and _hmac.compare_digest(svc_hdr, DTS_SSO_SERVICE_TOKEN):
                return True
        return False

    def _serve_mp4_range(self, file_path: str):
        """流式只读响应 MP4 文件，完整支持 HTTP Range (206 Partial Content / 416)。"""
        try:
            total = os.path.getsize(file_path)
        except OSError:
            self._reply_json(404, {"ok": False, "code": "CLIP_NOT_FOUND", "message": "切片文件不可读"})
            return
        if total <= 0:
            self._reply_json(404, {"ok": False, "code": "CLIP_EMPTY", "message": "切片文件为空"})
            return

        range_hdr = (self.headers.get("Range") or "").strip()
        start = 0
        end = total - 1
        is_partial = False

        if range_hdr:
            m = re.match(r"^bytes=(\d*)-(\d*)$", range_hdr)
            if not m:
                self.send_response(416)
                self._cors_headers()
                self.send_header("Content-Range", f"bytes */{total}")
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.close_connection = True
                self.end_headers()
                return
            r_start, r_end = m.group(1), m.group(2)
            if r_start == "" and r_end == "":
                self.send_response(416)
                self._cors_headers()
                self.send_header("Content-Range", f"bytes */{total}")
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.close_connection = True
                self.end_headers()
                return
            if r_start == "":
                suffix = int(r_end)
                if suffix <= 0:
                    self.send_response(416)
                    self._cors_headers()
                    self.send_header("Content-Range", f"bytes */{total}")
                    self.send_header("Content-Length", "0")
                    self.send_header("Connection", "close")
                    self.close_connection = True
                    self.end_headers()
                    return
                start = max(0, total - suffix)
                end = total - 1
            else:
                start = int(r_start)
                end = int(r_end) if r_end != "" else (total - 1)
                if start >= total or end < start:
                    self.send_response(416)
                    self._cors_headers()
                    self.send_header("Content-Range", f"bytes */{total}")
                    self.send_header("Content-Length", "0")
                    self.send_header("Connection", "close")
                    self.close_connection = True
                    self.end_headers()
                    return
                end = min(end, total - 1)
            is_partial = True

        length = end - start + 1
        self.send_response(206 if is_partial else 200)
        self._cors_headers()
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if is_partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
        self.send_header("Cache-Control", "private, max-age=300")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Connection", "close")
        self.close_connection = True
        self.end_headers()
        if self.command == "HEAD":
            return
        with open(file_path, "rb") as fp:
            fp.seek(start)
            remaining = length
            while remaining > 0:
                chunk = fp.read(min(65536, remaining))
                if not chunk:
                    break
                try:
                    self.wfile.write(chunk)
                except (BrokenPipeError, ConnectionResetError):
                    break
                remaining -= len(chunk)

    def _reply_json(self, status: int, payload: dict, extra_headers: dict = None):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self._cors_headers()
        if extra_headers:
            for hk, hv in extra_headers.items():
                self.send_header(hk, hv)
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.close_connection = True
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_OPTIONS(self):
        self.send_response(204)
        self._cors_headers()
        self.send_header("Content-Length", "0")
        self.send_header("Connection", "close")
        self.close_connection = True
        self.end_headers()

    def _reject_write(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length > 0:
            self.rfile.read(min(length, 65536))
        self._reply_json(405, {
            "code": "READONLY_SYSTEM",
            "message": "S5 数字孪生系统遵循只监不控边界，禁止写操作",
        })

    def do_POST(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/api/v1/auth/sso/exchange":
            # 仅允许携带内部 SSO 换票服务凭据 DTS_SSO_SERVICE_TOKEN 的边缘桥调用；
            # 绝不接受 DTS_VIDEO_INBOUND_SERVICE_TOKENS（只读视频入站令牌物理隔离，防越权伪造会话）。
            hdr_tok = (self.headers.get("X-SSO-Service-Token") or "").strip()
            if not DTS_SSO_SERVICE_TOKEN or not hdr_tok or not _hmac.compare_digest(hdr_tok, DTS_SSO_SERVICE_TOKEN):
                self._reply_json(401, {"code": 40101, "message": "无效服务身份"})
                return
            try:
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(min(max(length, 0), 65536)) or b"{}")
            except Exception:
                self._reply_json(400, {"code": 40001, "message": "请求格式错误"})
                return
            ok, info = _consume_dts_ticket(str(body.get("ticket") or ""))
            if not ok:
                self._reply_json(401, {"code": 40101, "message": info})
                return
            sid = _sign_dts_session(info)
            cookie = f"DTS_SESSION={sid}; Path=/; HttpOnly; Secure; SameSite=Lax; Max-Age={_DTS_SESSION_TTL}"
            self._reply_json(200, {"code": 0, "ok": True, "data": {"username": info.get("username"), "subject": info.get("subject")}}, {"Set-Cookie": cookie})
            return
        if path == "/api/v1/auth/sso/revoke":
            ck = http.cookies.SimpleCookie()
            try: ck.load(self.headers.get("Cookie", ""))
            except Exception: pass
            if "DTS_SESSION" in ck:
                with _DTS_SESSIONS_LOCK:
                    _DTS_SESSIONS.pop(ck["DTS_SESSION"].value, None)
            self._reply_json(200, {"code": 0}, {"Set-Cookie": "DTS_SESSION=; Path=/; HttpOnly; Secure; SameSite=Lax; Max-Age=0"})
            return
        self._reject_write()
    def do_PUT(self): self._reject_write()
    def do_PATCH(self): self._reject_write()
    def do_DELETE(self): self._reject_write()

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        region_id = (qs.get("regionId") or qs.get("region_id") or ["SHEN_TIE"])[0]
        project_id = (qs.get("projectId") or qs.get("project_id") or [""])[0]

        if path == "/api/v1/dts/integrated/scene":
            # 整合库 bpoc_integrated_v10 的 dts schema 只读场景视图：默认关闭（开关=0 时返回 503 明确提示未启用，绝不回退旧项目或伪造数据）。
            if not OG_BRIDGE.enabled():
                self._reply_json(503, {
                    "ok": False,
                    "code": "OPENGAUSS_READ_DISABLED",
                    "message": "整合库只读接入开关未开启（DTS_OPENGAUSS_READ_ENABLED=0）",
                })
                return
            eff_pid = (project_id or "").strip()
            eff_rid = (region_id or "").strip()
            # 强制要求明确项目与区域，避免未指定范围时读取跨项目全量或默认落到 PROJECT_B
            if not eff_pid or not eff_rid:
                self._reply_json(400, {
                    "ok": False,
                    "code": "PROJECT_AND_REGION_REQUIRED",
                    "message": "读取整合库场景必须同时指定有效的 projectId 与 regionId",
                })
                return
            res = OG_BRIDGE.get_scene_bundle(eff_pid, eff_rid)
            self._reply_json(200 if res.get("ok") else 503, res)
            return

        if path in ("/api/v1/dts/process/plans", "/api/v1/dts/process/executions", "/api/v1/dts/process/progress"):
            # 对齐 S1 确认单参数规范：省略 taskId 或传单个非空 taskId；空值或重复 taskId 返回 400
            raw_task_vals = list(qs.get("taskId") or []) + list(qs.get("task_id") or [])
            if len(raw_task_vals) > 1 or (len(raw_task_vals) == 1 and not raw_task_vals[0].strip()):
                self._reply_json(400, {
                    "ok": False,
                    "code": "INVALID_TASK_ID_PARAM",
                    "message": "taskId 参数仅支持省略或传入单个非空工单号",
                })
                return
            task_id = raw_task_vals[0].strip() if raw_task_vals else ""

            req_hdrs = {k: v for k, v in self.headers.items()}
            allowed, st_code, err_code, err_msg, norm_region = PSMS_ADAPTER.check_scope(
                region_id=region_id,
                project_id=project_id,
                headers=req_hdrs,
            )
            if not allowed:
                self._reply_json(st_code, {"ok": False, "code": err_code, "message": err_msg})
                return
            if path == "/api/v1/dts/process/plans":
                http_st, payload = PSMS_ADAPTER.get_raw_proxy("plans", norm_region, task_id=task_id or None, project_id=project_id or None)
                self._reply_json(http_st, payload)
                return
            if path == "/api/v1/dts/process/executions":
                http_st, payload = PSMS_ADAPTER.get_raw_proxy("executions", norm_region, task_id=task_id or None, project_id=project_id or None)
                self._reply_json(http_st, payload)
                return
            payload = PSMS_ADAPTER.get_progress_snapshot(norm_region, task_id=task_id or None, project_id=project_id or None)
            self._reply_json(200, payload)
            return

        if path == "/api/v1/auth/me":
            ck = http.cookies.SimpleCookie()
            try: ck.load(self.headers.get("Cookie", ""))
            except Exception: pass
            sess = None
            if "DTS_SESSION" in ck:
                u = _verify_dts_session(ck["DTS_SESSION"].value)
                if u:
                    sess = {"user": u}
            if not sess:
                self._reply_json(401, {"code": 40101, "message": "未登录或登录已过期"})
            else:
                u = sess["user"]
                self._reply_json(200, {"code": 0, "data": {"username": u.get("username"), "subject": u.get("subject"), "localSubject": u.get("localSubject")}})
            return
        if path == "/api/v1/auth/sso/health":
            self._reply_json(200, {"code": 0, "audience": "dts", "configured": bool(DTS_SSO_SERVICE_TOKEN)})
            return
        if path == "/api/v1/dts/runtime-config":
            eff_pid = (project_id or "").strip()
            eff_rid = (qs.get("regionId") or qs.get("region_id") or [""])[0].strip()
            force_ref = (qs.get("refresh") or ["0"])[0].strip().lower() in ("1", "true", "yes")
            if (eff_pid and not _SCOPE_ID_RE.match(eff_pid)) or (eff_rid and not _SCOPE_ID_RE.match(eff_rid)):
                self._reply_json(400, {"ok": False, "code": "INVALID_SCOPE_PARAM", "message": "projectId 或 regionId 参数格式非法"})
                return
            cfg_res = RUNTIME_CONFIG_SERVICE.get_runtime_config(
                project_id=eff_pid,
                region_id=eff_rid,
                force_refresh=force_ref,
            )
            self._reply_json(200, cfg_res)
            return

        if path in (
            "/health",
            "/api/v1/dts/health",
            "/api/v1/dts/devices",
            "/api/v1/dts/alerts",
            "/api/v1/dts/tasks",
            "/api/v1/dts/storage",
            "/api/v1/dts/safety",
            "/api/v1/dts/overview",
            "/api/v1/dts/public-inbox/status",
        ):
            clean_pid = (project_id or "").strip()
            clean_rid = (region_id or "").strip()
            if (clean_pid and not _SCOPE_ID_RE.match(clean_pid)) or (clean_rid and not _SCOPE_ID_RE.match(clean_rid)):
                self._reply_json(400, {"ok": False, "code": "INVALID_SCOPE_PARAM", "message": "projectId 或 regionId 参数格式非法"})
                return

        if path in ("/health", "/api/v1/dts/health"):
            snap = AGGREGATOR.build_snapshot(region_id, project_id=project_id)
            self._reply_json(200, {
                "ok": True,
                "readOnly": True,
                "service": "project-b-unified-dts-readonly",
                "projectId": snap["projectId"],
                "projectIsolated": snap["projectIsolated"],
                "regionId": snap["regionId"],
                "uptimeSec": round(time.time() - START_TS, 1),
                "inboxEventCount": snap["inboxEventCount"],
                "lastCommittedMs": snap["lastCommittedMs"],
                "upstreams": snap["upstreams"],
                "psmsAdapter": PSMS_ADAPTER.get_health_summary(),
            })
            return
        if path == "/api/v1/dts/devices":
            snap = AGGREGATOR.build_snapshot(region_id, project_id=project_id)
            self._reply_json(200, snap["devicesResponse"])
            return
        if path == "/api/v1/dts/alerts":
            snap = AGGREGATOR.build_snapshot(region_id, project_id=project_id)
            self._reply_json(200, snap["alertsResponse"])
            return
        if path == "/api/v1/dts/tasks":
            snap = AGGREGATOR.build_snapshot(region_id, project_id=project_id)
            self._reply_json(200, snap["tasksResponse"])
            return
        if path == "/api/v1/dts/storage":
            snap = AGGREGATOR.build_snapshot(region_id, project_id=project_id)
            resp = dict(snap["storageResponse"])
            if (qs.get("includeReserved") or ["0"])[0] in ("1", "true", "TRUE"):
                resp["allItemsWithReserved"] = list(resp["items"]) + list(resp["reservedPhase2Silos"])
            self._reply_json(200, resp)
            return
        if path == "/api/v1/dts/safety":
            snap = AGGREGATOR.build_snapshot(region_id, project_id=project_id)
            self._reply_json(200, snap["safetyResponse"])
            return
        if path == "/api/v1/dts/overview":
            snap = AGGREGATOR.build_snapshot(region_id, project_id=project_id)
            self._reply_json(200, {
                "generatedAt": snap["generatedAt"],
                "projectId": snap["projectId"],
                "projectIsolated": snap["projectIsolated"],
                "regionId": snap["regionId"],
                "regionIsolated": True,
                "region_note": snap["regionNote"],
                "readonlyBoundary": snap["readonlyBoundary"],
                "devicesCount": len(snap["devicesResponse"]["items"]),
                "alertsCount": len(snap["alertsResponse"]["items"]),
                "tasksCount": len(snap["tasksResponse"]["items"]),
                "storageCount": len(snap["storageResponse"]["items"]),
                "reservedPhase2SilosCount": snap["storageResponse"]["reservedPhase2Count"],
                "fencesCount": len(snap["safetyResponse"]["fences"]),
                "camerasCount": len(snap["safetyResponse"]["cameras"]),
                "inboxEventCount": snap["inboxEventCount"],
                "inbox_events_count": snap["inboxEventCount"],
                "lastCommittedMs": snap["lastCommittedMs"],
                "publicDeviceCount": snap["publicDeviceCount"],
                "upstreams": snap["upstreams"],
                "upstream": snap["upstreams"],
                "tasks": snap["tasksResponse"]["items"],
                "storage": snap["storageResponse"]["items"],
                "safety": snap["safetyResponse"],
                "psmsAdapter": PSMS_ADAPTER.get_health_summary(),
            })
            return
        if path == "/api/v1/dts/public-inbox/status":
            snap = AGGREGATOR.build_snapshot(region_id, project_id=project_id)
            self._reply_json(200, snap["inboxStatusResponse"])
            return

        # ---------------- TaskID 三维纯动画回放只读接口（契约二 4.1）----------------
        # 仅允许 GET/HEAD（do_PUT/do_PATCH/do_DELETE/do_POST 非认证白名单一律 405）；
        # 显式校验 Cookie 中的 DTS_SESSION（调用 _verify_dts_session 验签，绝不只查头存在性）。
        if path in (
            "/api/v1/dts/replay/tasks",
            "/api/v1/dts/replay/telemetry",
        ) or (
            path.startswith("/api/v1/dts/replay/tasks/") and path.endswith("/timeline")
        ):
            ck = http.cookies.SimpleCookie()
            try:
                ck.load(self.headers.get("Cookie", ""))
            except Exception:
                ck = http.cookies.SimpleCookie()
            sess_user = None
            if "DTS_SESSION" in ck:
                sess_user = _verify_dts_session(ck["DTS_SESSION"].value)
            if not sess_user:
                self._reply_json(401, {"ok": False, "code": 40101, "message": "未登录或 DTS_SESSION 会话已过期"})
                return

            eff_pid = (project_id or "").strip()
            eff_rid = (qs.get("regionId") or qs.get("region_id") or [""])[0].strip()

            if path == "/api/v1/dts/replay/telemetry":
                act = (qs.get("action") or [""])[0]
                tid = (qs.get("taskId") or [""])[0]
                detail = (qs.get("detail") or [""])[0]
                queued = REPLAY_SERVICE.record_ui_event(
                    username=str(sess_user.get("username") or ""),
                    action=act,
                    task_id=tid,
                    project_id=eff_pid,
                    region_id=eff_rid,
                    detail=detail,
                )
                if not queued:
                    self._reply_json(400, {"ok": False, "code": "INVALID_TELEMETRY_ACTION", "message": "不支持的回放操作类型或参数无效"})
                    return
                self._reply_json(200, {"ok": True, "queued": True})
                return

            if path == "/api/v1/dts/replay/tasks":
                kw = (qs.get("keyword") or [""])[0]
                try:
                    lim = int((qs.get("limit") or ["50"])[0])
                except Exception:
                    lim = 50
                res = REPLAY_SERVICE.list_tasks(project_id=eff_pid, region_id=eff_rid, keyword=kw, limit=lim)
                self._reply_json(200, res)
                return

            raw_tid = path[len("/api/v1/dts/replay/tasks/"):-len("/timeline")]
            tid = urllib.parse.unquote(raw_tid)
            st_code, body = REPLAY_SERVICE.get_timeline(tid, project_id=eff_pid, region_id=eff_rid)
            self._reply_json(st_code, body)
            return

        # ---------------- 路径段短期 HMAC 租约只读 MP4 切片网关（跨子域 <video> 免 Cookie HTTP 206 秒开）----------------
        if path.startswith("/api/v1/dts/video/media/lease/"):
            rest = path[len("/api/v1/dts/video/media/lease/"):].strip("/")
            parts = rest.split("/", 1)
            if len(parts) != 2 or not parts[0] or not parts[1]:
                self._reply_json(401, {"ok": False, "code": "INVALID_VIDEO_LEASE", "message": "视频回放租约路径格式无效"})
                return
            lease_id = urllib.parse.unquote(parts[0]).strip()
            raw_cam = urllib.parse.unquote(parts[1]).strip("/")
            clip_id_q = (qs.get("clipId") or [""])[0]
            active_lease_secret = getattr(VIDEO_SERVICE, "lease_secret", "") or DTS_VIDEO_LEASE_SECRET
            v_st, v_code, v_msg = verify_media_lease_id(active_lease_secret, lease_id, raw_cam, clip_id_q)
            if v_st != 200:
                self._reply_json(v_st, {"ok": False, "code": v_code, "message": v_msg})
                return
            st_code, file_path, err_msg = VIDEO_SERVICE.resolve_clip_file(raw_cam, clip_id_q)
            if st_code != 200 or not file_path:
                self._reply_json(st_code, {"ok": False, "code": "CLIP_ACCESS_DENIED" if st_code == 403 else "CLIP_NOT_FOUND", "message": err_msg or "切片不可访问"})
                return
            self._serve_mp4_range(file_path)
            return

        # ---------------- 只读 MP4 切片 HTTP Range (206) 媒体网关（方案 A，兼容 SCS buildGatewayPlaybackUrl）----------------
        if path.startswith("/api/v1/dts/video/media/playback/"):
            if not self._has_valid_video_access():
                self._reply_json(401, {"ok": False, "code": 40101, "message": "未登录或 DTS_SESSION 会话已过期"})
                return
            raw_cam = urllib.parse.unquote(path[len("/api/v1/dts/video/media/playback/"):]).strip("/")
            clip_id_q = (qs.get("clipId") or [""])[0]
            st_code, file_path, err_msg = VIDEO_SERVICE.resolve_clip_file(raw_cam, clip_id_q)
            if st_code != 200 or not file_path:
                self._reply_json(st_code, {"ok": False, "code": "CLIP_ACCESS_DENIED" if st_code == 403 else "CLIP_NOT_FOUND", "message": err_msg or "切片不可访问"})
                return
            self._serve_mp4_range(file_path)
            return

        # ---------------- 多路视频监控公共只读接口（SYS-E-12 / 契约三）----------------
        if path in (
            "/api/v1/dts/video/cameras",
            "/api/v1/dts/video/live-url",
            "/api/v1/dts/video/recordings",
            "/api/v1/dts/video/playback-url",
            "/api/v1/dts/video/config",
        ):
            if not self._has_valid_video_access():
                self._reply_json(401, {"ok": False, "code": 40101, "message": "未登录或 DTS_SESSION 会话已过期"})
                return

            eff_pid = (project_id or "").strip()
            eff_rid = (qs.get("regionId") or qs.get("region_id") or [region_id or "SHEN_TIE"])[0].strip()
            sys_code = (qs.get("systemCode") or qs.get("system_code") or ["DTS"])[0].strip()

            if path == "/api/v1/dts/video/config":
                cfg = VIDEO_SERVICE.get_video_config(project_id=eff_pid, region_id=eff_rid)
                self._reply_json(200, {"ok": True, "videoConfig": cfg})
                return

            snap = AGGREGATOR.build_snapshot(eff_rid, project_id=eff_pid)
            cams = (snap.get("safetyResponse") or {}).get("cameras") or []

            if path == "/api/v1/dts/video/cameras":
                area = (qs.get("areaCode") or qs.get("area_code") or [""])[0]
                dev = (qs.get("deviceCode") or qs.get("device_code") or [""])[0]
                res = VIDEO_SERVICE.list_cameras(cams, system_code=sys_code, project_id=eff_pid, region_id=eff_rid, area_code=area, device_code=dev)
                self._reply_json(200, res)
                return

            cam_code = (qs.get("cameraCode") or qs.get("cameraId") or [""])[0]
            task_id_q = (qs.get("taskId") or [""])[0]

            if path == "/api/v1/dts/video/live-url":
                prof = (qs.get("profile") or [""])[0]
                proto = (qs.get("protocol") or [""])[0]
                st_code, body = VIDEO_SERVICE.get_live_url(
                    cams, system_code=sys_code, camera_code=cam_code, profile=prof, protocol=proto,
                    task_id=task_id_q, project_id=eff_pid, region_id=eff_rid,
                )
                self._reply_json(st_code, body)
                return

            st_q = (qs.get("startTime") or [""])[0]
            et_q = (qs.get("endTime") or [""])[0]
            if path == "/api/v1/dts/video/recordings":
                stype = (qs.get("streamType") or ["ALL"])[0]
                st_code, body = VIDEO_SERVICE.search_recordings(
                    cams, system_code=sys_code, camera_code=cam_code, start_time=st_q, end_time=et_q,
                    stream_type=stype, project_id=eff_pid, region_id=eff_rid,
                )
                self._reply_json(st_code, body)
                return

            clip_q = (qs.get("clipId") or [""])[0]
            target_q = (qs.get("targetTime") or [""])[0]
            pre_raw = (qs.get("preSec") or [""])[0]
            post_raw = (qs.get("postSec") or [""])[0]
            pre_val = int(pre_raw) if pre_raw.isdigit() else None
            post_val = int(post_raw) if post_raw.isdigit() else None
            st_code, body = VIDEO_SERVICE.get_playback_url(
                cams, system_code=sys_code, camera_code=cam_code, start_time=st_q, end_time=et_q,
                target_time=target_q, clip_id=clip_q, task_id=task_id_q,
                pre_sec=pre_val, post_sec=post_val, project_id=eff_pid, region_id=eff_rid,
            )
            self._reply_json(st_code, body)
            return

        self._reply_json(404, {"code": "NOT_FOUND", "message": f"Unknown DTS endpoint: {path}"})


class ThreadingDtsServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    AGGREGATOR.start_background_refresher()
    httpd = ThreadingDtsServer((BIND_HOST, BIND_PORT), DtsReadonlyHandler)
    print(f"DTS Readonly Server listening on http://{BIND_HOST}:{BIND_PORT}", flush=True)

    def stop_handler(signum, _frame):
        print(f"Stopping DTS Readonly Server on signal {signum}", flush=True)
        threading.Thread(target=httpd.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, stop_handler)
    signal.signal(signal.SIGINT, stop_handler)
    try:
        httpd.serve_forever()
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()
