# -*- coding: utf-8 -*-
"""DTS 多路视频监控公共只读接口（SYS-E-12 / 契约三）单元测试。

覆盖：
- 从 SYS `/api/v1/sys/configs/business-params?subsystemCode=DTS` 拉取 `video.*` 参数 + 缓存 + 降级默认；
- 摄像头元数据列表支持 8 路及以上（含 CAM-07/08 及 SCS 动态扩展机位），绝不硬编码截断为 6 路；
- 实时流地址未绑定时如实返回 UNBOUND 与中等码流档位估算，绝不泄露 RTSP 凭据；
- 历史录像按时间段检索校验合法时间窗，未接现场 NVR 时如实返回 UNBOUND_NVR 空分段，不伪造现场录像；
- Handler 集成：要求有效 DTS_SESSION（未登录 401）；所有非 GET 写请求严格 405 READONLY_SYSTEM。
"""
import http.client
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

import dts_video_gateway as vg  # noqa: E402


class FakeSysOpener:
    def __init__(self):
        self.calls = []
        self.raise_exc = None
        self.resp_values = {
            "video.live.defaultGrid": "8",
            "video.live.profile": "SUB",
            "video.stream.preferProtocol": "WEBRTC",
            "video.stream.subBitrateMbps": "2",
            "video.stream.mainBitrateMbps": "4",
            "video.stream.gopSec": "2",
            "video.record.mode": "SUB_CONT_MAIN_EVENT",
            "video.record.retentionDays": "15",
            "video.record.preEventSec": "15",
            "video.record.postEventSec": "30",
        }

    def open(self, req, timeout=5):
        self.calls.append({
            "method": req.get_method(),
            "url": req.full_url,
            "headers": {k.lower(): v for k, v in req.header_items()},
        })
        if self.raise_exc is not None:
            raise self.raise_exc
        payload = {"code": 0, "data": {"values": dict(self.resp_values), "configVersion": 1798160400000}}

        class _R:
            status = 200
            def read(self_inner):
                return json.dumps(payload).encode("utf-8")
            def __enter__(self_inner):
                return self_inner
            def __exit__(self_inner, *a):
                return False

        return _R()


def _sample_safety_cameras():
    cams = [
        {"cameraId": f"CAM-0{i}", "name": f"机位 {i}", "zoneCode": "REBAR_HANDOVER" if i <= 4 else "EAST_GATE",
         "cadX": 3700 + i * 20, "cadY": 1600 + i * 5, "cadZ": 10.0, "status": "ONLINE",
         "streamProtocol": "UNBOUND", "streamUrl": None, "dataSource": "FALLBACK_SIM"}
        for i in range(1, 9)
    ]
    cams[0]["streamProtocol"] = "HLS"
    cams[0]["streamUrl"] = "https://stream.bpoc.internal/live/cam01/index.m3u8"
    cams[0]["dataSource"] = "LIVE_S4_SCS"
    cams.append({
        "cameraId": "CAM-09", "name": "SCS 动态扩展机位 09", "zoneCode": "SILO_LOADING",
        "cadX": 3820, "cadY": 1575, "cadZ": 11.0, "status": "ONLINE",
        "streamProtocol": "UNBOUND", "streamUrl": None, "dataSource": "LIVE_S4_SCS",
    })
    return cams


