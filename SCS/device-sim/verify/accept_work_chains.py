"""Run the Java SCS local HTTP acceptance with synthetic warehouse and device data."""

import argparse
import base64
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import hmac
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from itertools import count
import json
import os
from pathlib import Path
import socket
from subprocess import DEVNULL, STDOUT, Popen
import sys
from threading import Thread
from time import monotonic, sleep, time
from types import SimpleNamespace
from urllib.parse import parse_qsl, urlencode, urlsplit
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "device-sim"))

from door_interlock import door_interlock_sim as door
from door_interlock import fly_ash_rail_scene as bulk_in
from door_interlock import fly_ash_road_scene as bulk_out
from door_interlock import steel_rail_sim as steel_in
from door_interlock import steel_road_scene as steel_out
from door_interlock.fly_ash_rail_sim import FlyAshRailSimulation
from door_interlock.fly_ash_road_sim import FlyAshRoadSimulation
from door_interlock.shared_site_demo import SharedSiteScenario
from door_interlock.shared_site_sim import SAFETY, SITE_API, SharedSite
from door_interlock.work_chain_runner import LOCATION, SILO_CODES, SPAN, TRIP

SCOPE = dict(project_id="PROJECT_B", region_id="SHEN_TIE", site_id="SITE-ZSB-01", zone_id="REBAR_HANDOVER")
PSMS = "svc-psms-dev"
FACILITY = "svc-psms-facility-sim"
SCS = "svc-scs-dev"
LEGACY_DOOR = "SIM-STEEL-DOOR-07"
LEGACY_FENCE = "FENCE-REBAR-HANDOVER"
LEGACY_DEVICE = "SIM-BRIDGE-07"
STEEL_PATH = "/api/v1/wms/steel-location-status"
SILO_PATH = "/api/v1/wms/silo-metering"


def utc(offset=0):
    return (datetime.now(timezone.utc) + timedelta(milliseconds=offset)).isoformat(timespec="milliseconds")


class ServiceIdentities:
    def __init__(self):
        self.secret = uuid4().hex + uuid4().hex

    def token(self, subject, audience):
        def encode(data):
            return base64.urlsafe_b64encode(data).rstrip(b"=")

        claims = dict(iss="scs-psms-simulation", sub=subject, aud=audience, nbf=int(time()) - 30, exp=int(time()) + 3600)
        message = b".".join(encode(json.dumps(item).encode()) for item in ({"alg": "HS256"}, claims))
        signature = hmac.new(self.secret.encode(), message, sha256).digest()
        return (message + b"." + encode(signature)).decode()


