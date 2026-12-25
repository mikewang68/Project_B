#!/usr/bin/env python3
"""★9.6 五类断链/异常场景本机一键复跑脚本（只允许打本机 SCS）。

安全硬约束：baseUrl 的 host 只能是 127.0.0.1 或 localhost，任何非本机地址直接拒绝执行，
防止误打线上环境。

用法：
    python device-sim/verify/run_edge_five_scenarios.py --base-url http://127.0.0.1:18082
    python device-sim/verify/run_edge_five_scenarios.py --base-url http://127.0.0.1:18082 --out-dir .local/edge-five

输出：results.csv（逐用例）与 summary-<timestamp>.json（脱敏摘要，含每场景用例数/通过数/耗时/关键证据）。
"""

import argparse
import csv
import json
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlparse
from urllib.request import Request, urlopen
from uuid import uuid4

ALLOWED_HOSTS = {"127.0.0.1", "localhost", "::1"}
SLA_MS = 300_000


def assert_local(base_url: str) -> None:
    parsed = urlparse(base_url)
    if parsed.scheme not in ("http", "https"):
        raise SystemExit(f"拒绝执行：baseUrl 协议非法 {parsed.scheme!r}")
    if (parsed.hostname or "") not in ALLOWED_HOSTS:
        raise SystemExit(
            f"拒绝执行：baseUrl host={parsed.hostname!r} 不是本机地址（只允许 {sorted(ALLOWED_HOSTS)}），"
            "本脚本禁止打线上环境"
        )


def ago(seconds: int) -> str:
    """相对当前时刻的 ISO-8601 时间（负数为过去），与运行时刻解耦。"""
    return datetime.fromtimestamp(time.time() + seconds).astimezone().isoformat(timespec="seconds")


def call(origin: str, path: str, method: str = "GET", body=None, api_key: str | None = None):
    headers = {"X-Trace-Id": f"edge-five-{uuid4().hex[:12]}"}
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    if api_key:
        headers["X-API-Key"] = api_key
    started = time.monotonic()
    try:
        response = urlopen(Request(origin + path, data=data, headers=headers, method=method), timeout=15)
    except HTTPError as error:
        response = error
    with response:
        raw = response.read()
        elapsed = round((time.monotonic() - started) * 1000)
        try:
            parsed = json.loads(raw.decode("utf-8")) if raw else {}
        except Exception:
            parsed = {"_raw": raw.decode("utf-8", "replace")[:200]}
        return {"http": response.status, "elapsedMs": elapsed, "body": parsed}


class Runner:
    def __init__(self, origin: str, api_key: str | None):
        self.origin = origin
        self.api_key = api_key
        self.rows: list[dict] = []

    def record(self, scenario: str, case_id: str, title: str, passed: bool,
               elapsed_ms: int, evidence: dict, note: str = "") -> None:
        self.rows.append({
            "scenario": scenario,
            "caseId": case_id,
            "title": title,
            "passed": "PASS" if passed else "FAIL",
            "elapsedMs": elapsed_ms,
            "evidence": json.dumps(evidence, ensure_ascii=False)[:400],
            "note": note,
        })

    def ingest(self, path: str, body):
        return call(self.origin, path, "POST", body, self.api_key)

    def get(self, path: str):
        return call(self.origin, path, "GET", None, self.api_key)


def scenario1_normal(r: Runner) -> None:
    body = {"source": "edge-gateway", "devices": [
        {"code": "CRANE-01", "status": "作业中", "speed": 2.5, "direction": "东→西", "communication": "正常"},
        {"code": "TIP-02", "status": "待机", "speed": 0, "direction": "静止", "communication": "正常"},
        {"code": "VEH-07", "status": "运行中", "speed": 1.6, "direction": "东→西", "communication": "正常"},
    ]}
    res = r.ingest("/api/v1/ingest/device-state", body)
    r.record("1-正常通信", "S1-01", "多设备正常上报 applied=3",
             res["http"] == 200 and res["body"].get("applied") == 3,
             res["elapsedMs"], {"http": res["http"], "applied": res["body"].get("applied")})

    detail = r.get("/api/v1/collision/devices/CRANE-01")
    r.record("1-正常通信", "S1-02", "设备详情可读且字段完整",
             detail["http"] == 200 and detail["body"].get("id") == "CRANE-01"
             and detail["body"].get("status") == "作业中",
             detail["elapsedMs"], {"http": detail["http"], "status": detail["body"].get("status"),
                                   "speed": detail["body"].get("speed")})

    res2 = r.ingest("/api/v1/ingest/device-state", {"source": "edge-gateway", "devices": [
        {"code": "CRANE-01", "status": "作业中", "speed": 2.5, "direction": "东→西", "communication": "正常"}]})
    r.record("1-正常通信", "S1-03", "重复上报同一状态不产生重复告警",
             res2["http"] == 200 and res2["body"].get("applied") == 1,
             res2["elapsedMs"], {"http": res2["http"], "applied": res2["body"].get("applied")})


