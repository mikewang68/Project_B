"""G-01–G-08 steel railway intake on the in-process safety contract."""
from __future__ import annotations

from dataclasses import dataclass

from . import door_interlock_sim as door

PROCESS_VERSION = "steel-rail-intake-v1"
TRAIN = "sim-train-01"
WAGON = "sim-wagon-01"
BATCH = "sim-steel-batch-01"
GANTRY = "sim-gantry-crane-01"
GANTRY_TOOL = "sim-gantry-steel-tool-01"
RAIL_SEGMENT = "sim-steel-rail-work-01"
GANTRY_ROUTE = "sim-wagon-to-transfer-01"
BRIDGE_ROUTE = "sim-transfer-to-bay-03"
SHUNT_ROUTE = "sim-shunt-exit-01"
CROSSING = "sim-rail-crossing-01"
WORK_AREA = "sim-steel-work-area-01"
BOOKING = "sim-wms-booking-01"
TAG = "sim-rfid-bundle-01"
AUTHORITY = "sim-shunt-authority-01"
PLAN_VERSION = 1
STEEL_SPEC = "HRB400E-25"
BUNDLE_COUNT = 1
EXPECTED_KG = 2_000
EMPTY_KG = 20
LOAD_TOLERANCE_KG = 100
STABLE_LOAD_SPREAD_KG = 50
HEARTBEAT_MS = 1_000

WMS = "sim-wms"
RAIL = "sim-rail-control"
GANTRY_CONTROL = "sim-gantry-control"
HEALTH = "sim-equipment-health"
CREW = "sim-crew-supervisor"
INSPECTION = "sim-inspection-service"
GANTRY_OPERATOR = "sim-gantry-operator-01"
BRIDGE_OPERATOR = "sim-bridge-operator-01"
SIGNALER = "sim-signaler-01"
BAY_INSPECTOR = "sim-bay-inspector-01"
WAGON_INSPECTOR = "sim-wagon-inspector-01"

WMS_STATE = "wms.intake"
RAIL_STATE = "rail.state"
GANTRY_STATE = "gantry.state"
BRIDGE_STATE = "crane.state"
HEALTH_STATE = "equipment.health"
AREA_STATE = "work.area"
CREW_STATE = "crew.state"
CARGO_STATE = "cargo.position"
STEEL_RECORD = "inspection.steel"
WAGON_RECORD = "inspection.wagon"

SIGNALS = {
    **door.SIGNALS,
    WMS_STATE: (WMS, BATCH, 3_000),
    RAIL_STATE: (RAIL, TRAIN, 3_000),
    GANTRY_STATE: (GANTRY_CONTROL, GANTRY, 3_000),
    HEALTH_STATE: (HEALTH, WORK_AREA, 3_000),
    AREA_STATE: (door.AREA_SENSOR, WORK_AREA, 2_000),
    CREW_STATE: (CREW, WORK_AREA, 3_000),
    CARGO_STATE: (door.AREA_SENSOR, door.LOAD, 2_000),
    STEEL_RECORD: (INSPECTION, door.LOAD, 3_000),
    WAGON_RECORD: (INSPECTION, WAGON, 3_000),
}


def action_definition(step, name, executor, predecessors):
    instance = f"{step}-lift-01-{name.lower().replace('_', '-')}"
    return door.Action(step, door.ACTION_INSTANCE.get(name, instance), executor, predecessors)


# Every dependency points to a verified action receipt for this task and lift.
ACTIONS = {
    name: action_definition(step, name, executor, predecessors)
    for step, name, executor, predecessors in (
        ("G-01", "LOCK_INTAKE", WMS, ()),
        ("G-02", "CONFIRM_RAIL_READY", RAIL, ("LOCK_INTAKE",)),
        ("G-03", "GANTRY_GRIP", GANTRY_CONTROL, ("CONFIRM_RAIL_READY",)),
        ("G-03", "GANTRY_PRELOAD", GANTRY_CONTROL, ("GANTRY_GRIP",)),
        ("G-03", "GANTRY_RAISE", GANTRY_CONTROL, ("GANTRY_PRELOAD",)),
        ("G-04", "GANTRY_TRAVEL", GANTRY_CONTROL, ("GANTRY_RAISE",)),
        ("G-04", "GANTRY_LOWER", GANTRY_CONTROL, ("GANTRY_TRAVEL",)),
        ("G-04", "GANTRY_RELEASE", GANTRY_CONTROL, ("GANTRY_LOWER",)),
        ("G-04", "GANTRY_RETREAT", GANTRY_CONTROL, ("GANTRY_RELEASE",)),
        ("G-05", "PICK_UP", door.CRANE_CONTROL, ("GANTRY_RETREAT",)),
        ("G-05", "BRIDGE_PRELOAD", door.CRANE_CONTROL, ("PICK_UP",)),
        ("G-06", "RAISE", door.CRANE_CONTROL, ("BRIDGE_PRELOAD",)),
        ("G-06", "BRIDGE_APPROACH", door.CRANE_CONTROL, ("RAISE",)),
        ("G-06", "OPEN_DOOR", door.FACILITY, ("BRIDGE_APPROACH",)),
        ("G-06", "CROSS_DOOR", door.CRANE_CONTROL, ("PICK_UP", "RAISE", "BRIDGE_APPROACH", "OPEN_DOOR")),
        ("G-06", "BRIDGE_ALIGN_BAY", door.CRANE_CONTROL, ("CROSS_DOOR",)),
        ("G-06", "BRIDGE_LOWER", door.CRANE_CONTROL, ("BRIDGE_ALIGN_BAY",)),
        ("G-06", "BRIDGE_RELEASE", door.CRANE_CONTROL, ("BRIDGE_LOWER",)),
        ("G-06", "BRIDGE_RETREAT", door.CRANE_CONTROL, ("BRIDGE_RELEASE",)),
        ("G-06", "CLOSE_DOOR", door.FACILITY, ()),
        ("G-07", "ENTER_BAY_INSPECTION", INSPECTION, ("BRIDGE_RETREAT",)),
        ("G-07", "BIND_STEEL_TAG", INSPECTION, ("ENTER_BAY_INSPECTION",)),
        ("G-07", "VERIFY_STEEL", INSPECTION, ("BIND_STEEL_TAG",)),
        ("G-07", "EXIT_BAY_INSPECTION", INSPECTION, ("VERIFY_STEEL",)),
        ("G-07", "POST_WMS_INTAKE", WMS, ("VERIFY_STEEL", "EXIT_BAY_INSPECTION")),
        ("W-03", "QUARANTINE_STEEL", WMS, ("VERIFY_STEEL", "EXIT_BAY_INSPECTION")),
        ("G-08", "ENTER_WAGON_INSPECTION", INSPECTION, ("POST_WMS_INTAKE",)),
        ("G-08", "CHECK_WAGON", INSPECTION, ("ENTER_WAGON_INSPECTION",)),
        ("G-08", "EXIT_WAGON_INSPECTION", INSPECTION, ("CHECK_WAGON",)),
        ("G-08", "SHUNT_TRAIN", RAIL, ("EXIT_WAGON_INSPECTION",)),
    )
}
GANTRY_ACTIONS = {name for name in ACTIONS if name.startswith("GANTRY_")}
BRIDGE_ACTIONS = {name for name, action in ACTIONS.items() if action.executor == door.CRANE_CONTROL}
BAY_VISIT = {"ENTER_BAY_INSPECTION", "BIND_STEEL_TAG", "VERIFY_STEEL", "EXIT_BAY_INSPECTION"}
WAGON_VISIT = {"ENTER_WAGON_INSPECTION", "CHECK_WAGON", "EXIT_WAGON_INSPECTION"}
POSTINGS = {"POST_WMS_INTAKE": "STORED", "QUARANTINE_STEEL": "QUARANTINED"}
BRIDGE_CARRY = {"BRIDGE_APPROACH", "OPEN_DOOR", "CROSS_DOOR", "BRIDGE_ALIGN_BAY"}
INSIDE_DOOR = {"BRIDGE_ALIGN_BAY", "BRIDGE_LOWER", "BRIDGE_RELEASE", "BRIDGE_RETREAT"}
TRANSFER_INBOUND = {"LOCK_INTAKE", "CONFIRM_RAIL_READY", "GANTRY_GRIP", "GANTRY_PRELOAD", "GANTRY_RAISE", "GANTRY_TRAVEL"}


