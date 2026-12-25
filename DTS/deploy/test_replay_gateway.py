# -*- coding: utf-8 -*-
"""DTS 网关纯 GET 回放接口与数据源单元测试（无外部依赖，标准库 unittest）。

覆盖契约二 4.1：
- SYS 汇聚表作为真实主源（通过内网 HTTP GET + X-SSO-Service-Token 拉取，绝不发 POST）；
- 支持任意 projectId（不写死 PROJECT_B）与参数合法性校验；
- SYS 异常/不可达时如实报错（502/503），绝不伪造时间轴冒充真实任务；
- 契约标准样例回放包（SAMPLE_REPLAY）明确标注为样例数据，含异常暂停→人工恢复节点供演示闭环；
- Handler 集成：Cookie DTS_SESSION 经 _verify_dts_session 验签，未登录 401；非 GET 写请求仍 405 READONLY_SYSTEM。
"""
import http.server
import json
import os
import sys
import threading
import unittest
import urllib.parse

DEPLOY_DIR = os.path.dirname(os.path.abspath(__file__))
if DEPLOY_DIR not in sys.path:
    sys.path.insert(0, DEPLOY_DIR)

import dts_replay_gateway as rg  # noqa: E402


class FakeResponse:
    def __init__(self, status, payload):
        self.status = status
        self._raw = json.dumps(payload).encode("utf-8")

    def read(self):
        return self._raw

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


class FakeOpener:
    """记录每次请求的 method/url/headers，模拟 SYS Java 接口。"""

    def __init__(self):
        self.calls = []
        self.tasks_resp = (200, {"code": 0, "message": "success", "data": [
            {
                "taskId": "TL-GY000001", "stepCount": 5,
                "startedAt": "2026-12-25T02:00:00Z", "lastEventAt": "2026-12-25T02:02:00Z",
                "hasException": True, "sampleSubsystem": "PSMS", "sourceKind": "BIZ_BACKEND",
            },
            {
                "taskId": "SYS-CFG-20261225", "stepCount": 9,
                "startedAt": "2026-12-25T02:53:36Z", "lastEventAt": "2026-12-25T03:12:46Z",
                "hasException": False, "sampleSubsystem": "SYS", "sourceKind": "BIZ_BACKEND",
            },
        ]})
        self.timelines = {
            "TL-GY000001": (200, {"code": 0, "message": "success", "data": [
                {"id": "e2", "taskId": "TL-GY000001", "eventTime": "2026-12-25T02:00:30Z", "subsystemCode": "WMS",
                 "actionType": "BIZ_STEP", "actionCode": "STOCK_IN", "stepSeq": 3, "statusCode": "SUCCESS",
                 "deviceCode": "CR-02", "locationCode": "REBAR-BAY-07", "outcomeSummary": "入库", "sourceKind": "BIZ_BACKEND"},
                {"id": "e1", "taskId": "TL-GY000001", "eventTime": "2026-12-25T02:00:00Z", "subsystemCode": "PSMS",
                 "actionType": "BIZ_STEP", "actionCode": "DISPATCH", "stepSeq": 1, "statusCode": "SUCCESS",
                 "deviceCode": "CR-02", "outcomeSummary": "任务下发", "sourceKind": "BIZ_BACKEND"},
                {"id": "e3", "taskId": "TL-GY000001", "eventTime": "2026-12-25T02:01:00Z", "subsystemCode": "SCS",
                 "actionType": "EXCEPTION", "actionCode": "FENCE_ALARM", "stepSeq": 4, "statusCode": "EXCEPTION",
                 "deviceCode": "CR-02", "outcomeSummary": "越界告警暂停", "sourceKind": "BIZ_BACKEND"},
            ]}),
            "WITH-CLICKS": (200, {"code": 0, "message": "success", "data": [
                {"id": "b1", "taskId": "WITH-CLICKS", "eventTime": "2026-12-25T02:00:00Z", "subsystemCode": "PSMS",
                 "actionType": "BIZ_STEP", "actionCode": "DISPATCH", "stepSeq": 1, "statusCode": "SUCCESS", "outcomeSummary": "任务下发"},
                {"id": "c1", "taskId": "WITH-CLICKS", "eventTime": "2026-12-25T02:00:05Z", "subsystemCode": "DTS",
                 "actionType": "CLICK", "actionCode": "DTS_REPLAY_PLAY", "stepSeq": 2, "statusCode": "SUCCESS", "outcomeSummary": "点击播放"},
                {"id": "a1", "taskId": "WITH-CLICKS", "eventTime": "2026-12-25T02:00:08Z", "subsystemCode": "IAM",
                 "actionType": "AUTH", "actionCode": "SSO_LOGIN", "stepSeq": 3, "statusCode": "SUCCESS", "outcomeSummary": "统一登录"},
                {"id": "b2", "taskId": "WITH-CLICKS", "eventTime": "2026-12-25T02:00:20Z", "subsystemCode": "WMS",
                 "actionType": "BIZ_STEP", "actionCode": "STOCK_IN", "stepSeq": 4, "statusCode": "SUCCESS", "outcomeSummary": "入库"},
            ]}),
            "ONLY-CLICKS": (200, {"code": 0, "message": "success", "data": [
                {"id": "c9", "taskId": "ONLY-CLICKS", "eventTime": "2026-12-25T02:00:00Z", "subsystemCode": "DTS",
                 "actionType": "CLICK", "actionCode": "DTS_REPLAY_SEEK", "stepSeq": 1, "statusCode": "SUCCESS", "outcomeSummary": "点击拖动"},
            ]}),
            "EMPTY-1": (200, {"code": 0, "message": "success", "data": []}),
        }
        self.raise_exc = None
        self.status_override = None
        self.post_status = 200
        self.post_calls = []

    def open(self, req, timeout=5):
        method = req.get_method()
        url = req.full_url
        hdrs = {k: v for k, v in req.header_items()}
        body = req.data.decode("utf-8") if req.data is not None else None
        self.calls.append({"method": method, "url": url, "headers": hdrs, "body": body})
        if method == "POST":
            self.post_calls.append({"url": url, "headers": hdrs, "body": body})
            return FakeResponse(self.post_status, {"code": 0, "data": {"inserted": len(json.loads(body or '{"events":[]}')["events"]), "duplicated": 0}})
        if self.raise_exc is not None:
            raise self.raise_exc
        if self.status_override is not None:
            return FakeResponse(self.status_override, {"code": self.status_override, "message": "upstream error"})
        path = urllib.parse.urlsplit(url).path
        if path.endswith("/logs/task-events/tasks"):
            return FakeResponse(self.tasks_resp[0], self.tasks_resp[1])
        for tid, (st, body) in self.timelines.items():
            if path.endswith("/logs/task-events/tasks/" + urllib.parse.quote(tid, safe="") + "/timeline"):
                return FakeResponse(st, body)
        return FakeResponse(404, {"code": 404, "message": "not found"})