class Warehouse:
    def __init__(self, identities):
        self.events = []
        self.reset()
        self.token = identities.token(SCS, "wms")
        self.psms_token = identities.token(SCS, "psms")
        fixture = self

        class Endpoint(BaseHTTPRequestHandler):
            def do_GET(self):
                route = urlsplit(self.path)
                query = dict(parse_qsl(route.query))
                if self.headers.get("Authorization") != "Bearer " + fixture.token:
                    self.send_error(401)
                    return
                trace = self.headers.get("X-Trace-Id")
                if route.path not in {STEEL_PATH, SILO_PATH} or not trace:
                    self.send_error(400)
                    return
                fixture.events.append(dict(path=route.path, query=query, trace=trace))
                status, delay, stage = fixture.transport.get(route.path, (200, 0, "headers"))
                if delay and stage == "headers":
                    sleep(delay)
                payload = json.dumps(fixture.observation(route.path, query)).encode() if status == 200 else b"{}"
                try:
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    if delay and stage == "body":
                        self.wfile.flush()
                        sleep(delay)
                    self.wfile.write(payload)
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                    pass

            def do_POST(self):
                if (self.path != "/api/integrations/scs/permit-revocations"
                        or self.headers.get("Authorization") != "Bearer " + fixture.psms_token):
                    self.send_error(403)
                    return
                self.rfile.read(int(self.headers.get("Content-Length", "0")))
                self.send_response(200)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *_):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Endpoint)
        self.thread = Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @property
    def origin(self):
        return f"http://127.0.0.1:{self.server.server_port}"

    def reset(self):
        self.now_ms = 0
        self.transport = {}
        self.override = {}
        self.frames = {}

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def observation(self, path, query):
        task = query["task_id"]
        chain = next((name for name, task_id in TASK_IDS.items() if task_id == task), None)
        stamp = door.timestamp(self.now_ms) if chain else utc()
        common = {**query, "quality_code": "GOOD", "ts_event": stamp}
        if path == STEEL_PATH:
            batch = steel_out.BATCH if chain == "T" else steel_in.BATCH
            reading = dict(bay_id=door.BAY if chain == "G" else "BAY-07", stock_revision=1, batch_id=batch,
                           remaining_bearing_kg=8_000, inventory_in_progress=False, isolation_active=False,
                           stock_frozen=False, available_for_picking=True,
                           lock=dict(lock_id="sim-warehouse-lock", lock_revision=1, task_id=task,
                                     valid_until=door.timestamp(self.now_ms + 20_000) if chain else utc(20_000),
                                     direction=query["direction"], status="LOCKED"))
        else:
            stock = self.frames.get(("B", bulk_in.STOCK), {})
            silo_signal = bulk_in.SILO_B if query["silo_id"] == SILO_CODES[bulk_in.B] else bulk_in.SILO_A
            silo = self.frames.get(("B", silo_signal), {})
            weight = self.frames.get(("C", bulk_out.WEIGHT), {})
            scale = self.frames.get(("C", bulk_out.SCALE), {})
            gross = scale.get("kg", 0) if scale.get("kind") == "GROSS" else 0
            reading = dict(book_inventory_kg=1_500_000, available_capacity_kg=800_000,
                           incoming_expected_kg=stock.get("expected_kg", bulk_in.PAYLOAD_KG), level_pct=silo.get("level_pct", 60),
                           level_ts_event=stamp, level_quality_code="GOOD", silo_enabled=True,
                           top_feed_state="IDLE", bottom_discharge_state="IDLE", meter_valid=True,
                           loaded_qty_kg=max(0, weight.get("live_net_kg", 0)), target_qty_kg=bulk_out.TARGET_KG,
                           weight_ts_event=stamp, weight_quality_code="GOOD", tare_weight_kg=bulk_out.TARE_KG,
                           tare_ticket_id=bulk_out.TARE_TICKET_ID, tare_ts_event=stamp, tare_quality_code="GOOD",
                           gross_ticket_id=scale.get("ticket_id", ""), gross_ts_event=stamp, gross_quality_code="GOOD",
                           gross_weight_kg=gross, vehicle_net_kg=max(0, gross - bulk_out.TARE_KG))
        return {**common, **reading, **self.override.get(path, {})}


class ScsHttp:
    def __init__(self, port, identities):
        self.http = HTTPConnection("127.0.0.1", port, timeout=12)
        self.tokens = {}
        self.identities = identities
        self.calls = 0

    def exchange(self, method, path, source, payload=None, *, run=None, chain=None):
        trace = f"scs-accept-{self.calls + 1}-{uuid4().hex[:10]}"
        self.calls += 1
        headers = {"X-Trace-Id": trace}
        caller = PSMS if source == door.PSMS else source
        if caller:
            if caller not in self.tokens:
                self.tokens[caller] = self.identities.token(caller, "scs")
            headers["Authorization"] = "Bearer " + self.tokens[caller]
        if run:
            headers.update({"X-SCS-Simulation-Run": run, "X-SCS-Simulation-Chain": chain})
        if method == "GET":
            path += "?" + urlencode(SCOPE)
            body = None
        else:
            value = {**(payload or {}), **SCOPE, "simulated": True}
            if path == door.API + "/facts/batch":
                value["events"] = [{**event, "site_id": SCOPE["site_id"]} for event in value["events"]]
            headers["Content-Type"] = "application/json"
            body = json.dumps(value, allow_nan=False).encode()
        start = monotonic()
        self.http.request(method, path, body, headers)
        response = self.http.getresponse()
        raw = response.read()
        if response.getheader("X-Trace-Id") != trace:
            raise AssertionError(f"Missing trace for {method} {path}")
        return response.status, json.loads(raw), trace, round((monotonic() - start) * 1000)

    def checked(self, method, endpoint, source, body=None, expected=200):
        status, result, trace, elapsed_ms = self.exchange(method, door.API + endpoint, source, body)
        assert status == expected, (method, endpoint, status, result)
        return result, trace, elapsed_ms