def action_scope(action: str) -> dict:
    definition = ACTIONS[action]
    device_ids, tool_ids, people = [], [], []
    if action in GANTRY_ACTIONS or action == "CONFIRM_RAIL_READY":
        source, target, routes = RAIL_SEGMENT, door.TRANSFER, [GANTRY_ROUTE]
        device_ids, tool_ids = [GANTRY], [GANTRY_TOOL]
        people = [(GANTRY_OPERATOR, "CRANE_OPERATOR"), (SIGNALER, "SIGNALER")]
    elif action in BRIDGE_ACTIONS or action in door.DOOR_ACTIONS:
        source, target, routes = door.TRANSFER, door.BAY, [BRIDGE_ROUTE, door.DOOR]
        if definition.executor == door.FACILITY:
            device_ids = [door.DOOR]
        else:
            device_ids, tool_ids = [door.CRANE], [door.TOOL]
            people = [(BRIDGE_OPERATOR, "CRANE_OPERATOR")]
    elif definition.step_id == "G-08":
        source, target = RAIL_SEGMENT, SHUNT_ROUTE if action == "SHUNT_TRAIN" else RAIL_SEGMENT
        routes = [SHUNT_ROUTE, CROSSING] if action == "SHUNT_TRAIN" else [RAIL_SEGMENT]
        if action in WAGON_VISIT:
            people = [(WAGON_INSPECTOR, "WAGON_INSPECTOR")]
    else:
        source, target, routes = (RAIL_SEGMENT if action == "LOCK_INTAKE" else door.BAY), door.BAY, []
        if action in BAY_VISIT:
            people = [(BAY_INSPECTOR, "BAY_INSPECTOR")]
    return {
        "source_zone_id": source, "target_zone_id": target, "route_or_door_ids": routes,
        "device_ids": device_ids, "tool_ids": tool_ids, "vehicle_or_material_ids": [TRAIN, WAGON, BATCH, door.LOAD],
        "personnel_and_roles": [{"person_id": person, "role": role} for person, role in people],
    }


HOIST_SWITCHES = ("ready", "stopped", "local_protection_ok", "load_valid", "grip_locked", "grip_released",
                  "preload_allowed", "preload_engaged", "movement_inhibited", "rail_fouled")
FRAME_FIELDS = {
    WMS_STATE: (("bay_available", "inventory_clear", "maintenance_clear", "available_for_picking"),
                ("train_id", "wagon_id", "batch_id", "material_id", "bay_id", "booking_id", "posting_id", "inspection_id"),
                ("expected_kg", "free_kg", "bearing_limit_kg")),
    RAIL_STATE: (("in_segment", "tail_outside", "braked", "aligned", "protected", "route_locked", "shunt_coupled"),
                 ("wagon_id", "segment_id", "authority_id", "route_id"), ("speed_kmh",)),
    GANTRY_STATE: (HOIST_SWITCHES, ("tool_id",), ("load_kg", "limit_kg", "height_m", "clearance_m")),
    BRIDGE_STATE: (HOIST_SWITCHES, ("tool_id",), ("load_kg", "limit_kg", "height_m", "clearance_m")),
    HEALTH_STATE: (("gantry_unrestricted", "bridge_unrestricted"), (), ()),
    AREA_STATE: (("rail_others_clear", "gantry_route_clear", "transfer_support_ready", "transfer_others_clear",
                  "bridge_route_clear", "bay_others_clear", "bay_isolated", "rail_segment_clear",
                  "road_crossing_clear", "shunt_route_clear"), (), ()),
    CREW_STATE: (("gantry_authorized", "gantry_safe_station", "bridge_authorized", "bridge_safe_station",
                  "bay_authorized", "wagon_authorized", "monitor_ready", "ppe_ok"),
                 ("gantry_operator", "bridge_operator", "signaler", "bay_inspector", "wagon_inspector"), ()),
    CARGO_STATE: (("supported", "stable"), ("batch_id",), ()),
    STEEL_RECORD: (("appearance_ok",), ("person_id", "tag_id", "record_id", "spec", "batch_id", "bay_id"), ()),
    WAGON_RECORD: (("floor_clear", "gear_clear", "wagon_fit"), ("wagon_id", "person_id", "record_id"), ()),
}