class DtsReplayGatewayServiceTest(unittest.TestCase):
    def setUp(self):
        self.opener = FakeOpener()
        self.svc = rg.ReplayGatewayService(
            sys_base_url="http://sys.test:20982",
            sys_token="dts-readonly-token-0123456789abcdef",
            opener=self.opener,
        )
        self.svc.disable_background_flush = True

    def test_1_list_tasks_merges_sys_real_tasks_and_clearly_labeled_samples(self):
        res = self.svc.list_tasks(project_id="PROJECT_B", region_id="", keyword="", limit=50)
        self.assertTrue(res["ok"])
        self.assertTrue(res["sysReachable"])
        tasks = res["tasks"]
        real = [t for t in tasks if t["taskId"] == "TL-GY000001"]
        self.assertEqual(len(real), 1)
        self.assertEqual(real[0]["stepCount"], 5)
        self.assertTrue(real[0]["hasException"])
        self.assertNotEqual(real[0]["sourceKind"], "SAMPLE_REPLAY")
        samples = [t for t in tasks if t["sourceKind"] == "SAMPLE_REPLAY"]
        self.assertGreaterEqual(len(samples), 2)
        self.assertTrue(all("样例" in (t.get("dataSourceLabel") or "") for t in samples))
        # All upstream calls MUST be HTTP GET, never POST, and carry token header
        self.assertTrue(self.opener.calls)
        for c in self.opener.calls:
            self.assertEqual(c["method"], "GET")
            lower_hdrs = {k.lower(): v for k, v in c["headers"].items()}
            self.assertEqual(lower_hdrs.get("x-sso-service-token"), "dts-readonly-token-0123456789abcdef")

    def test_2_list_tasks_passes_project_filter_without_hardcoding_project_b(self):
        self.svc.list_tasks(project_id="PROJECT_D", region_id="SITE_D1", keyword="GY", limit=20)
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(self.opener.calls[0]["url"]).query)
        self.assertEqual(q.get("projectId"), ["PROJECT_D"])
        self.assertEqual(q.get("regionId"), ["SITE_D1"])
        self.assertEqual(q.get("keyword"), ["GY"])

    def test_3_list_tasks_degrades_honestly_when_sys_down(self):
        self.opener.raise_exc = TimeoutError("sys timeout")
        res = self.svc.list_tasks(project_id="PROJECT_B")
        self.assertFalse(res["sysReachable"])
        self.assertIn("sysError", res)
        # Sample packages still available and marked SAMPLE_REPLAY, never mixed in as real
        self.assertTrue(all(t["sourceKind"] == "SAMPLE_REPLAY" for t in res["tasks"]))

    def test_4_get_timeline_from_sys_sorts_by_time_and_computes_t0_duration_exceptions(self):
        st, body = self.svc.get_timeline("TL-GY000001", project_id="PROJECT_B")
        self.assertEqual(st, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["sourceKind"], "SYS_TASK_LOG")
        self.assertEqual(body["taskId"], "TL-GY000001")
        steps = body["steps"]
        self.assertEqual([s["stepSeq"] for s in steps], [1, 3, 4])
        self.assertEqual(steps[0]["relativeMs"], 0)
        self.assertEqual(steps[1]["relativeMs"], 30000)
        self.assertEqual(body["t0Ms"], steps[0]["eventTimeMs"])
        self.assertEqual(len(body["exceptionPoints"]), 1)
        self.assertEqual(body["exceptionPoints"][0]["stepIndex"], 2)
        # Machine GET to SYS timeline, NOT POST
        last = self.opener.calls[-1]
        self.assertEqual(last["method"], "GET")
        self.assertIn("/timeline", last["url"])

    def test_5_empty_sys_timeline_never_falls_back_to_fake_sample_for_that_taskid(self):
        st, body = self.svc.get_timeline("EMPTY-1", project_id="PROJECT_B")
        self.assertEqual(st, 200)
        self.assertEqual(body["steps"], [])
        self.assertEqual(body["sourceKind"], "SYS_TASK_LOG")

    def test_6_sys_upstream_error_returns_502_or_503_never_fabricated_timeline(self):
        self.opener.status_override = 403
        st, body = self.svc.get_timeline("TL-GY000001", project_id="PROJECT_B")
        self.assertIn(st, (502, 503))
        self.assertFalse(body["ok"])
        self.assertNotIn("steps", body)

        self.opener.status_override = None
        self.opener.raise_exc = OSError("connection refused")
        st2, body2 = self.svc.get_timeline("TL-GY000001")
        self.assertEqual(st2, 503)
        self.assertFalse(body2["ok"])

    def test_7_invalid_task_id_rejected_400_without_upstream_call(self):
        for bad in ["", "   ", "../etc/passwd", "bad/id", "x" * 200, "task?id=1"]:
            before = len(self.opener.calls)
            st, body = self.svc.get_timeline(bad)
            self.assertEqual(st, 400, f"bad taskId {bad!r} should 400")
            self.assertFalse(body["ok"])
            self.assertEqual(len(self.opener.calls), before, "invalid input must not hit upstream")

    def test_8_sample_timelines_have_steel_and_bulk_process_kinds_and_exception_recovery(self):
        st1, b1 = self.svc.get_timeline(rg.SAMPLE_STEEL_TASK_ID)
        st2, b2 = self.svc.get_timeline(rg.SAMPLE_BULK_TASK_ID)
        self.assertEqual(st1, 200)
        self.assertEqual(st2, 200)
        self.assertEqual(b1["sourceKind"], "SAMPLE_REPLAY")
        self.assertEqual(b1["processKind"], "steel")
        self.assertEqual(b2["processKind"], "bulk")
        self.assertGreaterEqual(len(b1["steps"]), 10)
        self.assertGreater(len(b1["exceptionPoints"]), 0)
        # Steps strictly increasing relativeMs, all carrying mapping fields for 3D replay
        rels = [s["relativeMs"] for s in b1["steps"]]
        self.assertEqual(rels, sorted(rels))
        self.assertTrue(all(s.get("stageHint") for s in b1["steps"]))
        # After exception there must be a human-confirmed recovery step
        codes = [s["actionCode"] for s in b1["steps"]]
        self.assertTrue(any("RECOVER" in c or "CONFIRM" in c for c in codes))
        # Sample timestamps must match current project year (2026), not stale 2025
        self.assertTrue(b1["steps"][0]["eventTime"].startswith("2026-"), f"stale year: {b1['steps'][0]['eventTime']}")
        self.assertTrue(b2["steps"][0]["eventTime"].startswith("2026-"), f"stale year: {b2['steps'][0]['eventTime']}")

    def test_12_dts_general_click_telemetry_actions_and_project_filter_meta(self):
        # 契约二第3节：除回放控制外，DTS 页面选中设备/任务、SSO外跳、打开视频墙也应支持埋点
        for act in ("select_device", "select_task", "jump_wms", "jump_scs", "jump_psms", "jump_ehms", "open_video", "video_grid", "video_zoom", "video_playback"):
            ok = self.svc.record_ui_event(username="session_admin", action=act, task_id="", project_id="PROJECT_B", detail="SILO-01")
            self.assertTrue(ok, f"DTS UI action {act} should be whitelisted")
        sent = self.svc.flush_ui_events_once()
        self.assertEqual(sent, 10)
        events = json.loads(self.opener.post_calls[-1]["body"])["events"]
        self.assertTrue(all(ev["subsystemCode"] == "DTS" and ev["actionType"] == "CLICK" for ev in events))
        self.assertTrue(any(ev["actionCode"] == "DTS_JUMP_WMS" for ev in events))
        self.assertTrue(any(ev["actionCode"] == "DTS_OPEN_VIDEO" for ev in events))

        st, body = self.svc.get_timeline("EMPTY-1", project_id="PROJECT_B")
        self.assertEqual(st, 200)
        self.assertEqual(body.get("projectFilterUsed"), "PROJECT_B")
        self.assertEqual(body["steps"], [])

    def test_9_click_and_auth_separated_from_biz_steps_and_replay_self_events_never_loop(self):
        st, body = self.svc.get_timeline("WITH-CLICKS")
        self.assertEqual(st, 200)
        # Only BIZ_STEP (and EXCEPTION) drive 3D replay; CLICK/AUTH go to auditEvents
        self.assertEqual([s["id"] for s in body["steps"]], ["b1", "b2"])
        self.assertEqual([s["id"] for s in body["auditEvents"]], ["c1", "a1"])
        self.assertEqual(body["replayControlCount"], 1)

        # A task that ONLY has self-recorded DTS_REPLAY_* clicks must have 0 drive steps (never fabricate steps)
        st2, body2 = self.svc.get_timeline("ONLY-CLICKS")
        self.assertEqual(st2, 200)
        self.assertEqual(body2["steps"], [])
        self.assertEqual(body2["replayControlCount"], 1)

    def test_10_record_ui_event_uses_server_session_username_and_flushes_via_post_token(self):
        ok = self.svc.record_ui_event(
            username="session_admin", action="play", task_id="TL-GY000001",
            project_id="PROJECT_B", detail="pos=12.5s",
        )
        self.assertTrue(ok)
        # Bad action or empty username must be rejected
        self.assertFalse(self.svc.record_ui_event(username="", action="play", task_id="TL-GY000001"))
        self.assertFalse(self.svc.record_ui_event(username="u", action="drop_database; rm -rf /", task_id="TL-GY000001"))

        sent = self.svc.flush_ui_events_once()
        self.assertEqual(sent, 1)
        self.assertEqual(len(self.opener.post_calls), 1)
        pc = self.opener.post_calls[0]
        self.assertTrue(pc["url"].endswith("/api/v1/sys/logs/task-events"))
        lower_hdrs = {k.lower(): v for k, v in pc["headers"].items()}
        self.assertEqual(lower_hdrs.get("x-sso-service-token"), "dts-readonly-token-0123456789abcdef")
        payload = json.loads(pc["body"])
        ev = payload["events"][0]
        self.assertEqual(ev["subsystemCode"], "DTS")
        self.assertEqual(ev["actionType"], "CLICK")
        self.assertEqual(ev["username"], "session_admin")
        self.assertTrue(ev["actionCode"].startswith("DTS_REPLAY_"))
        self.assertEqual(ev["taskId"], "TL-GY000001")
        self.assertEqual(ev["sourceKind"], "UI_REPORT")
        # Queue drained after success
        self.assertEqual(self.svc.pending_ui_event_count(), 0)

    def test_11_flush_failure_keeps_events_queued_for_retry_but_drops_400_poison_batch(self):
        self.svc.record_ui_event(username="session_admin", action="pause", task_id="TL-GY000001")
        self.opener.post_status = 500
        sent = self.svc.flush_ui_events_once()
        self.assertEqual(sent, 0)
        self.assertEqual(self.svc.pending_ui_event_count(), 1)
        # Retry succeeds later
        self.opener.post_status = 200
        self.assertEqual(self.svc.flush_ui_events_once(), 1)
        self.assertEqual(self.svc.pending_ui_event_count(), 0)

        # HTTP 400 poison batch must be dropped instead of permanently blocking subsequent valid telemetry
        self.svc.record_ui_event(username="session_admin", action="video_zoom", task_id="", detail="CAM-07")
        self.opener.post_status = 400
        self.assertEqual(self.svc.flush_ui_events_once(), 0)
        self.assertEqual(self.svc.pending_ui_event_count(), 0)
        self.assertGreaterEqual(self.svc._dropped_ui_events, 1)

        # Subsequent valid event flushes cleanly with accurate non-replay category label
        self.opener.post_status = 200
        self.svc.record_ui_event(username="session_admin", action="video_zoom", task_id="", detail="CAM-07")
        self.assertEqual(self.svc.flush_ui_events_once(), 1)
        ev = json.loads(self.opener.post_calls[-1]["body"])["events"][0]
        self.assertIn("视频监控交互", ev["outcomeSummary"])
        self.assertNotIn("三维回放控制", ev["outcomeSummary"])