MODELS = SharedSite().engines
TASK_IDS = {name: model.task_id for name, model in MODELS.items()}


class RemoteChain:
    def __init__(self, site, name):
        self.site, self.name = site, name
        model = MODELS[name]
        self.task_id, self.process_version, self.signals, self.actions = model.task_id, model.process_version, model.signals, model.actions
        self.task_revision, self.silo, self.rework_required = 1, bulk_in.A, False
        self.completed = {}

    @property
    def now_ms(self):
        return self.site.now_ms

    def advance(self, milliseconds):
        self.site.advance(milliseconds, self.name)

    def request(self, method, path, source, payload=None):
        status, result = self.site.exchange(self.name, method, path, source, payload)
        if status == 200 and path.endswith("/silo-switch"):
            self.task_revision, self.silo = result["task_revision"], result["silo_id"]
        if status == 200 and path.endswith("/action-events") and result.get("receipt_id"):
            self.completed[result["receipt_id"]] = payload["action_instance_id"]
        if status == 200 and path.endswith("/facts/batch"):
            for event, receipt in zip(payload["events"], result["results"], strict=True):
                if receipt.get("usable"):
                    self.site.warehouse.frames[self.name, event["signal_key"]] = dict(event["value"])
        return status, result

    def dependencies(self, action):
        if self.name == "B":
            return FlyAshRailSimulation.dependencies(self, action)
        if self.name == "C":
            return FlyAshRoadSimulation.dependencies(self, action)
        return self.actions[action].predecessors

    def _completed(self):
        return {action: receipt for action, item in self.actions.items() for receipt, instance in self.completed.items()
                if item.instance_id == instance}

    def state(self):
        status, result = self.request("GET", door.API + "/simulation/state", door.PSMS)
        assert status == 200, result
        return result

    @property
    def reduction_due(self):
        return self.state()["reduction_due"]

    @property
    def stop_reasons(self):
        return self.state()["stop_reasons"]


class RemoteSite:
    def __init__(self, client, warehouse):
        warehouse.reset()
        self.client, self.warehouse = client, warehouse
        self.run = str(uuid4())
        self.now_ms = 0
        self.clock_observer = None
        self.engines = {name: RemoteChain(self, name) for name in MODELS}
        self.last = None

    def exchange(self, chain, method, path, source, payload):
        status, result, trace, elapsed_ms = self.client.exchange(method, path, source, payload, run=self.run, chain=chain)
        self.last = dict(trace=trace, elapsed_ms=elapsed_ms, http_status=status)
        return status, result

    def request(self, method, path, source, payload=None):
        path = path.replace(SITE_API + "/", door.API + "/sites/" + SCOPE["site_id"] + "/", 1)
        return self.exchange("S", method, path, source, payload)

    def advance(self, milliseconds, origin):
        status, result = self.exchange(origin, "POST", door.API + "/simulation/clock", FACILITY, {"elapsed_ms": milliseconds})
        assert status == 200, result
        self.now_ms = self.warehouse.now_ms = result["now_ms"]
        if self.clock_observer:
            self.clock_observer(origin)

    @property
    def tripped(self):
        status, result = self.request("GET", SITE_API + "/timeline", SAFETY)
        assert status == 200, result
        return result["tripped_utilities"]

    @property
    def holds(self):
        status, result = self.request("GET", SITE_API + "/timeline", SAFETY)
        assert status == 200, result
        return {("quarantine", steel_in.BATCH): SimpleNamespace(evidence=claim["evidence"])
                for claim in result["claims"] if claim.get("kind") == "quarantine"}


