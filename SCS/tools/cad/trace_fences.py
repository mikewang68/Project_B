#!/usr/bin/env python3
"""按《给大连大.dwg》的真实轮廓重描 SCS 的 4 个电子围栏，生成 CAD-ZSB 坐标包。

顶点全部取自 DTS 从同一张图纸提取的结果。两个系统共用同一个脱敏局部米制坐标系
（图纸坐标减去原点平移 512000 / 3254935），所以 SCS 的围栏和 DTS 三维场景落在同一批角点上。
DTS 的提取结果按内容 SHA-256 锁定；对方重新提取后本脚本会拒绝运行，需要人工复核轮廓再更新锁定值。

脚本只读 DTS 目录，只写 SCS 自己的目录：
  - 坐标包   backend/src/main/resources/db/interlock/<版本>.json
  - 出处清单 docs/fence-outline/<版本>.provenance.json
  - 核对图   docs/fence-outline/*.png（需要 matplotlib；--dxf 可叠加图纸线条）

用法（在仓库任意位置执行）：
  python SCS/tools/cad/trace_fences.py [--repo Project_B 根目录] [--check]
                                      [--dxf 从给大连大.dwg 转出的 DXF --ezdxf-deps 含 ezdxf 的目录]
"""
import argparse
from datetime import date
import hashlib
import json
import math
import re
import sys
from pathlib import Path

VERSION = "CAD-ZSB-V1.1"
GENERATED_BY = "SCS (S4 安全联锁监控系统 · 敬昌龙)，围栏轮廓按 给大连大.dwg 重描，坐标系定义沿用 DTS 会签版本"
PIVOT = (512000.0, 3254935.0)
DWG_SHA256 = "272074567d2b9bad3f0d2067d83a60214f6fec6ff188b2dfed293fcd30ac5d42"
DTS_TWIN3D = Path("DTS/apps/admin/src/twin3d")
DTS_INPUTS = {
    "siteLayoutV4.json": "5e6fe2aadbb51c6a33d413137ca0e1f45f3a08ffd4a0e4f12ef88c86012190fd",
    "cadBuildingsV54.json": "3610cedaece4e113ec6621534e3fb08479be76e4fa29eae72707d659ae04183b",
    "cadRoadsV53.json": "4f3f13910fdcdf1f4567e130adfab1af1f1e1bf4a1701b9f61819ec592ac9e9c",
}
PACKAGE = Path("backend/src/main/resources/db/interlock") / f"{VERSION}.json"
DOC_DIR = Path("docs/fence-outline")
PREVIOUS = DOC_DIR / "CAD-ZSB-V1.0.json"
TOLERANCE_M = 0.01
EPSILON = 1e-9
SITE_WINDOW = (3290.0, 1470.0, 4640.0, 1890.0)
SCS_ROOT = Path(__file__).resolve().parents[2]


# ---- 几何 -----------------------------------------------------------------------------
def signed_area(ring):
    return sum(x1 * y2 - x2 * y1 for (x1, y1), (x2, y2) in zip(ring, ring[1:] + ring[:1])) / 2.0


def distance_to_segment(point, start, end):
    (px, py), (sx, sy), (ex, ey) = point, start, end
    dx, dy = ex - sx, ey - sy
    length = dx * dx + dy * dy
    if length == 0:
        return math.hypot(px - sx, py - sy)
    ratio = max(0.0, min(1.0, ((px - sx) * dx + (py - sy) * dy) / length))
    return math.hypot(px - (sx + ratio * dx), py - (sy + ratio * dy))


def on_polyline(point, line, tolerance=TOLERANCE_M):
    return any(distance_to_segment(point, first, second) <= tolerance for first, second in zip(line, line[1:]))


def turn(center, first, second):
    return (first[0] - center[0]) * (second[1] - center[1]) - (first[1] - center[1]) * (second[0] - center[0])


def is_simple(ring):
    """任意两条不相邻的边没有穿越点。"""
    count = len(ring)
    edges = [(ring[index], ring[(index + 1) % count]) for index in range(count)]
    for first in range(count):
        for second in range(first + 1, count):
            adjacent = second == first + 1 or (first == 0 and second == count - 1)
            if adjacent:
                continue
            a, b = edges[first]
            c, d = edges[second]
            crosses_ab = turn(a, b, c) * turn(a, b, d) < -EPSILON
            crosses_cd = turn(c, d, a) * turn(c, d, b) < -EPSILON
            if crosses_ab and crosses_cd:
                return False
    return True


