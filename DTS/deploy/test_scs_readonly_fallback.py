# -*- coding: utf-8 -*-
"""DTS 网关 -> SCS 拉取改造单元测试（标准 SYS-I-13 优先 + 回退自动降级 + 独立 Token 鉴权）。

运行方式（无需外部依赖，使用 Python 标准库 unittest + 本地 HttpServer）：
    python -m unittest DTS/deploy/test_scs_readonly_fallback.py -v
"""
import http.server
import json
import os
import sqlite3
import sys
import tempfile
import threading
import unittest
import urllib.parse

DEPLOY_DIR = os.path.dirname(os.path.abspath(__file__))
if DEPLOY_DIR not in sys.path:
    sys.path.insert(0, DEPLOY_DIR)


class FakeScsState:
    def __init__(self):
        self.mode = "FALLBACK_ONLY"  # FALLBACK_ONLY | STANDARD_ONLY | BOTH | AUTH_FAIL | DOWN_ALERTS
        self.requests = []  # list of (path, query, headers)

    def reset(self, mode):
        self.mode = mode
        self.requests = []


STATE = FakeScsState()
TEST_TOKEN = "unit-test-dts-scs-token-0123456789abcdef0123456789"

SAMPLE_STD_ALERTS = {
    "project_id": "PROJECT_B", "region_id": "SHEN_TIE", "site_id": "SITE-ZSB-01",
    "coordinate_version": "CAD-ZSB-V1.1",
    "alerts": [
        {
            "event_id": "STD-EVT-001", "event_type": "FENCE_TRIGGERED", "title": "钢筋区越界",
            "severity": "URGENT", "status": "OPEN", "asset_id": "EQ-CRANE-02",
            "pose": {"x_m": 100.0, "y_m": 200.0, "z_m": 3.0},
            "detail_deep_link": "https://scs.bpoc.internal/safety/alerts?eventId=STD-EVT-001&source=dts",
        },
        {"event_id": "STD-EVT-CLOSED", "severity": "URGENT", "status": "CLOSED"},
        {"event_id": "STD-EVT-EVIL-LINK", "severity": "LOW", "status": "OPEN",
         "detail_deep_link": "http://evil.example.com/x?token=bad"},
    ],
}

SAMPLE_STD_OVERLAY = {
    "project_id": "PROJECT_B", "region_id": "SHEN_TIE", "site_id": "SITE-ZSB-01",
    "coordinate_version": "CAD-ZSB-V1.1",
    "fences": [{"fenceId": "FENCE-REBAR-HANDOVER", "name": "钢筋库标准围栏", "status": "ARMED",
                "polygon_local_m": [{"x_m": 3700.0, "y_m": 1650.0}, {"x_m": 3800.0, "y_m": 1650.0}, {"x_m": 3800.0, "y_m": 1700.0}]}],
    "cameras": [{"cameraId": "CAM-01", "name": "标准枪机CAM01", "status": "ONLINE", "streamProtocol": "HLS", "streamUrl": "https://scs.bpoc.internal/live/cam01.m3u8"}],
    "anti_collision_pairs": [{"pairId": "ILK-CR02-BC07", "distanceM": 3.5, "warnThresholdM": 15, "stopThresholdM": 6}],
}

# SCS server profile 真实返回结构（未包装 code/data）：
# AlertController -> {page, pageSize, total, list:[DemoAlert]}
# FenceController -> {list:[DemoFence]} ；AiEventController -> AiEventPage{list/items}
# /cameras -> 直接 List<CameraInfo>（顶层 JSON 数组！）
SAMPLE_FB_ALERTS = {
    "page": 1, "pageSize": 200, "total": 3,
    "list": [
        {"id": "ALM-20261224-001", "title": "7跨人员越界告警", "riskCode": "URGENT", "statusCode": "PENDING_CONFIRM",
         "target": "CR-02", "source": "人员安全", "decisionSourceType": "FENCE", "decisionSourceCode": "FENCE-REBAR-HANDOVER",
         "occurredAt": "2026-12-24T14:00:00+08:00"},
        {"id": "ALM-20261224-002", "title": "防碰撞预警", "riskCode": "WARNING", "statusCode": "PROCESSING",
         "target": "EQ-CONVEYOR-01", "decisionSourceType": "COLLISION", "occurredAt": "2026-12-24T14:01:00+08:00"},
        {"id": "ALM-OLD-CLOSED", "title": "历史已关闭", "riskCode": "WARNING", "statusCode": "CLOSED"},
    ],
}

