#!/usr/bin/env python3
"""按《给大连大.dwg》生成 SCS 二维底图和站场窗口。

SCS 页面上的围栏、人员、设备位置都是"底图百分比 0~100"。本脚本把这块百分比对应到
CAD-ZSB 米制坐标里一块固定的站场窗口，并从 DTS 对同一张图纸的提取结果生成等比底图：
  百分比   x% = (x - 窗口西边) / 窗口宽度 * 100
           y% = (窗口北边 - y) / 窗口高度 * 100        （屏幕上方为北）
网关把米制位置按上式换算后再上报，后端的接口、校验、库表都不用改。

输入按内容 SHA-256 锁定，与 trace_fences.py 相同。坐标包里的 4 个围栏在这里换算成百分比，
作为围栏模块的演示数据，页面上画的围栏和坐标包是同一批顶点。

脚本只读 DTS 目录和 SCS 的坐标包，只写 SCS 自己的目录：
  - 前端底图   frontend/src/generated/sitePlan.ts（等比视图坐标：宽为 100，高为 100×窗口高÷窗口宽）
  - 后端窗口   backend/src/main/resources/db/siteplan/<版本>.plan.json（窗口、8 大分区、围栏、锚点，百分比）
  - 模拟器窗口 device-sim/common/site_window.py（窗口常量和米制 → 百分比的换算）
  - 核对图     docs/site-plan/site-plan.png（需要 matplotlib）

写文件之前先自检，任何一项不过就不写：窗口盖住站界和 4 个围栏，8 大分区互不重叠，
设施中心点落在各自的分区里，底图上的标注在平面图的各个宽度下互不压盖、不伸出平面图。
--check 只做自检并核对磁盘上的产物是不是最新的。

用法（在仓库任意位置执行）：
  python SCS/tools/cad/build_site_plan.py [--repo Project_B 根目录] [--check] [--no-images] [--frontend-only]
"""
import argparse
from datetime import date
import json
import math
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import trace_fences as tf

GENERATED_BY = "SCS (S4 安全联锁监控系统 · 敬昌龙)，站场窗口和二维底图按 给大连大.dwg 生成"
FRONTEND_OUT = Path("frontend/src/generated/sitePlan.ts")
BACKEND_OUT = Path("backend/src/main/resources/db/siteplan") / f"{tf.VERSION}.plan.json"
SIM_OUT = Path("device-sim/common/site_window.py")
DOC_DIR = Path("docs/site-plan")
MARGIN_M = 10.0
ROUND_M = 10.0
PCT_DIGITS = 3
VIEW_DIGITS = 3
EPS = 1e-6

# 04 基线第一节没有给分区轮廓，这里按文字描述落到 DTS 提取到的设施上。
# legacy 是旧版"装卸区 A/B"那套区域名：字典、告警、分析还在用，这次只换位置不换名字。
AREA_LEGACY = {
    "AREA-WH-STEEL": ("LOADING_AREA_A", "装卸区 A"),
    "AREA-RAIL-STEEL": ("GANTRY_CRANE_AREA", "龙门吊作业区"),
    "AREA-TIP-ROOM": ("CONTAINER_TIPPER_AREA", "翻箱机区"),
    "AREA-RAIL-BULK": ("CONTAINER_TIPPER_AREA", "翻箱机区"),
    "AREA-SILO-BULK": ("LOADING_AREA_B", "装卸区 B"),
    "AREA-YARD-OPEN": ("TEMPORARY_WORK_AREA", "临时施工区域"),
    "AREA-CRANE-TIRE": (None, None),
    "AREA-ROAD-GATE": (None, None),
}
AREA_NAMES = {
    "AREA-RAIL-STEEL": "钢材铁路卸车与转接区",
    "AREA-WH-STEEL": "钢筋仓库室内储装区",
    "AREA-YARD-OPEN": "露天堆放与加工辅助区",
    "AREA-RAIL-BULK": "散料铁路集装箱卸车区",
    "AREA-TIP-ROOM": "半封闭翻箱卸料与输送区",
    "AREA-SILO-BULK": "水泥粉煤灰筒仓与罐车装料区",
    "AREA-CRANE-TIRE": "轮胎式起重机作业区",
    "AREA-ROAD-GATE": "厂区出入口地磅与停车区",
}
# 旧区域名的列出顺序沿用改造前（区域在场统计按这个顺序出行），兜底的"车辆通道"排最后。
LEGACY_AREA_ORDER = ["装卸区 A", "龙门吊作业区", "装卸区 B", "临时施工区域", "翻箱机区", "车辆通道"]
# 围栏在旧围栏模型里的分类、底色和风险等级。缓冲距离取坐标包里的米制值。
FENCE_META = {
    "FENCE-REBAR-HANDOVER": ("AREA-RAIL-STEEL", "危险区域", "danger", "紧急"),
    "FENCE-TIPPER-ZONE": ("AREA-TIP-ROOM", "设备区域", "warning", "严重"),
    "FENCE-SILO-LOADING": ("AREA-SILO-BULK", "设备区域", "normal", "一般"),
    "FENCE-EAST-GATE": ("AREA-ROAD-GATE", "预警区域", "warning", "预警"),
}
# 平面图是等比缩放的，标注不跟着缩放，否则窄卡片上只有五六个像素：字号按屏幕像素定，卡片窄了逐级收起。
# 字号、行高、断点、留白与 frontend/src/styles/site-plan.scss 一致，改一处要改另一处。
LABEL_FONT_PX = {"key": 11, "major": 10, "minor": 9}
LABEL_LINE_HEIGHT = 1.25
LABEL_PADDING_PX = 4
LABEL_GAP_PX = 2
# 平面图宽度（像素）不超过多少，就只显示到哪一级；围栏名称单独一个断点。None 表示都不显示。
LABEL_BREAKPOINTS = ((480, None), (700, "key"), (1000, "major"))
FENCE_LABEL_BREAKPOINT = 520
# 标注的落点和级别：级别、落点（CAD-ZSB 局部坐标，米；None 表示放在建筑中心）、对齐（可省）。
# key 在窄卡片上也显示，major 中等以上，minor 只在大图上显示。没列到的建筑放中心、minor；值为 None 的不标。
LABEL_PLACES = {
    "钢筋仓库": ("key", (3577, 1723)),
    "ZONE-OPEN-STORAGE": ("key", (3455, 1680)),
    "水泥筒仓": ("key", (3781, 1558)),
    "翻箱卸料室": ("key", (4035, 1527), "start"),
    "ZONE-PARKING": ("key", (4420, 1578)),
    "东大门": ("key", (4574, 1655)),
    "ZONE-REBAR-PROC": ("major", None),
    "ZONE-TIRE-CRANE": ("major", (4267, 1524)),
    "ZONE-MECH-WH": ("major", (4407, 1546)),
    "ZONE-OFFICE": ("major", None),
    "粉煤灰筒仓": ("major", (3921, 1561)),
    "汽车衡": ("major", (4557, 1592)),
    # 小建筑挨着大标注，挪到不挡的地方
    "BLDG-WATER-STATION": ("minor", (3413, 1657)),
    "BLDG-CRANE-SUB": ("minor", (3520, 1676), "start"),
    "BLDG-SEDIMENT-W": ("minor", (3420, 1513)),
    "BLDG-PUBLIC-RESTROOM": ("minor", (4287, 1541)),
    "ZONE-DORM": ("minor", (4444, 1637), "start"),
    "BLDG-BOX-SUB-03": ("minor", (4482, 1592)),
    "BLDG-WB-CONTROL": ("minor", (4504, 1637), "start"),
    "BLDG-GUARDHOUSE": None,  # 东大门的门卫室和雨棚，"东大门"已经指到这里
}
# 围栏名称放哪一侧，以及地图上用的短名称。规则与前端 fenceMapLabel.ts 相同，这里只为自检。
FENCE_LABEL_SIDES = {"FENCE-SILO-LOADING": "above", "FENCE-EAST-GATE": "left"}
FENCE_LABELS = {
    "FENCE-REBAR-HANDOVER": "07 跨交接区",
    "FENCE-TIPPER-ZONE": "翻箱卸料",
    "FENCE-SILO-LOADING": "筒仓库底散装",
    "FENCE-EAST-GATE": "东大门·汽车衡",
}