def point_in_ring(point, ring):
    inside = False
    for (x1, y1), (x2, y2) in zip(ring, ring[1:] + ring[:1]):
        if (y1 > point[1]) != (y2 > point[1]) and point[0] < x1 + (point[1] - y1) * (x2 - x1) / (y2 - y1):
            inside = not inside
    return inside


def inside_or_on(point, ring, tolerance=TOLERANCE_M):
    return point_in_ring(point, ring) or on_polyline(point, ring, tolerance)


def rounded(point):
    return (round(point[0], 3), round(point[1], 3))


# ---- 轮廓规则：每个顶点带出处，能对应到折线的再带上那条折线 -----------------------------
def rectangle(x0, y0, x1, y1, labels):
    return [((x, y), label) for (x, y), label in zip(((x0, y0), (x1, y0), (x1, y1), (x0, y1)), labels)]


def rebar_handover(layout):
    """第 7 跨门前的交接平台：跨位线，从门吊北轨到仓库南外墙。"""
    rebar = layout["rebar"]
    bay = next(item for item in rebar["bays"] if item["bridgeCraneId"] == "BC-07")
    apron = rebar["transferApronY"]
    assert apron[0] == rebar["craneRunway"]["northRailY"], "交接平台南边应压在门吊北侧轨道上"
    assert apron[1] == rebar["warehouse"]["minY"], "交接平台北边应压在仓库南外墙上"
    west, east = "07 跨西边线（BC-07 桥吊轨道西端）", "07 跨东边线（BC-07 桥吊轨道东端）"
    return rectangle(bay["minX"], apron[0], bay["maxX"], apron[1],
                     [f"{west} × 门吊北侧轨道", f"{east} × 门吊北侧轨道", f"{east} × 钢筋仓库南外墙", f"{west} × 钢筋仓库南外墙"])


def tipper_zone(layout):
    """1# 卸料室外墙加翻箱机轨道条带。"""
    unit = next(item for item in layout["ash"]["unloadingComplexes"] if item["id"] == "BULK-UNLOAD-01")
    return tipper_outline(unit)


def tipper_outline(unit):
    """卸料室外墙加翻箱机轨道条带，供各工位的底图参考轮廓复用。"""
    west, east = unit["cadX"] - unit["roomWidthM"] / 2, unit["cadX"] + unit["roomWidthM"] / 2
    south, north = unit["cadY"] - unit["roomDepthM"] / 2, unit["cadY"] + unit["roomDepthM"] / 2
    rail_south, rail_north, rail_end = unit["tipperSouthY"], unit["tipperNorthY"], unit["tipperRailMaxX"]
    assert east < rail_end and south < rail_south < rail_north < north, "翻箱机轨道应落在卸料室的进深之内"
    return [
        ((west, south), "卸料室西南角（外墙）"), ((east, south), "卸料室东南角（外墙）"),
        ((east, rail_south), "卸料室东外墙 × 翻箱机南侧轨道"), ((rail_end, rail_south), "翻箱机南侧轨道东端"),
        ((rail_end, rail_north), "翻箱机北侧轨道东端"), ((east, rail_north), "卸料室东外墙 × 翻箱机北侧轨道"),
        ((east, north), "卸料室东北角（外墙）"), ((west, north), "卸料室西北角（外墙）"),
    ]


def silo_loading(layout):
    """水泥筒仓模块的外轮廓。"""
    module = next(item for item in layout["ash"]["siloModules"] if item["material"] == "cement")
    x0, y0, x1, y1 = module["bounds"]
    return rectangle(x0, y0, x1, y1, ["水泥筒仓模块西南角", "水泥筒仓模块东南角", "水泥筒仓模块东北角", "水泥筒仓模块西北角"])


