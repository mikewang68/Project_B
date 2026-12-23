"""站场窗口对账：模拟器用的窗口、路线和后端的窗口文件必须是同一份。不联网、不起子进程。"""
import importlib.util
import json
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


def load(name, relative):
    spec = importlib.util.spec_from_file_location(name, ROOT / relative)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


site_window = load("site_window_under_test", "common/site_window.py")
device_bridge = load("device_bridge_under_test", "bridge/device_state_bridge.py")
uwb_tags = load("uwb_tags_under_test", "uwb/uwb_sim.py")


def read_json(relative):
    return json.loads((ROOT / relative).read_text(encoding="utf-8"))


def inside(point, ring):
    """射线法：点是否落在多边形里。ring 是 [[x, y], ...]，口径与传入的点一致。"""
    x, y = point
    hit = False
    for (x1, y1), (x2, y2) in zip(ring, ring[1:] + ring[:1]):
        if (y1 > y) != (y2 > y) and x < x1 + (y - y1) * (x2 - x1) / (y2 - y1):
            hit = not hit
    return hit


class SiteWindowTest(unittest.TestCase):
    def centre(self):
        return ((site_window.X_MIN + site_window.X_MAX) / 2, (site_window.Y_MIN + site_window.Y_MAX) / 2)

    def test_window_matches_the_backend_site_plan_file(self):
        plan = read_json(f"../backend/src/main/resources/db/siteplan/{site_window.COORDINATE_VERSION}.plan.json")
        window = plan["window"]
        self.assertEqual(site_window.COORDINATE_VERSION, plan["coordinate_version"])
        self.assertEqual((window["x_min"], window["x_max"]), (site_window.X_MIN, site_window.X_MAX))
        self.assertEqual((window["y_min"], window["y_max"]), (site_window.Y_MIN, site_window.Y_MAX))
        self.assertEqual((window["width"], window["height"]), (site_window.WIDTH, site_window.HEIGHT))

    def test_percent_origin_is_the_north_west_corner(self):
        self.assertEqual((0.0, 0.0), site_window.to_percent(site_window.X_MIN, site_window.Y_MAX))
        self.assertEqual((100.0, 100.0), site_window.to_percent(site_window.X_MAX, site_window.Y_MIN))
        centre = self.centre()
        self.assertEqual((50.0, 50.0), site_window.to_percent(*centre))
        north = site_window.to_percent(centre[0], centre[1] + site_window.HEIGHT / 10)
        self.assertEqual(40.0, north[1])  # 往北走 42 米（窗口高度的十分之一），屏幕上的 y 反而变小

    def test_demo_routes_stay_inside_the_window_and_out_of_every_fence(self):
        routes = read_json("uwb/routes.json")["people"]
        vehicles = read_json("vehicle/profiles.json")["vehicles"]
        fences = read_json(
            f"../backend/src/main/resources/db/siteplan/{site_window.COORDINATE_VERSION}.plan.json")["fences"]
        for who in routes + vehicles + uwb_tags.DEFAULT_PEOPLE:
            label = who.get("tagId") or who.get("code")
            for point in who.get("path") or who.get("path_m"):
                x_pct, y_pct = site_window.to_percent(*point)
                self.assertTrue(0 <= x_pct <= 100 and 0 <= y_pct <= 100, f"{label} 的路线点 {point} 落在站场窗口外")
                for fence in fences:
                    self.assertFalse(inside((x_pct, y_pct), fence["polygon_pct"]),
                                     f"{label} 的路线点 {point} 落在围栏 {fence['id']} 里，演示时会误报闯入")

    def test_builtin_uwb_routes_match_the_first_four_in_routes_json(self):
        routes = read_json("uwb/routes.json")["people"]
        self.assertEqual(4, len(uwb_tags.DEFAULT_PEOPLE))
        for built_in, configured in zip(uwb_tags.DEFAULT_PEOPLE, routes):
            self.assertEqual((configured["tagId"], configured["path"]), (built_in["tagId"], built_in["path"]))

    def test_device_bridge_carries_the_same_window_in_its_own_copy(self):
        centre = self.centre()
        self.assertEqual((site_window.X_MIN, site_window.Y_MAX, site_window.WIDTH, site_window.HEIGHT),
                         (device_bridge.SITE_X_MIN, device_bridge.SITE_Y_MAX,
                          device_bridge.SITE_WIDTH, device_bridge.SITE_HEIGHT))
        self.assertEqual(site_window.to_percent(*centre), device_bridge.to_percent(*centre))
        # 门吊大车沿钢筋库门吊轨道走：轨道两端都在窗口里
        for x in (device_bridge.CRANE_RAIL_X0, device_bridge.CRANE_RAIL_X1):
            self.assertTrue(0 <= device_bridge.to_percent(x, device_bridge.CRANE_RAIL_Y)[0] <= 100)


if __name__ == "__main__":
    unittest.main()