# ---- 矩形运算 -----------------------------------------------------------------------------
def rectangle(x0, y0, x1, y1):
    assert x0 < x1 and y0 < y1, f"矩形两角点顺序不对：{(x0, y0, x1, y1)}"
    return [(x0, y0), (x1, y0), (x1, y1), (x0, y1)]


def rect_of(ring):
    xs, ys = [point[0] for point in ring], [point[1] for point in ring]
    return min(xs), min(ys), max(xs), max(ys)


def centre(rect):
    return ((rect[0] + rect[2]) / 2, (rect[1] + rect[3]) / 2)


def subtract(base, holes):
    """轴对齐矩形 base 减去同向的若干矩形 holes，返回互不相接的矩形列表。"""
    x0, y0, x1, y1 = base
    clipped = [(max(h[0], x0), max(h[1], y0), min(h[2], x1), min(h[3], y1)) for h in holes]
    clipped = [h for h in clipped if h[0] < h[2] and h[1] < h[3]]
    cuts = sorted({x0, x1} | {value for h in clipped for value in (h[0], h[2]) if x0 < value < x1})
    parts = []
    for left, right in zip(cuts, cuts[1:]):
        middle = (left + right) / 2
        spans = sorted((h[1], h[3]) for h in clipped if h[0] <= middle <= h[2])
        merged = []
        for low, high in spans:
            if merged and low <= merged[-1][1]:
                merged[-1][1] = max(merged[-1][1], high)
            else:
                merged.append([low, high])
        free = y0
        for low, high in merged:
            if low - free > EPS:
                parts.append((left, free, right, low))
            free = high
        if y1 - free > EPS:
            parts.append((left, free, right, y1))
    return parts


def clip_east(ring, cut):
    """保留凸多边形 x ≥ cut 的部分。"""
    out = []
    for current, following in zip(ring, ring[1:] + ring[:1]):
        inside, next_inside = current[0] >= cut, following[0] >= cut
        if inside:
            out.append(current)
        if inside != next_inside:
            ratio = (cut - current[0]) / (following[0] - current[0])
            out.append((cut, current[1] + ratio * (following[1] - current[1])))
    return out


def convex_overlap(first, second):
    """两个凸多边形是否有面积为正的重叠（分离轴）。只共边不算重叠。"""
    for ring in (first, second):
        for (x1, y1), (x2, y2) in zip(ring, ring[1:] + ring[:1]):
            axis = (y1 - y2, x2 - x1)
            a = [point[0] * axis[0] + point[1] * axis[1] for point in first]
            b = [point[0] * axis[0] + point[1] * axis[1] for point in second]
            if min(max(a), max(b)) - max(min(a), min(b)) <= EPS:
                return False
    return True


def resolve(point, areas):
    for area in areas:
        if any(tf.inside_or_on(point, part) for part in area["parts"]):
            return area
    return None


# ---- 站场窗口 -----------------------------------------------------------------------------
def make_window(layout, roads, package):
    xs, ys = [], []
    for ring in [layout["siteShell"]["bounds"]] + [[(v["x_m"], v["y_m"]) for v in fence["polygon_local_m"]] for fence in package["fences"]]:
        xs += [point[0] for point in ring]
        ys += [point[1] for point in ring]
    xs += [point[0] for curb in roads["curbs"] for point in curb]
    ys += [point[1] for curb in roads["curbs"] for point in curb]
    x_min = math.floor((min(xs) - MARGIN_M) / ROUND_M) * ROUND_M
    y_min = math.floor((min(ys) - MARGIN_M) / ROUND_M) * ROUND_M
    x_max = math.ceil((max(xs) + MARGIN_M) / ROUND_M) * ROUND_M
    y_max = math.ceil((max(ys) + MARGIN_M) / ROUND_M) * ROUND_M
    assert tf.SITE_WINDOW[0] <= x_min < x_max <= tf.SITE_WINDOW[2], "窗口的横向范围超出了预期"
    assert tf.SITE_WINDOW[1] <= y_min < y_max <= tf.SITE_WINDOW[3], "窗口的纵向范围超出了预期"
    return {"x_min": x_min, "x_max": x_max, "y_min": y_min, "y_max": y_max,
            "width": x_max - x_min, "height": y_max - y_min}


def pct(window, point):
    """后端口径：窗口内的百分比，上北下南。"""
    return [round((point[0] - window["x_min"]) / window["width"] * 100, PCT_DIGITS),
            round((window["y_max"] - point[1]) / window["height"] * 100, PCT_DIGITS)]


def view(window, point):
    """前端底图的等比视图坐标：横纵同一个比例，宽为 100。"""
    scale = 100 / window["width"]
    return [round((point[0] - window["x_min"]) * scale, VIEW_DIGITS),
            round((window["y_max"] - point[1]) * scale, VIEW_DIGITS)]


def view_rect(window, rect):
    left, top = view(window, (rect[0], rect[3]))
    right, bottom = view(window, (rect[2], rect[1]))
    return [left, top, right, bottom]