def scoped_scene(client, warehouse):
    return SharedSiteScenario(site=RemoteSite(client, warehouse))


def single_chain_scene(client, warehouse):
    scene = scoped_scene(client, warehouse)

    def refresh_shared_points(_origin):
        for key in ("utilities", "mobile"):
            scene.report(key)

    scene.site.clock_observer = refresh_shared_points
    return scene


def decision(body, expected, reason=None):
    assert body["decision"] == expected, body
    assert bool(body["permit_id"]) == (expected == "PASS"), body
    if reason:
        assert reason in body["blocking_reasons"], body


def show_result(label, response, trace, elapsed_ms, *, reason=None):
    return dict(case=label, trace=trace, elapsed_ms=elapsed_ms, decision=response["decision"],
                permit_id=response["permit_id"], blocking_reasons=response["blocking_reasons"], reason=reason,
                evidence=[condition for condition in response.get("conditions", [])
                          if (condition.get("source_id") == "WMS" or (reason and reason in (
                              condition.get("condition_key"), condition.get("reason_code"))))])


def warehouse_cases(client, warehouse):
    results = []
    warehouse.reset()
    task = "WO-STEEL-WMS-" + uuid4().hex[:12]
    body = dict(task_id=task, task_revision=1, process_version="steel-rail-v1", step_id="G-06", bay_id="BAY-07",
                span_code=SPAN, location_code=LOCATION, batch_id=steel_in.BATCH, expected_load_kg=2000, device_ids=[LEGACY_DEVICE],
                zone_state_signal=dict(signal_id="zone-" + uuid4().hex, zone_id=SCOPE["zone_id"], operation="ENABLE", requested_at=utc()))
    action = client.checked("PUT", f"/tasks/{task}", PSMS, body)[0]["action_instance_id"]
    other = task + "-other-location"
    other_location = "SIM-LOC-01-02"
    other_body = {**body, "task_id": other, "location_code": other_location,
                  "zone_state_signal": {**body["zone_state_signal"], "signal_id": "zone-" + uuid4().hex}}
    other_action = client.checked("PUT", f"/tasks/{other}", PSMS, other_body)[0]["action_instance_id"]
    session = uuid4().hex
    seq = count(1)

    def facts(clear, *, stopped=False):
        signals = [("door.open_limit", LEGACY_DOOR, True), ("zone.clear", LEGACY_FENCE, clear)]
        if stopped:
            signals.append(("bridge.stopped", LEGACY_DEVICE, True))
        events = [dict(event_id="fact-" + uuid4().hex, source_id=FACILITY, source_session_id=session, seq=next(seq),
                       object_id=obj, signal_key=signal, stream_id=signal, ts_event=utc(), quality_code="GOOD",
                       simulated=True, cached=False, value=value) for signal, obj, value in signals]
        recorded = client.checked("POST", "/facts/batch", FACILITY, {"events": events})[0]
        assert all(event["status"] == "ACCEPTED" for event in recorded["results"]), recorded

    def assess(label, expected, reason=None, clear=True, *, task_id=task, action_id=action, location=LOCATION):
        facts(clear)
        request = dict(request_id=uuid4().hex, task_id=task_id, task_revision=1, process_version="steel-rail-v1",
                       step_id="G-06", action_instance_id=action_id, requested_action="CROSS_DOOR", device_ids=[LEGACY_DEVICE],
                       route_or_door_ids=[LEGACY_DOOR], predecessor_receipt_ids=[], requested_time=utc())
        response, trace, elapsed = client.checked("POST", "/permit-requests", PSMS, request)
        decision(response, expected, reason)
        assert any(event["trace"] == trace and event["path"] == STEEL_PATH and event["query"]["task_id"] == task_id
                   and event["query"]["location_code"] == location
                   for event in warehouse.events), (trace, warehouse.events[-4:])
        results.append(show_result(label, response, trace, elapsed, reason=reason))
        return response, elapsed

    warehouse.transport[STEEL_PATH] = (200, 2.65, "headers")
    _, elapsed = assess("钢材查询延迟响应头", "UNKNOWN", "WMS_QUERY_TIMEOUT")
    assert 1900 <= elapsed < 2600, elapsed
    warehouse.transport[STEEL_PATH] = (503, 0, "headers")
    assess("钢材仓储端 503", "UNKNOWN", "WMS_HTTP_ERROR")
    warehouse.transport.clear()
    warehouse.override[STEEL_PATH] = {"bay_id": "OTHER-BAY"}
    assess("工单与货位映射错配", "HOLD", "WMS_LOCATION_OR_BATCH_MISMATCH")
    warehouse.override[STEEL_PATH] = {"remaining_bearing_kg": 1000}
    assess("钢材承载余量不足", "HOLD", "WMS_BEARING_LIMIT")
    warehouse.override[STEEL_PATH] = {"lock": None}
    assess("钢材锁定缺失", "HOLD", "WMS_STEEL_LOCK_INVALID")
    warehouse.override[STEEL_PATH] = dict(stock_revision=2, inventory_in_progress=True, isolation_active=True)
    assess("盘点整跨隔离", "HOLD", "WMS_SPAN_ISOLATED")
    warehouse.override[STEEL_PATH] = dict(stock_revision=9)
    assess("同跨另一货位版次递增仍受隔离", "HOLD", "WMS_SPAN_ISOLATED", task_id=other,
           action_id=other_action, location=other_location)
    warehouse.override[STEEL_PATH] = dict(stock_revision=2)
    assess("隔离标志解除但版本未递增", "HOLD", "WMS_SPAN_ISOLATION_RELEASE_PENDING")
    warehouse.override[STEEL_PATH] = dict(stock_revision=3)
    assess("仓储版次递增但人员未撤离", "HOLD", "WMS_SPAN_ISOLATION_RELEASE_PENDING", clear=False)
    issued, _ = assess("仓储解除且实测清场", "PASS")
    permit = issued["permit_id"]
    facts(False)
    revoked = client.checked("GET", f"/permits/{permit}", PSMS)[0]
    assert revoked["permit_state"] == "REVOKED" and "ZONE_OCCUPIED" in revoked["blocking_reasons"], revoked
    results[-1]["intrusion_after_issue"] = dict(permit_state=revoked["permit_state"], reasons=revoked["blocking_reasons"])
    sleep(0.025)
    facts(True, stopped=True)
    review, trace, _ = client.checked("POST", "/reconciliations", PSMS, dict(request_id=uuid4().hex, task_id=task,
                                    task_revision=1, action_instance_id=action, check_type="RESUME_CHECK",
                                    permit_id=permit, permit_revision=revoked["permit_revision"]))
    assert review["result"] == "READY_FOR_REAPPLY" and review["physical_outcome"] == "STOPPED", review
    results[-1]["recovery"] = {**review, "trace": trace}
    print("Steel WMS cases passed", flush=True)

    s = single_chain_scene(client, warehouse)

    def scene_assess(label, chain, name, expected, reason):
        result = chain.apply(name)
        decision(result, expected, reason)
        last = s.site.last
        results.append(show_result(label, result, last["trace"], last["elapsed_ms"], reason=reason))
        assert any(event["trace"] == last["trace"] and event["path"] == SILO_PATH for event in warehouse.events), last
        return last["elapsed_ms"]

    warehouse.transport[SILO_PATH] = (200, 2.65, "body")
    elapsed = scene_assess("筒仓查询延迟响应体", s.b, "LOCK_SILO", "UNKNOWN", "WMS_QUERY_TIMEOUT")
    assert 1900 <= elapsed < 2600, elapsed
    warehouse.transport.clear()
    s.b.tick(6)
    now = s.site.now_ms
    warehouse.override[SILO_PATH] = dict(level_ts_event=door.timestamp(now - 5001))
    scene_assess("料位超期 5001ms", s.b, "LOCK_SILO", "UNKNOWN", "WMS_LEVEL_STALE")
    warehouse.override[SILO_PATH] = dict(level_pct=100, available_capacity_kg=0)
    scene_assess("满仓及容量不足", s.b, "LOCK_SILO", "HOLD", "WMS_SILO_CAPACITY_INSUFFICIENT")
    warehouse.override[SILO_PATH] = dict(bottom_discharge_state="ACTIVE")
    scene_assess("同仓底部在发料", s.b, "LOCK_SILO", "HOLD", "WMS_SILO_DIRECTION_CONFLICT")
    warehouse.override[SILO_PATH] = dict(level_ts_event=door.timestamp(now - 5000))
    scene_assess("料位刚到 5000ms", s.b, "LOCK_SILO", "PASS", None)

    s = single_chain_scene(client, warehouse)
    s.c.prepare_meter_check()
    s.c.calibrate_meter()
    now = s.site.now_ms
    warehouse.override[SILO_PATH] = dict(weight_ts_event=door.timestamp(now - 1001))
    scene_assess("称重超期 1001ms", s.c, "VERIFY_METER", "UNKNOWN", "WMS_WEIGHT_STALE")
    warehouse.override[SILO_PATH] = dict(tare_ticket_id="WRONG-TARE")
    scene_assess("罐车皮重磅单错配", s.c, "VERIFY_METER", "HOLD", "WMS_WEIGHT_TICKET_MISMATCH")
    warehouse.override[SILO_PATH] = dict(vehicle_trip_id="WRONG-TRIP")
    scene_assess("罐车趟次错配", s.c, "VERIFY_METER", "UNKNOWN", "WMS_SCOPE_MISMATCH")
    warehouse.override[SILO_PATH] = dict(meter_valid=False)
    scene_assess("罐车计量仪表无效", s.c, "VERIFY_METER", "UNKNOWN", "WMS_WEIGHT_QUALITY_UNCERTAIN")
    warehouse.override[SILO_PATH] = dict(tare_quality_code="BAD")
    scene_assess("罐车皮重单据质量无效", s.c, "VERIFY_METER", "UNKNOWN", "WMS_WEIGHT_QUALITY_UNCERTAIN")
    warehouse.override[SILO_PATH] = dict(weight_ts_event=door.timestamp(now - 1000))
    scene_assess("称重刚到 1000ms", s.c, "VERIFY_METER", "PASS", None)
    print("Silo WMS cases passed", flush=True)
    return results


