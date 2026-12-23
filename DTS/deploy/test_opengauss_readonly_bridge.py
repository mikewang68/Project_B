#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""opengauss_readonly_bridge.py 单元测试（纯 mock，零外部数据库依赖）。"""
import json
import unittest
from opengauss_readonly_bridge import OpenGaussReadOnlyBridge, JAVA_BRIDGE_SOURCE


class FakeProc:
    def __init__(self, response_lines):
        self._out = "\n".join(response_lines) + "\n"
        import io
        self.stdout = io.StringIO(self._out)
        self.stdin = io.StringIO()
        self._alive = True

    def poll(self):
        return None if self._alive else 0

    def terminate(self):
        self._alive = False


class OpenGaussBridgeTests(unittest.TestCase):
    def test_disabled_by_default_and_no_subprocess_started(self):
        b = OpenGaussReadOnlyBridge(env={})
        self.assertFalse(b.enabled())
        res = b.query("scenes", "PROJECT_B", "SHEN_TIE")
        self.assertFalse(res["ok"])
        self.assertEqual("OPENGAUSS_READ_DISABLED", res["code"])

    def test_rejects_sql_injection_and_path_traversal_identifiers(self):
        b = OpenGaussReadOnlyBridge(env={"DTS_OPENGAUSS_READ_ENABLED": "1"})
        for bad in ("PROJECT_B' OR '1'='1", "../../etc/passwd", "a b", "x; DROP TABLE dts_yard_scene"):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    b.query("scenes", bad, "SHEN_TIE")
        with self.assertRaises(ValueError):
            b.query("drop_everything", "PROJECT_B", "SHEN_TIE")

    def test_java_source_has_no_write_statements(self):
        # 只读 SQL 契约：不含 INSERT/UPDATE/DELETE/DDL 关键字调用（除 setReadOnly / 错误描述）
        upper = JAVA_BRIDGE_SOURCE.upper()
        for kw in ("INSERT INTO", "UPDATE ", "DELETE FROM", "CREATE TABLE", "ALTER TABLE", "DROP TABLE"):
            self.assertNotIn(kw, upper)
        self.assertIn('c.setReadOnly(true)', JAVA_BRIDGE_SOURCE)

    def test_get_scene_bundle_empty_database_returns_real_zeros(self):
        b = OpenGaussReadOnlyBridge(env={"DTS_OPENGAUSS_READ_ENABLED": "1"})
        fake = FakeProc([
            '{"id":"r1","ok":true,"result":{"ok":true,"op":"scenes","rows":[],"count":0}}',
        ])
        b._proc = fake
        res = b.get_scene_bundle("PROJECT_B", "XIZANG_TIE")
        self.assertTrue(res["ok"])
        self.assertEqual(0, res["sceneCount"])
        self.assertEqual(0, res["layersCount"])
        self.assertEqual([], res["scenes"])
        self.assertEqual("bpoc_integrated_v10.dts", res["source"])
        b.close()

    def test_scene_bundle_reads_children_only_when_scenes_present(self):
        b = OpenGaussReadOnlyBridge(env={"DTS_OPENGAUSS_READ_ENABLED": "1"})
        fake = FakeProc([
            '{"id":"r1","ok":true,"result":{"ok":true,"op":"scenes","rows":[{"id":1}],"count":1}}',
            '{"id":"r2","ok":true,"result":{"ok":true,"op":"layers","rows":[{"layer_code":"L1"}],"count":1}}',
            '{"id":"r3","ok":true,"result":{"ok":true,"op":"assets","rows":[],"count":0}}',
            '{"id":"r4","ok":true,"result":{"ok":true,"op":"process","rows":[{"step_no":1}],"count":1}}',
            '{"id":"r5","ok":true,"result":{"ok":true,"op":"links","rows":[],"count":0}}',
        ])
        b._proc = fake
        res = b.get_scene_bundle("PROJECT_B", "SHEN_TIE")
        self.assertEqual(1, res["sceneCount"])
        self.assertEqual(1, res["layersCount"])
        self.assertEqual(0, res["assetsCount"])
        self.assertEqual(1, res["processStepsCount"])
        self.assertEqual(0, res["crossSystemLinksCount"])
        b.close()


if __name__ == "__main__":
    unittest.main()
