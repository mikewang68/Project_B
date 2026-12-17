"""UWB 定位 → SCS 人员位置接入（联调用网关替身）。

监听 UWB 引擎的 UDP JSON 输出（uwb_sim.py 默认 127.0.0.1:9000），把标签坐标换算成
首页底图的百分比坐标，批量 POST /api/v1/ingest/person-position，让人物标记在地图上真的走动。

同一条 UDP 流里的基站帧（type=station）另走 /api/v1/ingest/uwb-station，
独立按 --station-interval（默认 5s）转发新收到的健康帧；成功后不重发缓存，
停报由后端的 10s 新鲜度检查转为离线，避免旧帧被反复刷新成在线。

说明：正式的定位引擎→底座链路由网关负责；本脚本只是联调替身，让
「UWB 标签 → SCS 人员位置」这条链路可以端到端跑通，不代表正式网关实现。

坐标口径：
  UWB 上报的是站场米制坐标（x_m / y_m），口径是 CAD-ZSB 局部坐标（《给大连大.dwg》图纸坐标减去
  原点平移量，见 SCS/tools/cad/build_site_plan.py）。SCS 首页底图是按这张图生成的等比平面图，
  用的是窗口内的百分比（0~100）。换算由 common/site_window.py 完成：
      x_pct = (x_m - X_MIN) / WIDTH * 100      y_pct = (Y_MAX - y_m) / HEIGHT * 100
  屏幕上方为北，所以 y 是反的。uwb_sim.py 的默认路线和 routes.json 已经画在真实的道路和作业区上。

人员映射：
  默认直接用帧里的 personId 当 SCS 人员编号（personnel_code）——这是对接约定。
  现场 UWB 引擎若只给标签号、人员号另存一张表，用 --map "WB-1001=P-1001,..." 补对照。
  对不上台账的标签会被忽略——上报方不能成为第二条人员主数据来源。

用法：
  python uwb/uwb_to_scs.py --scs http://127.0.0.1:20986 --api-key-env SCS_API_KEY
  python uwb/uwb_to_scs.py --scs http://127.0.0.1:20986 --dry-run     # 只看换算结果，不上报

凭据不硬编码：从 --api-key 或环境变量读取（--api-key-env 指定变量名）。
纯标准库。
"""
from __future__ import annotations

import argparse
import json
import os
import socket
import sys
import time
import urllib.error
import urllib.request

sys.path.insert(0, str(__import__("pathlib").Path(__file__).resolve().parent.parent))
import common.site_window as site_window


def parse_map(spec: str) -> dict[str, str]:
    """'WB-1001=P-1001,WB-1002=P-1002' → {tagId: personId}；留空表示直接用帧里的 personId。"""
    mapping: dict[str, str] = {}
    for item in spec.split(","):
        item = item.strip()
        if not item:
            continue
        if "=" not in item:
            raise SystemExit(f"[uwb] --map 项格式应为 标签号=人员编号，收到: {item}")
        tag, person = item.split("=", 1)
        mapping[tag.strip()] = person.strip()
    return mapping


class Collector:
    """按标签保留最新一帧；只保留仍在上报的标签，避免掉线标签留成幽灵点位。"""

    def __init__(self, tag_map: dict[str, str], stale_seconds: float):
        self.tag_map = tag_map
        self.stale_seconds = stale_seconds
        self.latest: dict[str, dict] = {}
        self.unknown_tags: set[str] = set()
        self.stations: dict[str, dict] = {}

    def feed(self, pkt: dict, now: float) -> None:
        kind = pkt.get("type")
        if kind == "event":
            # SOS/围栏事件暂不改位置，只打日志，便于演示时肉眼确认链路是通的
            print(f"[uwb] event tag={pkt.get('tagId')} {pkt.get('event')}={pkt.get('value')}")
            return
        if kind == "station":
            # 基站健康（IF-IN-UWB-STATION）：只做在线/同步/信噪比的透传，不参与定位解算
            sid = str(pkt.get("stationId") or "").strip()
            if sid:
                self.stations[sid] = {
                    "at": now,
                    "report": {
                        "stationId": sid,
                        "online": bool(pkt.get("online", True)),
                        "clockSynced": bool(pkt.get("clockSynced", True)),
                        "snrDb": pkt.get("snrDb"),
                        "powerOk": bool(pkt.get("powerOk", True)),
                        "tagCount": pkt.get("tagCount"),
                    },
                }
            return
        if kind != "tag":
            return
        tag = str(pkt.get("tagId") or "").strip()
        person = self.tag_map.get(tag) or str(pkt.get("personId") or "").strip()
        if not person:
            if tag and tag not in self.unknown_tags:
                self.unknown_tags.add(tag)
                print(f"[uwb] 既无映射也无 personId 的标签已忽略: {tag}（用 --map 补充）")
            return
        x_m, y_m = pkt.get("x_m"), pkt.get("y_m")
        if x_m is None or y_m is None:
            return
        x_pct, y_pct = site_window.to_percent(float(x_m), float(y_m))
        self.latest[person] = {
            "id": person,
            "x": round(x_pct, 1),
            "y": round(y_pct, 1),
            "battery": pkt.get("battery_pct"),
            "accuracy": pkt.get("accuracy_m"),
            "at": now,
            "tag": tag,
        }

    def snapshot(self, now: float) -> list[dict]:
        fresh = []
        for person, pos in list(self.latest.items()):
            if now - pos["at"] > self.stale_seconds:
                del self.latest[person]
                continue
            fresh.append({k: pos[k] for k in ("id", "x", "y", "battery", "accuracy")})
        return fresh

    def station_snapshot(self, now: float) -> list[dict]:
        """Only unsent, recent station frames; retry failures for at most stale_seconds."""
        reports = []
        for sid, entry in list(self.stations.items()):
            if now - entry["at"] > self.stale_seconds:
                del self.stations[sid]
                continue
            reports.append(entry["report"])
        return reports

    def acknowledge_stations(self, reports: list[dict]) -> None:
        for report in reports:
            sid = report["stationId"]
            entry = self.stations.get(sid)
            # Do not remove a newer frame if a caller has received one during a send.
            if entry is not None and entry["report"] is report:
                del self.stations[sid]