def run_chains(client, warehouse):
    s = scoped_scene(client, warehouse)
    before = client.calls
    result = s.run()
    station, chains = result["station"], result["processes"]
    assert sorted(station["verified_shared_gates"]) == [f"W-{i:02}" for i in range(1, 9)], station["verified_shared_gates"]
    assert not station["claims"] and not station["tripped_utilities"], station["claims"]
    expected = dict(G=8, T=10, B=15, C=13)
    for name, run in chains.items():
        gates = run.get("verified_gate_receipts")
        assert sorted(gates) == [f"{name}-{i:02}" for i in range(1, expected[name] + 1)], (name, gates)
        complete = {event["receipt_id"]: event for event in run["events"] if event["event"] == "COMPLETED"}
        assert set(gates.values()) <= set(complete), (name, gates)
        assert all(event["evidence"] for event in complete.values()), name
    result["http_exchanges"] = client.calls - before
    result["simulation_run"] = s.site.run
    print("Four work chains and W-01 through W-08 passed", flush=True)
    return result


def additional_chain_cases(client, warehouse):
    s = single_chain_scene(client, warehouse)
    g = s.g.run()
    assert len(g["verified_gate_receipts"]) == 8 and g["task_exit_verified"] and g["wms_posting"] == "STORED", g
    s = single_chain_scene(client, warehouse)
    t = s.t.run(overweight=True)
    assert "T-09" not in t["verified_gate_receipts"] and "T-10" not in t["verified_gate_receipts"], t
    assert "GROSS_SCALE" in t["truck_footprint"], t["truck_footprint"]
    s = single_chain_scene(client, warehouse)
    b = s.b.run()
    assert len(b["verified_gate_receipts"]) == 14 and "B-10" not in b["verified_gate_receipts"] and b["train_exit_verified"], b
    s = single_chain_scene(client, warehouse)
    c = s.c.run("weight_loss")
    assert "LIVE_WEIGHT_STALE_OVER_1S" in c["stop_reasons"] and c["work_position_locked"] and not c["physical_feeding"], c
    assert not c["site_exit_verified"] and not c["fill_authorized"], c
    s = single_chain_scene(client, warehouse)
    mismatch = s.c.run("reweigh_mismatch")
    assert "C-13" not in mismatch["verified_gate_receipts"] and "GROSS_SCALE" in mismatch["truck_footprint"], mismatch
    print("Normal intake and abnormal road/weight cases passed", flush=True)
    return dict(steel_rail_normal=g, steel_road_overweight=t, ash_rail_normal=b,
                ash_road_weight_loss=c, ash_road_reweigh_mismatch=mismatch)


