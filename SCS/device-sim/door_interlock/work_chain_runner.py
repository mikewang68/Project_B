"""Run the local four-chain state machines for the SCS Java simulation profile."""

import json
from pathlib import Path
import sys

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import door_interlock_sim as door
from door_interlock import fly_ash_rail_scene as ash_rail
from door_interlock import fly_ash_road_scene as tanker
from door_interlock import steel_rail_sim as steel_rail
from door_interlock import steel_road_scene as steel_road
from door_interlock.shared_site_sim import SITE_API, SharedSite

SPAN = "SIM-SPAN-01"
LOCATION = "SIM-LOC-01-01"
SILO_CODES = {ash_rail.A: "SIM-SILO-01", ash_rail.B: "SIM-SILO-02"}
TRIP = "SIM-TRIP-01"
STEEL_INBOUND = {"CROSS_DOOR", "BRIDGE_ALIGN_BAY", "BRIDGE_LOWER"}
ASH_INBOUND = {"LOCK_SILO", "RECHECK_SETUP", "SET_DISTRIBUTOR", "TIP_FEED", "RESUME_FEED"}
ASH_LOADING = {"VERIFY_METER", "OPEN_VALVE", "START_FEED"}
MAX_RUNS = 12


def permit_action(sim, method, path, source, body):
    if method != "POST":
        return None
    if path == door.API + "/permit-requests":
        action = body.get("requested_action")
        definition = sim.actions.get(action) if isinstance(action, str) else None
        if (definition and source in (door.PSMS, definition.executor) and sim.task_registered
                and body.get("task_id") == sim.task_id and body.get("task_revision") == sim.task_revision
                and body.get("process_version") == sim.process_version and body.get("step_id") == definition.step_id
                and body.get("action_instance_id") == definition.instance_id
                and isinstance(body.get("request_id"), str) and (source, body["request_id"]) not in sim.requests):
            return action
    if path.startswith(door.API + "/permits/") and path.endswith("/start"):
        permit = sim.permits.get(path.split("/")[-2])
        if (permit and source == permit.executor and permit.state == "READY" and not permit.start_id
                and body.get("task_revision") == permit.task_revision and body.get("permit_revision") == permit.revision):
            return permit.action
    return None


def steel_context(sim, action):
    inbound = sim.chain == "G"
    if (inbound and action not in STEEL_INBOUND) or (not inbound and action != "BIND_PICK"):
        return None
    if inbound:
        area = sim._fresh(steel_rail.AREA_STATE)
        clear = area and area.value["bay_others_clear"] and area.value["bay_inspector_at"] == "OUTSIDE"
        binding = dict(batch_id=steel_rail.BATCH, bay_id=door.BAY, expected_load_kg=steel_rail.EXPECTED_KG)
    else:
        area = sim._fresh(steel_road.DOOR_AREA)
        clear = area and area.value["other_targets_clear"] and not door.in_door(area.value)
        binding = dict(batch_id=steel_road.BATCH)
    clearance = {"result": "PASS" if clear else "UNKNOWN"}
    if area:
        clearance["ts_event"] = door.timestamp(area.ts_ms)
    return dict(kind="STEEL", direction="INBOUND" if inbound else "OUTBOUND", span_code=SPAN,
                location_code=LOCATION, binding=binding, clearance=clearance)


def silo_context(sim, action):
    if sim.chain == "B":
        if action not in ASH_INBOUND:
            return None
        stock = sim._fresh(ash_rail.STOCK)
        binding = {"expected_load_kg": stock.value["expected_kg"]} if stock else {}
        return dict(kind="INBOUND", direction="INBOUND", silo_id=SILO_CODES[sim.silo], binding=binding)
    if action == "LOCK_LOADING":
        check = "OUTBOUND_BOOKING"
    elif action in ASH_LOADING:
        check = "LOADING"
    elif action == "MOVE_TO_EXIT_QUEUE":
        check = "REWEIGH"
    else:
        return None
    binding = dict(target_qty_kg=sim.plan.value["planned_kg"] if sim.plan else tanker.TARGET_KG)
    if sim.tare:
        binding.update(tare_ticket_id=sim.tare.value["ticket_id"], tare_weight_kg=sim.tare.value["kg"])
    if check == "REWEIGH" and sim.gross:
        binding.update(gross_ticket_id=sim.gross.value["ticket_id"], gross_weight_kg=sim.gross.value["kg"])
    elif check == "LOADING":
        measured = sim._fresh(tanker.WEIGHT)
        if measured and measured.value["live_net_kg"] >= 0:
            binding["measured_loaded_qty_kg"] = measured.value["live_net_kg"]
    return dict(kind=check, direction="OUTBOUND", silo_id=SILO_CODES[tanker.SILO], vehicle_id=tanker.TRUCK,
                vehicle_trip_id=TRIP, binding=binding)