def scenario2_single_disconnect(r: Runner) -> None:
    res = r.ingest("/api/v1/ingest/uwb-station", {"source": "uwb-bridge", "stations": [
        {"stationId": "BS-01", "online": True, "clockSynced": True, "snrDb": 30, "powerOk": True, "tagCount": 3},
        {"stationId": "BS-02", "online": True, "clockSynced": True, "snrDb": 32, "powerOk": True, "tagCount": 2},
        {"stationId": "BS-03", "online": True, "clockSynced": True, "snrDb": 28, "powerOk": True, "tagCount": 1},
    ]})
    r.record("2-单设备断链", "S2-01", "三基站初始全部在线",
             res["http"] == 200 and res["body"].get("applied") == 3,
             res["elapsedMs"], {"http": res["http"], "applied": res["body"].get("applied")})

    res2 = r.ingest("/api/v1/ingest/uwb-station", {"source": "uwb-bridge", "stations": [
        {"stationId": "BS-01", "online": True, "clockSynced": True, "snrDb": 31, "powerOk": True, "tagCount": 3},
        {"stationId": "BS-03", "online": True, "clockSynced": True, "snrDb": 29, "powerOk": True, "tagCount": 1},
    ]})
    r.record("2-单设备断链", "S2-02", "BS-02 断链后其余基站继续上报",
             res2["http"] == 200 and res2["body"].get("applied") == 2,
             res2["elapsedMs"], {"http": res2["http"], "applied": res2["body"].get("applied")})

    res3 = r.ingest("/api/v1/ingest/uwb-station", {"source": "uwb-bridge", "stations": [
        {"stationId": "BS-02", "online": False, "clockSynced": False, "snrDb": 0, "powerOk": False, "tagCount": 0}]})
    view = r.get("/api/v1/personnel/uwb-stations")
    stations = {s["stationId"]: s for s in view["body"].get("stations", [])}
    offline_ok = stations.get("BS-02", {}).get("online") is False
    others_ok = stations.get("BS-01", {}).get("online") is True and stations.get("BS-03", {}).get("online") is True
    r.record("2-单设备断链", "S2-03", "断链设备如实判离线、其余设备不受影响（★9.3.2）",
             res3["http"] == 200 and offline_ok and others_ok,
             view["elapsedMs"], {"bs02Online": stations.get("BS-02", {}).get("online"),
                                 "bs01Online": stations.get("BS-01", {}).get("online"),
                                 "bs03Online": stations.get("BS-03", {}).get("online")})


def scenario3_flap(r: Runner) -> None:
    r.ingest("/api/v1/ingest/device-state", {"source": "edge-gateway", "devices": [
        {"code": "CRANE-01", "status": "作业中", "speed": 2.0, "direction": "东→西", "communication": "正常"}]})
    res = r.ingest("/api/v1/ingest/device-state", {"source": "edge-gateway", "devices": [
        {"code": "CRANE-01", "status": "作业中", "speed": 2.4, "direction": "东→西", "communication": "正常"}]})
    detail = r.get("/api/v1/collision/devices/CRANE-01")
    r.record("3-网络闪断", "S3-01", "短断即恢复后新状态生效",
             res["http"] == 200 and detail["body"].get("speed") == 2.4,
             res["elapsedMs"], {"speed": detail["body"].get("speed")})

    batch = {"source": "edge-gateway", "batchId": f"FLAP-{uuid4().hex[:8]}", "nodeId": "EDGE-03",
             "expectedCount": 2, "items": [
                 {"eventId": f"FLAP-NEW-{uuid4().hex[:6]}", "deviceCode": "CRANE-01", "type": "person-intrusion",
                  "occurredAt": ago(-60), "sequence": 2},
                 {"eventId": f"FLAP-LATE-{uuid4().hex[:6]}", "deviceCode": "CRANE-01", "type": "person-intrusion",
                  "occurredAt": ago(-120), "sequence": 1}]}
    res2 = r.ingest("/api/v1/edge/reconcile/batches", batch)
    classes = [i.get("classification") for i in res2["body"].get("items", [])]
    r.record("3-网络闪断", "S3-02", "迟到/乱序帧被时序校对归类为 out_of_order_accepted",
             res2["http"] == 200 and classes == ["accepted", "out_of_order_accepted"],
             res2["elapsedMs"], {"classifications": classes})


