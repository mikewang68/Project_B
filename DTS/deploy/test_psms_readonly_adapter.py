#!/usr/bin/env python3
"""
DTS ↔ S1 (PSMS) 只读适配器自动化契约与全场景集成测试（可重复离线执行）。

运行命令：
  python -m unittest discover -s deploy -p "test_psms_readonly_adapter.py" -v
"""
import copy
import http.server
import json
import os
import socketserver
import sys
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request

DEPLOY_DIR = os.path.dirname(os.path.abspath(__file__))
if DEPLOY_DIR not in sys.path:
    sys.path.insert(0, DEPLOY_DIR)

import dts_readonly_server as dts_srv
from psms_readonly_adapter import PsmsAdapterConfig, PsmsReadonlyAdapter


TEST_READ_TOKEN = "TEST-ONLY-EPHEMERAL-TOKEN-9f8e7d"


class MockPsmsState:
    def __init__(self):
        self.lock = threading.Lock()
        self.expected_token = TEST_READ_TOKEN
        self.plans_rev = 62
        self.execs_rev = 62
        self.plans = []
        self.executions = []
        self.delay_sec = 0.0
        self.mismatch_countdown = 0
        self.received_requests = []

    def revision_sync(self, rev, plans, execs):
        with self.lock:
            self.plans_rev = rev
            self.execs_rev = rev
            self.plans = plans
            self.executions = execs

    def reset_default(self):
        with self.lock:
            self.expected_token = TEST_READ_TOKEN
            self.plans_rev = 62
            self.execs_rev = 62
            self.delay_sec = 0.0
            self.mismatch_countdown = 0
            self.received_requests.clear()
            self.plans = [
                {
                    "taskId": "TL-GY000102",
                    "planId": "PLN-B",
                    "version": "v1.0",
                    "lineId": "L-02",
                    "route": "货1线->卸料棚->SILO-01",
                    "cargo": "散装水泥",
                    "spec": "P·O 42.5",
                    "plannedQty": 60,
                    "unit": "吨",
                    "area": "散料区",
                    "startAt": "2026-12-22T08:00:00+08:00",
                    "endAt": "2026-12-22T12:00:00+08:00",
                },
                {
                    "taskId": "TL-GY000101",
                    "planId": "PLN-A",
                    "version": "v2.3",
                    "lineId": "L-01",
                    "route": "货3线->07跨钢筋库",
                    "cargo": "螺纹钢",
                    "spec": "HRB400E Φ20",
                    "plannedQty": 20,
                    "unit": "捆",
                    "area": "钢材区",
                    "startAt": "2026-12-22T09:00:00+08:00",
                    "endAt": "2026-12-22T11:30:00+08:00",
                },
            ]
            # 故意颠倒顺序，且 execution.version 为数字 16（与 plan.version 字符串不同）
            self.executions = [
                {
                    "taskId": "TL-GY000101",
                    "version": 16,
                    "stage": "结果反馈",
                    "step": 4,
                    "node": "仓储实收",
                    "status": "等待仓储",
                    "progress": 64,
                    "completedQty": 12,
                    "receivedQty": 5,
                    "unit": "捆",
                    "device": "CR-02",
                    "workPosition": "07跨交接区",
                    "location": "钢材库07跨",
                    "track": "货3线",
                    "storage": "REBAR-BAY-07",
                    "waitReason": "等待仓储实收回执，已收 5 捆",
                    "blocked": False,
                    "exceptionId": None,
                    "exception": None,
                    "updatedAt": "2026-12-22T09:20:00+08:00",
                },
                {
                    "taskId": "TL-GY000102",
                    "version": 3,
                    "stage": "装卸作业",
                    "step": 2,
                    "node": "翻箱卸料",
                    "status": "执行中",
                    "progress": None,
                    "completedQty": 20,
                    "receivedQty": None,
                    "unit": "吨",
                    "device": None,
                    "workPosition": None,
                    "location": None,
                    "track": "货1线",
                    "storage": None,
                    "waitReason": None,
                    "blocked": False,
                    "exceptionId": None,
                    "exception": None,
                    "updatedAt": "2026-12-22T09:18:00+08:00",
                },
            ]


class ThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    allow_reuse_address = True
    daemon_threads = True