def push(scs: str, api_key: str, path: str, key: str, items: list[dict],
         source_id: str = "") -> tuple[int, str]:
    url = scs.rstrip("/") + path
    # 命名来源接入时 body.source 必须与绑定 id 一致（后端 ScsMachineBodyAdvice 防伪造校验）
    body = json.dumps({"source": source_id or "device-sim/uwb", key: items},
                      ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=body, method="POST")
    req.add_header("Content-Type", "application/json; charset=utf-8")
    if api_key:
        req.add_header("X-API-Key", api_key)
    if source_id:
        # per-device 接入（v2）：带 X-SCS-Source-ID 走命名来源绑定，不再依赖全局 key 的 legacy 通道
        req.add_header("X-SCS-Source-ID", source_id)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")[:200]
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")[:200]
    except Exception as e:  # 网络/证书/超时
        return 0, str(e)[:200]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--scs", required=True, help="SCS 基址，如 http://127.0.0.1:20986")
    ap.add_argument("--api-key", default="", help="SCS 机器凭据（不要写进脚本）")
    ap.add_argument("--api-key-env", default="SCS_API_KEY", help="改用环境变量读取凭据")
    ap.add_argument("--source-id-env", default="SCS_SOURCE_ID",
                    help="per-device 来源标识的环境变量名（X-SCS-Source-ID 头）；未设置则维持全局 key 通道")
    ap.add_argument("--listen", default="127.0.0.1:9000", help="UDP 监听地址（uwb_sim 的 --dest）")
    ap.add_argument("--map", default="", help="标签号=SCS 人员编号，逗号分隔；留空则直接用帧里的 personId")
    ap.add_argument("--interval", type=float, default=1.0, help="批量上报间隔（秒）；UWB 可到 5Hz，别跟着刷")
    ap.add_argument("--stale-seconds", type=float, default=10.0, help="标签及待转发基站帧的最长保留时间（秒）")
    ap.add_argument("--station-interval", type=float, default=5.0, help="基站状态上报间隔（秒）")
    ap.add_argument("--duration", type=float, default=0, help=">0 运行秒数；0 持续")
    ap.add_argument("--dry-run", action="store_true", help="只打印换算结果，不上报")
    a = ap.parse_args()

    api_key = a.api_key or os.environ.get(a.api_key_env, "")
    if not api_key and not a.dry_run:
        print(f"[uwb] 缺少凭据：用 --api-key 或设置环境变量 {a.api_key_env}", file=sys.stderr)
        return 2
    source_id = os.environ.get(a.source_id_env, "").strip()

    tag_map = parse_map(a.map)
    host, port = a.listen.rsplit(":", 1)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind((host, int(port)))
    sock.settimeout(0.2)

    collector = Collector(tag_map, a.stale_seconds)
    mode = "dry-run" if a.dry_run else a.scs
    print(f"[uwb] listen udp://{host}:{port} -> {mode} interval={a.interval}s "
          f"window={site_window.COORDINATE_VERSION} "
          f"x {site_window.X_MIN:g}~{site_window.X_MAX:g} y {site_window.Y_MIN:g}~{site_window.Y_MAX:g} m "
          f"map={'帧内 personId' if not tag_map else str(len(tag_map)) + ' 条对照'}")

    started = time.monotonic()
    last_post = float("-inf")
    last_station_post = float("-inf")
    while True:
        now = time.monotonic()
        if a.duration > 0 and now - started >= a.duration:
            break
        try:
            data, _ = sock.recvfrom(4096)
        except socket.timeout:
            data = None
        except OSError as e:
            print(f"[uwb] 接收失败: {e}", file=sys.stderr)
            break
        now = time.monotonic()
        if data:
            try:
                collector.feed(json.loads(data.decode("utf-8", "replace")), now)
            except (ValueError, UnicodeDecodeError):
                print("[uwb] 非 JSON 帧已丢弃")

        # Independent of person batches: station-only streams must also reach SCS.
        if now - last_station_post >= max(1.0, a.station_interval):
            stations = collector.station_snapshot(now)
            if stations:
                last_station_post = now
                if a.dry_run:
                    print(f"[uwb] dry-run {len(stations)} station(s): "
                          + json.dumps(stations, ensure_ascii=False))
                    collector.acknowledge_stations(stations)
                else:
                    s_status, s_text = push(a.scs, api_key, "/api/v1/ingest/uwb-station",
                                            "stations", stations, source_id)
                    if s_status == 200:
                        collector.acknowledge_stations(stations)
                    print(f"[uwb] push {len(stations)} station(s)  -> HTTP {s_status} {s_text[:140]}")

        # A station HTTP request may have taken time; recheck person freshness now.
        now = time.monotonic()
        if now - last_post < max(0.2, a.interval):
            continue
        positions = collector.snapshot(now)
        if not positions:
            continue
        last_post = now
        if a.dry_run:
            print(f"[uwb] dry-run {len(positions)} position(s): "
                  + json.dumps(positions, ensure_ascii=False))
            continue
        status, text = push(a.scs, api_key, "/api/v1/ingest/person-position", "positions", positions, source_id)
        print(f"[uwb] push {len(positions)} position(s) -> HTTP {status} {text[:140]}")

    sock.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