def valid_frame(signal: str, value: dict) -> bool:
    if signal in door.SIGNALS and not door.valid_frame(signal, value):
        return False
    if signal not in FRAME_FIELDS:
        return True
    switches, identifiers, measures = FRAME_FIELDS[signal]
    if not (all(type(value.get(key)) is bool for key in switches)
            and all(isinstance(value.get(key), str) for key in identifiers)
            and all(door.number(value.get(key)) and value[key] >= 0 for key in measures)):
        return False
    if signal == WMS_STATE:
        return type(value.get("plan_version")) is int and value.get("posting") in ("PENDING", *POSTINGS.values())
    if signal == RAIL_STATE:
        return not (value["in_segment"] and value["tail_outside"])
    if signal in {GANTRY_STATE, BRIDGE_STATE}:
        places = ("WAGON", "TRANSIT", "TRANSFER", "PARK") if signal == GANTRY_STATE else (
            "TRANSFER", "APPROACH", "TRANSIT", "WAREHOUSE", "BAY", "PARK")
        return value.get("place") in places and not (value["grip_locked"] and value["grip_released"])
    if signal == AREA_STATE:
        return (value.get("bay_inspector_at") in ("OUTSIDE", "BAY", "OTHER")
                and value.get("wagon_inspector_at") in ("OUTSIDE", "WAGON", "OTHER"))
    if signal == CARGO_STATE:
        return value.get("place") in ("WAGON", "GANTRY", "TRANSFER", "BRIDGE", "BAY")
    if signal == STEEL_RECORD:
        return type(value.get("count")) is int and value["count"] >= 0
    return True


def wms_matches(value: dict) -> bool:
    return (value["train_id"], value["wagon_id"], value["batch_id"], value["material_id"], value["bay_id"],
            value["plan_version"], value["expected_kg"]) == (TRAIN, WAGON, BATCH, door.LOAD, door.BAY,
                                                             PLAN_VERSION, EXPECTED_KG)


def train_matches(value: dict) -> bool:
    return value["wagon_id"] == WAGON and value["segment_id"] == RAIL_SEGMENT


def train_stopped(value: dict) -> bool:
    return train_matches(value) and value["in_segment"] and value["aligned"] and value["braked"] and value["speed_kmh"] == 0


def cargo_at(value: dict, place: str, supported: bool = True) -> bool:
    return (value["batch_id"] == BATCH and value["place"] == place and value["supported"] is supported
            and (value["stable"] or not supported))


def load_within_limit(value: dict) -> bool:
    return value["load_valid"] and value["load_kg"] < value["limit_kg"] and EXPECTED_KG < value["limit_kg"]


def has_load(value: dict) -> bool:
    return value["grip_locked"] and load_within_limit(value) and abs(value["load_kg"] - EXPECTED_KG) <= LOAD_TOLERANCE_KG


def empty(value: dict) -> bool:
    return value["load_valid"] and value["load_kg"] <= EMPTY_KG


def hoist_clear(value: dict, distance: float) -> bool:
    return (value["place"] == "PARK" and value["stopped"] and value["grip_released"] and empty(value)
            and not value["rail_fouled"] and value["clearance_m"] >= distance)


def gantry_clear(value: dict) -> bool:
    return hoist_clear(value, 2.0)


def bridge_secured(value: dict) -> bool:
    return hoist_clear(value, 3.0) and value["movement_inhibited"]


def travel_height(value: dict, bridge: bool) -> bool:
    return 1.0 <= value["height_m"] <= 1.5 if bridge else 2.0 <= value["height_m"] <= 2.5


def steel_matches(value: dict) -> bool:
    return (value["appearance_ok"] and (value["count"], value["spec"], value["batch_id"], value["bay_id"])
            == (BUNDLE_COUNT, STEEL_SPEC, BATCH, door.BAY))


@dataclass(frozen=True)
class Window:
    first: door.Fact
    latest: door.Fact
    low: float
    high: float


TRAIN_WINDOW = "TRAIN_STANDSTILL_10_SECONDS"
GANTRY_WINDOW = "GANTRY_LOAD_STABLE_3_SECONDS"
BRIDGE_WINDOW = "BRIDGE_LOAD_STABLE_3_SECONDS"
HANDOFF_WINDOW = "HANDOFF_STABLE_5_SECONDS"
WINDOWS = {
    TRAIN_WINDOW: (RAIL_STATE, 10_000),
    GANTRY_WINDOW: (GANTRY_STATE, 3_000),
    BRIDGE_WINDOW: (BRIDGE_STATE, 3_000),
    HANDOFF_WINDOW: (CARGO_STATE, 5_000),
}