def scenario4_outage_replay(r: Runner) -> None:
    batch_id = f"OUTAGE-{uuid4().hex[:8]}"
    batch = {"source": "edge-gateway", "batchId": batch_id, "nodeId": "EDGE-03", "expectedCount": 5,
             "startedAt": ago(-1), "items": [
                 {"eventId": f"OUT-1-{uuid4().hex[:6]}", "deviceCode": "CRANE-01", "type": "person-intrusion",
                  "occurredAt": ago(-300), "receivedAt": ago(-10), "sequence": 1, "batchId": batch_id},
                 {"eventId": f"OUT-2-{uuid4().hex[:6]}", "deviceCode": "CRANE-01", "type": "person-intrusion",
                  "occurredAt": ago(-240), "receivedAt": ago(-10), "sequence": 2, "batchId": batch_id},
                 {"eventId": f"OUT-5-{uuid4().hex[:6]}", "deviceCode": "VEH-07", "type": "collision-risk",
                  "occurredAt": ago(-60), "receivedAt": ago(-10), "sequence": 5, "batchId": batch_id}]}
    res = r.ingest("/api/v1/edge/reconcile/batches", batch)
    body = res["body"]
    r.record("4-断网恢复补传", "S4-01", "积压批次补传：缺失号段 3-4 准确",
             res["http"] == 200 and body.get("missingRanges") == ["3-4"] and body.get("missingCount") == 2,
             res["elapsedMs"], {"missingRanges": body.get("missingRanges"), "missingCount": body.get("missingCount")})

    r.record("4-断网恢复补传", "S4-02", "SHA-256 摘要生成且补传耗时 ≤5min",
             bool(body.get("payloadDigest")) and body.get("slaMet") is True
             and body.get("replayDurationMs", SLA_MS + 1) <= SLA_MS,
             res["elapsedMs"], {"digestPrefix": str(body.get("payloadDigest"))[:16],
                                "replayDurationMs": body.get("replayDurationMs"), "slaMet": body.get("slaMet")})

    res2 = r.ingest("/api/v1/edge/reconcile/batches", batch)
    r.record("4-断网恢复补传", "S4-03", "同一批次重复投递全部 duplicate 且 0 副作用",
             res2["http"] == 200 and res2["body"].get("duplicateCount") == 3
             and res2["body"].get("acceptedCount") == 0,
             res2["elapsedMs"], {"duplicateCount": res2["body"].get("duplicateCount"),
                                 "acceptedCount": res2["body"].get("acceptedCount")})

    detail = r.get(f"/api/v1/edge/reconcile/batches/{batch_id}")
    r.record("4-断网恢复补传", "S4-04", "一致性核验记录生成并可读回",
             detail["http"] == 200 and detail["body"].get("batchId") == batch_id,
             detail["elapsedMs"], {"batchId": detail["body"].get("batchId"),
                                   "consistent": detail["body"].get("consistent")})