# ---- 8 大分区 -----------------------------------------------------------------------------
def build_areas(layout, buildings):
    rebar, ash = layout["rebar"], layout["ash"]
    shell = [tuple(point) for point in layout["siteShell"]["bounds"]]
    shell_box = rect_of(shell)
    steel_run, bulk_run = rebar["craneRunway"], ash["craneRunway"]
    apron, warehouse = rebar["transferApronY"], rebar["warehouse"]
    assert bulk_run["minX"] < steel_run["minX"] < warehouse["minX"], "门吊轨道和仓库的西边线顺序变了"
    assert bulk_run["northRailY"] < steel_run["southRailY"], "两组门吊轨道的南北顺序变了"
    assert apron[0] == steel_run["northRailY"] and apron[1] == warehouse["minY"], "交接平台不再压在门吊轨道和仓库南墙之间"

    def by_id(identifier):
        return next(item for item in buildings if item["id"] == identifier)

    def bounds_rect(item):
        x0, y0, x1, y1 = item["bounds"]
        return rectangle(x0, y0, x1, y1)

    # 翻箱卸料与输送区：4 组卸料室外墙加翻箱机轨道条带。
    tipper = []
    for unit in ash["unloadingComplexes"]:
        west, east = unit["cadX"] - unit["roomWidthM"] / 2, unit["cadX"] + unit["roomWidthM"] / 2
        south, north = unit["cadY"] - unit["roomDepthM"] / 2, unit["cadY"] + unit["roomDepthM"] / 2
        tipper.append((west, south, east, north))
        if unit["tipperRailMaxX"] > east:
            tipper.append((east, unit["tipperSouthY"], unit["tipperRailMaxX"], unit["tipperNorthY"]))

    # 露天堆放与加工辅助区：仓库西侧和北侧，让开两组门吊轨道。
    yard = [
        (shell_box[0], shell_box[1], bulk_run["minX"], shell_box[3]),
        (bulk_run["minX"], bulk_run["northRailY"], steel_run["minX"], shell_box[3]),
        (bulk_run["minX"], shell_box[1], steel_run["minX"], bulk_run["southRailY"]),
        (steel_run["minX"], warehouse["maxY"], warehouse["maxX"], shell_box[3]),
        (steel_run["minX"], warehouse["minY"], warehouse["minX"], warehouse["maxY"]),
    ]

    modules = ash["siloModules"]
    silo_box = (min(m["bounds"][0] for m in modules), min(m["bounds"][1] for m in modules),
                max(m["bounds"][2] for m in modules), max(m["bounds"][3] for m in modules))

    gate_cut = layout["siteShell"]["accessRoads"][2][0][0]
    parts = {
        "AREA-RAIL-STEEL": [(steel_run["minX"], steel_run["southRailY"], steel_run["maxX"], apron[1])],
        "AREA-WH-STEEL": [(warehouse["minX"], warehouse["minY"], warehouse["maxX"], warehouse["maxY"])],
        "AREA-YARD-OPEN": yard,
        "AREA-TIP-ROOM": tipper,
        "AREA-RAIL-BULK": subtract((bulk_run["minX"], bulk_run["southRailY"], bulk_run["maxX"], bulk_run["northRailY"]), tipper),
        "AREA-SILO-BULK": [silo_box],
        "AREA-CRANE-TIRE": [tuple(by_id("ZONE-TIRE-CRANE")["bounds"])],
        "AREA-ROAD-GATE": None,
    }
    areas = []
    for code, rects in parts.items():
        legacy_code, legacy_name = AREA_LEGACY[code]
        if rects is None:
            rings = [clip_east(shell, gate_cut)]
        else:
            rings = [rectangle(*rect) for rect in rects]
        areas.append({"code": code, "name": AREA_NAMES[code], "legacy_code": legacy_code,
                      "legacy_name": legacy_name, "parts": rings})
    return areas


def area_checks(areas, layout, buildings):
    for index, first in enumerate(areas):
        for second in areas[index + 1:]:
            for a in first["parts"]:
                for b in second["parts"]:
                    assert not convex_overlap(a, b), f"{first['code']} 与 {second['code']} 有重叠"

    def must(point, code, label):
        hit = resolve(point, areas)
        assert hit is not None and hit["code"] == code, f"{label} {point} 应落在 {code}，实际是 {hit and hit['code']}"

    by_id = {item["id"]: item for item in buildings}
    for code in ("ZONE-OPEN-STORAGE", "BLDG-MAINT-SHOP", "BLDG-CRANE-SUB", "BLDG-WATER-STATION", "ZONE-SUB-35KV", "ZONE-REBAR-PROC", "ZONE-RSV-REBAR"):
        must(centre(rect_of(by_id[code]["polygon"])), "AREA-YARD-OPEN", code)
    must(centre(rect_of(by_id["ZONE-TIRE-CRANE"]["polygon"])), "AREA-CRANE-TIRE", "ZONE-TIRE-CRANE")
    for code in ("ZONE-MECH-WH", "ZONE-PARKING", "ZONE-OFFICE", "ZONE-DORM", "BLDG-GUARDHOUSE", "BLDG-WB-CONTROL"):
        must(centre(rect_of(by_id[code]["polygon"])), "AREA-ROAD-GATE", code)
    for unit in layout["ash"]["unloadingComplexes"]:
        must((unit["cadX"], unit["cadY"]), "AREA-TIP-ROOM", unit["id"])
        must((unit["tipperUnloadX"], unit["tipperRailY"]), "AREA-TIP-ROOM", unit["tipperId"])
    for silo in layout["ash"]["silos"]:
        must((silo["cadX"], silo["cadY"]), "AREA-SILO-BULK", silo["id"])
    for gantry in layout["rebar"]["gantries"]:
        must((gantry["cadX"], gantry["cadY"]), "AREA-RAIL-STEEL", gantry["id"])
    for gantry in layout["ash"]["bulkGantries"]:
        must((gantry["cadX"], gantry["cadY"]), "AREA-RAIL-BULK", gantry["id"])
    for bay in layout["rebar"]["bays"]:
        must(((bay["minX"] + bay["maxX"]) / 2, (bay["minY"] + bay["maxY"]) / 2), "AREA-WH-STEEL", bay["id"])
    for track in layout["rebar"]["tracks"]:
        must(((layout["rebar"]["trackRangeX"][0] + layout["rebar"]["trackRangeX"][1]) / 2, track["cadY"]), "AREA-RAIL-STEEL", track["label"])
    for track in layout["ash"]["tracks"]:
        must(((layout["ash"]["trackRangeX"][0] + layout["ash"]["trackRangeX"][1]) / 2, track["cadY"]), "AREA-RAIL-BULK", track["label"])
    for scale in (item for item in layout["weighbridges"] if item["kind"] == "truck_scale"):
        must((scale["cadX"], scale["cadY"]), "AREA-ROAD-GATE", scale["id"])


