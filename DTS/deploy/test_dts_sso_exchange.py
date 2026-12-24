# -*- coding: utf-8 -*-
"""DTS 网关 SSO exchange 端点单测：验证仅内部边缘凭据可换票、业务写方法仍严格 405。"""
import http.server
import json
import os
import sys
import threading
import unittest
import urllib.request
import urllib.error

DEPLOY_DIR = os.path.dirname(os.path.abspath(__file__))
if DEPLOY_DIR not in sys.path:
    sys.path.insert(0, DEPLOY_DIR)

SVC_TOKEN = "dts-test-svc-token-012345678901234567890123456789"


class FakeIamHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass
    def do_POST(self):
        length = int(self.headers.get('Content-Length') or 0)
        body = json.loads(self.rfile.read(length) or b'{}')
        tok = self.headers.get('X-SSO-Service-Token', '')
        if tok != SVC_TOKEN or body.get('audience') != 'dts' or body.get('ticket') != 'valid-ticket-1':
            self.send_response(403); self.send_header('Content-Type', 'application/json'); self.end_headers()
            self.wfile.write(b'{"code":40301,"message":"denied"}')
            return
        raw = json.dumps({"code": 0, "data": {"username": "leiwen_platform_admin", "subject": "u-1", "localSubject": "admin-dts"}}).encode()
        self.send_response(200); self.send_header('Content-Type', 'application/json'); self.send_header('Content-Length', str(len(raw))); self.end_headers()
        self.wfile.write(raw)


class DtsSsoExchangeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.iam = http.server.ThreadingHTTPServer(('127.0.0.1', 0), FakeIamHandler)
        threading.Thread(target=cls.iam.serve_forever, daemon=True).start()
        iam_port = cls.iam.server_address[1]
        os.environ.update({
            'DTS_SSO_SERVICE_TOKEN': SVC_TOKEN,
            'DTS_SSO_IAM_BASE_URL': f'http://127.0.0.1:{iam_port}/api/v1/iam',
            'DTS_INBOX_DB': '/nonexistent.sqlite',
            'DTS_PSMS_ENABLED': '0',
            'DTS_OPENGAUSS_READ_ENABLED': '0',
        })
        import dts_readonly_server as dts
        cls.dts = dts
        cls.srv = dts.ThreadingDtsServer(('127.0.0.1', 0), dts.DtsReadonlyHandler)
        cls.port = cls.srv.server_address[1]
        threading.Thread(target=cls.srv.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown(); cls.srv.server_close()
        cls.iam.shutdown(); cls.iam.server_close()

    def req(self, method, path, body=None, headers=None):
        h = {'Content-Type': 'application/json'}
        if headers: h.update(headers)
        data = json.dumps(body).encode() if body is not None else None
        rq = urllib.request.Request(f'http://127.0.0.1:{self.port}' + path, data=data, headers=h, method=method)
        try:
            r = urllib.request.urlopen(rq, timeout=8)
            return r.status, dict(r.headers), json.loads(r.read().decode())
        except urllib.error.HTTPError as e:
            return e.code, dict(e.headers), json.loads(e.read().decode())

    def test_browser_direct_exchange_without_service_token_rejected(self):
        st, _, _ = self.req('POST', '/api/v1/auth/sso/exchange', {'ticket': 'valid-ticket-1'})
        self.assertEqual(st, 401)

    def test_valid_exchange_sets_cookie_and_auth_me_works(self):
        st, hdrs, body = self.req('POST', '/api/v1/auth/sso/exchange', {'ticket': 'valid-ticket-1'}, {'X-SSO-Service-Token': SVC_TOKEN})
        self.assertEqual(st, 200)
        cookie = hdrs.get('Set-Cookie') or hdrs.get('set-cookie')
        self.assertIn('DTS_SESSION=', cookie)
        self.assertIn('HttpOnly', cookie)
        st2, _, me = self.req('GET', '/api/v1/auth/me', headers={'Cookie': cookie.split(';')[0]})
        self.assertEqual(st2, 200)
        self.assertEqual(me['data']['username'], 'leiwen_platform_admin')

    def test_signed_session_verifies_across_processes_with_empty_memory(self):
        st, hdrs, _ = self.req('POST', '/api/v1/auth/sso/exchange', {'ticket': 'valid-ticket-1'}, {'X-SSO-Service-Token': SVC_TOKEN})
        self.assertEqual(st, 200)
        cookie_val = (hdrs.get('Set-Cookie') or '').split(';')[0].split('=', 1)[1]
        # Simulate another pod's process whose local _DTS_SESSIONS memory dict is empty
        orig = dict(self.dts._DTS_SESSIONS)
        try:
            self.dts._DTS_SESSIONS.clear()
            st2, _, me = self.req('GET', '/api/v1/auth/me', headers={'Cookie': 'DTS_SESSION=' + cookie_val})
            self.assertEqual(st2, 200)
            self.assertEqual(me['data']['username'], 'leiwen_platform_admin')
            # Tampered signature must fail
            bad = cookie_val[:-3] + ('abc' if not cookie_val.endswith('abc') else 'xyz')
            st3, _, _ = self.req('GET', '/api/v1/auth/me', headers={'Cookie': 'DTS_SESSION=' + bad})
            self.assertEqual(st3, 401)
        finally:
            self.dts._DTS_SESSIONS.update(orig)

    def test_business_write_endpoints_still_405(self):
        st, _, b = self.req('POST', '/api/v1/dts/alerts', {'x': 1})
        self.assertEqual(st, 405)
        self.assertEqual(b['code'], 'READONLY_SYSTEM')


if __name__ == '__main__':
    unittest.main(verbosity=2)