def warehouse_context(sim, action):
    if action is None:
        return None
    context = steel_context(sim, action) if sim.chain in "GT" else silo_context(sim, action)
    if context:
        context.update(task_id=sim.task_id, now=door.timestamp(sim.now_ms))
    return context


def warehouse_condition(check, context):
    if not isinstance(check, dict):
        check = dict(condition_key="WMS_OBSERVATION_MISSING", result="UNKNOWN", required=True)
    check = {**check, "fresh_until_ms": None}
    if check["result"] != "PASS":
        check["condition_key"] = check.get("reason_code") or check["condition_key"]
    else:
        maximum_age = {"STEEL": 3000, "INBOUND": 5000, "OUTBOUND_BOOKING": 5000, "LOADING": 1000, "REWEIGH": 1000}
        check["fresh_until_ms"] = door.source_time_ms(check["ts_event"]) + maximum_age[context["kind"]]
    return check


def exchange(runs, command):
    run = command["run"]
    if run not in runs:
        if len(runs) >= MAX_RUNS:
            return {"status": 503, "body": {"reason_code": "SIMULATION_SESSION_LIMIT"}}
        runs[run] = SharedSite()
    site = runs[run]
    chain, method, path = (command[key] for key in ("chain", "method", "path"))
    body = {**command["body"], "site_id": door.SITE}
    if path == door.API + "/facts/batch" and type(body.get("events")) is list:
        if not all(isinstance(event, dict) for event in body["events"]):
            return {"status": 400, "body": {"reason_code": "INVALID_FACT_BATCH"}}
        body["events"] = [{**event, "site_id": door.SITE} for event in body["events"]]
    source = door.PSMS if command["source"] == "svc-psms-dev" else command["source"]
    if path == door.API + "/simulation/clock":
        ms = body.get("elapsed_ms")
        if method != "POST" or source != "svc-psms-facility-sim" or type(ms) is not int or not 0 <= ms <= 60_000:
            return {"status": 400, "body": {"reason_code": "INVALID_SIMULATION_CLOCK"}}
        site.advance(ms)
        return {"status": 200, "body": {"now_ms": site.now_ms}}
    if chain == "S":
        station_path = SITE_API + "/" + path.split("/", 6)[-1]
        status, result = site.request(method, station_path, source, body)
        return {"status": status, "body": result}
    sim = site.engines[chain]
    if method == "GET" and path == door.API + "/simulation/state":
        if source != door.PSMS:
            return {"status": 403, "body": {"reason_code": "SOURCE_OUT_OF_SCOPE"}}
        result = {"task_revision": sim.task_revision, "now_ms": sim.now_ms}
        if chain == "B":
            result.update(silo_id=sim.silo, rework_required=sim.rework_required)
        if chain == "C":
            result.update(reduction_due=sim.reduction_due, stop_reasons=sim.stop_reasons)
        return {"status": 200, "body": result}
    action = permit_action(sim, method, path, source, body)
    context = warehouse_context(sim, action)
    if command["operation"] == "prepare":
        return {"warehouse": context}
    if context:
        sim.warehouse_check = (action, warehouse_condition(command.get("warehouse_check"), context))
    try:
        status, result = sim.request(method, path, source, body)
        return {"status": status, "body": result}
    finally:
        sim.warehouse_check = None


def main():
    runs = {}
    for line in sys.stdin.buffer:
        command = json.loads(line)
        result = exchange(runs, command)
        sys.stdout.buffer.write(json.dumps(result, ensure_ascii=False, allow_nan=False).encode("utf-8") + b"\n")
        sys.stdout.buffer.flush()


if __name__ == "__main__":
    main()