def curb(curbs, start, end):
    """取首尾点匹配的路缘石折线，方向统一为 start → end。"""
    def near(point, target):
        return math.hypot(point[0] - target[0], point[1] - target[1]) <= TOLERANCE_M

    for line in curbs:
        if near(line[0], start) and near(line[-1], end):
            return [rounded(point) for point in line]
        if near(line[0], end) and near(line[-1], start):
            return [rounded(point) for point in reversed(line)]
    raise LookupError(f"找不到路缘石 {start} → {end}")


def crossing_at_x(lines, x):
    """竖线 x 与这组顺次相连的折线的交点，同时返回交点所在的那条折线。"""
    for line in lines:
        for first, second in zip(line, line[1:]):
            if first[0] != second[0] and min(first[0], second[0]) - TOLERANCE_M <= x <= max(first[0], second[0]) + TOLERANCE_M:
                ratio = (x - first[0]) / (second[0] - first[0])
                return rounded((x, first[1] + ratio * (second[1] - first[1]))), line
    raise LookupError(f"竖线 x={x} 没有穿过这组路缘石")


def east_gate(roads, layout):
    """大门口被路缘石围出的路面。两处路口没有路缘，用开口两端的连线封闭。"""
    curbs = roads["curbs"]
    east_x = max(point[0] for point in layout["siteShell"]["bounds"])
    main_north = curb(curbs, (4135.686, 1624.041), (4517.65, 1624.036))
    merge = curb(curbs, (4517.65, 1624.036), (4521.067, 1624.364))
    north_rise = curb(curbs, (4521.067, 1624.364), (4577.308, 1635.238))
    north_curve = curb(curbs, (4577.308, 1635.238), (4580.294, 1635.561))
    north_straight = curb(curbs, (4580.294, 1635.561), (4615.53, 1636.404))
    south_straight = curb(curbs, (4615.53, 1624.601), (4584.262, 1623.852))
    south_curve = curb(curbs, (4584.262, 1623.852), (4563.402, 1611.686))
    island_west = curb(curbs, (4563.402, 1611.686), (4542.311, 1576.402))
    island_nose = curb(curbs, (4542.311, 1576.402), (4550.036, 1562.785))
    cross_road = curb(curbs, (4511.59, 1562.785), (4339.11, 1562.787))
    island_foot = curb(curbs, (4511.59, 1562.785), (4519.316, 1567.168))
    island_link = curb(curbs, (4519.316, 1567.168), (4521.732, 1571.21))
    island_arc = curb(curbs, (4521.732, 1571.21), (4500.274, 1609.037))

    west_label = "主路路面上的封闭线：导流岛北端点正上方 × 主路北侧路缘"
    gate_label = "站界东边"
    # 从导流岛北端点正上方出发，沿主路北侧路缘向东到大门口。
    outline = [((island_arc[-1][0], main_north[0][1]), west_label, main_north)]
    outline += [(point, "主路北侧路缘", main_north) for point in main_north[1:]]
    for label, line in (("主路北侧路缘（办公区支路汇入弯）", merge), ("主路北侧路缘（抬升段）", north_rise),
                        ("主路北侧路缘（大门前缓和曲线）", north_curve)):
        assert line[0] == outline[-1][0], "主路北侧路缘不连续"
        outline += [(point, label, line) for point in line[1:]]
    assert north_straight[0] == outline[-1][0], "主路北侧路缘不连续"
    outline += [(point, "主路北侧路缘（大门外直线段）", north_straight) for point in north_straight[1:] if point[0] < east_x]
    gate_north, _ = crossing_at_x([north_straight], east_x)
    outline.append((gate_north, f"{gate_label} × 主路北侧路缘", north_straight))
    # 站界处折回，沿主路南侧路缘向西，再沿绿化岛西侧的斜路路缘向西南。
    gate_south, gate_line = crossing_at_x([south_straight, south_curve], east_x)
    assert gate_line is south_curve, "主路南侧路缘的线位变了"
    outline.append((gate_south, f"{gate_label} × 主路南侧路缘", gate_line))
    for label, line in (("主路南侧路缘（缓和曲线）", south_curve), ("斜路东侧路缘（绿化岛西边）", island_west),
                        ("绿化岛端部曲线", island_nose)):
        if outline[-1][2] is not gate_line:
            assert line[0] == outline[-1][0], "大门口南侧路缘不连续"
        outline += [(point, label, line) for point in line[1:]]
    # 斜路在这里穿过东西向路，两侧路缘断开，用开口两端的连线封口。
    assert island_nose[-1][1] == cross_road[0][1] == island_foot[0][1], "斜路路口两侧路缘端点不等高"
    outline.append((cross_road[0], "斜路路口开口处连线（东西向路北侧路缘的端点）", cross_road))
    for label, line in (("导流岛根部曲线", island_foot), ("导流岛过渡段", island_link), ("导流岛弧线", island_arc)):
        assert line[0] == outline[-1][0], "导流岛路缘不连续"
        outline += [(point, label, line) for point in line[1:]]
    return outline