def put_evidence(path, result):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".part")
    temporary.write_text(json.dumps(result, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    temporary.replace(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT / "backend/target/safety-gate-service.jar")
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--case", choices=("wms", "chains", "additional", "all"), default="all")
    args = parser.parse_args()
    if not os.environ.get("SCS_PSMS_SIM_DB_URL"):
        parser.error("Set the isolated test database environment before running acceptance")
    identities = ServiceIdentities()
    warehouse = Warehouse(identities)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    settings = dict(SCS_PSMS_SIM_JWT_SECRET=identities.secret, SCS_PSMS_SIM_CALLBACK_BASE_URL=warehouse.origin,
                    SCS_PSMS_SIM_CALLBACK_TOKEN=warehouse.psms_token, SCS_PSMS_SIM_WMS_BASE_URL=warehouse.origin,
                    SCS_PSMS_SIM_WMS_TOKEN=warehouse.token, SCS_PSMS_SIM_PYTHON=sys.executable,
                    SCS_PSMS_SIM_CHAIN_RUNNER=str(ROOT / "device-sim/door_interlock/work_chain_runner.py"),
                    SCS_PSMS_SIM_PORT=str(port))
    log = args.jar.parent / f"scs-acceptance-{args.case}-http.log"
    with log.open("wb") as output:
        process = Popen(["java", "-Xms64m", "-Xmx448m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=4", "-jar", str(args.jar),
                         "--spring.profiles.active=psms-simulation"], stdout=output, stderr=STDOUT, stdin=DEVNULL,
                        env={**os.environ, **settings})
        try:
            deadline = monotonic() + 70
            while monotonic() < deadline:
                if process.poll() is not None:
                    raise RuntimeError(f"SCS exited during startup. See {log}")
                try:
                    health = HTTPConnection("127.0.0.1", port, timeout=2)
                    health.request("GET", "/health/live")
                    response = health.getresponse()
                    response.read()
                    health.close()
                    if response.status == 200:
                        break
                except OSError:
                    pass
                sleep(0.25)
            else:
                raise RuntimeError(f"SCS startup timed out. See {log}")
            client = ScsHttp(port, identities)
            record = dict(recorded_at=utc(), scs_port=port, mock_port=warehouse.server.server_port)
            if args.case in {"wms", "all"}:
                record["wms_cases"] = warehouse_cases(client, warehouse)
                record["warehouse_queries"] = list(warehouse.events)
                put_evidence(args.evidence, record)
            if args.case in {"chains", "all"}:
                record["work_chains"] = run_chains(client, warehouse)
                record["warehouse_queries"] = list(warehouse.events)
                put_evidence(args.evidence, record)
            if args.case in {"chains", "additional", "all"}:
                record["additional_chain_cases"] = additional_chain_cases(client, warehouse)
            record["warehouse_queries"] = warehouse.events
            record["scs_http_exchanges"] = client.calls
            put_evidence(args.evidence, record)
        finally:
            process.terminate()
            process.wait(timeout=20)
            warehouse.close()


if __name__ == "__main__":
    main()