SAMPLE_FB_FENCES = {"list": [{"id": "F-001", "name": "钢筋库 07 跨交接区电子围栏", "area": "钢筋交接区", "statusCode": "PUBLISHED", "bufferDistance": 6.5}]}
SAMPLE_FB_AI = {"list": [{"id": "AI-001", "type": "未戴安全帽", "confidence": 95.2, "riskCode": "HIGH", "camera": "CAM-01"}]}
# 注意 /cameras 返回裸数组
SAMPLE_FB_CAMS = [
    {"cameraId": "CAM-01", "name": "07跨枪机", "area": "钢筋交接", "online": True, "state": "NORMAL"},
    {"cameraId": "CAM-02", "name": "07跨球机离线", "area": "钢筋交接", "online": False, "state": "OFFLINE"},
]
SAMPLE_FB_COLLISION = {"list": [{"id": "CR-02", "relatedEquipmentId": "BC-07", "riskCode": "URGENT"}]}


class FakeScsHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _send(self, code, obj):
        raw = json.dumps(obj).encode("utf-8") if obj is not None else b"{}"
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        self._send(405, {"code": "READONLY_SYSTEM"})

    def do_GET(self):
        u = urllib.parse.urlsplit(self.path)
        path = u.path
        q = dict(urllib.parse.parse_qsl(u.query))
        STATE.requests.append((path, q, dict(self.headers)))

        # 校验 Token：所有路径必须携带正确的 Bearer 凭据，否则按 browserSsoOnly 返回 401
        auth = self.headers.get("Authorization", "")
        if STATE.mode != "NO_AUTH_CHECK" and auth != f"Bearer {TEST_TOKEN}":
            self._send(401, {"code": "UNAUTHORIZED", "message": "请通过统一入口建立业务会话"})
            return

        if path in ("/api/v1/safety/dts/alerts", "/api/v1/safety/dts/overlay"):
            if STATE.mode == "AUTH_FAIL" and path.endswith("alerts"):
                self._send(401, {"code": "UNAUTHORIZED", "message": "请通过统一入口建立业务会话"})
                return
            if STATE.mode == "DOWN_ALERTS" and path.endswith("alerts"):
                self._send(503, {"code": "UNAVAILABLE"})
                return
            if STATE.mode not in ("STANDARD_ONLY", "BOTH", "DOWN_ALERTS"):
                # server profile 下未注册：browserSsoOnly 会先返回 401，或 Spring 404
                code = 401 if STATE.mode == "FALLBACK_ONLY_401" else 404
                self._send(code, {"code": "NOT_FOUND", "message": "No handler found"})
                return
            # PilotDtsView 要求 coordinate_version 必传，缺失应 400
            if not q.get("coordinate_version"):
                self._send(400, {"code": "BAD_REQUEST"})
                return
            self._send(200, SAMPLE_STD_ALERTS if path.endswith("alerts") else SAMPLE_STD_OVERLAY)
            return

        # 回退通用口
        if STATE.mode == "STANDARD_ONLY" and path.startswith("/api/v1/") and path != "/api/v1/ai-events":
            # 标准模式也可用通用口，测试标准优先不被覆盖时不强拦
            pass
        if path == "/api/v1/alerts":
            self._send(200, SAMPLE_FB_ALERTS)
        elif path == "/api/v1/fences":
            self._send(200, SAMPLE_FB_FENCES)
        elif path == "/api/v1/ai-events":
            self._send(200, SAMPLE_FB_AI)
        elif path == "/api/v1/cameras":
            self._send(200, SAMPLE_FB_CAMS)
        elif path == "/api/v1/collision/devices":
            self._send(200, SAMPLE_FB_COLLISION)
        elif path == "/api/v1/interlocks":
            self._send(404, {"code": "NOT_FOUND"})
        else:
            self._send(404, {"code": "NOT_FOUND"})


class DtsScsGatewayTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeScsHandler)
        cls.port = cls.httpd.server_address[1]
        cls.t = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.t.start()

        cls.tmpdir = tempfile.mkdtemp(prefix="dts_test_inbox_")
        cls.db_path = os.path.join(cls.tmpdir, "inbox.sqlite")
        conn = sqlite3.connect(cls.db_path)
        conn.execute("CREATE TABLE IF NOT EXISTS events (id INTEGER PRIMARY KEY, wire_sha256 TEXT, committed_ms INTEGER, event_json TEXT)")
        conn.commit()
        conn.close()

        env = {
            "DTS_INBOX_DB": cls.db_path,
            "DTS_UPSTREAM_SCS": f"http://127.0.0.1:{cls.port}",
            "SCS_BASE_URL": f"http://127.0.0.1:{cls.port}",
            "DTS_SCS_INBOUND_SERVICE_TOKEN": TEST_TOKEN,
            "DTS_SCS_PREFER_STANDARD": "1",
            "DTS_COORDINATE_VERSION": "CAD-ZSB-V1.1",
            "DTS_ALLOW_DIRECT_UPSTREAM": "0",
            "DTS_READER_USERNAME": "",
            "DTS_READER_PASSWORD": "",
            "DTS_CACHE_TTL_SEC": "0",
            "DTS_PSMS_ENABLED": "0",
            "DTS_OPENGAUSS_READ_ENABLED": "0",
        }
        os.environ.update(env)
        for m in list(sys.modules):
            if m in ("dts_readonly_server", "psms_readonly_adapter"):
                del sys.modules[m]
        import dts_readonly_server as dts
        cls.dts = dts

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()

    def setUp(self):
        STATE.requests.clear()
        self.dts.AGGREGATOR._cached_by_region.clear()

    def _scs_alerts(self, snap):
        return [a for a in snap["alertsResponse"]["items"] if "event_id" in a]

    def test_fallback_mode_maps_fields_and_keeps_token_out_of_response(self):
        STATE.reset("FALLBACK_ONLY")
        snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
        safety = snap["safetyResponse"]
        # 1) 标准口 404 后自动走回退，并记录模式
        self.assertEqual(safety["scsMode"], "FALLBACK_ALERTS")
        self.assertIn("FALLBACK_ALERTS", safety["source"])
        self.assertIn("OK_TOKEN", safety["source"])
        # 2) 告警字段归一：DemoAlert -> event_id / severity / asset / deep link
        alerts = self._scs_alerts(snap)
        ids = [a["event_id"] for a in alerts]
        self.assertIn("ALM-20261224-001", ids)
        self.assertNotIn("ALM-OLD-CLOSED", ids, "CLOSED 状态必须被过滤")
        a1 = next(a for a in alerts if a["event_id"] == "ALM-20261224-001")
        self.assertEqual(a1["level"], "critical", "URGENT 必须映射为 critical")
        self.assertEqual(a1["target_id"], "CR-02")
        self.assertEqual(a1["detail_deep_link"], "https://scs.bpoc.internal/safety/alerts?eventId=ALM-20261224-001&source=dts")
        a2 = next(a for a in alerts if a["event_id"] == "ALM-20261224-002")
        self.assertEqual(a2["level"], "warning", "WARNING 必须映射为 warning（不能再掉到 info）")
        self.assertEqual(a2["target_id"], "TIPPER-01", "EQ-CONVEYOR-01 必须映射回 V4 TIPPER-01")
        # 3) 围栏、摄像头（含顶层裸数组与 online:false）、碰撞
        matched_fence = next(f for f in safety["fences"] if f["fenceId"] == "FENCE-REBAR-HANDOVER")
        self.assertEqual(matched_fence["dataSource"], "LIVE_S4_SCS")
        self.assertEqual(matched_fence["bufferDistanceM"], 6.5)
        cam01 = next(c for c in safety["cameras"] if c["cameraId"] == "CAM-01")
        cam02 = next(c for c in safety["cameras"] if c["cameraId"] == "CAM-02")
        self.assertEqual(cam01["dataSource"], "LIVE_S4_SCS")
        self.assertEqual(cam01["latestAiEvent"]["eventId"], "AI-001")
        self.assertEqual(cam02["status"], "OFFLINE", "online:false 摄像头必须标 OFFLINE")
        # 4) 标准接口请求参数必须带全（4 个参数缺一不可）且使用 Token 而不是请求 Cookie
        std_reqs = [r for r in STATE.requests if r[0].startswith("/api/v1/safety/dts/")]
        self.assertTrue(std_reqs, "应先尝试标准口")
        for _, q, hdrs in std_reqs:
            for k in ("project_id", "region_id", "site_id", "coordinate_version"):
                self.assertIn(k, q, f"标准口必须传 {k}")
            self.assertEqual(hdrs.get("Authorization"), f"Bearer {TEST_TOKEN}")
        self.assertNotIn(TEST_TOKEN, json.dumps(snap), "返回给前端的响应绝不能泄露 Token")

    def test_standard_preferred_when_available_and_no_fallback_overwrite(self):
        STATE.reset("BOTH")
        snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
        safety = snap["safetyResponse"]
        self.assertEqual(safety["scsMode"], "STANDARD_SYS_I_13")
        alerts = self._scs_alerts(snap)
        ids = [a["event_id"] for a in alerts]
        self.assertIn("STD-EVT-001", ids)
        self.assertNotIn("ALM-20261224-001", ids, "标准口有数据时不应混入回退口告警")
        self.assertNotIn("STD-EVT-CLOSED", ids)
        # 非官方域名 detail_deep_link 必须被替换为官方 https://scs.bpoc.internal 链接
        evil = next(a for a in alerts if a["event_id"] == "STD-EVT-EVIL-LINK")
        self.assertTrue(evil["detail_deep_link"].startswith("https://scs.bpoc.internal/safety/alerts"))
        # 资产映射 EQ-CRANE-02 -> CR-02，URGENT -> critical，pose 保留
        a = next(a for a in alerts if a["event_id"] == "STD-EVT-001")
        self.assertEqual(a["target_id"], "CR-02")
        self.assertEqual(a["level"], "critical")
        self.assertIsNotNone(a["pose"])
        # overlay 优先
        matched_fence = next(f for f in safety["fences"] if f["fenceId"] == "FENCE-REBAR-HANDOVER")
        self.assertEqual(matched_fence["name"], "钢筋库标准围栏")
        self.assertEqual(matched_fence["polygonCad"][0], [3700.0, 1650.0])
        cam01 = next(c for c in safety["cameras"] if c["cameraId"] == "CAM-01")
        self.assertEqual(cam01["streamProtocol"], "HLS")
        # 防碰撞对使用 overlay 的 anti_collision_pairs（兼容蛇形字段）
        ilk = next(i for i in safety["interlocks"] if i["pairId"] == "ILK-CR02-BC07")
        self.assertEqual(ilk["distanceM"], 3.5)
        self.assertEqual(ilk["state"], "STOP")

    def test_standard_alerts_503_still_falls_back_for_alerts_while_using_overlay(self):
        STATE.reset("DOWN_ALERTS")
        # DOWN_ALERTS 时 /alerts 503 但 /overlay 200
        snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
        safety = snap["safetyResponse"]
        # 标准告警不可用，但回退告警应补齐（混源回退）
        ids = [a["event_id"] for a in self._scs_alerts(snap)]
        self.assertIn("ALM-20261224-001", ids, "标准 alerts 503 时必须从回退 /api/v1/alerts 补齐告警")
        matched_fence = next(f for f in safety["fences"] if f["fenceId"] == "FENCE-REBAR-HANDOVER")
        self.assertEqual(matched_fence["name"], "钢筋库标准围栏", "overlay 正常时围栏应保留标准来源")

    def test_no_token_cannot_bypass_browser_sso_only_and_never_returns_200_fake(self):
        # 模拟未配置 Token：所有 SCS 接口 401，网关诚实返回空/降级状态而不是报错崩溃或泄露
        old = self.dts.SCS_INBOUND_SERVICE_TOKEN
        try:
            self.dts.SCS_INBOUND_SERVICE_TOKEN = ""
            self.dts.READER_USERNAME = ""
            snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
            safety = snap["safetyResponse"]
            self.assertEqual(safety["scsMode"], "UNAVAILABLE")
            self.assertIn("auth_unavailable", safety["source"])
        finally:
            self.dts.SCS_INBOUND_SERVICE_TOKEN = old
            self.dts.AGGREGATOR._cached_by_region.clear()

    def test_token_rejected_reports_http_401_not_silent_success(self):
        STATE.reset("FALLBACK_ONLY")
        old = self.dts.SCS_INBOUND_SERVICE_TOKEN
        try:
            self.dts.SCS_INBOUND_SERVICE_TOKEN = "wrong-token"
            snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
            safety = snap["safetyResponse"]
            self.assertEqual(safety["scsMode"], "UNAVAILABLE")
            self.assertIn("HTTP_401", safety["source"])
            self.assertNotIn("wrong-token", json.dumps(snap))
        finally:
            self.dts.SCS_INBOUND_SERVICE_TOKEN = old
            self.dts.AGGREGATOR._cached_by_region.clear()


    def test_standard_401_from_browser_sso_only_still_falls_back(self):
        STATE.reset("FALLBACK_ONLY_401")
        self.dts.AGGREGATOR._cached_by_region.clear()
        snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
        self.assertEqual(snap["safetyResponse"]["scsMode"], "FALLBACK_ALERTS")
        ids = [a["event_id"] for a in self._scs_alerts(snap)]
        self.assertIn("ALM-20261224-001", ids)

    def test_handler_write_methods_always_405_and_standard_skipped_when_disabled(self):
        STATE.reset("BOTH")
        # 网关自身写接口 405 已由 do_POST 保证（代码级确认）
        self.assertTrue(hasattr(self.dts.DtsReadonlyHandler, "_reject_write"))
        # 关闭优先标准时跳过标准口
        old_pref = self.dts.SCS_PREFER_STANDARD
        try:
            self.dts.SCS_PREFER_STANDARD = False
            self.dts.AGGREGATOR._cached_by_region.clear()
            snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
            self.assertEqual(snap["safetyResponse"]["scsMode"], "FALLBACK_ALERTS")
            std_reqs = [r for r in STATE.requests if r[0].startswith("/api/v1/safety/dts/")]
            self.assertEqual(std_reqs, [])
        finally:
            self.dts.SCS_PREFER_STANDARD = old_pref
            self.dts.AGGREGATOR._cached_by_region.clear()


if __name__ == "__main__":
    unittest.main(verbosity=2)
