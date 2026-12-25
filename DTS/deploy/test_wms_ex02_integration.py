# -*- coding: utf-8 -*-
"""DTS 网关 -> WMS-EX02 机器 Token 通道与回退单测（无外部依赖）。"""
import http.server
import json
import os
import sys
import tempfile
import threading
import unittest

DEPLOY_DIR = os.path.dirname(os.path.abspath(__file__))
if DEPLOY_DIR not in sys.path:
    sys.path.insert(0, DEPLOY_DIR)

WMS_TOK = "unit-wms-ex02-token-012345678901234567890123456789"
STATE = {"ex02_ready": True, "requests": []}


class FakeWmsHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, obj):
        raw = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        STATE["requests"].append((self.path, dict(self.headers)))
        path = self.path.split("?")[0]
        if path == "/api/v1/integrations/dts/inventory-balances":
            auth = self.headers.get("Authorization", "")
            if not STATE["ex02_ready"] or auth != f"Bearer {WMS_TOK}":
                self._send(401, {"code": "AUTH_UNAUTHENTICATED", "message": "请先登录"})
                return
            self._send(200, {
                "projectId": "PROJECT_B", "regionId": "SHEN_TIE",
                "items": [
                    {"locationCode": "SILO-01", "availableTon": 1234.5, "batchNo": "LOT-C1", "materialName": "散装水泥", "capacityTon": 3000, "physicalLevelM": None},
                    {"locationCode": "A05", "availableTon": 876.0, "batchNo": "LOT-F5", "materialName": "粉煤灰"},
                    {"locationCode": "REBAR-BAY-03", "availableTon": 42.0, "materialName": "盘螺"},
                ],
            })
            return
        # legacy endpoints require SSO cookie (not provided)
        self._send(401, {"code": "AUTH_UNAUTHENTICATED", "message": "请先登录"})


class DtsWmsEx02Test(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeWmsHandler)
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()
        port = cls.httpd.server_address[1]
        os.environ.update({
            "DTS_UPSTREAM_WMS": f"http://127.0.0.1:{port}",
            "WMS_BASE_URL": f"http://127.0.0.1:{port}",
            "DTS_UPSTREAM_SCS": f"http://127.0.0.1:{port}",
            "DTS_SCS_INBOUND_SERVICE_TOKEN": "",
            "WMS_DTS_READONLY_TOKEN": WMS_TOK,
            "DTS_WMS_PREFER_EX02": "1",
            "DTS_INBOX_DB": "/nonexistent/inbox.sqlite",
            "DTS_CACHE_TTL_SEC": "0",
            "DTS_PSMS_ENABLED": "0",
            "DTS_OPENGAUSS_READ_ENABLED": "0",
            "DTS_READER_USERNAME": "",
        })
        for m in ("dts_readonly_server", "psms_readonly_adapter"):
            sys.modules.pop(m, None)
        import dts_readonly_server as dts
        cls.dts = dts

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()

    def setUp(self):
        STATE["requests"].clear()
        self.dts.AGGREGATOR._cached_by_region.clear()

    def test_ex02_token_pulls_real_silo_tons_and_leaks_no_token(self):
        STATE["ex02_ready"] = True
        snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
        st = snap["storageResponse"]
        self.assertIn("OK_WMS_TOKEN", snap["upstreams"]["wms"])
        # find storage items matching SILO-01 (cement) and SILO-09 (A05 flyash)
        items = st["items"]
        s1 = next(i for i in items if i.get("locationCode") == "SILO-01" or i.get("siloCode") == "SILO-01" or i.get("locationId") == "SILO-01")
        self.assertEqual(s1["bookStockTons"], 1234.5)
        self.assertEqual(s1["dataSource"], "LIVE_S2_WMS")
        self.assertIsNone(s1["physicalLevelM"], "无测点时物理料位必须保持 null，绝不从吨数伪造")
        # no cookie needed; token not leaked in snapshot JSON
        self.assertNotIn(WMS_TOK, json.dumps(snap, ensure_ascii=False))

    def test_ex02_401_when_not_deployed_falls_back_without_breaking_snapshot(self):
        STATE["ex02_ready"] = False
        snap = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE")
        self.assertIn("HTTP_401", snap["upstreams"]["wms"])
        self.assertEqual(snap["storageResponse"]["liveMatchedCount"], 0, "WMS 不可用时绝不能把兜底假数据标为 LIVE_S2_WMS")
        # fallback items marked honestly as FALLBACK_SIM
        for item in snap["storageResponse"]["items"]:
            if item.get("phase") == "PHASE1_ACTIVE":
                self.assertNotEqual(item.get("dataSource"), "LIVE_S2_WMS")
        self.assertNotIn(WMS_TOK, json.dumps(snap, ensure_ascii=False))

    def test_dynamic_project_isolation_never_leaks_project_b_or_coerces_region(self):
        STATE["ex02_ready"] = True
        # 1) 活跃项目 PROJECT_B/SHEN_TIE 正常参数化透传并命中实时库存
        snap_b = self.dts.AGGREGATOR.build_snapshot("SHEN_TIE", project_id="PROJECT_B")
        self.assertEqual(snap_b["projectId"], "PROJECT_B")
        self.assertFalse(snap_b["projectIsolated"])
        self.assertGreater(snap_b["storageResponse"]["liveMatchedCount"], 0)

        # 2) 动态新建项目 PROJECT_D / SITE_D1：不被强改回 SHEN_TIE，不请求 PROJECT_B 上游，不串出 PROJECT_B 任何实时库存/告警
        STATE["requests"].clear()
        snap_d = self.dts.AGGREGATOR.build_snapshot("SITE_D1", project_id="PROJECT_D")
        self.assertEqual(snap_d["projectId"], "PROJECT_D")
        self.assertEqual(snap_d["regionId"], "SITE_D1")
        self.assertTrue(snap_d["projectIsolated"])
        self.assertEqual(snap_d["storageResponse"]["liveMatchedCount"], 0)
        self.assertEqual(snap_d["alertsResponse"]["items"], [])
        self.assertEqual(snap_d["tasksResponse"]["items"], [])
        self.assertEqual(snap_d["inboxEventCount"], 0)
        self.assertEqual(STATE["requests"], [], "非活跃项目隔离视图不应向默认 PROJECT_B 上游拉取数据")
        for item in snap_d["storageResponse"]["items"]:
            self.assertEqual(item.get("dataSource"), "PROJECT_ISOLATED")
            self.assertEqual(item.get("bookStockTons"), 0.0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