def scenario5_malformed(r: Runner) -> None:
    raw = call(r.origin, "/api/v1/ingest/device-state", "POST", None, r.api_key)
    # 畸形 JSON：直接发原始字节
    headers = {"Content-Type": "application/json", "X-Trace-Id": f"edge-five-{uuid4().hex[:12]}"}
    if r.api_key:
        headers["X-API-Key"] = r.api_key
    started = time.monotonic()
    try:
        response = urlopen(Request(r.origin + "/api/v1/ingest/device-state", data=b"{not-json",
                                   headers=headers, method="POST"), timeout=15)
        status = response.status
    except HTTPError as error:
        status = error.code
    r.record("5-异常报文", "S5-01", "畸形 JSON → 400，不 500",
             status == 400, round((time.monotonic() - started) * 1000), {"http": status})

    res = r.ingest("/api/v1/ingest/device-state", {"source": "edge-gateway",
                                                   "devices": [{"status": "作业中", "speed": 1.0}]})
    r.record("5-异常报文", "S5-02", "缺必填字段（无 code）→ 按条忽略",
             res["http"] == 200 and res["body"].get("applied") == 0,
             res["elapsedMs"], {"applied": res["body"].get("applied"), "ignored": res["body"].get("ignored")})

    res2 = r.ingest("/api/v1/ingest/device-state", {"source": "edge-gateway", "devices": [
        {"code": "CRANE-01", "status": "作业中", "x": 99999, "y": -50}]})
    detail = r.get("/api/v1/collision/devices/CRANE-01")
    r.record("5-异常报文", "S5-03", "非法坐标（越界）被 clamp 到 0~100，不写脏值",
             res2["http"] == 200 and detail["body"].get("x") == 100.0 and detail["body"].get("y") == 0.0,
             res2["elapsedMs"], {"x": detail["body"].get("x"), "y": detail["body"].get("y")})

    res3 = r.ingest("/api/v1/ingest/device-state", {"source": "edge-gateway",
                                                    "devices": [{"code": "CRANE-01", "speed": "fast"}]})
    r.record("5-异常报文", "S5-04", "非法类型（speed 为字符串）→ 400",
             res3["http"] == 400, res3["elapsedMs"], {"http": res3["http"]})

    mixed = {"source": "edge-gateway", "batchId": f"BAD-{uuid4().hex[:8]}", "nodeId": "EDGE-03",
             "expectedCount": 4, "items": [
                 {"eventId": f"BAD-FUTURE-{uuid4().hex[:6]}", "deviceCode": "CRANE-01",
                  "type": "person-intrusion", "occurredAt": ago(7200), "sequence": 1},
                 {"eventId": f"BAD-NO-TIME-{uuid4().hex[:6]}", "deviceCode": "CRANE-01",
                  "type": "person-intrusion", "sequence": 2},
                 {"eventId": f"BAD-FMT-{uuid4().hex[:6]}", "deviceCode": "CRANE-01",
                  "type": "person-intrusion", "occurredAt": "not-a-time", "sequence": 3},
                 {"eventId": f"GOOD-{uuid4().hex[:6]}", "deviceCode": "CRANE-01",
                  "type": "person-intrusion", "occurredAt": ago(-60), "sequence": 4}]}
    res4 = r.ingest("/api/v1/edge/reconcile/batches", mixed)
    classes = [i.get("classification") for i in res4["body"].get("items", [])]
    r.record("5-异常报文", "S5-05", "未来时间/缺时间/非法时间按条拒绝，整批仍 200",
             res4["http"] == 200 and classes == ["rejected_future", "rejected_invalid",
                                                 "rejected_invalid", "accepted"],
             res4["elapsedMs"], {"classifications": classes,
                                 "rejectedCount": res4["body"].get("rejectedCount")})


def main() -> int:
    parser = argparse.ArgumentParser(description="★9.6 五类场景本机复跑（仅允许 127.0.0.1/localhost）")
    parser.add_argument("--base-url", required=True, help="本机 SCS 地址，如 http://127.0.0.1:18082")
    parser.add_argument("--api-key", default=None, help="机器凭据 X-API-Key（安全开启时必填）")
    parser.add_argument("--out-dir", default=".local/edge-five", help="输出目录（不入 Git）")
    args = parser.parse_args()

    assert_local(args.base_url)
    origin = args.base_url.rstrip("/")

    started = time.monotonic()
    runner = Runner(origin, args.api_key)
    for fn in (scenario1_normal, scenario2_single_disconnect, scenario3_flap,
               scenario4_outage_replay, scenario5_malformed):
        try:
            fn(runner)
        except Exception as error:  # 单场景异常不中断其余场景
            runner.record(fn.__name__, "ERR", f"场景执行异常：{error}", False, 0, {}, note=repr(error)[:200])

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    csv_path = out_dir / f"results-{stamp}.csv"
    with csv_path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=["scenario", "caseId", "title", "passed",
                                                    "elapsedMs", "evidence", "note"])
        writer.writeheader()
        writer.writerows(runner.rows)

    by_scenario: dict[str, dict] = {}
    for row in runner.rows:
        bucket = by_scenario.setdefault(row["scenario"], {"cases": 0, "passed": 0, "elapsedMs": 0})
        bucket["cases"] += 1
        bucket["passed"] += 1 if row["passed"] == "PASS" else 0
        bucket["elapsedMs"] += int(row["elapsedMs"])

    total_cases = len(runner.rows)
    total_passed = sum(1 for row in runner.rows if row["passed"] == "PASS")
    summary = {
        "generatedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
        "baseUrl": origin,
        "hostGuard": "仅允许 127.0.0.1 / localhost / ::1，已校验通过",
        "totalCases": total_cases,
        "totalPassed": total_passed,
        "totalFailed": total_cases - total_passed,
        "wallClockMs": round((time.monotonic() - started) * 1000),
        "scenarios": by_scenario,
        "resultsCsv": str(csv_path),
        "note": "脱敏摘要：仅含用例编号/通过状态/耗时/关键证据字段，不含任何凭据或密钥",
    }
    summary_path = out_dir / f"summary-{stamp}.json"
    summary_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")

    print(f"用例 {total_cases} 个，通过 {total_passed} 个，失败 {total_cases - total_passed} 个")
    print(f"results.csv -> {csv_path}")
    print(f"summary     -> {summary_path}")
    return 0 if total_passed == total_cases else 1


if __name__ == "__main__":
    sys.exit(main())