def make_mock_psms_handler(state: MockPsmsState):
    class MockPsmsHandler(http.server.BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            del fmt, args

        def _send(self, code: int, payload: dict):
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            try:
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
            except (BrokenPipeError, ConnectionAbortedError, ConnectionResetError):
                pass

        def _record_and_reject_write(self):
            with state.lock:
                state.received_requests.append((self.command, self.path, self.headers.get("Authorization", "")))
            self._send(405, {"code": "METHOD_NOT_ALLOWED", "message": "Read-only GET required"})

        def do_POST(self): self._record_and_reject_write()
        def do_PUT(self): self._record_and_reject_write()
        def do_PATCH(self): self._record_and_reject_write()
        def do_DELETE(self): self._record_and_reject_write()

        def do_GET(self):
            parsed = urllib.parse.urlsplit(self.path)
            auth = self.headers.get("Authorization", "")
            with state.lock:
                state.received_requests.append((self.command, self.path, auth))
                expected = state.expected_token
                delay = state.delay_sec

            if delay > 0:
                time.sleep(delay)

            if auth != f"Bearer {expected}":
                self._send(403, {"code": "FORBIDDEN", "message": "Invalid or missing DTS read token"})
                return

            qs = urllib.parse.parse_qs(parsed.query)
            task_filter = (qs.get("taskId") or [""])[0].strip()

            with state.lock:
                if parsed.path == "/api/v1/process/plans":
                    rev = state.plans_rev
                    if state.mismatch_countdown > 0:
                        state.mismatch_countdown -= 1
                        rev = state.execs_rev - 1
                    rows = [r for r in state.plans if (not task_filter or r.get("taskId") == task_filter)]
                    self._send(200, {"revision": rev, "data": rows})
                    return
                if parsed.path == "/api/v1/process/executions":
                    rev = state.execs_rev
                    rows = [r for r in state.executions if (not task_filter or r.get("taskId") == task_filter)]
                    self._send(200, {"revision": rev, "data": rows})
                    return

            self._send(404, {"code": "NOT_FOUND"})

    return MockPsmsHandler


def http_json(url: str, method: str = "GET", body=None, headers=None):
    data = None if body is None else json.dumps(body).encode("utf-8")
    hdrs = {"Accept": "application/json"}
    if body is not None:
        hdrs["Content-Type"] = "application/json"
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=5.0) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, json.loads(raw), raw
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8")
        return err.code, json.loads(raw), raw