class SteelRailSimulation(door.DoorInterlockSimulation):
    """One synthetic train, wagon, batch, lift and assigned warehouse bay."""

    process_version = PROCESS_VERSION
    signals = SIGNALS
    actions = ACTIONS
    _valid_frame = staticmethod(valid_frame)

    def __init__(self):
        super().__init__()
        self.windows: dict[str, Window] = {}
        self.owners: dict[str, str] = {}
        self.transfer_occupant: str | None = None
        self.steel_check: door.Fact | None = None
        self.wagon_check: door.Fact | None = None

    def _validate_action_scope(self, action: str, body: dict) -> None:
        if any(body[key] != expected for key, expected in action_scope(action).items()):
            raise door.ContractError(409, "RAIL_ACTION_SCOPE_MISMATCH")

    def _predecessors_complete(self, action: str, predecessors: list[str]) -> bool:
        if action == "ENTER_WAGON_INSPECTION" and len(predecessors) == 1:
            prior = self.receipts.get(predecessors[0])
            return prior is not None and prior.action in POSTINGS
        return super()._predecessors_complete(action, predecessors)

    @staticmethod
    def _resources(action: str) -> tuple[str, ...]:
        if action in GANTRY_ACTIONS or action == "CONFIRM_RAIL_READY":
            return GANTRY, RAIL_SEGMENT
        if action in BRIDGE_ACTIONS or action in BAY_VISIT or action == "OPEN_DOOR":
            return door.CRANE, door.BAY
        if ACTIONS[action].step_id == "G-08":
            return RAIL_SEGMENT,
        if action in POSTINGS or action == "LOCK_INTAKE":
            return door.BAY,
        return ()

    def _reserve_resources(self, permit: door.Permit) -> None:
        super()._reserve_resources(permit)
        resources = self._resources(permit.action)
        for resource in resources:
            self.owners[resource] = permit.permit_id
        if resources:
            self._record("RESOURCES_RESERVED", permit_id=permit.permit_id, resources=list(resources))

    def _release_resources(self, permit: door.Permit) -> None:
        super()._release_resources(permit)
        resources = [key for key in self._resources(permit.action) if self.owners.get(key) == permit.permit_id]
        for resource in resources:
            del self.owners[resource]
        if resources:
            self._record("RESOURCES_RELEASED", permit_id=permit.permit_id, resources=resources)

    def _observe_fact(self, signal, previous, current, restarted) -> None:
        gap = restarted or (previous is not None and (
            current.seq != previous.seq + 1 or current.ts_ms - previous.ts_ms > HEARTBEAT_MS
        ))
        super()._observe_fact(signal, previous, current, gap)
        fact = self._fresh(signal)
        if signal == RAIL_STATE:
            self._sample(TRAIN_WINDOW, fact if fact and train_stopped(fact.value) else None, gap)
        if signal in (GANTRY_STATE, BRIDGE_STATE):
            key = GANTRY_WINDOW if signal == GANTRY_STATE else BRIDGE_WINDOW
            valid_preload = fact and fact.value["stopped"] and fact.value["preload_engaged"] and has_load(fact.value)
            self._sample(key, fact if valid_preload else None, gap,
                         load=fact.value["load_kg"] if valid_preload else 0)
        if signal == CARGO_STATE and fact and fact.value["place"] == "TRANSFER" and fact.value["batch_id"] == BATCH:
            if self.transfer_occupant is None:
                self.transfer_occupant = BATCH
                self._record("TRANSFER_OCCUPIED", batch_id=BATCH, evidence=fact.event_id)
        if signal in (GANTRY_STATE, CARGO_STATE):
            cargo, gantry = self._fresh(CARGO_STATE), self._fresh(GANTRY_STATE)
            safe = cargo and gantry and cargo_at(cargo.value, "TRANSFER") and gantry_clear(gantry.value)
            if gap or not safe:
                self.windows.pop(HANDOFF_WINDOW, None)
            if signal == CARGO_STATE and safe:
                together = 0 <= cargo.ts_ms - gantry.ts_ms <= HEARTBEAT_MS
                self._sample(HANDOFF_WINDOW, cargo if together else None, gap)

    def _sample(self, key, fact: door.Fact | None, reset: bool, load: float = 0) -> None:
        if fact is None:
            self.windows.pop(key, None)
            return
        prior = self.windows.get(key)
        if not reset and prior and fact.ts_ms - prior.latest.ts_ms <= HEARTBEAT_MS:
            low, high = min(prior.low, load), max(prior.high, load)
            if high - low <= STABLE_LOAD_SPREAD_KG:
                self.windows[key] = Window(prior.first, fact, low, high)
                return
        self.windows[key] = Window(fact, fact, load, load)

    def _window_condition(self, key, since_ms=0) -> dict:
        signal, duration = WINDOWS[key]
        fact = self._fresh(signal)
        window = self.windows.get(key)
        if not fact or self.now_ms - fact.ts_ms > HEARTBEAT_MS:
            return self._condition(key, None, fact)
        deadline = fact.ts_ms + HEARTBEAT_MS
        if key == HANDOFF_WINDOW:
            gantry = self._fresh(GANTRY_STATE)
            if not gantry or self.now_ms - gantry.ts_ms > HEARTBEAT_MS:
                return self._condition(key, None, fact)
            deadline = min(deadline, gantry.ts_ms + HEARTBEAT_MS)
        elapsed = max(0, fact.ts_ms - max(window.first.ts_ms, since_ms)) if window else 0
        result = self._condition(key, elapsed >= duration, fact)
        result.update(window_start_ref=window.first.event_id if window else None, elapsed_ms=elapsed,
                      fresh_until_ms=deadline)
        return result

    def _guard(self, signal, key, predicate) -> dict:
        fact = self._fresh(signal)
        return self._condition(key, bool(predicate(fact.value)) if fact else None, fact)

    def _conditions(self, action: str, permit: door.Permit | None = None) -> list[dict]:
        checks = super()._conditions(action, permit) if action in door.ACTION_INSTANCE else []
        running = permit is not None and permit.state == "IN_PROGRESS"

        def check(signal, key, predicate):
            checks.append(self._guard(signal, key, predicate))

        for resource in self._resources(action):
            owner = self.owners.get(resource)
            available = owner is None or (permit is not None and owner == permit.permit_id)
            checks.append({**self._condition("WORK_RESOURCE_AVAILABLE", available), "resource_id": resource})

        if action == "CLOSE_DOOR":
            return checks
        check(WMS_STATE, "WMS_TASK_AND_VERSION_MATCH", wms_matches)
        if action == "LOCK_INTAKE":
            check(WMS_STATE, "WMS_BOOKING_AVAILABLE", lambda v: v["booking_id"] in (("", BOOKING) if running else ("",)))
            check(RAIL_STATE, "WAGON_AT_ASSIGNED_WORK_SEGMENT", lambda v: train_matches(v) and v["in_segment"])
            check(CARGO_STATE, "CARGO_ON_ASSIGNED_WAGON", lambda v: cargo_at(v, "WAGON"))
        else:
            check(WMS_STATE, "WMS_BOOKING_MATCH", lambda v: v["booking_id"] == BOOKING)

        if ACTIONS[action].step_id in {"G-01", "G-02", "G-03", "G-04", "G-05", "G-06"}:
            check(WMS_STATE, "BAY_CAPACITY_AND_BEARING", lambda v: min(v["free_kg"], v["bearing_limit_kg"]) >= EXPECTED_KG)
            check(WMS_STATE, "BAY_AVAILABLE_WITHOUT_CONFLICT", lambda v: v["bay_available"] and v["inventory_clear"] and v["maintenance_clear"])
            check(WMS_STATE, "STEEL_PENDING_INTAKE", lambda v: v["posting"] == "PENDING" and not v["available_for_picking"])
        if action in {"LOCK_INTAKE", "CONFIRM_RAIL_READY", "PICK_UP", "BRIDGE_PRELOAD"} | GANTRY_ACTIONS:
            check(AREA_STATE, "TRANSFER_SUPPORT_READY", lambda v: v["transfer_support_ready"] and v["transfer_others_clear"])
        if action in TRANSFER_INBOUND or (action == "GANTRY_LOWER" and not running):
            checks.append(self._condition("TRANSFER_UNOCCUPIED", self.transfer_occupant is None))
        if action == "CONFIRM_RAIL_READY" or action in GANTRY_ACTIONS:
            checks.extend(self._rail_work_guards())
            check(AREA_STATE, "GANTRY_ROUTE_AND_CREW_CLEAR", lambda v: v["gantry_route_clear"] and v["wagon_inspector_at"] == "OUTSIDE")
            check(CREW_STATE, "GANTRY_CREW_AT_SAFE_STATIONS", lambda v: v["gantry_operator"] == GANTRY_OPERATOR
                  and v["signaler"] == SIGNALER and v["gantry_authorized"] and v["gantry_safe_station"] and v["ppe_ok"])
            check(HEALTH_STATE, "GANTRY_HEALTH_CLEAR", lambda v: v["gantry_unrestricted"])
            checks.extend(self._hoist_guards(action, running, bridge=False))
        if action in BRIDGE_ACTIONS or action == "OPEN_DOOR":
            check(AREA_STATE, "BRIDGE_ROUTE_AND_BAY_CLEAR", lambda v: v["bridge_route_clear"] and v["bay_others_clear"] and v["bay_inspector_at"] == "OUTSIDE")
            check(HEALTH_STATE, "BRIDGE_HEALTH_CLEAR", lambda v: v["bridge_unrestricted"])
            check(CREW_STATE, "BRIDGE_OPERATOR_AT_SAFE_STATION", lambda v: v["bridge_operator"] == BRIDGE_OPERATOR
                  and v["bridge_authorized"] and v["bridge_safe_station"] and v["ppe_ok"])
            check("zone.occupancy", "BAY_ROUTE_AVAILABLE", lambda v: v["target_bay_available"] and v["other_targets_clear"])
            checks.extend(self._hoist_guards(action, running, bridge=True))
        if action in ("PICK_UP", "BRIDGE_PRELOAD", "RAISE"):
            check(GANTRY_STATE, "GANTRY_CLEAR_OF_HANDOFF", gantry_clear)
            check("door.state", "BOUND_DOOR_SERVICEABLE", lambda v: v["available"] and v["power_ok"] and v["anti_pinch"] and not v["moving"])
            if action != "RAISE" or not running:
                checks.append(self._condition("HANDOFF_OCCUPIED_BY_BATCH", self.transfer_occupant == BATCH))
                checks.append(self._window_condition(HANDOFF_WINDOW))
        if action in INSIDE_DOOR or action in BAY_VISIT or action in POSTINGS:
            check("zone.occupancy", "FULLY_BEYOND_DOOR", door.fully_exited)
        if action in BAY_VISIT or action in POSTINGS:
            check(BRIDGE_STATE, "BRIDGE_STOPPED_INHIBITED_AND_CLEAR_3M", bridge_secured)
            check(CARGO_STATE, "STEEL_STABLE_IN_ASSIGNED_BAY", lambda v: cargo_at(v, "BAY"))
        if action in BAY_VISIT:
            check(WMS_STATE, "STEEL_PENDING_INTAKE", lambda v: v["posting"] == "PENDING" and not v["available_for_picking"])
            checks.extend(self._inspection_guards(action, running, wagon=False))
        if action in POSTINGS:
            checks.extend(self._posting_guards(action, running))
        if ACTIONS[action].step_id == "G-08":
            check(GANTRY_STATE, "GANTRY_OUT_OF_RAIL_ENVELOPE", lambda v: gantry_clear(v) and v["movement_inhibited"])
            check(BRIDGE_STATE, "BRIDGE_OUT_OF_RAIL_ENVELOPE", bridge_secured)
            check(CARGO_STATE, "LIFT_UNLOADED_IN_ASSIGNED_BAY", lambda v: cargo_at(v, "BAY"))
            check(WMS_STATE, "LIFT_DISPOSITION_CONFIRMED", self._posted_as_verified)
            check(AREA_STATE, "QUARANTINE_MAINTAINED", lambda v: self.steel_check is not None
                  and (steel_matches(self.steel_check.value) or v["bay_isolated"]))
            check(AREA_STATE, "BAY_INSPECTOR_OUTSIDE", lambda v: v["bay_inspector_at"] == "OUTSIDE")
        if action in WAGON_VISIT:
            checks.extend(self._rail_work_guards())
            checks.extend(self._inspection_guards(action, running, wagon=True))
        if action == "SHUNT_TRAIN":
            checks.extend(self._shunt_guards(running))
        return checks

    def _rail_work_guards(self) -> list[dict]:
        return [
            self._guard(RAIL_STATE, "WAGON_SECURED_AND_PROTECTED", lambda v: train_stopped(v) and v["protected"]),
            self._window_condition(TRAIN_WINDOW),
            self._guard(AREA_STATE, "RAIL_WORK_AREA_CLEAR", lambda v: v["rail_others_clear"] and not v["rail_segment_clear"]),
        ]

    def _hoist_guards(self, action: str, running: bool, *, bridge: bool) -> list[dict]:
        signal = BRIDGE_STATE if bridge else GANTRY_STATE
        tool = door.TOOL if bridge else GANTRY_TOOL
        pick, preload, raise_action, lower, release, retreat = (
            ("PICK_UP", "BRIDGE_PRELOAD", "RAISE", "BRIDGE_LOWER", "BRIDGE_RELEASE", "BRIDGE_RETREAT") if bridge else
            ("GANTRY_GRIP", "GANTRY_PRELOAD", "GANTRY_RAISE", "GANTRY_LOWER", "GANTRY_RELEASE", "GANTRY_RETREAT")
        )
        pickup_place, destination = ("TRANSFER", "BAY") if bridge else ("WAGON", "TRANSFER")
        airborne_place = "BRIDGE" if bridge else "GANTRY"
        carry = BRIDGE_CARRY if bridge else {"GANTRY_TRAVEL"}
        checks = []

        def check(key, predicate, stream=signal):
            checks.append(self._guard(stream, key, predicate))

        check("HOIST_AND_TOOL_READY", lambda v: v["ready"] and v["local_protection_ok"] and v["tool_id"] == tool)
        check("HOIST_LOAD_WITHIN_LIMIT", load_within_limit)
        check("HOIST_HEIGHT_ENVELOPE", lambda v: v["height_m"] <= (1.5 if bridge else 2.5))
        if action != retreat or not running:
            check("HOIST_MOVEMENT_ENABLED", lambda v: not v["movement_inhibited"])
        if not running:
            initial_place = {
                lower: destination, release: destination, retreat: destination,
                "OPEN_DOOR": "APPROACH", "CROSS_DOOR": "APPROACH", "BRIDGE_ALIGN_BAY": "WAREHOUSE",
            }.get(action, pickup_place)
            check("HOIST_AT_AUTHORIZED_START_POSITION", lambda v: v["stopped"] and v["place"] == initial_place)
        if action in {"CONFIRM_RAIL_READY", pick} and not running:
            check("HOIST_OPEN_AND_EMPTY", lambda v: v["grip_released"] and empty(v))
        if action in {"CONFIRM_RAIL_READY", pick, preload, raise_action}:
            check("CARGO_AT_PICKUP", lambda v: cargo_at(v, pickup_place)
                  or (action == raise_action and running and cargo_at(v, airborne_place, False)), CARGO_STATE)
        if action == preload:
            check("APPROVED_PRELOAD_AND_GRIP_LOCKED", lambda v: v["preload_allowed"] and v["grip_locked"])
            if not running:
                check("PRELOAD_NOT_YET_ENGAGED", lambda v: not v["preload_engaged"])
        if action == raise_action and not running:
            checks.append(self._window_condition(BRIDGE_WINDOW if bridge else GANTRY_WINDOW))
        cargo = self._fresh(CARGO_STATE)
        lowering_onto_support = action == lower and running and cargo and cargo_at(cargo.value, destination)
        if action == raise_action or action in carry or (action == lower and not lowering_onto_support):
            check("GRIP_AND_CARRYING_LOAD_VALID", has_load)
        if action in carry or (action == lower and not running):
            check("LOAD_AT_TRAVEL_HEIGHT", lambda v: travel_height(v, bridge))
        if action in carry or action == lower:
            check("CARGO_ON_AUTHORIZED_HOIST", lambda v: cargo_at(v, airborne_place, False)
                  or (action == lower and running and cargo_at(v, destination)), CARGO_STATE)
        if action == "OPEN_DOOR":
            check("BRIDGE_HOLDING_AT_DOOR_APPROACH", lambda v: v["place"] == "APPROACH" and v["stopped"])
        if action == lower:
            check("GRIP_REMAINS_LOCKED_WHILE_LOWERING", lambda v: v["grip_locked"])
        if action in {release, retreat}:
            check("CARGO_SUPPORTED_FOR_RELEASE", lambda v: cargo_at(v, destination), CARGO_STATE)
            check("HOIST_UNLOADED", empty)
        if action == release and not running:
            check("GRIP_LOCKED_AT_RELEASE_START", lambda v: v["grip_locked"])
        if action == retreat:
            check("GRIP_ACTUALLY_RELEASED", lambda v: v["grip_released"])
        return checks

    def _inspection_guards(self, action: str, running: bool, *, wagon: bool) -> list[dict]:
        zone = "WAGON" if wagon else "BAY"
        location = "wagon_inspector_at" if wagon else "bay_inspector_at"
        record_signal = WAGON_RECORD if wagon else STEEL_RECORD
        person_key, person = ("wagon_inspector", WAGON_INSPECTOR) if wagon else ("bay_inspector", BAY_INSPECTOR)
        crew_key = "wagon_authorized" if wagon else "bay_authorized"
        allowed = ("OUTSIDE", zone) if running and action.startswith(("ENTER_", "EXIT_")) else (
            ("OUTSIDE",) if action.startswith("ENTER_") else (zone,)
        )
        checks = [
            self._guard(CREW_STATE, "INSPECTOR_AUTHORIZED_AND_MONITORED", lambda v: v[person_key] == person
                        and v[crew_key] and v["monitor_ready"] and v["ppe_ok"]),
            self._guard(AREA_STATE, "INSPECTOR_IN_AUTHORIZED_POSITION", lambda v: v[location] in allowed
                        and (v["rail_others_clear"] if wagon else v["bay_others_clear"])),
        ]
        if action in {"VERIFY_STEEL", "EXIT_BAY_INSPECTION"}:
            checks.append(self._guard(record_signal, "TAG_BOUND_BEFORE_VERIFICATION", lambda v: v["tag_id"] == TAG and v["person_id"] == person))
        if action == "BIND_STEEL_TAG":
            checks.append(self._guard(record_signal, "STEEL_TAG_BINDING_PENDING", lambda v: v["person_id"] == person
                                      and not v["record_id"] and v["tag_id"] in (("", TAG) if running else ("",))))
        if action in {"VERIFY_STEEL", "CHECK_WAGON"} and not running:
            checks.append(self._guard(record_signal, "INSPECTION_RECORD_PENDING", lambda v: not v["record_id"] and v["person_id"] == person))
        return checks

    def _posting_guards(self, action: str, running: bool) -> list[dict]:
        is_intake = action == "POST_WMS_INTAKE"
        verified = steel_matches(self.steel_check.value) if self.steel_check else None
        posting = POSTINGS[action]
        checks = [
            self._condition("STEEL_VERIFICATION_PASSED" if is_intake else "STEEL_VERIFICATION_FAILED",
                            verified is is_intake if verified is not None else None, self.steel_check),
            self._guard(AREA_STATE, "BAY_INSPECTOR_OUTSIDE", lambda v: v["bay_inspector_at"] == "OUTSIDE" and v["bay_others_clear"]),
            self._guard(WMS_STATE, "WMS_POSTING_TRANSITION_VALID", lambda v: (
                v["posting"] == "PENDING" and not v["available_for_picking"]
            ) or (running and self._posted_as_verified(v) and v["posting"] == posting)),
        ]
        if not is_intake:
            checks.append(self._guard(AREA_STATE, "QUARANTINE_PHYSICALLY_ISOLATED", lambda v: v["bay_isolated"]))
        # A verified inspection record is historical evidence, like its completion receipt.
        checks[0]["fresh_until_ms"] = None
        return checks

    def _posted_as_verified(self, value: dict) -> bool:
        if not self.steel_check:
            return False
        passed = steel_matches(self.steel_check.value)
        posting = "STORED" if passed else "QUARANTINED"
        return (value["posting"] == posting and value["available_for_picking"] is passed
                and bool(value["posting_id"]) and value["inspection_id"] == self.steel_check.value["record_id"])

    def _shunt_guards(self, running: bool) -> list[dict]:
        checked = self.wagon_check.value if self.wagon_check else None
        passed = all(checked[key] for key in ("floor_clear", "gear_clear", "wagon_fit")) if checked else None
        inspection = self._condition("WAGON_INSPECTION_PASSED", passed, self.wagon_check)
        inspection["fresh_until_ms"] = None
        checks = [
            inspection,
            self._guard(RAIL_STATE, "SHUNT_AUTHORITY_AND_ROUTE_LOCKED", lambda v: train_matches(v)
                        and v["authority_id"] == AUTHORITY and v["route_id"] == SHUNT_ROUTE
                        and v["route_locked"] and v["shunt_coupled"] and not v["protected"]),
            self._guard(AREA_STATE, "RAIL_PERSONNEL_OUT", lambda v: v["wagon_inspector_at"] == "OUTSIDE" and v["rail_others_clear"]),
            self._guard(AREA_STATE, "SHUNT_PATH_AND_CROSSING_CLEAR", lambda v: v["shunt_route_clear"] and v["road_crossing_clear"]),
        ]
        if not running:
            checks.extend([
                self._guard(RAIL_STATE, "TRAIN_AT_SHUNT_START", train_stopped),
                self._guard(AREA_STATE, "TRAIN_OCCUPATION_CONFIRMED", lambda v: not v["rail_segment_clear"]),
            ])
        return checks

    def _completion_facts(self, permit: door.Permit, completion_ms: int) -> tuple[door.Fact, ...] | None:
        action = permit.action
        evidence = []
        if action in door.ACTION_INSTANCE:
            inherited = super()._completion_facts(permit, completion_ms)
            if inherited is None:
                return None
            evidence.extend(inherited)
        rules = self._completion_rules(action)
        for signal, predicate in rules:
            fact = self._fresh(signal)
            if (fact is None or fact.event_id == permit.motion_facts.get(signal)
                    or not permit.motion_ms <= fact.ts_ms <= completion_ms or not predicate(fact.value)):
                return None
            evidence.append(fact)
        window_key = {"GANTRY_PRELOAD": GANTRY_WINDOW, "BRIDGE_PRELOAD": BRIDGE_WINDOW, "GANTRY_RETREAT": HANDOFF_WINDOW}.get(action)
        if window_key:
            if self._window_condition(window_key, permit.motion_ms)["result"] != "PASS":
                return None
            dwell = self.windows[window_key]
            if dwell.latest.ts_ms > completion_ms:
                return None
            evidence.extend((dwell.first, dwell.latest))
        return tuple({fact.event_id: fact for fact in evidence}.values()) or None

    def _completion_rules(self, action: str):
        return {
            "LOCK_INTAKE": [(WMS_STATE, lambda v: v["booking_id"] == BOOKING)],
            "CONFIRM_RAIL_READY": [(RAIL_STATE, lambda v: train_stopped(v) and v["protected"])],
            "GANTRY_GRIP": [(GANTRY_STATE, lambda v: v["place"] == "WAGON" and v["stopped"] and v["grip_locked"])],
            "GANTRY_PRELOAD": [(GANTRY_STATE, lambda v: v["place"] == "WAGON" and v["preload_engaged"] and has_load(v))],
            "GANTRY_RAISE": [(GANTRY_STATE, lambda v: v["place"] == "WAGON" and v["stopped"] and travel_height(v, False)),
                             (CARGO_STATE, lambda v: cargo_at(v, "GANTRY", False))],
            "GANTRY_TRAVEL": [(GANTRY_STATE, lambda v: v["place"] == "TRANSFER" and v["stopped"])],
            "GANTRY_LOWER": [(GANTRY_STATE, lambda v: v["place"] == "TRANSFER" and v["stopped"] and empty(v)),
                             (CARGO_STATE, lambda v: cargo_at(v, "TRANSFER"))],
            "GANTRY_RELEASE": [(GANTRY_STATE, lambda v: v["place"] == "TRANSFER" and v["stopped"] and v["grip_released"])],
            "GANTRY_RETREAT": [(GANTRY_STATE, gantry_clear), (CARGO_STATE, lambda v: cargo_at(v, "TRANSFER"))],
            "PICK_UP": [(BRIDGE_STATE, lambda v: v["place"] == "TRANSFER" and v["stopped"] and has_load(v))],
            "BRIDGE_PRELOAD": [(BRIDGE_STATE, lambda v: v["place"] == "TRANSFER" and v["preload_engaged"] and has_load(v))],
            "RAISE": [(BRIDGE_STATE, lambda v: v["place"] == "TRANSFER" and v["stopped"] and travel_height(v, True)),
                      (CARGO_STATE, lambda v: cargo_at(v, "BRIDGE", False))],
            "BRIDGE_APPROACH": [(BRIDGE_STATE, lambda v: v["place"] == "APPROACH" and v["stopped"]),
                                ("zone.occupancy", lambda v: all(head < door.ZONE_ENTRY_M for _, head in v["spans_m"].values()))],
            "OPEN_DOOR": [("door.state", lambda v: v["open_limit"] and not v["moving"] and v["held_open"])],
            "CROSS_DOOR": [(BRIDGE_STATE, lambda v: v["place"] == "WAREHOUSE" and v["stopped"]),
                           ("zone.occupancy", door.fully_exited)],
            "BRIDGE_ALIGN_BAY": [(BRIDGE_STATE, lambda v: v["place"] == "BAY" and v["stopped"])],
            "BRIDGE_LOWER": [(BRIDGE_STATE, lambda v: v["place"] == "BAY" and v["stopped"] and empty(v)),
                             (CARGO_STATE, lambda v: cargo_at(v, "BAY"))],
            "BRIDGE_RELEASE": [(BRIDGE_STATE, lambda v: v["place"] == "BAY" and v["stopped"] and v["grip_released"])],
            "BRIDGE_RETREAT": [(BRIDGE_STATE, bridge_secured)],
            "CLOSE_DOOR": [("door.state", lambda v: v["closed_limit"] and not v["moving"])],
            "ENTER_BAY_INSPECTION": [(AREA_STATE, lambda v: v["bay_inspector_at"] == "BAY")],
            "BIND_STEEL_TAG": [(STEEL_RECORD, lambda v: v["person_id"] == BAY_INSPECTOR and v["tag_id"] == TAG)],
            "VERIFY_STEEL": [(STEEL_RECORD, lambda v: v["person_id"] == BAY_INSPECTOR and v["tag_id"] == TAG and bool(v["record_id"]))],
            "EXIT_BAY_INSPECTION": [(AREA_STATE, lambda v: v["bay_inspector_at"] == "OUTSIDE" and v["bay_others_clear"])],
            "POST_WMS_INTAKE": [(WMS_STATE, self._posted_as_verified)],
            "QUARANTINE_STEEL": [(WMS_STATE, self._posted_as_verified)],
            "ENTER_WAGON_INSPECTION": [(AREA_STATE, lambda v: v["wagon_inspector_at"] == "WAGON")],
            "CHECK_WAGON": [(WAGON_RECORD, lambda v: v["person_id"] == WAGON_INSPECTOR and v["wagon_id"] == WAGON and bool(v["record_id"]))],
            "EXIT_WAGON_INSPECTION": [(AREA_STATE, lambda v: v["wagon_inspector_at"] == "OUTSIDE" and v["rail_others_clear"])],
            "SHUNT_TRAIN": [(RAIL_STATE, lambda v: not v["in_segment"] and v["tail_outside"]),
                            (AREA_STATE, lambda v: v["rail_segment_clear"])],
        }[action]

    def _on_completed(self, permit: door.Permit) -> None:
        if permit.action == "RAISE":
            self.transfer_occupant = None
            self._record("TRANSFER_RELEASED", batch_id=BATCH, receipt_id=permit.receipt_id,
                         evidence=self.facts[CARGO_STATE].event_id)
        if permit.action == "VERIFY_STEEL":
            self.steel_check = self.facts[STEEL_RECORD]
            result = "PASS" if steel_matches(self.steel_check.value) else "QUARANTINE_REQUIRED"
            self._record("STEEL_INSPECTION_RESULT", result=result, receipt_id=permit.receipt_id,
                         evidence=self.steel_check.event_id)
        if permit.action == "CHECK_WAGON":
            self.wagon_check = self.facts[WAGON_RECORD]

    def _reconcile(self, source: str, body: dict) -> dict:
        self._authorize(source, door.PSMS)
        permit = self._permit(body["permit_id"])
        if permit.action in door.DOOR_ACTIONS:
            return super()._reconcile(source, body)
        resources = self._resources(permit.action)
        if (permit.state != "REVOKED" or not resources or self.owners.get(resources[0]) != permit.permit_id
                or body["task_id"] != door.TASK or body["permit_revision"] != permit.revision):
            raise door.ContractError(409, "RECONCILIATION_SCOPE_MISMATCH")
        if not permit.stop_reported or self.now_ms < permit.start_until_ms:
            raise door.ContractError(409, "RECONCILIATION_EVIDENCE_MISSING")
        conditions = self._conditions(permit.action, permit)
        evidence = {entry["evidence_ref"] for entry in conditions if entry["evidence_ref"]}
        historical = {fact.event_id for fact in (self.steel_check, self.wagon_check) if fact}
        new_evidence = evidence - historical
        if (self._decision(conditions) != "PASS" or not new_evidence
                or new_evidence.intersection(permit.revocation_facts.values())
                or any(fact.ts_ms < permit.revoked_ms for fact in self.facts.values() if fact.event_id in new_evidence)):
            raise door.ContractError(409, "SAFE_START_STATE_UNPROVEN")
        self._record("RECONCILED", permit_id=permit.permit_id, evidence=sorted(evidence))
        self._release_resources(permit)
        return {"permit_state": permit.state, "reservation_released": True, "receipt_id": None}

    def _timeline_view(self) -> dict:
        result = super()._timeline_view()
        completed = {permit.action: receipt for receipt, permit in self.receipts.items()}
        checkpoints = ("LOCK_INTAKE", "CONFIRM_RAIL_READY", "GANTRY_RAISE", "GANTRY_RETREAT", "BRIDGE_PRELOAD",
                       "BRIDGE_RETREAT", "QUARANTINE_STEEL" if "QUARANTINE_STEEL" in completed else "POST_WMS_INTAKE",
                       "SHUNT_TRAIN")
        gates = {f"G-{index:02}": completed[action] for index, action in enumerate(checkpoints, start=1)
                 if action in completed}
        cargo = self._fresh(CARGO_STATE)
        wms = self._fresh(WMS_STATE)
        pickable = ("POST_WMS_INTAKE" in completed and wms_matches(wms.value) and self._posted_as_verified(wms.value)
                    and wms.value["available_for_picking"]) if wms else None
        return {**result, "process_version": self.process_version, "train_id": TRAIN, "wagon_id": WAGON,
                "batch_id": BATCH, "bay_id": door.BAY, "lift_count": 1, "resource_owners": dict(self.owners),
                "verified_receipts": completed, "verified_gate_receipts": gates,
                "transfer_occupancy_known": cargo is not None and cargo.value["batch_id"] == BATCH,
                "transfer_occupied_by": self.transfer_occupant,
                "wms_posting": wms.value["posting"] if wms else None,
                "available_for_picking": pickable,
                "task_exit_verified": "SHUNT_TRAIN" in completed}
