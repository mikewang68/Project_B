"""Unit tests guarding the production ConfigMap-mounted SSO launcher scripts.

运行：python -m unittest -v test_bpoc_cloud_launcher.py
防回退意义：确保线上靠 ConfigMap/sso-portal-launcher 挂载维持的 3 项关键行为不被破坏：
  1. 创建 portal 前端软链接到 /etc/portal-frontend；
  2. 替换 IAM/SYS 127.0.0.1 本地回环地址为集群内网地址；
  3. DTS SSO HARDEN：强制 DTS 兜底注入 entryBaseUrl=https://dts.bpoc.internal/dts/ 且 ssoEnabled=True。
"""
import ast
import io
import json
import os
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
LAUNCHER_DIR = os.path.join(HERE, 'bpoc-cloud-launcher')


class PortalLauncherTests(unittest.TestCase):
    def test_start_portal_rewrites_e21_bff_before_exec(self):
        portal_py = os.path.join(LAUNCHER_DIR, 'start_portal.py')
        src = open(portal_py, encoding='utf-8').read()

        # Strip the final exec(compile(...)) call by replacing it with a capture call into our test dict,
        # executed in an isolated dict namespace (never touches real builtins.exec).
        # Exact multi-line shape observed in live /app/e21_bff.py (verified 2026-12-25: each token count=1)
        fake_bff = (
            '                    "entryBasePath": "/dts/",\n'
            '                    "entryBaseUrl": base_url,\n'
            '                    "ssoEnabled": False,\n'
            '                    "children": [\n'
            '                        {\n'
            '                            "stableMenuKey": "DTS:workbench",\n'
            '                        },\n'
            '                    ],\n'
            '                op_perms["DTS"] = ["dts:workbench:view", "dts:bigscreen:view", "dts:calibration:view"]\n'
            '                    if sess.get("userContext") is not None:\n'
            '                        try:\n'
            '                            result, _ = sso_request_json(IAM_BASE_URL + IAM_CONTEXT_PATH + "/auth/me",\n'
            '                                headers={"Authorization": "Bearer " + sess["token"]})\n'
            '                            data = result.get("data", {})\n'
            '                            context = data.get("userContext")\n'
            '                            if result.get("code") != 0 or data.get("user", {}).get("id") != sess["user"].get("id"):\n'
            '                                raise ValueError("Portal principal mismatch")\n'
            '                            full, readonly, mode = scope_session_flags(context)\n'
            '                            sess.update(user=data["user"], roles=data.get("roles", []),\n'
            '                                permissions=data.get("permissions", []), userContext=context,\n'
            '                                superAdmin=full, readOnly=readonly, accessMode=mode)\n'
            '                        except Exception:\n'
            '                            # No stale authorization or context is returned on an outage or revoke.\n'
            '                            revoke_session(sid)\n'
            '                            return None, None\n'
            'IAM = "http://127.0.0.1:{IAM_PORT}"\n'
            'SYS = "http://127.0.0.1:{SYS_PORT}"\n'
        )

        # Replace final exec line with capturing expression
        needle = 'exec(compile(code, src_path, "exec"), g)'
        self.assertIn(needle, src, 'start_portal.py exec pattern changed - update test')
        instrumented = src.replace(needle, 'capture_result(code, src_path, g)')

        captured = {}

        def capture_result(code_text, src_path, g):
            _ = src_path, g
            captured['code_text'] = code_text

        real_open = open

        def fake_open(path, mode='r', encoding=None, *a, **kw):
            if path == '/app/e21_bff.py':
                return io.StringIO(fake_bff)
            return real_open(path, mode, encoding=encoding, *a, **kw)

        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {'BASE_DIR': tmp}, clear=True), \
                 mock.patch('builtins.open', side_effect=fake_open), \
                 mock.patch('os.symlink', side_effect=lambda s_t, d_t: captured.setdefault('symlink', (s_t, d_t))):
                ns = {'__name__': 'test_sandbox', 'capture_result': capture_result}
                exec(compile(instrumented, portal_py, 'exec'), ns)

        code_text = captured['code_text']
        self.assertIn('"entryBaseUrl": "https://dts.bpoc.internal/dts/",', code_text)
        self.assertIn('"ssoEnabled": True,', code_text)
        self.assertNotIn('"ssoEnabled": False,', code_text)
        self.assertIn('"stableMenuKey": "DTS:home",', code_text)
        self.assertNotIn('"stableMenuKey": "DTS:workbench",', code_text)
        self.assertIn('"dts:scene:view"', code_text)
        self.assertNotIn('"dts:workbench:view"', code_text)
        self.assertIn('iam.bpoc-cloud.svc.cluster.local:28184', code_text)
        self.assertIn('sys.bpoc-cloud.svc.cluster.local:20982', code_text)
        self.assertIn('for _attempt in range(2):', code_text)
        self.assertIn('if _failure.status in (401, 403):', code_text)
        self.assertEqual(captured['symlink'], ('/etc/portal-frontend', mock.ANY if False else captured['symlink'][1]))

    def test_edge_launcher_allows_http_and_binds_all_interfaces(self):
        edge_py = os.path.join(LAUNCHER_DIR, 'start_edge.py')
        src = open(edge_py, encoding='utf-8').read()
        ast.parse(src)
        self.assertIn('kw["allow_http"] = True', src)
        self.assertIn('("0.0.0.0", int(cfg["port"]))', src)
        self.assertIn('InternalEdgeBridge', src)

    def test_mounts_snapshot_covers_critical_configmaps(self):
        snap_path = os.path.join(LAUNCHER_DIR, 'live-workload-mounts-snapshot-20261225.json')
        snap = json.load(open(snap_path, encoding='utf-8'))
        text = json.dumps(snap, ensure_ascii=False)
        for must_have_cm in (
            'sso-portal-launcher',
            'dts-sso-gateway-code',
            'dts-web-sso-assets-20261224',
            'sso-cross-domain-deep-link',
        ):
            self.assertIn(must_have_cm, text)
        self.assertNotIn('valueFrom', text)


if __name__ == '__main__':
    unittest.main()