# ---- 锚点：演示人员和设备的落位，名称供后端种子引用 ----------------------------------------
def build_anchors(layout, buildings):
    rebar, ash = layout["rebar"], layout["ash"]
    unit = ash["unloadingComplexes"]
    bay = lambda index: next(item for item in rebar["bays"] if item["bayIndex"] == index)
    middle = lambda rect: ((rect[0] + rect[2]) / 2, (rect[1] + rect[3]) / 2)
    rail = lambda item: (item["tipperSouthY"] + item["tipperNorthY"]) / 2
    gantry = lambda identifier: next(item for item in rebar["gantries"] if item["id"] == identifier)
    spot = lambda identifier: centre(rect_of(next(item for item in buildings if item["id"] == identifier)["polygon"]))
    apron_y = sum(rebar["transferApronY"]) / 2
    tracks_x = ash["trackRangeX"]
    road = layout["siteShell"]["accessRoads"][0][0][1]
    return {
        "warehouse-bay-03": (middle((bay(3)["minX"], bay(3)["minY"], bay(3)["maxX"], bay(3)["maxY"])), "AREA-WH-STEEL"),
        "warehouse-bay-07": (middle((bay(7)["minX"], bay(7)["minY"], bay(7)["maxX"], bay(7)["maxY"])), "AREA-WH-STEEL"),
        "warehouse-bay-11": (middle((bay(11)["minX"], bay(11)["minY"], bay(11)["maxX"], bay(11)["maxY"])), "AREA-WH-STEEL"),
        "apron-bay-05": ((bay(5)["cadX"], apron_y), "AREA-RAIL-STEEL"),
        "apron-bay-11": ((bay(11)["cadX"], apron_y), "AREA-RAIL-STEEL"),
        "gantry-cr-02": ((gantry("CR-02")["cadX"], gantry("CR-02")["cadY"]), "AREA-RAIL-STEEL"),
        "runway-east": ((rebar["craneRunway"]["maxX"] - 40, apron_y), "AREA-RAIL-STEEL"),
        "tipper-unit-01": ((unit[0]["tipperParkX"], rail(unit[0])), "AREA-TIP-ROOM"),
        "tipper-unit-02": ((unit[1]["cadX"], unit[1]["cadY"]), "AREA-TIP-ROOM"),
        "bulk-track-east": (((tracks_x[0] + tracks_x[1]) / 2 + 80, ash["tracks"][1]["cadY"]), "AREA-RAIL-BULK"),
        "silo-cement": ((ash["siloModules"][0]["bounds"][0] + 28, sum(ash["siloRowCentersY"]) / 2), "AREA-SILO-BULK"),
        "silo-fly-ash": ((unit[2]["cadX"], ash["siloRowCentersY"][1]), "AREA-SILO-BULK"),
        "open-storage": (spot("ZONE-OPEN-STORAGE"), "AREA-YARD-OPEN"),
        "rebar-processing": (spot("ZONE-REBAR-PROC"), "AREA-YARD-OPEN"),
        "main-road-silo": ((unit[1]["tipperParkX"] + 40, road), None),
        "main-road-east": ((4225.0, road), None),
        "truck-loading-road": ((bay(9)["cadX"], rebar["truckLoadingY"]), "AREA-WH-STEEL"),
    }


# ---- 前端底图 -----------------------------------------------------------------------------
def clean(name):
    return re.sub(r"\s*[(（].*?[)）]\s*$", "", name).strip()


def scale_corners(item):
    angle = math.radians(item["angleDeg"])
    ux, uy = math.cos(angle), math.sin(angle)
    half_l, half_w = item["lengthM"] / 2, item["widthM"] / 2
    cx, cy = item["cadX"], item["cadY"]
    return [(cx + a * half_l * ux - b * half_w * uy, cy + a * half_l * uy + b * half_w * ux)
            for a, b in ((-1, -1), (1, -1), (1, 1), (-1, 1))]


def build_risks(window, layout, buildings, fences):
    """按开发基线 02、04 的风险类型索引 CAD 实体。只输出前端参考几何，不定义禁入距离。"""
    result = []
    known = {f["id"]: f for f in fences}
    shell = layout["siteShell"]["bounds"]

    def add(source, name, category, note, ring, *, holes=(), fence=None, aliases=()):
        def convert(points):
            assert all(tf.inside_or_on(point, shell) for point in points), source
            vertices = [pct(window, point) for point in points]
            assert len(set(map(tuple, vertices))) == len(vertices) >= 2, source
            if len(vertices) > 2:
                assert tf.is_simple(vertices) and abs(tf.signed_area(vertices)) > 0, source
            return vertices

        for hole in holes:
            assert all(tf.point_in_ring(point, ring) for point in hole), source
        zone = {"id": source, "name": name, "category": category, "note": note, "aliases": list(aliases),
                "partsPct": [convert(ring)], "holesPct": [convert(hole) for hole in holes]}
        if fence:
            assert zone["partsPct"][0] == known[fence]["polygon_pct"], source
            zone["fenceId"] = fence
        result.append(zone)

    steel, bulk = layout["rebar"], layout["ash"]
    tipper_rings = {unit["id"]: [point for point, _ in tf.tipper_outline(unit)] for unit in bulk["unloadingComplexes"]}
    for section, title, holes in ((steel, "钢材", ()), (bulk, "散料", tipper_rings.values())):
        run = section["craneRunway"]
        add(section["tracks"][0]["id"].split("-")[0] + "-RUNWAY", title + "铁路门吊跨区", "吊装",
            "门吊两轨之间，注意吊装侵入和调车冲突。" + ("翻箱工位单列。" if section is bulk else ""),
            rectangle(run["minX"], run["southRailY"], run["maxX"], run["northRailY"]), holes=holes)
        for track in section["tracks"]:
            add(track["id"], track["label"] + "股道侵限", "铁路", "仅示股道中心线，侵限距离待核定。",
                [(x, track["cadY"]) for x in section["trackRangeX"]])

    add("REBAR-APRON-07", "钢筋库 07 跨转接平台", "吊装", "门吊北轨至仓库南墙，注意桥机与门吊交接干涉。",
        known["FENCE-REBAR-HANDOVER"]["ring"], fence="FENCE-REBAR-HANDOVER")
    for unit in bulk["unloadingComplexes"]:
        add(unit["id"], str(int(unit["id"].split("-")[-1])) + "# 翻箱卸料工位", "翻箱",
            "卸料室外墙及走行轨道，注意清场、对位和锁紧。", tipper_rings[unit["id"]],
            fence="FENCE-TIPPER-ZONE" if unit["id"] == "BULK-UNLOAD-01" else None, aliases=[unit["tipperId"]])
    for module in bulk["siloModules"]:
        add(module["id"], clean(module["name"]) + " · 库底装料", "装料",
            "筒仓模块外缘，注意仓压和罐车对位。装车范围随工况变化。", rectangle(*module["bounds"]),
            fence="FENCE-SILO-LOADING" if module["material"] == "cement" else None)
    for bay in steel["bays"]:
        add(bay["id"], f"钢筋库 {bay['bayIndex']:02d} 跨桥吊", "吊装", "库内跨位线，注意吊物下方人员及相邻桥机。",
            rectangle(bay["minX"], bay["minY"], bay["maxX"], bay["maxY"]), aliases=[bay["bridgeCraneId"]])

    by_id = {item["id"]: item for item in buildings if item["state"] != "planned"}
    for key, title, category, note, excluded in [
        ("ZONE-TIRE-CRANE", "轮胎起重机盲区巡查", "吊装", "作业区扣除卫生间，实际盲区随车辆移动。", "BLDG-PUBLIC-RESTROOM"),
        ("ZONE-OPEN-STORAGE", "露天堆放作业", "堆放", "堆场扣除维修间，注意堆放与装卸交叉作业。", "BLDG-MAINT-SHOP"),
        ("BLDG-MAINT-SHOP", "维修间清场", "检修", "维修间外墙，作业前核对人员清场。", None),
        ("ZONE-REBAR-PROC", "钢筋加工作业", "加工", "加工区图示边界，注意人员误入作业面。", None),
    ]:
        add(key, title, category, note, by_id[key]["polygon"], holes=[by_id[excluded]["polygon"]] if excluded else [])
    for key in ("ZONE-SUB-35KV", "BLDG-CRANE-SUB", "BLDG-BOX-SUB-01", "BLDG-BOX-SUB-02", "BLDG-BOX-SUB-03"):
        item = by_id[key]
        add(key, clean(item["name"]) + " · 防误入", "电气", "按电气设施图示轮廓，禁入范围和净距待核定。", item["polygon"])
    add("EAST-GATE", "东门人车混行", "交通", "按路缘和东侧站界，注意进出车辆、过衡占道。",
        known["FENCE-EAST-GATE"]["ring"], fence="FENCE-EAST-GATE")
    for scale in layout["weighbridges"]:
        add(scale["id"], scale["name"] + " · 占用冲突", "铁路" if scale["kind"] == "rail_scale" else "交通",
            "仅示衡器台面，注意过衡期间人员误入。", scale_corners(scale))
    assert len({zone["id"] for zone in result}) == len(result)
    assert {zone.get("fenceId") for zone in result if "fenceId" in zone} == set(known)
    return result