RULES = {
    "FENCE-REBAR-HANDOVER": rebar_handover,
    "FENCE-TIPPER-ZONE": tipper_zone,
    "FENCE-SILO-LOADING": silo_loading,
}


def build_outlines(inputs):
    layout, roads = inputs["siteLayoutV4.json"], inputs["cadRoadsV53.json"]
    assert [float(value) for value in layout["pivotOffset"]] == list(PIVOT), "DTS 的坐标原点平移量变了"
    outlines = {}
    for fence_id, rule in RULES.items():
        outlines[fence_id] = [(point, label, None) for point, label in rule(layout)]
    outlines["FENCE-EAST-GATE"] = east_gate(roads, layout)
    return outlines


def verify_outline(fence_id, outline, site_bounds, must_cover):
    """逐顶点核对出处，再做围栏自身的几何检查。must_cover 是必须落在围栏里的设施点。"""
    for point, label, line in outline:
        if line is not None:
            assert on_polyline(point, line), f"{fence_id} 顶点 {point}（{label}）没有落在它引用的路缘石上"
    ring = [rounded(point) for point, _, _ in outline]
    assert all(first != second for first, second in zip(ring, ring[1:] + ring[:1])), f"{fence_id} 有重复顶点"
    assert is_simple(ring), f"{fence_id} 自交"
    assert all(inside_or_on(point, site_bounds) for point in ring), f"{fence_id} 有顶点落在站界外"
    # PilotDtsView.event() 用顶点平均当告警位置，这个点必须落在围栏里面。
    mean = (sum(x for x, _ in ring) / len(ring), sum(y for _, y in ring) / len(ring))
    assert point_in_ring(mean, ring), f"{fence_id} 的顶点平均点落在围栏外"
    for name, point in must_cover:
        assert point_in_ring(point, ring), f"{fence_id} 没有盖住 {name} {point}"
    if signed_area(ring) < 0:
        ring.reverse()
        outline.reverse()
    assert signed_area(ring) > 0
    return ring


def coverage_points(fence_id, layout):
    rebar, ash = layout["rebar"], layout["ash"]
    apron = rebar["transferApronY"]
    bay = next(item for item in rebar["bays"] if item["bridgeCraneId"] == "BC-07")
    unit = next(item for item in ash["unloadingComplexes"] if item["id"] == "BULK-UNLOAD-01")
    rail_mid = (unit["tipperSouthY"] + unit["tipperNorthY"]) / 2
    cement = [item for item in ash["silos"] if item["material"] == "cement"]
    return {
        "FENCE-REBAR-HANDOVER": [("07 跨中线与交接平台中线的交点", ((bay["minX"] + bay["maxX"]) / 2, (apron[0] + apron[1]) / 2))],
        "FENCE-TIPPER-ZONE": [("卸料室中心", (unit["cadX"], unit["cadY"])), ("翻箱机卸料位", (unit["tipperUnloadX"], rail_mid)),
                              ("翻箱机等待位", (unit["tipperWaitX"], rail_mid))],
        "FENCE-SILO-LOADING": [(f"水泥筒仓 {item['id']}", (item["cadX"], item["cadY"])) for item in cement],
        "FENCE-EAST-GATE": [(item["id"], (item["cadX"], item["cadY"])) for item in layout["weighbridges"] if item["kind"] == "truck_scale"],
    }[fence_id]


# ---- 坐标包：在会签包原文上只替换围栏多边形和版本信息 ------------------------------------
def polygon_text(ring):
    vertices = ",\n".join("        { \"x_m\": %s, \"y_m\": %s }" % (json.dumps(x), json.dumps(y)) for x, y in ring)
    return '"polygon_local_m": [\n%s\n      ]' % vertices