class _FakeSessionVerify:
    def __init__(self):
        self.valid_tokens = {"good-session-token": {"username": "tester"}}

    def __call__(self, tok):
        return self.valid_tokens.get(tok)


class DtsReplayHttpHandlerTest(unittest.TestCase):
    """用真实 http.server 验证 Handler 集成：_verify_dts_session 鉴权、do_POST 白名单与 405 不变。"""

    @classmethod
    def setUpClass(cls):
        cls._orig_env = {k: os.environ.get(k) for k in ("DTS_INBOX_DB", "DTS_SSO_SERVICE_TOKEN")}
        os.environ["DTS_INBOX_DB"] = os.path.join(DEPLOY_DIR, "_nonexist_test_inbox.sqlite")
        os.environ["DTS_SSO_SERVICE_TOKEN"] = "test-dts-sso-sign-key-0123456789abcdef012345"
        import dts_readonly_server as srv
        cls.srv = srv
        cls._orig_svc_tok = getattr(srv, "DTS_SSO_SERVICE_TOKEN", None)
        srv.DTS_SSO_SERVICE_TOKEN = os.environ["DTS_SSO_SERVICE_TOKEN"]
        cls._orig_verify = srv._verify_dts_session
        srv._verify_dts_session = _FakeSessionVerify()
        # Inject isolated ReplayGatewayService instance so handler never touches real cluster SYS
        fake_opener = FakeOpener()
        cls.fake_opener = fake_opener
        cls.svc = rg.ReplayGatewayService(
            sys_base_url="http://sys.fake:20982",
            sys_token="fake-token-0123456789abcdef0123456789",
            opener=fake_opener,
        )
        cls.svc.disable_background_flush = True
        cls._orig_replay_svc = getattr(srv, "REPLAY_SERVICE", None)
        srv.REPLAY_SERVICE = cls.svc

        cls.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), srv.DtsReadonlyHandler)
        cls.port = cls.httpd.server_address[1]
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()
        cls.srv._verify_dts_session = cls._orig_verify
        if cls._orig_svc_tok is not None:
            cls.srv.DTS_SSO_SERVICE_TOKEN = cls._orig_svc_tok
        for k, v in cls._orig_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        if cls._orig_replay_svc is None:
            try:
                delattr(cls.srv, "REPLAY_SERVICE")
            except AttributeError:
                pass
        else:
            cls.srv.REPLAY_SERVICE = cls._orig_replay_svc

    def _req(self, method, path, headers=None, body=None):
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.request(method, path, body=body, headers=headers or {})
        resp = conn.getresponse()
        data = resp.read().decode("utf-8")
        st = resp.status
        conn.close()
        try:
            parsed = json.loads(data)
        except Exception:
            parsed = {"raw": data}
        return st, parsed

    def test_handler_replay_requires_valid_dts_session_cookie(self):
        st, body = self._req("GET", "/api/v1/dts/replay/tasks")
        self.assertEqual(st, 401)
        self.assertFalse(body.get("ok", False))

        st2, _ = self._req("GET", "/api/v1/dts/replay/tasks/TL-GY000001/timeline",
                           headers={"Cookie": "DTS_SESSION=forged.token"})
        self.assertEqual(st2, 401)

    def test_handler_replay_tasks_and_timeline_with_valid_session(self):
        st, body = self._req("GET", "/api/v1/dts/replay/tasks?projectId=PROJECT_C",
                             headers={"Cookie": "DTS_SESSION=good-session-token"})
        self.assertEqual(st, 200)
        self.assertTrue(body["ok"])
        self.assertIsInstance(body["tasks"], list)

        st2, body2 = self._req("GET", "/api/v1/dts/replay/tasks/TL-GY000001/timeline?projectId=PROJECT_C",
                               headers={"Cookie": "DTS_SESSION=good-session-token"})
        self.assertEqual(st2, 200)
        self.assertEqual(len(body2["steps"]), 3)

    def test_handler_replay_telemetry_accepts_get_with_session_and_queues_event(self):
        st, body = self._req("GET", "/api/v1/dts/replay/telemetry?action=play&taskId=TL-GY000001&projectId=PROJECT_C")
        self.assertEqual(st, 401)

        st2, body2 = self._req(
            "GET",
            "/api/v1/dts/replay/telemetry?action=exception_locate&taskId=TL-GY000001&detail=" + urllib.parse.quote("跳到第1个异常"),
            headers={"Cookie": "DTS_SESSION=good-session-token"},
        )
        self.assertEqual(st2, 200)
        self.assertTrue(body2.get("ok"))
        self.assertTrue(body2.get("queued"))

        # Telemetry stays queued until flush; flush uses POST upstream while browser only did GET
        self.fake_opener.post_calls.clear()
        sent = self.svc.flush_ui_events_once()
        self.assertGreaterEqual(sent, 1)
        sent_ev = json.loads(self.fake_opener.post_calls[-1]["body"])["events"][-1]
        self.assertEqual(sent_ev["username"], "tester")  # from server session, never spoofable from query

        # POST directly to telemetry endpoint from browser must still be 405
        st3, b3 = self._req("POST", "/api/v1/dts/replay/telemetry?action=play", headers={"Cookie": "DTS_SESSION=good-session-token"}, body="{}")
        self.assertEqual(st3, 405)
        self.assertEqual(b3.get("code"), "READONLY_SYSTEM")

    def test_handler_non_get_still_405_readonly_and_exchange_only_accepts_service_token(self):
        for m in ("PUT", "PATCH", "DELETE"):
            st, b = self._req(m, "/api/v1/dts/replay/tasks", headers={"Cookie": "DTS_SESSION=good-session-token"})
            self.assertEqual(st, 405)
            self.assertEqual(b.get("code"), "READONLY_SYSTEM")

        # Browser POST to replay must be 405 (never allowed by POST whitelist)
        st, b = self._req("POST", "/api/v1/dts/replay/tasks", headers={"Cookie": "DTS_SESSION=good-session-token"}, body="{}")
        self.assertEqual(st, 405)
        self.assertEqual(b.get("code"), "READONLY_SYSTEM")

        # Existing exchange endpoint untouched: browser without service token still 401
        st2, _ = self._req("POST", "/api/v1/auth/sso/exchange", body='{"ticket":"abc"}')
        self.assertEqual(st2, 401)


if __name__ == "__main__":
    unittest.main()