class DtsVideoGatewayServiceTest(unittest.TestCase):
    def setUp(self):
        self.opener = FakeSysOpener()
        self.svc = vg.VideoGatewayService(
            sys_base_url="http://sys.test:20982",
            sys_token="dts-readonly-token-0123456789abcdef",
            opener=self.opener,
            cache_ttl_sec=30.0,
        )

    def test_1_get_video_config_fetches_from_sys_via_get_and_falls_back_cleanly(self):
        cfg = self.svc.get_video_config(project_id="PROJECT_B")
        self.assertEqual(cfg["source"], "SYS_CONFIG")
        self.assertEqual(cfg["defaultGrid"], 8)
        self.assertEqual(cfg["subBitrateMbps"], 2.0)
        self.assertEqual(cfg["mainBitrateMbps"], 4.0)
        self.assertEqual(cfg["retentionDays"], 15)
        self.assertEqual(cfg["preferProtocol"], "WEBRTC")
        self.assertEqual(self.opener.calls[0]["method"], "GET")
        self.assertIn("/configs/business-params", self.opener.calls[0]["url"])
        self.assertEqual(self.opener.calls[0]["headers"].get("x-sso-service-token"), "dts-readonly-token-0123456789abcdef")

        # Failure on fresh service returns safe defaults, never crashes
        bad_opener = FakeSysOpener()
        bad_opener.raise_exc = TimeoutError("sys unreachable")
        svc2 = vg.VideoGatewayService("http://sys.test:20982", "tok", opener=bad_opener)
        cfg2 = svc2.get_video_config()
        self.assertEqual(cfg2["source"], "FALLBACK_DEFAULT")
        self.assertEqual(cfg2["defaultGrid"], 8)
        self.assertEqual(cfg2["subBitrateMbps"], 2.0)

    def test_2_list_cameras_supports_8_plus_cameras_and_area_filter(self):
        res = self.svc.list_cameras(_sample_safety_cameras(), system_code="DTS", project_id="PROJECT_B")
        self.assertTrue(res["ok"])
        self.assertEqual(res["count"], 9)
        ids = [c["cameraCode"] for c in res["cameras"]]
        self.assertIn("CAM-07", ids)
        self.assertIn("CAM-08", ids)
        self.assertIn("CAM-09", ids)
        self.assertEqual(res["videoConfig"]["defaultGrid"], 8)

        filtered = self.svc.list_cameras(_sample_safety_cameras(), system_code="WMS", area_code="SILO_LOADING")
        self.assertEqual([c["cameraCode"] for c in filtered["cameras"]], ["CAM-09"])

        # deviceCode 匹配就近区域摄像头（契约三 2.1）
        by_dev = self.svc.list_cameras(_sample_safety_cameras(), system_code="DTS", device_code="SILO-09")
        self.assertEqual(by_dev["deviceCode"], "SILO-09")
        self.assertEqual(by_dev["matchedAreaCode"], "SILO_LOADING")
        self.assertEqual([c["cameraCode"] for c in by_dev["cameras"]], ["CAM-09"])

        by_crane = self.svc.list_cameras(_sample_safety_cameras(), system_code="WMS", device_code="CR-02")
        self.assertEqual(by_crane["matchedAreaCode"], "REBAR_HANDOVER")
        self.assertTrue(all(c["areaCode"] == "REBAR_HANDOVER" for c in by_crane["cameras"]))

    def test_3_live_url_returns_bound_stream_or_honest_unbound_and_redacts_creds(self):
        cams = _sample_safety_cameras()
        st1, b1 = self.svc.get_live_url(cams, system_code="DTS", camera_code="CAM-01", profile="MAIN", protocol="HLS")
        self.assertEqual(st1, 200)
        self.assertEqual(b1["status"], "READY")
        self.assertEqual(b1["playUrl"], "https://stream.bpoc.internal/live/cam01/index.m3u8")
        self.assertEqual(b1["profile"], "MAIN")
        self.assertEqual(b1["bitrateKbps"], 4000)

        st2, b2 = self.svc.get_live_url(cams, system_code="PSMS", camera_code="CAM-07", profile="SUB", protocol="WEBRTC")
        self.assertEqual(st2, 200)
        self.assertEqual(b2["status"], "UNBOUND")
        self.assertIsNone(b2["playUrl"])
        self.assertEqual(b2["profile"], "SUB")
        self.assertEqual(b2["bitrateKbps"], 2000)

        # Credentials inside upstream URL must be stripped/rejected
        cams_cred = [dict(cams[0], streamUrl="rtsp://admin:SuperSecret@192.168.1.99:554/stream1", streamProtocol="RTSP")]
        st_cred, b_cred = self.svc.get_live_url(cams_cred, system_code="DTS", camera_code="CAM-01")
        self.assertEqual(st_cred, 200)
        self.assertEqual(b_cred["status"], "UNBOUND_RAW_RTSP")
        self.assertIsNone(b_cred["playUrl"])
        self.assertNotIn("SuperSecret", json.dumps(b_cred))

        st404, _ = self.svc.get_live_url(cams, system_code="DTS", camera_code="CAM-99")
        self.assertEqual(st404, 404)

        st400, _ = self.svc.get_live_url(cams, system_code="DTS", camera_code="../bad")
        self.assertEqual(st400, 400)

    def test_4_recordings_and_playback_validate_time_range_and_never_fake_field_nvr(self):
        cams = _sample_safety_cameras()
        st_bad, _ = self.svc.search_recordings(
            cams, system_code="DTS", camera_code="CAM-01",
            start_time="2026-12-25T10:00:00+08:00", end_time="2026-12-25T09:00:00+08:00",
        )
        self.assertEqual(st_bad, 400)

        st_ok, body = self.svc.search_recordings(
            cams, system_code="DTS", camera_code="CAM-01",
            start_time="2026-12-25T08:00:00+08:00", end_time="2026-12-25T10:00:00+08:00",
        )
        self.assertEqual(st_ok, 200)
        self.assertEqual(body["upstreamStatus"], "UNBOUND_NVR")
        self.assertEqual(body["segments"], [])

        st_pb, pb = self.svc.get_playback_url(
            cams, system_code="DTS", camera_code="CAM-01",
            start_time="2026-12-25T08:00:00+08:00", end_time="2026-12-25T10:00:00+08:00",
        )
        self.assertEqual(st_pb, 200)
        self.assertEqual(pb["status"], "UNBOUND_NVR")
        self.assertIsNone(pb["playUrl"])