def rewrite_package(base_text, rings, generated_at):
    """返回新包原文，并断言它与"基线包只改这几处"的结果完全一致。"""
    base = json.loads(base_text)
    fences = base["fences"]
    assert [fence["fence_id"] for fence in fences] == list(rings), "围栏清单与 V1.0 不一致"
    pattern = re.compile(r'"polygon_local_m": \[.*?\]', re.S)
    assert len(pattern.findall(base_text)) == len(fences), "原文里的 polygon_local_m 块数与围栏数不一致"
    order = iter(rings[fence["fence_id"]] for fence in fences)
    text = pattern.sub(lambda _: polygon_text(next(order)), base_text)
    text = re.sub(r'("coordinate_version": ")CAD-ZSB-V1\.0(")', rf"\g<1>{VERSION}\2", text)
    text = re.sub(r'"generated_at": "[^"]*"', f'"generated_at": "{generated_at}"', text)
    text = re.sub(r'"generated_by": "[^"]*"', lambda _: '"generated_by": ' + json.dumps(GENERATED_BY, ensure_ascii=False), text)
    expected = json.loads(json.dumps(base, ensure_ascii=False))
    expected.update(generated_at=generated_at, generated_by=GENERATED_BY)
    expected["coordinate_system"]["coordinate_version"] = VERSION
    for camera in expected["cameras"]:
        camera["coordinate_version"] = VERSION
    for fence, fence_id in zip(expected["fences"], rings):
        fence["coordinate_version"] = VERSION
        fence["polygon_local_m"] = [{"x_m": x, "y_m": y} for x, y in rings[fence_id]]
    assert json.loads(text) == expected, "新包里出现了预期之外的改动"
    return text


# ---- 核对图 -----------------------------------------------------------------------------
VIEWS = [
    ("overview.png", (3290, 1470, 4640, 1890), "全场：围栏对照 CAD 总图", 17.0, None),
    ("fence-rebar-handover.png", (3680, 1622, 3822, 1742), "钢筋库 07 跨交接区 FENCE-REBAR-HANDOVER", 16.0, "FENCE-REBAR-HANDOVER"),
    ("fence-tipper-zone.png", (3736, 1498, 3826, 1548), "1# 移动翻箱卸料协同区 FENCE-TIPPER-ZONE", 17.0, "FENCE-TIPPER-ZONE"),
    ("fence-silo-loading.png", (3726, 1538, 3830, 1602), "水泥筒仓库底散装区 FENCE-SILO-LOADING", 16.0, "FENCE-SILO-LOADING"),
    ("fence-east-gate.png", (4476, 1548, 4600, 1660), "东大门与汽车衡区 FENCE-EAST-GATE", 15.0, "FENCE-EAST-GATE"),
]


def dxf_segments(path, deps):
    """从 DXF 取模型空间的线段并换算到局部坐标，只给核对图叠底用。"""
    if deps:
        sys.path.insert(0, str(deps))
    import ezdxf
    from ezdxf import recover
    from ezdxf.path import make_path

    document, _ = recover.readfile(str(path))
    segments = []
    x0, y0, x1, y1 = SITE_WINDOW

    def inside(point):
        return x0 - 2 <= point[0] <= x1 + 2 and y0 - 2 <= point[1] <= y1 + 2

    for entity in document.modelspace():
        if entity.dxftype() in ("TEXT", "MTEXT", "WIPEOUT"):
            continue
        try:
            route = make_path(entity)
        except Exception:
            continue
        for part in route.sub_paths():
            points = [(p.x - PIVOT[0], p.y - PIVOT[1]) for p in part.flattening(0.05)]
            segments += [(first, second) for first, second in zip(points, points[1:]) if inside(first) or inside(second)]
    return segments