def build_frontend(window, layout, buildings, roads, greenbelts):
    rebar, ash = layout["rebar"], layout["ash"]
    warehouse = rebar["warehouse"]
    labels = []

    def label(text, point, level="minor", align="middle"):
        x, y = view(window, point)
        labels.append({"text": text, "x": x, "y": y, "level": level, "align": align})

    def placed(key, text, centre_point):
        place = LABEL_PLACES.get(key, ("minor", None))
        if place is None:
            return
        level, point = place[0], place[1]
        label(text, point or centre_point, level, place[2] if len(place) > 2 else "middle")

    for item in buildings:
        text = clean(item["name"]) + ("（缓建）" if item["state"] == "planned" else "")
        placed(item["id"], text, centre(rect_of(item["polygon"])))
    modules = ash["siloModules"]
    placed("钢筋仓库", "钢筋仓库", ((warehouse["minX"] + warehouse["maxX"]) / 2, (warehouse["minY"] + warehouse["maxY"]) / 2))
    placed("水泥筒仓", "水泥筒仓", centre(modules[0]["bounds"]))
    placed("粉煤灰筒仓", "粉煤灰筒仓", ((modules[1]["bounds"][0] + modules[-1]["bounds"][2]) / 2, centre(modules[0]["bounds"])[1]))
    placed("翻箱卸料室", "翻箱卸料室", (ash["unloadingComplexes"][0]["cadX"], ash["unloadingComplexes"][0]["cadY"]))
    placed("东大门", "东大门", (layout["siteShell"]["bounds"][1][0] - 10, 1655.0))
    placed("汽车衡", "汽车衡", centre(rect_of(scale_corners(layout["weighbridges"][1]))))
    rail_scale = next(item for item in layout["weighbridges"] if item["kind"] == "rail_scale")
    label("铁路轨道衡", (rail_scale["cadX"], rail_scale["cadY"] + 13))
    for key in ("rebar", "ash"):
        for index, track in enumerate(layout[key]["tracks"]):
            label(track["label"], (layout[key]["trackRangeX"][0] + 150 + index * 70, track["cadY"] - 2.4))
    bay_edges = sorted({round(value, 3) for bay in rebar["bays"] for value in (bay["minX"], bay["maxX"])})
    return {
        "coordinateVersion": tf.VERSION,
        "drawing": "给大连大.dwg",
        "window": {key: window[key] for key in ("x_min", "y_min", "x_max", "y_max")},
        "viewHeight": round(100 * window["height"] / window["width"], VIEW_DIGITS),
        "shell": [view(window, point) for point in layout["siteShell"]["bounds"]],
        "buildings": [{
            "id": item["id"], "name": clean(item["name"]), "category": item["category"],
            "planned": item["state"] == "planned", "polygon": [view(window, point) for point in item["polygon"]],
        } for item in buildings],
        "warehouse": {
            "id": warehouse["id"], "name": clean(warehouse["name"]),
            "rect": view_rect(window, (warehouse["minX"], warehouse["minY"], warehouse["maxX"], warehouse["maxY"])),
            "bayLines": [view(window, (x, warehouse["minY"]))[0] for x in bay_edges[1:-1]],
        },
        "greenbelts": [[view(window, point) for point in item["polygon"]] for item in greenbelts],
        "roads": [{"width": round(road["widthM"] * 100 / window["width"], VIEW_DIGITS),
                   "points": [view(window, point) for point in road["points"]]}
                  for road in roads["centerlines"] + roads["siloApronLanes"]],
        "curbs": [[view(window, point) for point in curb] for curb in roads["curbs"]],
        "rails": [{"id": track["id"], "label": track["label"],
                   "points": [view(window, (layout[key]["trackRangeX"][0], track["cadY"])),
                              view(window, (layout[key]["trackRangeX"][1], track["cadY"]))]}
                  for key in ("rebar", "ash") for track in layout[key]["tracks"]],
        "craneRunways": [
            {"label": label_text,
             "lines": [[view(window, (runway["minX"], rail_y)), view(window, (runway["maxX"], rail_y))]
                       for rail_y in (runway["southRailY"], runway["northRailY"])]}
            for label_text, runway in (("钢筋库门吊轨道", rebar["craneRunway"]), ("散料门吊轨道", ash["craneRunway"]))],
        "gantries": [{"id": item["id"], "name": clean(item["name"]).replace("门式起重机", "门吊"),
                      "points": [view(window, (item["cadX"], runway["southRailY"])), view(window, (item["cadX"], runway["northRailY"]))]}
                     for items, runway in ((rebar["gantries"], rebar["craneRunway"]), (ash["bulkGantries"], ash["craneRunway"]))
                     for item in items],
        "siloModules": [{"id": module["id"], "name": clean(module["name"]), "material": module["material"],
                         "rect": view_rect(window, module["bounds"])} for module in ash["siloModules"]],
        "silos": [{"id": silo["id"], "code": silo["code"],
                   "x": view(window, (silo["cadX"], silo["cadY"]))[0], "y": view(window, (silo["cadX"], silo["cadY"]))[1],
                   "r": round(silo["diameterM"] / 2 * 100 / window["width"], VIEW_DIGITS)} for silo in ash["silos"]],
        "tipperRooms": [{"id": unit["id"], "name": unit["tipperId"],
                         "rect": view_rect(window, (unit["cadX"] - unit["roomWidthM"] / 2, unit["cadY"] - unit["roomDepthM"] / 2,
                                                    unit["cadX"] + unit["roomWidthM"] / 2, unit["cadY"] + unit["roomDepthM"] / 2)),
                         "rail": view_rect(window, (unit["cadX"] + unit["roomWidthM"] / 2, unit["tipperSouthY"],
                                                    unit["tipperRailMaxX"], unit["tipperNorthY"]))}
                        for unit in ash["unloadingComplexes"]],
        "weighbridges": [{"id": item["id"], "name": item["name"], "polygon": [view(window, point) for point in scale_corners(item)]}
                         for item in layout["weighbridges"]],
        "labels": labels,
    }