class TestPsmsReadonlyAdapter(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.psms_state = MockPsmsState()
        cls.psms_server = ThreadingHTTPServer(("127.0.0.1", 0), make_mock_psms_handler(cls.psms_state))
        cls.psms_port = cls.psms_server.server_address[1]
        cls.psms_thread = threading.Thread(target=cls.psms_server.serve_forever, daemon=True)
        cls.psms_thread.start()

        cls.dts_server = ThreadingHTTPServer(("127.0.0.1", 0), dts_srv.DtsReadonlyHandler)
        cls.dts_port = cls.dts_server.server_address[1]
        cls.dts_thread = threading.Thread(target=cls.dts_server.serve_forever, daemon=True)
        cls.dts_thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.dts_server.shutdown()
        cls.dts_server.server_close()
        cls.psms_server.shutdown()
        cls.psms_server.server_close()

    def setUp(self):
        self.psms_state.reset_default()
        self.cfg = PsmsAdapterConfig(
            enabled=True,
            base_url=f"http://127.0.0.1:{self.psms_port}",
            plans_path="/api/v1/process/plans",
            executions_path="/api/v1/process/executions",
            read_token=TEST_READ_TOKEN,
            timeout_sec=0.8,
            refresh_interval_ms=3000,
            page_base_url="https://psms.bpoc.internal",
            snapshot_max_retries=2,
            project_id="PROJECT_B",
            allowed_regions=("SHEN_TIE", "XIZANG_TIE", "WUHAN_TIE"),
            active_region="SHEN_TIE",
        )
        dts_srv.PSMS_ADAPTER = PsmsReadonlyAdapter(self.cfg)

    def _dts_url(self, path: str) -> str:
        return f"http://127.0.0.1:{self.dts_port}{path}"

    def test_01_bearer_auth_merge_by_taskid_and_zero_token_leak(self):
        st, body, raw = http_json(self._dts_url("/api/v1/dts/process/progress?regionId=SHEN_TIE"))
        self.assertEqual(st, 200)
        self.assertTrue(body["ok"])
        self.assertFalse(body["stale"])
        self.assertEqual(body["revision"], 62)
        self.assertEqual(body["refreshIntervalMs"], 3000)
        self.assertEqual(body["psmsPageBaseUrl"], "https://psms.bpoc.internal")
        self.assertNotIn(TEST_READ_TOKEN, raw)

        # 验证严格按 taskId 合并（未受数组颠倒顺序、planId 或 string vs int version 干扰）
        by_id = {x["taskId"]: x for x in body["items"]}
        t1 = by_id["TL-GY000101"]
        self.assertEqual(t1["planId"], "PLN-A")
        self.assertEqual(t1["planVersion"], "v2.3")
        self.assertEqual(t1["executionVersion"], 16)
        self.assertEqual(t1["progress"], 64)
        self.assertEqual(t1["completedQty"], 12)
        self.assertEqual(t1["receivedQty"], 5)
        self.assertEqual(t1["unit"], "捆")
        self.assertEqual(t1["waitReason"], "等待仓储实收回执，已收 5 捆")
        self.assertFalse(t1["isArchived"])

        # 验证缺失字段诚实为 None，不自行推断设备位置或生成进度
        t2 = by_id["TL-GY000102"]
        self.assertEqual(t2["planId"], "PLN-B")
        self.assertIsNone(t2["progress"])
        self.assertEqual(t2["completedQty"], 20)
        self.assertIsNone(t2["receivedQty"])
        self.assertIsNone(t2["device"])
        self.assertIsNone(t2["workPosition"])
        self.assertIsNone(t2["location"])

        # 验证上游收到的是带 Bearer 的 GET 请求
        with self.psms_state.lock:
            reqs = list(self.psms_state.received_requests)
        self.assertEqual(len(reqs), 2)
        for method, path, auth in reqs:
            self.assertEqual(method, "GET")
            self.assertEqual(auth, f"Bearer {TEST_READ_TOKEN}")
            self.assertIn(path, ("/api/v1/process/plans", "/api/v1/process/executions"))

        # 验证 /health 不含令牌
        st_h, _, raw_h = http_json(self._dts_url("/api/v1/dts/health"))
        self.assertEqual(st_h, 200)
        self.assertNotIn(TEST_READ_TOKEN, raw_h)

    def test_02_readonly_405_and_zero_writes_to_psms(self):
        for method in ("POST", "PUT", "PATCH", "DELETE"):
            for path in ("/api/v1/dts/process/progress", "/api/v1/dts/process/plans", "/api/v1/dts/process/executions"):
                st, body, _ = http_json(self._dts_url(path), method=method, body={"probe": True})
                self.assertEqual(st, 405)
                self.assertEqual(body["code"], "READONLY_SYSTEM")
        with self.psms_state.lock:
            self.assertEqual(len(self.psms_state.received_requests), 0)

    def test_03_full_order_lifecycle_plan_accept_advance_block_archive(self):
        # 1) 仅新建计划（无执行记录）
        with self.psms_state.lock:
            self.psms_state.plans_rev = 100
            self.psms_state.execs_rev = 100
            self.psms_state.plans = [{
                "taskId": "TL-LIFE-01",
                "planId": "PLN-LIFE-01",
                "version": "v1.0",
                "lineId": "L-01",
                "route": "货3线->07跨",
                "cargo": "螺纹钢",
                "spec": "HRB400E",
                "plannedQty": 30,
                "unit": "捆",
                "area": "钢材区",
                "startAt": "2026-12-22T10:00:00+08:00",
                "endAt": "2026-12-22T12:00:00+08:00",
            }]
            self.psms_state.executions = []
        _, b1, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertEqual(b1["revision"], 100)
        self.assertEqual(len(b1["activeItems"]), 1)
        self.assertTrue(b1["activeItems"][0]["hasPlan"])
        self.assertFalse(b1["activeItems"][0]["hasExecution"])
        self.assertIsNone(b1["activeItems"][0]["progress"])

        # 2) 受理并推进至挂起 + 工艺异常 YC-TEST-01
        with self.psms_state.lock:
            self.psms_state.plans_rev = 101
            self.psms_state.execs_rev = 101
            self.psms_state.executions = [{
                "taskId": "TL-LIFE-01",
                "version": 5,
                "stage": "装卸执行",
                "step": 3,
                "node": "跨间转运",
                "status": "挂起",
                "progress": 50,
                "completedQty": 15,
                "receivedQty": 8,
                "unit": "捆",
                "device": "CR-02",
                "workPosition": "07跨交接区",
                "location": "钢材区07跨",
                "track": "货3线",
                "storage": "REBAR-BAY-07",
                "waitReason": "天车联锁等待放行",
                "blocked": True,
                "exceptionId": "YC-TEST-01",
                "exception": "吊具防摇告警待工艺确认",
                "updatedAt": "2026-12-22T10:25:00+08:00",
            }]
        _, b2, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertEqual(b2["revision"], 101)
        item2 = b2["activeItems"][0]
        self.assertTrue(item2["blocked"])
        self.assertEqual(item2["exceptionId"], "YC-TEST-01")
        self.assertEqual(item2["exceptionOwner"], "PSMS")
        self.assertEqual(b2["counts"]["blocked"], 1)

        # 3) 归档
        with self.psms_state.lock:
            self.psms_state.plans_rev = 102
            self.psms_state.execs_rev = 102
            self.psms_state.executions[0]["version"] = 9
            self.psms_state.executions[0]["status"] = "已归档"
            self.psms_state.executions[0]["progress"] = 100
            self.psms_state.executions[0]["completedQty"] = 30
            self.psms_state.executions[0]["receivedQty"] = 30
            self.psms_state.executions[0]["blocked"] = False
            self.psms_state.executions[0]["exceptionId"] = None
            self.psms_state.executions[0]["exception"] = None
        _, b3, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertEqual(b3["revision"], 102)
        self.assertEqual(b3["counts"]["active"], 0)
        self.assertEqual(b3["counts"]["archived"], 1)
        self.assertTrue(b3["archivedItems"][0]["isArchived"])

    def test_04_taskid_query_passthrough_and_raw_proxy(self):
        st, body, _ = http_json(self._dts_url("/api/v1/dts/process/progress?taskId=TL-GY000101"))
        self.assertEqual(st, 200)
        self.assertEqual([x["taskId"] for x in body["items"]], ["TL-GY000101"])

        st_p, bp, raw_p = http_json(self._dts_url("/api/v1/dts/process/plans?taskId=TL-GY000101"))
        st_e, be, raw_e = http_json(self._dts_url("/api/v1/dts/process/executions?taskId=TL-GY000101"))
        self.assertEqual(st_p, 200)
        self.assertEqual(st_e, 200)
        self.assertEqual(bp["revision"], be["revision"])
        self.assertEqual(len(bp["data"]), 1)
        self.assertEqual(len(be["data"]), 1)
        self.assertNotIn(TEST_READ_TOKEN, raw_p)
        self.assertNotIn(TEST_READ_TOKEN, raw_e)

    def test_05_revision_mismatch_retry_and_preserve_last_good_snapshot(self):
        # 预热一次完整快照 rev=62
        _, warm, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertTrue(warm["ok"])
        self.assertEqual(warm["revision"], 62)
        last_ok_at = warm["lastSuccessAt"]

        # 瞬时不一致（1 次后恢复一致 rev=63）-> 应自动重读成功
        with self.psms_state.lock:
            self.psms_state.plans_rev = 63
            self.psms_state.execs_rev = 63
            self.psms_state.mismatch_countdown = 1
        _, recovered, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertTrue(recovered["ok"])
        self.assertFalse(recovered["stale"])
        self.assertEqual(recovered["revision"], 63)
        self.assertEqual(recovered["attempts"], 2)

        # 持续不一致（超过重试次数）-> 必须保留 rev=63 上次完整快照，不可拼错位数据，不可回退模拟值
        with self.psms_state.lock:
            self.psms_state.plans_rev = 64
            self.psms_state.execs_rev = 65
            self.psms_state.mismatch_countdown = 0
        _, mismatched, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertFalse(mismatched["ok"])
        self.assertTrue(mismatched["stale"])
        self.assertEqual(mismatched["errorCode"], "REVISION_MISMATCH")
        self.assertEqual(mismatched["revision"], 63)
        self.assertEqual(len(mismatched["items"]), 2)
        self.assertIsNotNone(mismatched["lastSuccessAt"])
        self.assertGreaterEqual(mismatched["lastSuccessAt"], last_ok_at)

    def test_06_empty_list_honest_no_mock_fallback(self):
        with self.psms_state.lock:
            self.psms_state.plans_rev = 70
            self.psms_state.execs_rev = 70
            self.psms_state.plans = []
            self.psms_state.executions = []
        st, body, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertEqual(st, 200)
        self.assertTrue(body["ok"])
        self.assertFalse(body["stale"])
        self.assertEqual(body["revision"], 70)
        self.assertEqual(body["items"], [])

    def test_07_upstream_403_and_timeout_preserve_last_good_zero_token_leak(self):
        # 先建立 rev=62 历史快照
        _, warm, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertTrue(warm["ok"])

        # 模拟凭据失效 -> 上游 403
        with self.psms_state.lock:
            self.psms_state.expected_token = "ROTATED-NEW-SECRET-TOKEN"
        st, body403, raw403 = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertEqual(st, 200)
        self.assertFalse(body403["ok"])
        self.assertTrue(body403["stale"])
        self.assertEqual(body403["upstreamStatus"], 403)
        self.assertEqual(body403["errorCode"], "UPSTREAM_FORBIDDEN")
        self.assertEqual(body403["revision"], 62)
        self.assertEqual(len(body403["items"]), 2)
        self.assertNotIn(TEST_READ_TOKEN, raw403)
        self.assertNotIn("ROTATED-NEW-SECRET-TOKEN", raw403)

        # 原始代理端遇到 403 返回 502 结构化错误，同样零令牌泄露
        st_raw, b_raw, txt_raw = http_json(self._dts_url("/api/v1/dts/process/plans"))
        self.assertEqual(st_raw, 502)
        self.assertEqual(b_raw["errorCode"], "UPSTREAM_FORBIDDEN")
        self.assertNotIn(TEST_READ_TOKEN, txt_raw)

        # 恢复凭据但模拟上游超时（delay=1.2s > timeout=0.8s）
        with self.psms_state.lock:
            self.psms_state.expected_token = TEST_READ_TOKEN
            self.psms_state.delay_sec = 1.2
        st_t, body_t, raw_t = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertEqual(st_t, 200)
        self.assertFalse(body_t["ok"])
        self.assertTrue(body_t["stale"])
        self.assertEqual(body_t["errorCode"], "UPSTREAM_TIMEOUT")
        self.assertEqual(body_t["revision"], 62)
        self.assertEqual(len(body_t["items"]), 2)
        self.assertNotIn(TEST_READ_TOKEN, raw_t)

    def test_08_wms_exception_owner_and_scope_and_port_5193_guard(self):
        with self.psms_state.lock:
            self.psms_state.executions[0]["exceptionId"] = "WMS-EX-09"
            self.psms_state.executions[0]["exception"] = {"owner": "WMS", "message": "仓储实收短缺 7 捆"}
        _, body, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        t1 = [x for x in body["items"] if x["taskId"] == "TL-GY000101"][0]
        self.assertEqual(t1["exceptionOwner"], "WMS")

        # 区域隔离：XIZANG_TIE 不混入 SHEN_TIE 工单
        st_iso, body_iso, _ = http_json(self._dts_url("/api/v1/dts/process/progress?regionId=XIZANG_TIE"))
        self.assertEqual(st_iso, 200)
        self.assertTrue(body_iso["regionIsolated"])
        self.assertEqual(body_iso["items"], [])

        # 动态多项目默认模式：新建项目 PROJECT_D / SITE_D1 不再写死 403，返回严格跨项目隔离空视图（零 PROJECT_B 串数）
        st_pd, body_pd, _ = http_json(self._dts_url("/api/v1/dts/process/progress?projectId=PROJECT_D&regionId=SITE_D1"))
        self.assertEqual(st_pd, 200)
        self.assertEqual(body_pd["projectId"], "PROJECT_D")
        self.assertEqual(body_pd["regionId"], "SITE_D1")
        self.assertTrue(body_pd["projectIsolated"])
        self.assertEqual(body_pd["source"], "PROJECT_ISOLATED")
        self.assertEqual(body_pd["items"], [])

        # 非法语法参数返回 400
        st_bad_fmt, _, _ = http_json(self._dts_url("/api/v1/dts/process/progress?projectId=../evil"))
        self.assertEqual(st_bad_fmt, 400)

        # 活跃项目下未授权区域返回 403；显式配置 allowed_projects 白名单时域外项目仍返回 403
        st_bad_r, _, _ = http_json(self._dts_url("/api/v1/dts/process/progress?regionId=UNKNOWN_ZONE"))
        self.assertEqual(st_bad_r, 403)
        restricted_cfg = PsmsAdapterConfig(
            enabled=True,
            base_url=f"http://127.0.0.1:{self.psms_port}",
            read_token=TEST_READ_TOKEN,
            project_id="PROJECT_B",
            allowed_projects=("PROJECT_B", "PROJECT_C"),
        )
        dts_srv.PSMS_ADAPTER = PsmsReadonlyAdapter(restricted_cfg)
        st_bad_p, _, _ = http_json(self._dts_url("/api/v1/dts/process/progress?projectId=OTHER_PROJ"))
        self.assertEqual(st_bad_p, 403)
        dts_srv.PSMS_ADAPTER = PsmsReadonlyAdapter(self.cfg)

        # 严禁将孪生副本 5193 作为工艺源
        bad_cfg = PsmsAdapterConfig(enabled=True, base_url="http://127.0.0.1:5193", read_token=TEST_READ_TOKEN)
        dts_srv.PSMS_ADAPTER = PsmsReadonlyAdapter(bad_cfg)
        _, b5193, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertFalse(b5193["ok"])
        self.assertEqual(b5193["errorCode"], "INVALID_UPSTREAM_PORT")

    def test_09_kill_switch_rollback(self):
        off_cfg = PsmsAdapterConfig(enabled=False, base_url=f"http://127.0.0.1:{self.psms_port}", read_token=TEST_READ_TOKEN)
        dts_srv.PSMS_ADAPTER = PsmsReadonlyAdapter(off_cfg)
        st, body, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertEqual(st, 200)
        self.assertFalse(body["enabled"])
        self.assertEqual(body["errorCode"], "PSMS_DISABLED")
        self.assertEqual(body["items"], [])
        with self.psms_state.lock:
            self.assertEqual(len(self.psms_state.received_requests), 0)

    def test_10_s1_real_payload_replay_wms_null_exc_id_close_reason_and_400(self):
        # 1) 验证未显式开启时默认 DTS_PSMS_ENABLED=0（获准前默认关闭）
        saved_en = os.environ.pop("DTS_PSMS_ENABLED", None)
        try:
            default_cfg = PsmsAdapterConfig.from_env()
            self.assertFalse(default_cfg.enabled)
        finally:
            if saved_en is not None:
                os.environ["DTS_PSMS_ENABLED"] = saved_en

        # 2) 原样回放工艺侧 2026-12-22 实测报文（TL-GY000001 rev=33 + WMS 冻结无正式异常单号 + 已取消带 closeReason 且 0 值）
        with self.psms_state.lock:
            self.psms_state.plans_rev = 33
            self.psms_state.execs_rev = 33
            self.psms_state.plans = [
                {
                    "taskId": "TL-GY000001",
                    "planId": "P-9acde3be-fbf2-43dc-ba87-1453f912c5cb",
                    "version": "1",
                    "lineId": "01",
                    "route": "钢材铁路卸车入库",
                    "cargo": "钢筋",
                    "spec": "HRB400E Φ16",
                    "plannedQty": 12,
                    "unit": "捆",
                    "area": "ST-01",
                    "startAt": "2026-12-17T00:00:00.000Z",
                    "endAt": "2026-12-17T10:00:00.000Z",
                },
                {
                    "taskId": "TL-GY000002",
                    "planId": "P-WMS-FREEZE",
                    "version": "1",
                    "lineId": "02",
                    "route": "钢材铁路卸车入库",
                    "cargo": "钢筋",
                    "spec": "HRB400E Φ16",
                    "plannedQty": 10,
                    "unit": "捆",
                    "area": "ST-01",
                },
                {
                    "taskId": "TL-GY000003",
                    "planId": "P-CANCELLED",
                    "version": "2",
                    "lineId": "03",
                    "route": "散料入仓",
                    "cargo": "水泥",
                    "spec": "P·O 42.5",
                    "plannedQty": 50,
                    "unit": "吨",
                    "area": "SL-01",
                },
            ]
            self.psms_state.executions = [
                {
                    "taskId": "TL-GY000001",
                    "version": 32,
                    "route": "钢材铁路卸车入库",
                    "stage": "核对仓储入账",
                    "step": 4,
                    "node": "仓储实收",
                    "status": "等待仓储",
                    "progress": 58,
                    "completedQty": 12,
                    "unit": "捆",
                    "cargo": "钢筋",
                    "spec": "HRB400E Φ16",
                    "workPosition": "ST-01",
                    "device": "EQ01",
                    "location": "01-03",
                    "track": "货3道",
                    "storage": "1号库位 / 01-03",
                    "waitReason": "请回查仓储实绩和异常，全部记账后再核验",
                    "blocked": False,
                    "exceptionOwner": None,
                    "exceptionId": None,
                    "exception": None,
                    "receivedQty": 5,
                    "updatedAt": "2026-12-22T03:01:42.456Z",
                },
                {
                    "taskId": "TL-GY000002",
                    "version": 8,
                    "stage": "异常处置",
                    "step": 4,
                    "node": "仓储冻结核查",
                    "status": "异常挂起",
                    "progress": 0,
                    "completedQty": 0,
                    "receivedQty": 0,
                    "unit": "捆",
                    "blocked": True,
                    "exceptionOwner": "WMS",
                    "exceptionId": None,
                    "exception": [
                        {
                            "owner": "WMS",
                            "message": "仓储冻结或盘点差异",
                            "exceptionId": None,
                            "eventId": "WMS-EVT-888",
                            "locationCode": "01-03",
                            "countId": "CNT-20261222-01",
                        }
                    ],
                    "updatedAt": "2026-12-22T03:05:00.000Z",
                },
                {
                    "taskId": "TL-GY000003",
                    "version": 4,
                    "stage": "任务接收",
                    "step": 1,
                    "node": "计划撤销",
                    "status": "已取消",
                    "closeReason": "调度确认撤销原单",
                    "progress": 0,
                    "completedQty": 0,
                    "receivedQty": None,
                    "unit": "吨",
                    "blocked": False,
                    "exceptionOwner": None,
                    "exceptionId": None,
                    "exception": None,
                    "updatedAt": "2026-12-22T03:10:00.000Z",
                },
            ]

        st, body, _ = http_json(self._dts_url("/api/v1/dts/process/progress"))
        self.assertEqual(st, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["revision"], 33)
        self.assertEqual(body["counts"]["active"], 2)
        self.assertEqual(body["counts"]["archived"], 1)

        by_id = {x["taskId"]: x for x in body["items"]}
        t1 = by_id["TL-GY000001"]
        self.assertEqual(t1["planVersion"], "1")
        self.assertEqual(t1["executionVersion"], 32)
        self.assertEqual(t1["progress"], 58)
        self.assertEqual(t1["completedQty"], 12)
        self.assertEqual(t1["receivedQty"], 5)
        self.assertEqual(t1["updatedAt"], "2026-12-22T03:01:42.456Z")

        # WMS 有 eventId 但无正式 exceptionId -> exceptionId 必须保持 None，归属为 WMS，保留 locationCode/countId/eventId
        t2 = by_id["TL-GY000002"]
        self.assertFalse(t2["isArchived"])
        self.assertEqual(t2["exceptionOwner"], "WMS")
        self.assertIsNone(t2["exceptionId"])
        self.assertEqual(t2["progress"], 0)
        self.assertEqual(t2["completedQty"], 0)
        self.assertEqual(t2["receivedQty"], 0)
        self.assertEqual(t2["exceptions"][0]["locationCode"], "01-03")
        self.assertEqual(t2["exceptions"][0]["countId"], "CNT-20261222-01")
        self.assertEqual(t2["exceptions"][0]["eventId"], "WMS-EVT-888")
        self.assertIsNone(t2["exceptions"][0]["exceptionId"])

        # 已取消归入归档栏，保留 closeReason，0 与 None 严格区分
        t3 = by_id["TL-GY000003"]
        self.assertTrue(t3["isArchived"])
        self.assertEqual(t3["closeReason"], "调度确认撤销原单")
        self.assertEqual(t3["progress"], 0)
        self.assertEqual(t3["completedQty"], 0)
        self.assertIsNone(t3["receivedQty"])

        # 3) 空值或重复 taskId 返回 400
        st_empty, b_empty, _ = http_json(self._dts_url("/api/v1/dts/process/progress?taskId="))
        self.assertEqual(st_empty, 400)
        self.assertEqual(b_empty["code"], "INVALID_TASK_ID_PARAM")
        st_dup, b_dup, _ = http_json(self._dts_url("/api/v1/dts/process/progress?taskId=A&taskId=B"))
        self.assertEqual(st_dup, 400)
        self.assertEqual(b_dup["code"], "INVALID_TASK_ID_PARAM")

    def test_11_observed_psms_exceptions_survive_recovery_and_never_record_wms(self):
        """对齐李润泽 2026-12-23 确认单：同一工单两次挂起保留两个 exceptionId，恢复后均可点击复核；WMS 异常/空编号不入工艺列表。"""
        # 为隔离测试使用独立适配器实例（避免影响后续用例的缓存）
        cfg = PsmsAdapterConfig(
            enabled=True,
            base_url=f"http://127.0.0.1:{self.psms_port}",
            plans_path="/api/v1/process/plans",
            executions_path="/api/v1/process/executions",
            read_token=TEST_READ_TOKEN,
            timeout_sec=0.8,
            refresh_interval_ms=3000,
            page_base_url="https://psms.bpoc.internal",
            snapshot_max_retries=2,
        )
        adapter = PsmsReadonlyAdapter(cfg)
        prev_adapter = dts_srv.PSMS_ADAPTER
        dts_srv.PSMS_ADAPTER = adapter
        try:
            tid = "TL-HIST-001"
            base_plans = [{"taskId": tid, "planId": "PLN-H1", "cargo": "螺纹钢"}]

            def push(rev, exec_row):
                self.psms_state.revision_sync(rev, base_plans, [exec_row] if exec_row else [])
                st, body, raw = http_json(self._dts_url("/api/v1/dts/process/progress?regionId=SHEN_TIE"))
                self.assertEqual(st, 200)
                self.assertNotIn(TEST_READ_TOKEN, raw)
                return body

            # 1) 第 1 次挂起：YC-HIST-001
            b1 = push(900, {
                "taskId": tid, "status": "异常挂起", "blocked": True, "progress": 30,
                "exceptionOwner": "PSMS", "exceptionId": "YC-HIST-001", "exception": "第一次挂起原因",
            })
            self.assertTrue(b1["ok"])
            self.assertEqual([x["exceptionId"] for x in b1["observedExceptions"]], ["YC-HIST-001"])
            self.assertTrue(b1["observedExceptions"][0]["isCurrent"])

            # 2) 第 2 次挂起：YC-HIST-002（第 1 个已恢复）
            b2 = push(901, {
                "taskId": tid, "status": "异常挂起", "blocked": True, "progress": 45,
                "exceptionOwner": "PSMS", "exceptionId": "YC-HIST-002", "exception": "第二次挂起原因",
            })
            self.assertEqual(len(b2["observedExceptions"]), 2)
            by_eid = {x["exceptionId"]: x for x in b2["observedExceptions"]}
            self.assertFalse(by_eid["YC-HIST-001"]["isCurrent"])
            self.assertTrue(by_eid["YC-HIST-002"]["isCurrent"])

            # 3) WMS 归属异常（无正式 exceptionId + 对象内含 WMS 仓储编号）绝不混入工艺异常观察列表
            b3 = push(902, {
                "taskId": tid, "status": "装卸中", "blocked": False, "progress": 50,
                "exceptionOwner": "WMS", "exceptionId": None,
                "exception": [{"owner": "WMS", "message": "仓储差异", "exceptionId": "WMS-EX-999", "eventId": "EVT-999"}],
            })
            self.assertEqual({x["exceptionId"] for x in b3["observedExceptions"]}, {"YC-HIST-001", "YC-HIST-002"})

            # 4) 复核恢复：当前 exceptionId 清空为 null，但两个历史 exceptionId 仍保留在观察列表供复核
            b4 = push(903, {
                "taskId": tid, "status": "装卸中", "blocked": False, "progress": 60,
                "exceptionOwner": None, "exceptionId": None, "exception": None,
            })
            self.assertIsNone(b4["items"][0]["exceptionId"])
            obs = {x["exceptionId"]: x for x in b4["observedExceptions"]}
            self.assertEqual(set(obs.keys()), {"YC-HIST-001", "YC-HIST-002"})
            self.assertFalse(obs["YC-HIST-001"]["isCurrent"])
            self.assertFalse(obs["YC-HIST-002"]["isCurrent"])

            # 5) 区域隔离：其他区域不串数
            b_iso = adapter.get_progress_snapshot("XIZANG_TIE")
            self.assertEqual(b_iso["observedExceptions"], [])

            # 6) stale 故障期间观察列表仍保留，绝不切模拟值
            old_base = cfg.base_url
            cfg.base_url = "http://127.0.0.1:1"
            cfg.timeout_sec = 0.3
            try:
                s_stale = adapter.get_progress_snapshot("SHEN_TIE")
                self.assertTrue(s_stale["stale"])
                self.assertEqual({x["exceptionId"] for x in s_stale["observedExceptions"]}, {"YC-HIST-001", "YC-HIST-002"})
            finally:
                cfg.base_url = old_base
                cfg.timeout_sec = 0.8
        finally:
            dts_srv.PSMS_ADAPTER = prev_adapter


if __name__ == "__main__":
    unittest.main(verbosity=2)