def render(inputs, segments, previous, rings, target):
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    from matplotlib.collections import LineCollection
    from matplotlib.patches import Circle, Polygon as MplPolygon, Rectangle

    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "Noto Sans CJK SC", "DejaVu Sans"]
    plt.rcParams["axes.unicode_minus"] = False
    layout, roads = inputs["siteLayoutV4.json"], inputs["cadRoadsV53.json"]
    buildings = inputs["cadBuildingsV54.json"]

    def visible(window, points):
        x0, y0, x1, y1 = window
        xs, ys = [p[0] for p in points], [p[1] for p in points]
        return not (max(xs) < x0 or min(xs) > x1 or max(ys) < y0 or min(ys) > y1)

    def scale_corners(item):
        angle = math.radians(item["angleDeg"])
        ux, uy = math.cos(angle), math.sin(angle)
        half_l, half_w = item["lengthM"] / 2, item["widthM"] / 2
        cx, cy = item["cadX"], item["cadY"]
        return [(cx + a * half_l * ux - b * half_w * uy, cy + a * half_l * uy + b * half_w * ux)
                for a, b in ((-1, -1), (1, -1), (1, 1), (-1, 1))]

    for name, window, title, width, focus in VIEWS:
        x0, y0, x1, y1 = window
        figure, axes = plt.subplots(figsize=(width, width * (y1 - y0) / (x1 - x0)), dpi=110)
        axes.add_collection(LineCollection([seg for seg in segments if visible(window, list(seg))], colors="#a3acb6", linewidths=0.4))
        axes.add_collection(LineCollection([curb for curb in roads["curbs"] if visible(window, curb)], colors="#b0793a", linewidths=0.9))
        for item in buildings["greenbelts"]:
            if visible(window, item["polygon"]):
                axes.add_patch(MplPolygon(item["polygon"], closed=True, facecolor="#d9f0d3", edgecolor="#4c9a45", lw=0.7, alpha=0.8))
        for item in buildings["buildings"]:
            if visible(window, item["polygon"]):
                axes.add_patch(MplPolygon(item["polygon"], closed=True, facecolor="#dbe7f6", edgecolor="#2f6fb3", lw=0.8, alpha=0.85))
                xs, ys = [p[0] for p in item["polygon"]], [p[1] for p in item["polygon"]]
                axes.text((min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2, item["name"].split(" ")[0], fontsize=7, ha="center", va="center", color="#1d4e89")
        for road in roads["centerlines"]:
            if visible(window, road["points"]):
                axes.plot([p[0] for p in road["points"]], [p[1] for p in road["points"]], color="#e08a1e", lw=1.0, ls=(0, (5, 3)), alpha=0.9)
        for item in layout["weighbridges"]:
            axes.add_patch(MplPolygon(scale_corners(item), closed=True, facecolor="#fde2c8", edgecolor="#c2561a", lw=1.0))
            axes.text(item["cadX"], item["cadY"] + 2.5, item["id"], fontsize=6.5, ha="center", color="#8a3d10")
        for key in ("rebar", "ash"):
            runway = layout[key]["craneRunway"]
            for rail in (runway["southRailY"], runway["northRailY"]):
                axes.plot([runway["minX"], runway["maxX"]], [rail, rail], color="#111111", lw=0.8, ls=(0, (7, 2, 1, 2)), alpha=0.7)
            for track in layout[key]["tracks"]:
                axes.plot(layout[key]["trackRangeX"], [track["cadY"]] * 2, color="#3b6fd6", lw=1.0, alpha=0.8)
                axes.text(layout[key]["trackRangeX"][0] + 6, track["cadY"] + 0.8, track["label"], fontsize=7, color="#24499c")
            for gantry in layout[key].get("gantries", []) + layout[key].get("bulkGantries", []):
                axes.plot(gantry["cadX"], gantry["cadY"], marker="s", ms=7, color="#f97316")
                axes.text(gantry["cadX"], gantry["cadY"] - 2.2, gantry["id"], fontsize=6.5, ha="center", color="#9a3412")
        apron = layout["rebar"]["transferApronY"]
        warehouse = layout["rebar"]["warehouse"]
        axes.add_patch(Rectangle((warehouse["minX"], apron[0]), warehouse["maxX"] - warehouse["minX"], apron[1] - apron[0],
                                 facecolor="#f6e7a9", edgecolor="none", alpha=0.7))
        for bay in layout["rebar"]["bays"]:
            axes.add_patch(Rectangle((bay["minX"], bay["minY"]), bay["maxX"] - bay["minX"], bay["maxY"] - bay["minY"], fill=False, edgecolor="#38bdf8", lw=0.6))
            axes.text((bay["minX"] + bay["maxX"]) / 2, bay["maxY"] - 3, f"{bay['bayIndex']:02d}", fontsize=7, ha="center", color="#0e7490")
        for module in layout["ash"]["siloModules"]:
            axes.add_patch(Rectangle((module["bounds"][0], module["bounds"][1]), module["bounds"][2] - module["bounds"][0], module["bounds"][3] - module["bounds"][1],
                                     facecolor="#d9f2e6", edgecolor="#1f9d63", lw=0.7, alpha=0.8))
        for silo in layout["ash"]["silos"]:
            axes.add_patch(Circle((silo["cadX"], silo["cadY"]), silo["diameterM"] / 2, facecolor="none", edgecolor="#14803c", lw=0.5))
        for unit in layout["ash"]["unloadingComplexes"]:
            axes.add_patch(Rectangle((unit["cadX"] - unit["roomWidthM"] / 2, unit["cadY"] - unit["roomDepthM"] / 2), unit["roomWidthM"], unit["roomDepthM"],
                                     facecolor="#fbd3b0", edgecolor="#c2410c", lw=0.8, alpha=0.9))
        for fence in previous["fences"]:
            ring = [(v["x_m"], v["y_m"]) for v in fence["polygon_local_m"]]
            axes.add_patch(MplPolygon(ring, closed=True, fill=False, edgecolor="#dc2626", lw=1.4, ls=(0, (6, 3))))
            axes.text(min(p[0] for p in ring), min(p[1] for p in ring) - 0.9, "原 " + fence["fence_id"], fontsize=6.5, color="#b91c1c")
        for fence_id, ring in rings.items():
            axes.add_patch(MplPolygon(ring, closed=True, facecolor="#22c55e", edgecolor="#14532d", lw=1.8, alpha=0.28))
            axes.text(max(p[0] for p in ring), max(p[1] for p in ring) + 0.6, "新 " + fence_id, fontsize=7, ha="right", color="#14532d", weight="bold")
            if fence_id == focus:
                for index, (x, y) in enumerate(ring, 1):
                    axes.plot(x, y, marker="o", ms=3.5, color="#14532d")
                    axes.text(x, y + 0.35, str(index), fontsize=6, ha="center", color="#052e16")
        for camera in previous["cameras"]:
            axes.plot(camera["pose"]["x_m"], camera["pose"]["y_m"], marker="^", ms=6, color="#7c3aed")
            axes.text(camera["pose"]["x_m"] + 0.8, camera["pose"]["y_m"] + 0.5, camera["camera_id"], fontsize=6, color="#5b21b6")
        for device in previous["pilot_stage1_equipment_and_interlocks"]["devices"]:
            axes.plot(device["pose"]["x_m"], device["pose"]["y_m"], marker="o", ms=8, mfc="none", mec="#0f766e", mew=1.6)
            axes.text(device["pose"]["x_m"] + 1, device["pose"]["y_m"] + 1, device["dts_model_node_id"], fontsize=7, color="#0f766e")
        axes.set_xlim(x0, x1)
        axes.set_ylim(y0, y1)
        axes.set_aspect("equal")
        axes.grid(True, lw=0.25, color="#e5e7eb")
        axes.set_title(title, fontsize=11)
        axes.set_xlabel("x_m（图纸 x 减 512000）")
        axes.set_ylabel("y_m（图纸 y 减 3254935）")
        for text in axes.texts:
            text.set_clip_on(True)
        figure.tight_layout()
        figure.savefig(target / name)
        plt.close(figure)


# ---- 主流程 -----------------------------------------------------------------------------
def load_inputs(repo):
    inputs, hashes = {}, {}
    for name, pinned in DTS_INPUTS.items():
        raw = (repo / DTS_TWIN3D / name).read_bytes().replace(b"\r\n", b"\n")
        digest = hashlib.sha256(raw).hexdigest()
        if digest != pinned:
            raise SystemExit(f"{name} 的内容变了（sha256 {digest}），请复核围栏轮廓后更新 DTS_INPUTS")
        inputs[name] = json.loads(raw.decode("utf-8-sig"))
        hashes[name] = digest
    assert inputs["cadBuildingsV54.json"]["sourceDwgSha256"].lower() == DWG_SHA256, "DTS 提取用的图纸与 SCS 存档的不是同一版"
    return inputs, hashes


def strip_date(text):
    """比较时忽略 generated_at，它记录的是生成当天。"""
    return re.sub(r'"generated_at": "[^"]*"', "", text)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repo", type=Path, default=SCS_ROOT.parent, help="Project_B 仓库根目录")
    parser.add_argument("--date", default=date.today().isoformat(), help="写进 generated_at 的日期")
    parser.add_argument("--check", action="store_true", help="只校验不写文件；与磁盘上的坐标包或出处清单不一致时退出码为 1")
    parser.add_argument("--no-images", action="store_true", help="不生成核对图")
    parser.add_argument("--dxf", type=Path, help="从 给大连大.dwg 转出的 DXF，只在核对图上叠底")
    parser.add_argument("--ezdxf-deps", type=Path, help="含 ezdxf 的目录")
    args = parser.parse_args()
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    scs = args.repo / "SCS"
    inputs, hashes = load_inputs(args.repo)
    site_bounds = [tuple(point) for point in inputs["siteLayoutV4.json"]["siteShell"]["bounds"]]
    # 首次生成以会签的 V1.0 为底，之后复跑以磁盘上的 V1.1 为底，结果不变。
    base_path = scs / PACKAGE
    base_text = (base_path if base_path.exists() else scs / PREVIOUS).read_text(encoding="utf-8")
    previous = json.loads((scs / PREVIOUS).read_text(encoding="utf-8"))

    rings, fences = {}, []
    for fence_id, outline in build_outlines(inputs).items():
        ring = verify_outline(fence_id, outline, site_bounds, coverage_points(fence_id, inputs["siteLayoutV4.json"]))
        rings[fence_id] = ring
        old = next(item for item in previous["fences"] if item["fence_id"] == fence_id)
        fences.append({
            "fence_id": fence_id,
            "area_m2": round(abs(signed_area(ring)), 1),
            "previous_area_m2": round(abs(signed_area([(v["x_m"], v["y_m"]) for v in old["polygon_local_m"]])), 1),
            "vertices": [{"x_m": x, "y_m": y, "source": label} for (x, y), label, _ in outline],
        })

    package_text = rewrite_package(base_text, rings, args.date)
    provenance = {
        "geometry_version": VERSION,
        "replaces": "CAD-ZSB-V1.0",
        "generated_at": args.date,
        "drawing": {"file": "给大连大.dwg", "sha256": DWG_SHA256, "note": "SCS 存档件与 DTS 提取所用件的 SHA-256 一致"},
        "coordinate_frame": {"type": "脱敏局部米制直角坐标", "drawing_offset": list(PIVOT),
                             "note": "局部坐标 = 图纸坐标减去 drawing_offset；定义与 V1.0 相同，本版只改围栏多边形"},
        "inputs": {name: {"path": str(DTS_TWIN3D / name).replace("\\", "/"), "sha256": digest} for name, digest in hashes.items()},
        "fences": fences,
    }
    provenance_text = json.dumps(provenance, ensure_ascii=False, indent=2) + "\n"
    for fence in fences:
        print("%-24s 顶点 %-3d 面积 %8.1f m²（原 %8.1f m²）" % (fence["fence_id"], len(fence["vertices"]), fence["area_m2"], fence["previous_area_m2"]))

    outputs = {scs / PACKAGE: package_text, scs / DOC_DIR / f"{VERSION}.provenance.json": provenance_text}
    if args.check:
        stale = [path for path, text in outputs.items()
                 if not path.exists() or strip_date(path.read_text(encoding="utf-8")) != strip_date(text)]
        if stale:
            raise SystemExit("与磁盘上的结果不一致：" + "、".join(path.name for path in stale))
        print("校验通过，磁盘上的坐标包与出处清单是最新的")
        return
    for path, text in outputs.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8", newline="\n")
        print("已写入", path.relative_to(args.repo))
    if not args.no_images:
        segments = dxf_segments(args.dxf, args.ezdxf_deps) if args.dxf else []
        render(inputs, segments, previous, rings, scs / DOC_DIR)
        print("已写入核对图", (scs / DOC_DIR).relative_to(args.repo))


if __name__ == "__main__":
    main()