# ---- 标注自检 -----------------------------------------------------------------------------
def fence_label_items(fences, view_height):
    """四个围栏的名称在底图上的落点，视图坐标。规则同前端 fenceMapLabel.ts 的 fenceLabelAnchor。"""
    items = []
    for fence in fences:
        xs = [x for x, _ in fence["polygon_pct"]]
        ys = [y * view_height / 100 for _, y in fence["polygon_pct"]]
        left, right, top, bottom = min(xs), max(xs), min(ys), max(ys)
        east = (left + right) / 2 > 70  # 偏东的围栏右对齐，免得名称伸出平面图
        item = {"text": FENCE_LABELS.get(fence["id"], fence["name"]), "level": "key", "fence": True}
        if FENCE_LABEL_SIDES.get(fence["id"], "below") == "above":
            item.update(x=left + 0.25, y=top, align="start", valign="above")
        elif FENCE_LABEL_SIDES.get(fence["id"], "below") == "left":
            item.update(x=left, y=top + (bottom - top) * 0.25, align="end", valign="centre", gap=True)
        else:
            item.update(x=right if east else left + 0.25, y=bottom, align="end" if east else "start", valign="below")
        items.append(item)
    return items


def label_boxes(items, width_px):
    """平面图宽为 width_px 像素时各标注占的方框（像素）。排法同 site-plan.scss。"""
    level = next((floor for limit, floor in LABEL_BREAKPOINTS if width_px <= limit), "minor")
    rank = {"key": 0, "major": 1, "minor": 2}
    boxes = []
    for item in items:
        if item.get("fence"):
            if width_px <= FENCE_LABEL_BREAKPOINT:
                continue
        elif rank[item["level"]] > rank[level]:
            continue
        font = LABEL_FONT_PX[item["level"]]
        # 汉字按 1 个字宽，其余按 0.56 个字宽估
        width = sum(0.56 if ord(char) < 128 else 1.0 for char in item["text"]) * font + LABEL_PADDING_PX
        height = font * LABEL_LINE_HEIGHT
        left, top = item["x"] * width_px / 100, item["y"] * width_px / 100
        if item.get("gap"):
            left -= LABEL_GAP_PX
        left = {"middle": left - width / 2, "start": left, "end": left - width}[item.get("align", "middle")]
        top = {"centre": top - height / 2, "below": top + LABEL_GAP_PX, "above": top - LABEL_GAP_PX - height}.get(item.get("valign"), top - height / 2)
        boxes.append((left, top, left + width, top + height, item["text"]))
    return boxes


def label_checks(labels, fences, view_height):
    """平面图从手机小图到大屏的各个宽度下，标注互不压盖、不伸出平面图。返回问题清单。"""
    items = labels + fence_label_items(fences, view_height)
    lowest = LABEL_BREAKPOINTS[0][0] + 1  # 最窄一档不显示标注，从它上面一档开始查
    problems = {}
    for width in range(lowest, 2401, 10):
        boxes = label_boxes(items, width)
        for index, (left, top, right, bottom, text) in enumerate(boxes):
            if left < -1 or right > width + 1 or top < -1 or bottom > width * view_height / 100 + 1:
                problems.setdefault(("伸出平面图", text, ""), []).append(width)
            for other_left, other_top, other_right, other_bottom, other_text in boxes[index + 1:]:
                if left < other_right and other_left < right and top < other_bottom and other_top < bottom:
                    problems.setdefault(("压盖", text, other_text), []).append(width)
    return [f"{kind}：{first}{' 与 ' + second if second else ''}（平面图宽 {min(widths)}~{max(widths)}px）"
            for (kind, first, second), widths in sorted(problems.items())]


# ---- 后端产物 -----------------------------------------------------------------------------
def build_backend(window, areas, fences, anchors):
    fallback = {"legacy_code": "VEHICLE_LANE", "legacy_name": "车辆通道"}
    assert set(LEGACY_AREA_ORDER) == {area["legacy_name"] for area in areas if area["legacy_name"]} | {fallback["legacy_name"]}, "旧区域名清单与分区对不上"
    return {
        "schema_version": "1.0",
        "coordinate_version": tf.VERSION,
        "note": "pct 是站场窗口内的百分比：x = (x_m - window.x_min) / window.width * 100，"
                "y = (window.y_max - y_m) / window.height * 100，屏幕上方为北。areas 按先后判定，互不重叠。",
        "window": window,
        "fallback_area": fallback,
        "legacy_area_order": LEGACY_AREA_ORDER,
        "areas": [{"code": area["code"], "name": area["name"], "legacy_code": area["legacy_code"],
                   "legacy_name": area["legacy_name"], "parts_pct": [[pct(window, point) for point in part] for part in area["parts"]]}
                  for area in areas],
        "fences": fences,
        "anchors_pct": {name: pct(window, point) for name, (point, _) in anchors.items()},
    }