class _FakeSessionVerify:
    def __call__(self, tok):
        return {"username": "video_tester"} if tok == "good-video-session" else None


class DtsVideoHttpHandlerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._orig_env = {k: os.environ.get(k) for k in ("DTS_INBOX_DB", "DTS_SSO_SERVICE_TOKEN")}
        os.environ["DTS_INBOX_DB"] = os.path.join(DEPLOY_DIR, "_nonexist_video_inbox.sqlite")
        os.environ["DTS_SSO_SERVICE_TOKEN"] = "test-dts-sso-video-key-0123456789abcdef012345"
        import dts_readonly_server as srv
        cls.srv = srv
        cls._orig_verify = srv._verify_dts_session
        srv._verify_dts_session = _FakeSessionVerify()
        cls._orig_video_svc = getattr(srv, "VIDEO_SERVICE", None)
        srv.VIDEO_SERVICE = vg.VideoGatewayService(
            sys_base_url="http://sys.fake:20982",
            sys_token="fake-tok-0123456789abcdef0123456789",
            opener=FakeSysOpener(),
        )
        cls.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), srv.DtsReadonlyHandler)
        cls.port = cls.httpd.server_address[1]
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()
        cls.srv._verify_dts_session = cls._orig_verify
        if cls._orig_video_svc is not None:
            cls.srv.VIDEO_SERVICE = cls._orig_video_svc
        for k, v in cls._orig_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v

    def _req(self, method, path, headers=None, body=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.request(method, path, body=body, headers=headers or {})
        resp = conn.getresponse()
        raw = resp.read().decode("utf-8")
        st = resp.status
        conn.close()
        return st, json.loads(raw)

    def test_handler_safety_exposes_8_default_cameras_including_cam07_cam08(self):
        st, body = self._req("GET", "/api/v1/dts/safety?regionId=SHEN_TIE")
        self.assertEqual(st, 200)
        ids = [c["cameraId"] for c in body["cameras"]]
        self.assertGreaterEqual(len(ids), 8)
        self.assertIn("CAM-07", ids)
        self.assertIn("CAM-08", ids)

    def test_handler_video_endpoints_require_session_and_reject_writes_405(self):
        st401, _ = self._req("GET", "/api/v1/dts/video/cameras")
        self.assertEqual(st401, 401)

        hdr = {"Cookie": "DTS_SESSION=good-video-session"}
        st200, cams_body = self._req("GET", "/api/v1/dts/video/cameras?systemCode=PSMS&regionId=SHEN_TIE", headers=hdr)
        self.assertEqual(st200, 200)
        self.assertGreaterEqual(cams_body["count"], 8)
        self.assertEqual(cams_body["videoConfig"]["defaultGrid"], 8)

        st_live, live_body = self._req("GET", "/api/v1/dts/video/live-url?systemCode=WMS&cameraCode=CAM-07&profile=SUB", headers=hdr)
        self.assertEqual(st_live, 200)
        self.assertEqual(live_body["status"], "UNBOUND")

        st_rec, rec_body = self._req(
            "GET",
            "/api/v1/dts/video/recordings?systemCode=SCS&cameraCode=CAM-01&startTime=2026-12-25T08:00:00Z&endTime=2026-12-25T09:00:00Z",
            headers=hdr,
        )
        self.assertEqual(st_rec, 200)
        self.assertEqual(rec_body["upstreamStatus"], "UNBOUND_NVR")

        for m in ("POST", "PUT", "PATCH", "DELETE"):
            st405, b405 = self._req(m, "/api/v1/dts/video/cameras", headers=hdr, body="{}")
            self.assertEqual(st405, 405)
            self.assertEqual(b405["code"], "READONLY_SYSTEM")

    def test_5_dynamic_25_cameras_and_mp4_range_206_and_gap(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmpdir:
            clip_dir = os.path.join(tmpdir, "2027-01-01", "CAM-04")
            os.makedirs(clip_dir, exist_ok=True)
            clip_name = "CAM-04_20270101T090000_20270101T090300.mp4"
            clip_path = os.path.join(clip_dir, clip_name)
            payload_bytes = b"0123456789ABCDEF" * 64  # 1024 bytes synthetic MP4 fixture
            with open(clip_path, "wb") as f:
                f.write(payload_bytes)

            op = FakeSysOpener()
            op.resp_values["video.camera.totalCount"] = "25"
            op.resp_values["video.record.segmentDurationSec"] = "180"
            op.resp_values["video.record.namingPattern"] = "{cameraCode}_{startCST}_{endCST}.mp4"
            op.resp_values["video.camera.mappingsJson"] = json.dumps([
                {"cameraCode": "CAM-04", "nameZh": "钢筋库07跨", "nameEn": "Rebar Bay 07", "areaCode": "REBAR_HANDOVER", "deviceCodes": ["CR-02", "BC-07"], "enabled": True, "cadX": 3726, "cadY": 1720, "cadZ": 11.2},
            ], ensure_ascii=False)

            orig = self.srv.VIDEO_SERVICE
            self.srv.VIDEO_SERVICE = vg.VideoGatewayService(
                sys_base_url="http://sys.fake:20982",
                sys_token="fake-tok-0123456789abcdef0123456789",
                opener=op,
                clips_root=tmpdir,
            )
            try:
                hdr = {"Cookie": "DTS_SESSION=good-video-session"}
                st, cams_body = self._req("GET", "/api/v1/dts/video/cameras?systemCode=SCS&regionId=SHEN_TIE", headers=hdr)
                self.assertEqual(st, 200)
                self.assertEqual(cams_body["count"], 25)
                cam04 = next(c for c in cams_body["cameras"] if c["cameraCode"] == "CAM-04")
                self.assertEqual(cam04["nameEn"], "Rebar Bay 07")
                self.assertEqual(cam04["calibrationStatus"], "CALIBRATED")
                cam25 = next(c for c in cams_body["cameras"] if c["cameraCode"] == "CAM-25")
                self.assertEqual(cam25["calibrationStatus"], "PENDING_CALIBRATION")

                # Exact deviceCode lookup
                st_d, dev_body = self._req("GET", "/api/v1/dts/video/cameras?systemCode=PSMS&deviceCode=CR-02", headers=hdr)
                self.assertEqual(st_d, 200)
                self.assertEqual([c["cameraCode"] for c in dev_body["cameras"]], ["CAM-04"])

                # Recordings hit + targetTime playback startOffsetSec calculation
                st_pb, pb = self._req(
                    "GET",
                    "/api/v1/dts/video/playback-url?systemCode=SCS&cameraCode=CAM-04&targetTime=2027-01-01T09:01:25%2B08:00",
                    headers=hdr,
                )
                self.assertEqual(st_pb, 200)
                self.assertEqual(pb["status"], "READY")
                self.assertEqual(pb["startOffsetSec"], 85)
                self.assertTrue(pb["playUrl"].startswith("/api/v1/dts/video/media/playback/CAM-04?clipId="))

                # HTTP Range 206 Partial Content verification
                conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
                conn.request("GET", pb["playUrl"], headers={**hdr, "Range": "bytes=0-15"})
                resp = conn.getresponse()
                chunk = resp.read()
                self.assertEqual(resp.status, 206)
                self.assertEqual(resp.getheader("Accept-Ranges"), "bytes")
                self.assertEqual(resp.getheader("Content-Range"), "bytes 0-15/1024")
                self.assertEqual(chunk, b"0123456789ABCDEF")
                conn.close()

                # Path traversal & wrong camera rejection
                st_trav, _ = self._req("GET", "/api/v1/dts/video/media/playback/CAM-04?clipId=../../etc/passwd.mp4", headers=hdr)
                self.assertEqual(st_trav, 400)
                st_mismatch, _ = self._req("GET", "/api/v1/dts/video/media/playback/CAM-01?clipId=2027-01-01/CAM-04/" + clip_name, headers=hdr)
                self.assertEqual(st_mismatch, 403)

                # RECORDING_GAP negative verification
                st_gap, gap = self._req(
                    "GET",
                    "/api/v1/dts/video/playback-url?systemCode=SCS&cameraCode=CAM-04&targetTime=2027-01-01T15:00:00%2B08:00",
                    headers=hdr,
                )
                self.assertEqual(st_gap, 200)
                self.assertEqual(gap["status"], "RECORDING_GAP")
                self.assertIsNone(gap["playUrl"])

                # Write method still rejected with 405
                st_post, b_post = self._req("POST", pb["playUrl"], headers=hdr, body="{}")
                self.assertEqual(st_post, 405)
                self.assertEqual(b_post["code"], "READONLY_SYSTEM")
            finally:
                self.srv.VIDEO_SERVICE = orig

    def test_6_isolated_inbound_video_tokens_and_path_lease_206(self):
        import re
        import tempfile

        sensitive_query_re = re.compile(
            r"(?i)(?:^|[&;?])(?:[^=&;]*(?:password|passwd|pwd|token|secret|signature|credential|ticket|jwt|api[_-]?key|access[_-]?key|auth)[^=&;]*|key|sig|sign|ak|sk)(?:=|[&;]|$)"
        )
        video_tok = "scs-video-readonly-token-0123456789abcdef0123456789"
        short_tok = "too-short-token"
        lease_secret = "shared-dts-video-lease-secret-0123456789abcdef0123"

        with tempfile.TemporaryDirectory() as tmpdir:
            clip_dir = os.path.join(tmpdir, "2027-01-02", "CAM-04")
            os.makedirs(clip_dir, exist_ok=True)
            clip_name = "CAM-04_20270102T090000_20270102T090300.mp4"
            clip_path = os.path.join(clip_dir, clip_name)
            payload_bytes = b"LEASE206PAYLOAD!" * 64  # 1024 bytes
            with open(clip_path, "wb") as f:
                f.write(payload_bytes)

            orig_svc = self.srv.VIDEO_SERVICE
            orig_tokens = list(self.srv.DTS_VIDEO_INBOUND_SERVICE_TOKENS)
            orig_lease = self.srv.DTS_VIDEO_LEASE_SECRET
            try:
                self.srv.DTS_VIDEO_INBOUND_SERVICE_TOKENS = self.srv._parse_video_inbound_tokens(
                    f"{short_tok}, {video_tok}"
                )
                self.assertEqual(self.srv.DTS_VIDEO_INBOUND_SERVICE_TOKENS, [video_tok])
                self.srv.DTS_VIDEO_LEASE_SECRET = lease_secret
                self.srv.VIDEO_SERVICE = vg.VideoGatewayService(
                    sys_base_url="http://sys.fake:20982",
                    sys_token="fake-tok-0123456789abcdef0123456789",
                    opener=FakeSysOpener(),
                    clips_root=tmpdir,
                    lease_secret=lease_secret,
                    lease_ttl_sec=300,
                )

                # 1. Short token rejected on video APIs
                st_short, _ = self._req(
                    "GET",
                    "/api/v1/dts/video/cameras?systemCode=SCS",
                    headers={"X-SSO-Service-Token": short_tok},
                )
                self.assertEqual(st_short, 401)

                # 2. Dedicated inbound video token succeeds on /recordings & /playback-url
                vid_hdr = {"X-SSO-Service-Token": video_tok}
                st_rec, rec = self._req(
                    "GET",
                    "/api/v1/dts/video/recordings?systemCode=SCS&cameraCode=CAM-04"
                    "&startTime=2027-01-02T09:00:00%2B08:00&endTime=2027-01-02T09:05:00%2B08:00",
                    headers=vid_hdr,
                )
                self.assertEqual(st_rec, 200)
                self.assertEqual(rec["upstreamStatus"], "READY")
                self.assertEqual(len(rec["segments"]), 1)

                st_pb, pb = self._req(
                    "GET",
                    "/api/v1/dts/video/playback-url?systemCode=SCS&cameraCode=CAM-04&targetTime=2027-01-02T09:01:30%2B08:00",
                    headers=vid_hdr,
                )
                self.assertEqual(st_pb, 200)
                self.assertEqual(pb["status"], "READY")
                self.assertEqual(pb["startOffsetSec"], 90)
                play_url = pb["playUrl"]
                self.assertTrue(play_url.startswith("/api/v1/dts/video/media/lease/v1-"))
                query_part = urllib.parse.urlsplit(play_url).query
                self.assertIsNone(sensitive_query_re.search(query_part))

                # 3. Dedicated video token MUST NEVER work on /api/v1/auth/sso/exchange (physical isolation!)
                st_ex, _ = self._req(
                    "POST",
                    "/api/v1/auth/sso/exchange",
                    headers={**vid_hdr, "Content-Type": "application/json"},
                    body=json.dumps({"ticket": "fake-ticket"}),
                )
                self.assertEqual(st_ex, 401)

                # 4. Leased playUrl streams HTTP 206 Range WITHOUT Cookie or Service Token!
                conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
                conn.request("GET", play_url, headers={"Range": "bytes=0-15"})
                resp = conn.getresponse()
                chunk = resp.read()
                self.assertEqual(resp.status, 206)
                self.assertEqual(resp.getheader("Accept-Ranges"), "bytes")
                self.assertEqual(resp.getheader("Content-Range"), "bytes 0-15/1024")
                self.assertEqual(chunk, b"LEASE206PAYLOAD!")
                conn.close()

                # 5. Tampered lease / wrong camera / expired lease rejected with 401/403
                parts = urllib.parse.urlsplit(play_url)
                seg_parts = parts.path.split("/")
                # /api/v1/dts/video/media/lease/{leaseId}/{cameraCode}
                tampered_lid = seg_parts[7][:-4] + ("0000" if not seg_parts[7].endswith("0000") else "ffff")
                tampered_url = "/".join(seg_parts[:7] + [tampered_lid, seg_parts[8]]) + "?" + parts.query
                st_tamp, _ = self._req("GET", tampered_url)
                self.assertEqual(st_tamp, 403)

                wrong_cam_url = "/".join(seg_parts[:8] + ["CAM-01"]) + "?" + parts.query
                st_wcam, _ = self._req("GET", wrong_cam_url)
                self.assertEqual(st_wcam, 403)

                exp_lid, _ = vg.mint_media_lease_id(lease_secret, "CAM-04", pb["clipId"], ttl_sec=60, now_ts=1_700_000_000)
                exp_url = f"/api/v1/dts/video/media/lease/{exp_lid}/CAM-04?{parts.query}"
                st_exp, b_exp = self._req("GET", exp_url)
                self.assertEqual(st_exp, 401)
                self.assertEqual(b_exp["code"], "VIDEO_LEASE_EXPIRED")

                # 6. POST to lease URL still hard 405
                st_post, b_post = self._req("POST", play_url, body="{}")
                self.assertEqual(st_post, 405)
                self.assertEqual(b_post["code"], "READONLY_SYSTEM")
            finally:
                self.srv.VIDEO_SERVICE = orig_svc
                self.srv.DTS_VIDEO_INBOUND_SERVICE_TOKENS = orig_tokens
                self.srv.DTS_VIDEO_LEASE_SECRET = orig_lease

    def test_7_runtime_config_aggregates_sys_and_caches_with_since_version(self):
        class _RuntimeSysOpener(FakeSysOpener):
            def __init__(self):
                super().__init__()
                self.version = 1001
                self.resp_values = {
                    "dts.poll.intervalMs": "4000",
                    "dts.render.qualityPreset": "PERFORMANCE",
                    "dts.layer.defaultVisibilityJson": json.dumps(
                        {"storage": True, "health": True, "safety": True, "routeGuides": False, "plannedZones": False, "cadOverlay": True}
                    ),
                    "wms.steel.spanCount": "15",
                    "wms.steel.slotsPerSpan": "10",
                    "wms.steel.maxStackLayers": "6",
                    "wms.silo.totalCount": "40",
                    "wms.silo.highLevelAlertPct": "72",
                    "wms.silo.lowLevelAlertPct": "18",
                    "ehms.health.warningScore": "80",
                    "ehms.health.criticalScore": "55",
                    "scs.gantry.minWarningSpacingM": "16.5",
                    "scs.gantry.minHardSpacingM": "7.5",
                    "public.cargo.typesJson": json.dumps([{"code": "REBAR", "enabled": True}, {"code": "FLYASH", "enabled": True}]),
                    "public.workstation.catalogJson": json.dumps([{"code": "WS-01", "enabled": True}]),
                    "public.equipment.typesJson": json.dumps([{"code": "GANTRY", "enabled": True}]),
                    "public.waitReason.catalogJson": json.dumps([{"code": "WAIT-1", "enabled": True}]),
                }

            def open(self, req, timeout=5):
                self.calls.append({"method": req.get_method(), "url": req.full_url})
                if self.raise_exc is not None:
                    raise self.raise_exc
                qs = urllib.parse.parse_qs(urllib.parse.urlsplit(req.full_url).query)
                since_raw = (qs.get("sinceVersion") or [""])[0]
                if since_raw and int(since_raw) >= self.version:
                    payload = {"code": 0, "data": {"changed": False, "configVersion": self.version, "count": 0, "values": {}, "items": []}}
                else:
                    payload = {"code": 0, "data": {"changed": True, "configVersion": self.version, "values": dict(self.resp_values)}}

                class _R:
                    status = 200
                    def read(self_inner):
                        return json.dumps(payload).encode("utf-8")
                    def __enter__(self_inner):
                        return self_inner
                    def __exit__(self_inner, *a):
                        return False

                return _R()

        opener = _RuntimeSysOpener()
        orig_rt = self.srv.RUNTIME_CONFIG_SERVICE
        try:
            self.srv.RUNTIME_CONFIG_SERVICE = vg.DtsRuntimeConfigService(
                sys_base_url="http://sys.fake:20982",
                sys_token="fake-tok-0123456789abcdef0123456789",
                opener=opener,
                cache_ttl_sec=30.0,
            )
            st1, body1 = self._req("GET", "/api/v1/dts/runtime-config?projectId=PROJECT_B&regionId=SHEN_TIE")
            self.assertEqual(st1, 200)
            self.assertEqual(body1["source"], "SYS_CONFIG")
            self.assertEqual(body1["configVersion"], 1001)
            self.assertEqual(body1["dts"]["renderQualityPreset"], "PERFORMANCE")
            self.assertTrue(body1["dts"]["defaultLayerVisibility"]["storage"])
            self.assertFalse(body1["dts"]["defaultLayerVisibility"]["plannedZones"])
            self.assertEqual(body1["wms"]["steelSpanCount"], 15)
            self.assertEqual(body1["wms"]["siloHighLevelAlertPct"], 72.0)
            self.assertEqual(body1["ehms"]["healthWarningScore"], 80.0)
            self.assertEqual(body1["scs"]["gantryMinHardSpacingM"], 7.5)
            self.assertEqual(body1["publicCatalogs"]["cargoTypesCount"], 2)
            self.assertEqual(len(opener.calls), 1)

            # Force refresh with unchanged configVersion -> sends sinceVersion=1001 and preserves cached values!
            st2, body2 = self._req("GET", "/api/v1/dts/runtime-config?projectId=PROJECT_B&regionId=SHEN_TIE&refresh=1")
            self.assertEqual(st2, 200)
            self.assertIn("sinceVersion=1001", opener.calls[1]["url"])
            self.assertEqual(body2["dts"]["renderQualityPreset"], "PERFORMANCE")
            self.assertEqual(body2["wms"]["siloHighLevelAlertPct"], 72.0)

            # Bump version in SYS -> force refresh fetches updated value immediately
            opener.version = 1002
            opener.resp_values["dts.render.qualityPreset"] = "HIGH"
            st3, body3 = self._req("GET", "/api/v1/dts/runtime-config?projectId=PROJECT_B&regionId=SHEN_TIE&refresh=1")
            self.assertEqual(st3, 200)
            self.assertEqual(body3["configVersion"], 1002)
            self.assertEqual(body3["dts"]["renderQualityPreset"], "HIGH")

            # POST rejected with 405
            st_post, b_post = self._req("POST", "/api/v1/dts/runtime-config", body="{}")
            self.assertEqual(st_post, 405)
            self.assertEqual(b_post["code"], "READONLY_SYSTEM")
        finally:
            self.srv.RUNTIME_CONFIG_SERVICE = orig_rt


if __name__ == "__main__":
    unittest.main()
