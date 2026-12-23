"""Unit tests for EdgeBridge deep-link continuation (`next` parameter).

Tests run locally via unittest without external dependencies.
"""
import http.client
import http.server
import json
import threading
import unittest
import urllib.parse

from cross_domain_sso import CentralBridge, EdgeBridge, deep_link_next, reply, Denied


class DeepLinkValidationTests(unittest.TestCase):
    def test_valid_relative_deep_links_preserve_query_encoding(self):
        raw = "/process/records?taskId=WO%2F2026-01&from=dts&tag=a%26b"
        self.assertEqual(raw, deep_link_next({"next": [raw]}))

    def test_rejects_external_protocol_relative_and_traversal_urls(self):
        bad_values = [
            "https://evil.example/process/records?taskId=1",
            "http://evil.example/x",
            "//evil.example/process/records",
            "///evil.example/x",
            "/\\evil.example",
            "/process/../admin",
            "/%2e%2e/admin",
            "/%2f%2fevil.example",
            "/process/%5c..%5cadmin",
            "/process/records?x=1#fragment",
            "/process/records\t?taskId=1",
            "javascript:alert(1)",
            "",
            "/" + "a" * 1100,
        ]
        for value in bad_values:
            with self.subTest(value=value[:60]):
                with self.assertRaises(Denied) as ctx:
                    deep_link_next({"next": [value]})
                self.assertEqual(400, ctx.exception.status)

    def test_rejects_credential_like_query_keys(self):
        for key in ("token", "accessToken", "ticket", "password", "secret", "session", "Authorization", "credential"):
            with self.subTest(key=key):
                with self.assertRaises(Denied):
                    deep_link_next({"next": [f"/process/records?{key}=abc"]})

    def test_duplicate_next_parameter_rejected(self):
        with self.assertRaises(Denied):
            deep_link_next({"next": ["/a", "/b"]})


class DeepLinkBrowserFlowTests(unittest.TestCase):
    def setUp(self):
        self.servers = []
        self.logged_in = True

        class Native(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                assert data["ticket"] == "ticket-stays-server-side"
                reply(self, 200, {"ok": True}, cookies=["PSMS_SSO=host-only-cookie; Path=/; HttpOnly; SameSite=Lax"])

        native = self.serve(Native)

        owner = self

        class Edge(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_GET(self):
                owner.edge.dispatch(self)

        edge = self.serve(Edge)
        self.edge_url = f"http://127.0.0.1:{edge.server_port}"

        class Central(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_GET(self):
                owner.central.dispatch(self)

            def do_POST(self):
                owner.central.dispatch(self)

        central = self.serve(Central)
        self.central_url = f"http://127.0.0.1:{central.server_port}"

        def navigation(_):
            return {"systems": [{"appCode": "PSMS", "entryBasePath": "/production-dispatch/",
                                 "entryBaseUrl": self.edge_url + "/",
                                 "children": [{"stableMenuKey": "PSMS:ui-005",
                                               "entryPath": "/production-dispatch/dispatch/work-orders",
                                               "canLaunch": True}]}]}

        self.central = CentralBridge(
            {"psms": {"origin": self.edge_url, "credential": "c" * 32}},
            lambda h: {"token": "iam-token"} if self.logged_in else None,
            navigation,
            lambda s, a: "ticket-stays-server-side",
            allow_http=True,
        )
        self.edge = EdgeBridge("psms", self.edge_url, self.central_url, "c" * 32,
                               f"http://127.0.0.1:{native.server_port}/exchange", allow_http=True)

    def serve(self, handler):
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.servers.append(server)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        return server

    def tearDown(self):
        for s in self.servers:
            s.shutdown()
            s.server_close()

    def request(self, url, cookie=None):
        u = urllib.parse.urlsplit(url)
        conn = http.client.HTTPConnection(u.hostname, u.port, timeout=5)
        h = {"Cookie": cookie} if cookie else {}
        conn.request("GET", u.path + ("?" + u.query if u.query else ""), headers=h)
        r = conn.getresponse()
        hdrs = dict(r.getheaders())
        hdrs["_all_set_cookie"] = [v for k, v in r.getheaders() if k.lower() == "set-cookie"]
        value = (r.status, hdrs, r.read())
        conn.close()
        return value

    def test_deep_link_survives_unauthenticated_login_and_lands_on_exact_query(self):
        next_path = "/process/records?taskId=WO-8848%2FA&from=dts"
        start = self.edge_url + "/sso/start?" + urllib.parse.urlencode({"page": "PSMS:ui-005", "next": next_path})
        status, headers, _ = self.request(start)
        self.assertEqual(303, status)
        cookie = headers["Set-Cookie"].split(";")[0]
        auth_url = headers["Location"]
        # next must NOT leak into central bridge URL parameters
        self.assertNotIn("next=", auth_url)

        self.logged_in = False
        status, headers, _ = self.request(auth_url, cookie)
        self.assertEqual(303, status)
        self.assertTrue(headers["Location"].startswith("/portal/?ssoReturn="))
        sso_return = urllib.parse.parse_qs(urllib.parse.urlsplit(headers["Location"]).query)["ssoReturn"][0]
        # Also verify ssoReturn itself preserves every query key of /sso/authorize
        q_return = urllib.parse.parse_qs(urllib.parse.urlsplit(sso_return).query)
        self.assertEqual(["PSMS:ui-005"], q_return["page"])
        self.assertIn("state", q_return)

        self.logged_in = True
        status, headers, _ = self.request(self.central_url + sso_return)
        self.assertEqual(303, status)
        callback = headers["Location"]
        status, headers, _ = self.request(callback, cookie)
        self.assertEqual(303, status)
        # Lands on registered origin with exact path & query of next, and sets native PSMS_SSO cookie
        expected_path_query = urllib.parse.urlunsplit(("", "", "/process/records", "taskId=WO-8848%2FA&from=dts", ""))
        self.assertEqual(expected_path_query, urllib.parse.urlsplit(headers["Location"]).path + "?" + urllib.parse.urlsplit(headers["Location"]).query)
        self.assertEqual(self.edge_url, urllib.parse.urlunsplit(("", "", "", "", "") if False else (urllib.parse.urlsplit(headers["Location"]).scheme, urllib.parse.urlsplit(headers["Location"]).netloc, "", "", "")))
        self.assertTrue(any("PSMS_SSO=" in c for c in headers.get("_all_set_cookie", [])), headers.get("_all_set_cookie"))

    def test_without_next_falls_back_to_menu_target(self):
        status, headers, _ = self.request(self.edge_url + "/sso/start?page=PSMS%3Aui-005")
        self.assertEqual(303, status)
        cookie = headers["Set-Cookie"].split(";")[0]
        _, headers, _ = self.request(headers["Location"])
        status, headers, _ = self.request(headers["Location"], cookie)
        self.assertEqual(303, status)
        self.assertEqual(self.edge_url + "/dispatch/work-orders", headers["Location"])

    def test_malicious_next_is_rejected_at_edge_start_before_any_transaction(self):
        for bad in ("//evil.example/x", "https://evil.example/", "/%2f%2fevil.example"):
            url = self.edge_url + "/sso/start?" + urllib.parse.urlencode({"page": "PSMS:ui-005", "next": bad})
            self.assertEqual(400, self.request(url)[0])


if __name__ == "__main__":
    unittest.main()