# ---- 核对图 -----------------------------------------------------------------------------
def render(window, inputs, areas, fences, anchors, target):
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    from matplotlib.collections import LineCollection
    from matplotlib.patches import Circle, Polygon as MplPolygon

    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "Noto Sans CJK SC", "DejaVu Sans"]
    plt.rcParams["axes.unicode_minus"] = False
    layout, roads, buildings = inputs["siteLayoutV4.json"], inputs["cadRoadsV53.json"], inputs["cadBuildingsV54.json"]
    figure, axes = plt.subplots(figsize=(19, 19 * window["height"] / window["width"] + 0.6), dpi=110)
    colours = ["#f6e7a9", "#c9daf6", "#e2d6ee", "#fbd3b0", "#f9c9c9", "#d9f2e6", "#e8e2d2", "#d6e4e0"]

    for area, colour in zip(areas, colours):
        for part in area["parts"]:
            axes.add_patch(MplPolygon(part, closed=True, facecolor=colour, edgecolor="#8a94a6", lw=0.8, alpha=0.75))
        xs = [point[0] for part in area["parts"] for point in part]
        ys = [point[1] for part in area["parts"] for point in part]
        axes.text((min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2, f"{area['code']}\n{area['name']}"
                  + (f"\n→ {area['legacy_name']}" if area["legacy_name"] else "\n→ 车辆通道（兜底）"),
                  fontsize=8, ha="center", va="center", color="#1f2937", weight="bold")
    axes.add_collection(LineCollection([curb for curb in roads["curbs"]], colors="#b0793a", linewidths=0.7))
    for road in roads["centerlines"]:
        axes.plot([p[0] for p in road["points"]], [p[1] for p in road["points"]], color="#f59e0b", lw=road["widthM"] * 0.55, alpha=0.55, solid_capstyle="round")
    for item in buildings["buildings"]:
        axes.add_patch(MplPolygon(item["polygon"], closed=True, facecolor="#64748b", edgecolor="#1e293b", lw=0.6, alpha=0.75))
    warehouse = layout["rebar"]["warehouse"]
    axes.add_patch(MplPolygon([(warehouse["minX"], warehouse["minY"]), (warehouse["maxX"], warehouse["minY"]),
                               (warehouse["maxX"], warehouse["maxY"]), (warehouse["minX"], warehouse["maxY"])],
                              closed=True, facecolor="#64748b", edgecolor="#1e293b", lw=0.8, alpha=0.75))
    for key in ("rebar", "ash"):
        runway = layout[key]["craneRunway"]
        for rail_y in (runway["southRailY"], runway["northRailY"]):
            axes.plot([runway["minX"], runway["maxX"]], [rail_y, rail_y], color="#111111", lw=1.0, ls=(0, (7, 2, 1, 2)))
        for track in layout[key]["tracks"]:
            axes.plot(layout[key]["trackRangeX"], [track["cadY"]] * 2, color="#1d4ed8", lw=1.2)
    for silo in layout["ash"]["silos"]:
        axes.add_patch(Circle((silo["cadX"], silo["cadY"]), silo["diameterM"] / 2, facecolor="none", edgecolor="#14803c", lw=0.5))
    for fence in fences:
        ring = fence["ring"]
        axes.add_patch(MplPolygon(ring, closed=True, facecolor="#16a34a", edgecolor="#14532d", lw=1.6, alpha=0.5))
        mean = (sum(x for x, _ in ring) / len(ring), sum(y for _, y in ring) / len(ring))
        axes.text(mean[0], mean[1] + 5, fence["id"], fontsize=6.5, ha="center", color="#14532d", weight="bold")
    for name, (point, _) in anchors.items():
        axes.plot(point[0], point[1], marker="o", ms=4.5, color="#dc2626")
        axes.text(point[0] + 3, point[1] + 2.5, name, fontsize=5.6, color="#7f1d1d")
    axes.add_patch(MplPolygon([tuple(point) for point in layout["siteShell"]["bounds"]], closed=True, fill=False, edgecolor="#0f172a", lw=1.6))
    axes.set_xlim(window["x_min"], window["x_max"])
    axes.set_ylim(window["y_min"], window["y_max"])
    axes.set_aspect("equal")
    figure.tight_layout()
    figure.savefig(target / "site-plan.png")
    plt.close(figure)


# ---- 主流程 -----------------------------------------------------------------------------
def strip_date(text):
    return re.sub(r'"generated_at": "[^"]*"', "", text)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repo", type=Path, default=tf.SCS_ROOT.parent, help="Project_B 仓库根目录")
    parser.add_argument("--date", default=date.today().isoformat(), help="写进 generated_at 的日期")
    parser.add_argument("--check", action="store_true", help="只校验不写文件；与磁盘上的产物不一致时退出码为 1")
    parser.add_argument("--no-images", action="store_true", help="不生成核对图")
    parser.add_argument("--frontend-only", action="store_true", help="只生成或比对前端底图，不写其他产物")
    args = parser.parse_args()
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    scs = args.repo / "SCS"
    inputs, hashes = tf.load_inputs(args.repo)
    layout, roads, buildings = inputs["siteLayoutV4.json"], inputs["cadRoadsV53.json"], inputs["cadBuildingsV54.json"]
    package_path = scs / tf.PACKAGE
    package = json.loads(package_path.read_text(encoding="utf-8"))
    assert package["coordinate_system"]["coordinate_version"] == tf.VERSION, "坐标包的版本与工具不一致"
    assert {zone["id"] for zone in layout["siteShell"]["zones"]} == {item["id"] for item in buildings["buildings"]}, "DTS 的区域清单与建筑清单不再一一对应"

    window = make_window(layout, roads, package)
    areas = build_areas(layout, buildings["buildings"])
    area_checks(areas, layout, buildings["buildings"])

    fences = []
    for fence in package["fences"]:
        ring = [(vertex["x_m"], vertex["y_m"]) for vertex in fence["polygon_local_m"]]
        mean = (sum(x for x, _ in ring) / len(ring), sum(y for _, y in ring) / len(ring))
        area_code, kind, tone, risk = FENCE_META[fence["fence_id"]]
        hit = resolve(mean, areas)
        assert hit is not None and hit["code"] == area_code, f"{fence['fence_id']} 的中心点不在 {area_code}"
        area_name = hit["legacy_name"] or "车辆通道"
        fences.append({
            "id": fence["fence_id"], "name": fence["name"], "zone_code": fence["zone_code"], "area_code": area_code,
            "area": area_name, "kind": kind, "tone": tone, "risk_level": risk,
            "polygon_pct": [pct(window, point) for point in ring],
            "buffer_distance_m": fence["buffer_distance_m"], "height_m": fence["height_m"],
            "ring": ring,
        })

    anchors = build_anchors(layout, buildings["buildings"])
    for name, (point, expected) in anchors.items():
        hit = resolve(point, areas)
        assert (hit["code"] if hit else None) == expected, f"锚点 {name} {point} 应落在 {expected}，实际是 {hit and hit['code']}"

    plan = build_frontend(window, layout, buildings["buildings"], roads, buildings["greenbelts"])
    plan["risks"] = build_risks(window, layout, buildings["buildings"], fences)
    plan["annexes"] = [{"id": item["id"], "kind": kind, "polygon": [view(window, p) for p in item[key]]}
                       for item in buildings["buildings"] for key, kind in (("yardPolygon", "yard"), ("canopyPolygon", "canopy"))
                       if item.get(key)]
    plan["parkingPoints"] = [view(window, p) for p in buildings["frontOfficeParkingStalls"]]
    assert all(-0.001 <= value <= 100.001 for point in plan["shell"] for value in point), "底图越出窗口"
    assert all(0 <= label["y"] <= plan["viewHeight"] + 0.001 for label in plan["labels"]), "标注越出窗口"
    clashes = label_checks(plan["labels"], fences, plan["viewHeight"])
    assert not clashes, "标注挤在一起，改 LABEL_PLACES 或 LABEL_BREAKPOINTS：\n  " + "\n  ".join(clashes)
    backend = build_backend(window, areas, [{key: value for key, value in fence.items() if key != "ring"} for fence in fences], anchors)
    backend = {"generated_at": args.date, "generated_by": GENERATED_BY, **backend}
    # 原样复用分区的百分比轮廓，避免底图视图坐标二次舍入，也不能把多块轮廓连成一个多边形。
    plan["areas"] = [{"code": area["code"], "name": area["name"], "legacyName": area["legacy_name"],
                      "legacyCode": area["legacy_code"], "partsPct": area["parts_pct"]} for area in backend["areas"]]

    frontend_text = ("// 由 SCS/tools/cad/build_site_plan.py 生成，不要手改。\n"
                     f"// 来源：给大连大.dwg（DTS 提取结果，SHA-256 见 docs/site-plan/），坐标系 {tf.VERSION}。\n"
                     "import type { SitePlan } from '@/types/sitePlan'\n\n"
                     "export const sitePlan: SitePlan = " + json.dumps(plan, ensure_ascii=False, separators=(",", ":")) + "\n")
    backend_text = json.dumps(backend, ensure_ascii=False, indent=2) + "\n"
    # 模拟器单独部署，读不到后端的资源文件，所以把窗口另存成一个小模块给它们用。
    sim_text = (
        '"""站场窗口：SCS 首页底图百分比坐标对应的 CAD-ZSB 米制范围。\n'
        "\n"
        "由 SCS/tools/cad/build_site_plan.py 生成，不要手改。权威值在\n"
        f"SCS/backend/src/main/resources/db/siteplan/{tf.VERSION}.plan.json。\n"
        "模拟器把米制位置换成百分比再上报：\n"
        "    x_pct = (x_m - X_MIN) / WIDTH * 100\n"
        "    y_pct = (Y_MAX - y_m) / HEIGHT * 100        # 屏幕上方为北\n"
        '"""\n'
        f'COORDINATE_VERSION = "{tf.VERSION}"\n'
        f"X_MIN, X_MAX = {window['x_min']!r}, {window['x_max']!r}\n"
        f"Y_MIN, Y_MAX = {window['y_min']!r}, {window['y_max']!r}\n"
        "WIDTH, HEIGHT = X_MAX - X_MIN, Y_MAX - Y_MIN\n"
        "\n"
        "\n"
        "def to_percent(x_m, y_m):\n"
        '    """米制局部坐标（CAD-ZSB）→ 底图百分比。"""\n'
        "    return (x_m - X_MIN) / WIDTH * 100.0, (Y_MAX - y_m) / HEIGHT * 100.0\n"
    )
    provenance = {
        "geometry_version": tf.VERSION,
        "generated_at": args.date,
        "drawing": {"file": "给大连大.dwg", "sha256": tf.DWG_SHA256},
        "inputs": {name: {"path": str(tf.DTS_TWIN3D / name).replace("\\", "/"), "sha256": digest} for name, digest in hashes.items()},
        "window": window,
        "percent_formula": "x = (x_m - x_min) / width * 100；y = (y_max - y_m) / height * 100（屏幕上方为北）",
        "areas": [{"code": area["code"], "name": area["name"], "legacy_name": area["legacy_name"], "parts": len(area["parts"]),
                   "area_m2": round(sum(abs(tf.signed_area(part)) for part in area["parts"]), 1)} for area in areas],
        "anchors": {name: {"x_m": round(point[0], 3), "y_m": round(point[1], 3), "area": expected} for name, (point, expected) in anchors.items()},
    }
    provenance_text = json.dumps(provenance, ensure_ascii=False, indent=2) + "\n"

    print("窗口 x %g~%g、y %g~%g（%g×%g m）" % (window["x_min"], window["x_max"], window["y_min"], window["y_max"], window["width"], window["height"]))
    for area in provenance["areas"]:
        print("  %-18s %3d 块 %9.1f m²  %s%s" % (area["code"], area["parts"], area["area_m2"], area["name"],
                                               f" → {area['legacy_name']}" if area["legacy_name"] else ""))
    for fence in fences:
        print("  %-22s %2d 顶点  缓冲 %4.1f m  → %s" % (fence["id"], len(fence["polygon_pct"]), fence["buffer_distance_m"], fence["area"]))
    print("前端底图 %d 字节，后端窗口 %d 字节" % (len(frontend_text.encode("utf-8")), len(backend_text.encode("utf-8"))))

    outputs = {scs / FRONTEND_OUT: frontend_text, scs / BACKEND_OUT: backend_text, scs / DOC_DIR / f"{tf.VERSION}.plan.provenance.json": provenance_text,
               scs / SIM_OUT: sim_text}
    if args.frontend_only:
        outputs = {scs / FRONTEND_OUT: frontend_text}
    if args.check:
        stale = [path for path, text in outputs.items() if not path.exists() or strip_date(path.read_text(encoding="utf-8")) != strip_date(text)]
        if stale:
            raise SystemExit("与磁盘上的结果不一致：" + "、".join(path.name for path in stale))
        print("校验通过，磁盘上的底图和站场窗口是最新的")
        return
    for path, text in outputs.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8", newline="\n")
        print("已写入", path.relative_to(args.repo))
    if not args.no_images and not args.frontend_only:
        (scs / DOC_DIR).mkdir(parents=True, exist_ok=True)
        render(window, inputs, areas, fences, anchors, scs / DOC_DIR)
        print("已写入核对图", (scs / DOC_DIR / "site-plan.png").relative_to(args.repo))


if __name__ == "__main__":
    main()
