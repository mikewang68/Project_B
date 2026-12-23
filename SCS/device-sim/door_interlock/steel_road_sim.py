"""T-01 to T-10 outbound steel loading and physical exit verification."""
from __future__ import annotations

from . import door_interlock_sim as door
from . import steel_road_scene as sc
from .road_evidence import arrived, barrier_checks, gate_open, hits, pose, route_checks, update_footprint, within

HEARTBEAT_MS = 1_000
GROSS_TOLERANCE_KG = 100

FIELDS = {
    sc.TRUCK_STATE: ("truck_id order model", "roadworthy braked driver_at_controls", "rear_m front_m speed_kmh alignment_m"),
    sc.TRAFFIC: ("", "crossing_clear", ""),
    sc.SCALE: ("scale_id truck_id kind ticket_id", "calibrated stable single_vehicle", "kg capacity_kg"),
    sc.STOCK: ("order batch spec bay booking_id", "pickable inventory_clear maintenance_clear stack_clear", ""),
    sc.PEOPLE: ("driver operator signaler worker", "driver_authorized operator_ready signaler_ready worker_authorized ppe monitor", ""),
    sc.LOADING: ("worker_at", "fenced warning_ok bay_clear hoist_route_clear truck_at_shelter companion_at_shelter cab_clear bed_clear empty_bed work_released", ""),
    sc.CRANE: ("tool_id place cargo_id", "protection_ok healthy load_valid released preload_allowed preload_engaged inhibited", "load_kg limit_kg height_m clearance_m"),
    sc.TIE: ("record_id person spec", "secured placement_ok", ""),
    sc.SEAL: ("record_id seal_id truck_id order", "intact", ""),
    sc.EXIT_LOG: ("record_id truck_id order seal_id", "site_exit_confirmed", ""),
}


def valid_frame(signal, value):
    if signal in door.SIGNALS and not door.valid_frame(signal, value):
        return False
    if signal in sc.GATE_SPANS:
        switches = ("open_limit", "closed_limit", "moving", "held_open", "protection_ok", "under_bar_clear")
        return all(type(value.get(k)) is bool for k in switches) and not (value["open_limit"] and value["closed_limit"])
    if signal not in FIELDS:
        if signal in (sc.DOOR_STATE, sc.DOOR_AREA):
            return True
        return (all(isinstance(value.get(k), str) for k in ("batch", "spec", "tag", "slot"))
                and value.get("place") in ("BAY", "AIR", "TRUCK")
                and all(type(value.get(k)) is bool for k in ("supported", "stable")))
    strings, switches, measures = FIELDS[signal]
    if (not all(isinstance(value.get(k), str) for k in strings.split())
            or not all(type(value.get(k)) is bool for k in switches.split())
            or not all(door.number(value.get(k)) for k in measures.split())):
        return False
    if signal == sc.TRUCK_STATE:
        return abs(value["front_m"] - value["rear_m"] - sc.TRUCK_LENGTH_M) <= 0.10 and value["speed_kmh"] >= 0
    if signal == sc.TRAFFIC:
        return all(isinstance(value.get(field), dict) and set(value[field]) == set(keys)
                   and all(type(item) is bool for item in value[field].values())
                   for field, keys in (("roads_clear", sc.ROAD_RESOURCES), ("nodes_clear", sc.NODES)))
    if signal == sc.CRANE:
        return (not (value["released"] and value["grip_locked"])
                and value["place"] in ("BAY", "TRANSIT", "TRUCK", "PARK_OUT")
                and all(value[k] >= 0 for k in measures.split()))
    if signal == sc.STOCK:
        return type(value.get("revision")) is int and all(isinstance(value.get(k), list)
               and all(isinstance(item, str) for item in value[k]) for k in ("cargo", "picked"))
    if signal == sc.TIE:
        return all(type(value.get(k)) is int and value[k] >= 0 for k in ("count", "tools_out", "tools_back"))
    return True


def truck_bound(value):
    return (value["truck_id"], value["order"], value["model"]) == (sc.TRUCK, sc.ORDER, "FLATBED") and value["roadworthy"]


def at_node(value, node):
    return within(value, sc.NODES[node])


def door_clearance(value):
    return value["opening_width_m"] >= door.REQUIRED_WIDTH_M and value["opening_height_m"] >= door.REQUIRED_HEIGHT_M


def stock_bound(value):
    return ((value["order"], value["batch"], value["spec"], value["bay"], value["revision"])
            == (sc.ORDER, sc.BATCH, sc.SPEC, door.BAY, 1) and value["cargo"] == [lift.cargo for lift in sc.LIFTS])


def cargo_bound(value, lift):
    return (value["batch"], value["spec"], value["tag"]) == (sc.BATCH, sc.SPEC, lift.tag)


def cargo_on_truck(value, lift):
    return cargo_bound(value, lift) and value["place"] == "TRUCK" and value["slot"] == lift.slot and value["supported"] and value["stable"]


def held_load(value, lift):
    return (value["grip_locked"] and value["load_ok"] and value["load_valid"] and value["cargo_id"] == lift.cargo
            and abs(value["load_kg"] - sc.BUNDLE_KG) <= sc.LOAD_TOLERANCE_KG)


def empty_hoist(value):
    return value["load_valid"] and value["load_kg"] <= sc.EMPTY_LOAD_KG


def safe_crane(value):
    return value["place"] == "BAY" and value["stopped"] and value["released"] and empty_hoist(value) and value["clearance_m"] >= 3


class SteelRoadSimulation(door.DoorInterlockSimulation):
    task_id = sc.TASK
    process_version = sc.PROCESS_VERSION
    actions = sc.ACTIONS
    signals = sc.SIGNALS
    _valid_frame = staticmethod(valid_frame)

    def __init__(self):
        super().__init__()
        self.owners = {}
        self.truck_resources = set()
        self.parked_since = None
        self.preload_since = None
        self.preload_range = None
        self.dock_pose = None
        self.tare = None
        self.gross = None
        self.lift_mass = {}
        self.loaded = {}
        self.seal = None

    def _validate_action_scope(self, action, body):
        if any(body[key] != expected for key, expected in sc.action_scope(action).items()):
            raise door.ContractError(409, "ROAD_ACTION_SCOPE_MISMATCH")

    def _door_operation(self, action):
        lift_action = sc.LIFT_ACTIONS.get(action)
        return "CROSS_DOOR" if lift_action and lift_action[1] in ("CROSS", "RETURN") else action

    def _door_load_required(self, action):
        return not action.startswith("RETURN_LIFT_")

    def _before_door(self, action, zone):
        if self._door_load_required(action):
            return super()._before_door(action, zone)
        return all(zone["spans_m"][part][0] > door.ZONE_EXIT_M for part in ("bridge", "tool")) and not door.in_door(zone)

    def _beyond_door(self, action, zone):
        if self._door_load_required(action):
            return door.fully_exited(zone)
        return all(zone["spans_m"][part][1] < door.ZONE_ENTRY_M for part in ("bridge", "tool")) and not door.in_door(zone)

    @staticmethod
    def _resources(action):
        if action in sc.ROADS:
            leg = sc.ROADS[action]
            return (sc.TRUCK, leg.resource, leg.origin, leg.target) + ((leg.gate,) if leg.gate else ()) + (("shared-crossing",) if leg.crossing else ())
        if action in sc.GATE_ACTIONS:
            return (sc.GATE_ACTIONS[action][0],)
        if action in {"WEIGH_TARE", "WEIGH_GROSS"}:
            return sc.TRUCK, "TARE_SCALE" if action == "WEIGH_TARE" else "GROSS_SCALE"
        if action in sc.LIFT_ACTIONS or action in sc.TIE_ACTIONS or action in {
            "SECURE_LOADING_TRUCK", "SET_LOADING_PROTECTION", "BIND_PICK", "RESET_LOADING", "VERIFY_SEAL", "OPEN_DOOR", "CLOSE_DOOR",
        }:
            return sc.TRUCK, "LOADING_BAY", door.CRANE
        return (sc.TRUCK,)

    def _reserve_resources(self, permit):
        super()._reserve_resources(permit)
        resources = self._resources(permit.action)
        for resource in resources:
            self.owners[resource] = permit.permit_id
        self._record("RESOURCE_RESERVATION", permit_id=permit.permit_id, resources=list(resources))

    def _release_resources(self, permit):
        super()._release_resources(permit)
        freed = [key for key in self._resources(permit.action) if self.owners.get(key) == permit.permit_id]
        for key in freed:
            del self.owners[key]
        if freed:
            self._record("RESOURCE_RELEASED", permit_id=permit.permit_id, resources=freed)

    def _observe_fact(self, signal, previous, current, restarted):
        gap = restarted or (previous is not None and (current.seq != previous.seq + 1 or current.ts_ms - previous.ts_ms > HEARTBEAT_MS))
        super()._observe_fact(signal, previous, current, gap)
        fact = self._fresh(signal)
        if signal == sc.TRUCK_STATE:
            known = fact is not None and truck_bound(fact.value)
            parked = known and fact.value["braked"] and fact.value["speed_kmh"] <= 0.5
            if not parked:
                self.parked_since = None
            elif gap or self.parked_since is None or pose(fact.value) != pose(self.parked_since.value):
                self.parked_since = fact
            if known:
                update_footprint(self, fact, sc.NODES, sc.GATE_SPANS, sc.ROADS)
        if signal == sc.CRANE:
            valid = fact and fact.value["preload_engaged"] and fact.value["stopped"] and any(held_load(fact.value, lift) for lift in sc.LIFTS)
            if not valid:
                self.preload_since = self.preload_range = None
            else:
                mass = fact.value["load_kg"]
                if gap or self.preload_since is None or self.preload_since.value["cargo_id"] != fact.value["cargo_id"]:
                    self.preload_since, self.preload_range = fact, (mass, mass)
                else:
                    low, high = min(self.preload_range[0], mass), max(self.preload_range[1], mass)
                    if high - low > 50:
                        self.preload_since, self.preload_range = fact, (mass, mass)
                    else:
                        self.preload_range = low, high

    def _elapsed(self, key, signal, first, duration, from_ms=0):
        fact = self._fresh(signal)
        if fact is None or self.now_ms - fact.ts_ms > HEARTBEAT_MS:
            return self._condition(key, None, fact)
        elapsed = max(0, fact.ts_ms - max(first.ts_ms, from_ms)) if first else 0
        return {**self._condition(key, elapsed >= duration, fact), "elapsed_ms": elapsed,
                "window_start_ref": first.event_id if first else None, "fresh_until_ms": fact.ts_ms + HEARTBEAT_MS}

    def _conditions(self, action, permit=None):
        operation = self._door_operation(action)
        checks = super()._conditions(action, permit) if operation in door.DOOR_ACTIONS else []
        running = permit is not None and permit.state == "IN_PROGRESS"

        def check(signal, key, predicate):
            fact = self._fresh(signal)
            checks.append(self._condition(key, bool(predicate(fact.value)) if fact else None, fact))

        for resource in self._resources(action):
            owner = self.owners.get(resource)
            free = owner is None or (permit is not None and owner == permit.permit_id)
            checks.append({**self._condition("RESOURCE_AVAILABLE", free), "resource_id": resource})
        check(sc.TRUCK_STATE, "TRUCK_AND_ORDER_MATCH", truck_bound)
        step = sc.ACTIONS[action].step_id
        if action in sc.ROADS:
            self._road_guards(action, running, check)
        if action in sc.GATE_ACTIONS:
            gate, opening = sc.GATE_ACTIONS[action]
            barrier_checks(gate, opening, sc.GATE_SPANS[gate], running, sc.TRUCK_STATE, check)
        if action in {"WEIGH_TARE", "WEIGH_GROSS"}:
            node = "TARE_SCALE" if action == "WEIGH_TARE" else "GROSS_SCALE"
            check(sc.TRUCK_STATE, "TRUCK_ON_BOUND_SCALE", lambda v: at_node(v, node) and v["braked"])
            check(sc.TRAFFIC, "SCALE_SINGLE_TRUCK_SPACE", lambda v: v["nodes_clear"][node])
            check(sc.SCALE, "SCALE_READY_FOR_BOUND_TRUCK", lambda v: self._scale_ready(v, action))
            checks.append(self._elapsed("TRUCK_PARKED_5_SECONDS", sc.TRUCK_STATE, self.parked_since, 5_000))
            if action == "WEIGH_TARE":
                check(sc.LOADING, "EMPTY_BED_CONFIRMED", lambda v: v["empty_bed"])
        if step in {"T-02", "T-03", "T-04", "T-05", "T-06", "T-07"}:
            check(sc.STOCK, "WMS_BATCH_AND_BAY_AVAILABLE", lambda v: stock_bound(v) and v["pickable"] and v["inventory_clear"] and v["maintenance_clear"])
            if action == "LOCK_OUTBOUND":
                check(sc.TRUCK_STATE, "TRUCK_AT_WAITING_SLOT", lambda v: at_node(v, "WAIT") and v["braked"])
                check(sc.TRAFFIC, "LOADING_SLOT_AVAILABLE", lambda v: v["nodes_clear"]["LOADING_BAY"])
                check(sc.STOCK, "OUTBOUND_BOOKING_AVAILABLE", lambda v: v["booking_id"] in (("", sc.BOOKING) if running else ("",)))
                checks.append(self._condition("PLAN_WITHIN_TRUCK_CAPACITY", self._payload_limit() >= sc.BUNDLE_KG * len(sc.LIFTS) if self.tare else None))
            else:
                check(sc.STOCK, "OUTBOUND_BOOKING_MATCH", lambda v: v["booking_id"] == sc.BOOKING)
        if step in {"T-03", "T-04", "T-05", "T-06", "T-07", "T-08"}:
            self._loading_guards(action, running, check)
        if action in {"SECURE_LOADING_TRUCK", "BIND_PICK"} or step in {"T-06", "T-07", "T-08"} or action == "VERIFY_SEAL":
            check(sc.TRUCK_STATE, "TRUCK_STILL_BRAKED_AND_ALIGNED", lambda v: at_node(v, "LOADING_BAY") and v["braked"]
                  and v["speed_kmh"] == 0 and not v["driver_at_controls"] and abs(v["alignment_m"]) <= 0.20 and (self.dock_pose is None or pose(v) == self.dock_pose))
            check(sc.LOADING, "DRIVER_AND_COMPANIONS_OUTSIDE_LIFT_ZONE", lambda v: v["truck_at_shelter"] and v["companion_at_shelter"] and v["cab_clear"])
        if action in {"BIND_PICK", "SET_LOADING_PROTECTION"}:
            check(sc.STOCK, "STOCK_AND_ADJACENT_STACKS_CLEAR", lambda v: v["stack_clear"])
        if action == "BIND_PICK":
            for lift in sc.LIFTS:
                check(lift.signal, "PICK_IDENTITY_AND_STACK_W03", lambda v, lift=lift: self._at_stock(v, lift))
        if action in sc.LIFT_ACTIONS:
            lift, phase = sc.LIFT_ACTIONS[action]
            self._lift_guards(lift, phase, running, check, checks)
        if step in {"T-07", "T-08", "T-09", "T-10"}:
            for lift in sc.LIFTS:
                check(lift.signal, "LIFT_SETTLED_IN_ASSIGNED_BED_SLOT", lambda v, lift=lift: cargo_on_truck(v, lift))
        if action in sc.TIE_ACTIONS or action == "RESET_LOADING":
            self._tie_guards(action, running, check)
        if action == "VERIFY_SEAL":
            check(sc.LOADING, "LOADING_RELEASED_AND_PEOPLE_OUT", lambda v: v["work_released"] and v["worker_at"] == "OUTSIDE")
            check(sc.TIE, "TIE_AND_TOOL_COUNT_VERIFIED", self._tie_verified)
        if action in {"MOVE_TO_GROSS", "WEIGH_GROSS"} or step == "T-10":
            check(sc.SEAL, "SEAL_TRUCK_AND_ORDER_MATCH", lambda v: self._valid_seal(v) and self.seal is not None
                  and v["record_id"] == self.seal.value["record_id"])
        if step == "T-10":
            checks.append(self._condition("GROSS_TICKET_VERIFIED", self.gross is not None))
        return checks

    def _road_guards(self, action, running, check):
        leg = sc.ROADS[action]
        route_checks(leg, sc.NODES, running, sc.TRUCK_STATE, sc.TRAFFIC, check)
        check(sc.PEOPLE, "AUTHORIZED_DRIVER", lambda v: v["driver"] == sc.DRIVER and v["driver_authorized"])
        if action == "EXIT_SITE" and not running:
            check(sc.EXIT_LOG, "EXIT_LOG_PENDING", lambda v: not v["record_id"] and not v["site_exit_confirmed"])
        if action in {"USE_STEEL_LANE", "ENTER_LOADING_BAY"}:
            check(sc.DOOR_STATE, "WAREHOUSE_DOOR_OPEN_HELD", lambda v: v["open_limit"] and v["held_open"] and not v["moving"] and v["available"] and v["power_ok"] and v["anti_pinch"])
            check(sc.DOOR_STATE, "WAREHOUSE_OPENING_CLEARANCE", door_clearance)
            check(sc.LOADING, "LOADING_PROTECTED_BEFORE_TRUCK_ENTRY", lambda v: v["fenced"] and v["warning_ok"] and v["bay_clear"])
        if action == "MOVE_TO_GROSS":
            check(sc.LOADING, "LOADING_RELEASED_AND_PEOPLE_OUT", lambda v: v["work_released"] and v["worker_at"] == "OUTSIDE")

    def _loading_guards(self, action, running, check):
        if action == "SET_LOADING_PROTECTION" or action in {"OPEN_DOOR", "BIND_PICK"} or action in sc.LIFT_ACTIONS:
            check(sc.CRANE, "CRANE_TOOL_AND_ENVELOPE_READY", lambda v: v["ready"] and v["healthy"] and v["protection_ok"] and v["tool_id"] == door.TOOL
                  and v["load_valid"] and v["load_kg"] < v["limit_kg"] and sc.BUNDLE_KG < v["limit_kg"] and v["height_m"] <= 1.5)
            check(sc.PEOPLE, "OPERATOR_AND_SIGNALER_READY", lambda v: v["operator"] == sc.OPERATOR and v["signaler"] == sc.SIGNALER
                  and v["operator_ready"] and v["signaler_ready"] and v["ppe"])
            check(sc.LOADING, "BAY_AND_HOIST_ROUTE_CLEAR", lambda v: v["bay_clear"] and v["hoist_route_clear"] and v["worker_at"] == "OUTSIDE")
        if action not in {"SET_LOADING_PROTECTION", "RESET_LOADING"}:
            check(sc.LOADING, "FENCE_AND_WARNING_ACTIVE", lambda v: v["fenced"] and v["warning_ok"] and not v["work_released"])
        if action in {"BIND_PICK", "SECURE_LOADING_TRUCK"} or action in sc.LIFT_ACTIONS:
            check(sc.LOADING, "CAB_AND_BED_PERSONNEL_CLEAR", lambda v: v["cab_clear"] and v["bed_clear"] and v["worker_at"] == "OUTSIDE")

    @staticmethod
    def _at_stock(value, lift):
        return cargo_bound(value, lift) and value["place"] == "BAY" and value["slot"] == door.BAY and value["supported"] and value["stable"]

    def _lift_guards(self, lift, phase, running, check, checks):
        check(sc.STOCK, "PICK_LIST_MATCH", lambda v: v["picked"] == [item.cargo for item in sc.LIFTS] and v["stack_clear"])
        for prior in sc.LIFTS[:lift.number - 1]:
            check(prior.signal, "PREVIOUS_LIFT_REMAINS_STABLE", lambda v, prior=prior: cargo_on_truck(v, prior))
        check(lift.signal, "CARGO_IDENTITY_MATCH", lambda v: cargo_bound(v, lift))
        if phase in {"GRIP", "PRELOAD"} or (phase == "RAISE" and not running):
            check(lift.signal, "CARGO_AT_BOOKED_STOCK", lambda v: self._at_stock(v, lift))
        if phase == "CROSS":
            check(lift.signal, "CARGO_SUSPENDED_ON_LIFT", lambda v: v["place"] == "AIR" and not v["supported"])
        if phase in {"RELEASE", "RETREAT", "RETURN"}:
            check(lift.signal, "CARGO_ON_ASSIGNED_TRUCK_SUPPORT", lambda v: cargo_on_truck(v, lift))
            check(sc.CRANE, "HOIST_UNLOADED", empty_hoist)
        if phase in {"GRIP", "PRELOAD", "RAISE", "CROSS", "LOWER"}:
            actual = sum(mass for name, mass in self.loaded.items() if name != lift.cargo)
            carried = self._fresh(sc.CRANE)
            measured = carried.value["load_kg"] if carried and carried.value["cargo_id"] == lift.cargo else 0
            estimate = max(self.lift_mass.get(lift.cargo, sc.BUNDLE_KG), measured)
            checks.append(self._condition("TRUCK_REMAINING_CAPACITY", actual + estimate <= self._payload_limit() if self.tare else None))
        if not running:
            place = {"LOWER": "TRUCK", "RELEASE": "TRUCK", "RETREAT": "TRUCK", "RETURN": "PARK_OUT"}.get(phase, "BAY")
            check(sc.CRANE, "HOIST_AT_AUTHORIZED_START", lambda v: v["place"] == place and v["stopped"] and not v["inhibited"])
        if running and phase != "RETURN":
            check(sc.CRANE, "HOIST_MOVEMENT_ENABLED", lambda v: not v["inhibited"])
        if phase == "RELEASE" and not running:
            check(sc.CRANE, "GRIP_LOCKED_AT_RELEASE_START", lambda v: v["grip_locked"] and v["cargo_id"] == lift.cargo)
        if phase == "GRIP" and not running:
            check(sc.CRANE, "HOIST_OPEN_AND_EMPTY", lambda v: v["released"] and empty_hoist(v))
        if phase == "PRELOAD":
            check(sc.CRANE, "PRELOAD_APPROVED_AND_GRIP_LOCKED", lambda v: v["preload_allowed"] and v["grip_locked"] and v["cargo_id"] == lift.cargo and (running or not v["preload_engaged"]))
        if phase == "RAISE" and not running:
            checks.append(self._elapsed("PRELOAD_STABLE_3_SECONDS", sc.CRANE, self.preload_since, 3_000))
        cargo = self._fresh(lift.signal)
        supported = phase == "LOWER" and running and cargo is not None and cargo_on_truck(cargo.value, lift)
        if phase in {"RAISE", "CROSS"} or (phase == "LOWER" and not supported):
            check(sc.CRANE, "BOUND_LOAD_HELD", lambda v: held_load(v, lift))
        if phase == "LOWER":
            check(sc.CRANE, "GRIP_REMAINS_LOCKED_WHILE_LOWERING", lambda v: v["grip_locked"] and v["cargo_id"] == lift.cargo)
            check(lift.signal, "LOWERING_ON_BOUND_SUPPORT_ONLY", lambda v: (v["place"] == "AIR" and not v["supported"]) or (running and cargo_on_truck(v, lift)))
        if phase in {"RETREAT", "RETURN"}:
            check(sc.CRANE, "HOIST_ACTUALLY_RELEASED", lambda v: v["released"] and (phase != "RETURN" or v["clearance_m"] >= 3))

    def _tie_guards(self, action, running, check):
        check(sc.CRANE, "STOPPED_AND_CLEAR_3M", lambda v: safe_crane(v) and (v["inhibited"] or (action == "RESET_LOADING" and running)))
        if action == "RESET_LOADING":
            check(sc.LOADING, "LOADING_PERSONNEL_OUT", lambda v: v["worker_at"] == "OUTSIDE" and v["bed_clear"] and v["bay_clear"])
            check(sc.TIE, "TIE_AND_TOOL_COUNT_VERIFIED", self._tie_verified)
            return
        check(sc.PEOPLE, "TIE_WORKER_AUTHORIZED", lambda v: v["worker"] == sc.TIE_WORKER and v["worker_authorized"] and v["ppe"] and v["monitor"])
        allowed = ("BED", "OUTSIDE") if running and action in {"ENTER_TIE", "EXIT_TIE"} else (("OUTSIDE",) if action == "ENTER_TIE" else ("BED",))
        check(sc.LOADING, "WORKER_IN_AUTHORIZED_AREA", lambda v: v["worker_at"] in allowed and v["bed_clear"] and v["bay_clear"])
        if action == "CHECK_AND_TIE" and not running:
            check(sc.TIE, "TIE_RECORD_PENDING", lambda v: not v["record_id"] and v["person"] == sc.TIE_WORKER)
        if action == "EXIT_TIE":
            check(sc.TIE, "TIE_AND_TOOL_COUNT_VERIFIED", self._tie_verified)

    @staticmethod
    def _tie_verified(value):
        return (bool(value["record_id"]) and value["person"] == sc.TIE_WORKER and value["count"] == len(sc.LIFTS)
                and value["spec"] == sc.SPEC and value["secured"] and value["placement_ok"]
                and value["tools_out"] == value["tools_back"] == sc.TOOLS_ISSUED)

    @staticmethod
    def _valid_seal(value):
        return bool(value["record_id"]) and value["intact"] and (value["seal_id"], value["truck_id"], value["order"]) == (sc.SEAL_ID, sc.TRUCK, sc.ORDER)

    @staticmethod
    def _scale_ready(value, action):
        scale_id = sc.TARE_SCALE_ID if action == "WEIGH_TARE" else sc.GROSS_SCALE_ID
        return (value["scale_id"] == scale_id and value["truck_id"] == sc.TRUCK and value["calibrated"]
                and value["single_vehicle"] and 0 < value["capacity_kg"] <= sc.SCALE_LIMIT_KG)

    def _payload_limit(self):
        return min(sc.BED_LIMIT_KG, sc.GROSS_LIMIT_KG - self.tare.value["kg"], sc.SCALE_LIMIT_KG - self.tare.value["kg"])

    def _weigh_reasons(self, value, action):
        kind = "TARE" if action == "WEIGH_TARE" else "GROSS"
        kg = value["kg"]
        reasons = []
        if value["kind"] != kind or not value["ticket_id"] or not value["stable"]:
            reasons.append("STABLE_WEIGH_TICKET_MISSING")
        if not 0 < kg <= min(sc.GROSS_LIMIT_KG, value["capacity_kg"]):
            reasons.append("GROSS_OR_SCALE_LIMIT_EXCEEDED")
        if kind == "GROSS" and self.tare:
            if value["ticket_id"] == self.tare.value["ticket_id"]:
                reasons.append("WEIGH_TICKET_ALREADY_USED")
            if abs(kg - self.tare.value["kg"] - sum(self.loaded.values())) > GROSS_TOLERANCE_KG:
                reasons.append("WEIGHED_NET_DIFFERS_FROM_LOADED_MASS")
        return reasons

    def _completion_facts(self, permit, completion_ms):
        action = permit.action
        evidence = []
        operation = self._door_operation(action)
        if operation in door.DOOR_ACTIONS:
            inherited = super()._completion_facts(permit, completion_ms)
            if inherited is None:
                return None
            signal = sc.DOOR_AREA if operation == "CROSS_DOOR" else sc.DOOR_STATE
            if inherited[0].event_id == permit.motion_facts.get(signal):
                return None
            evidence.extend(inherited)
        for signal, predicate in self._completion_rules(permit):
            fact = self._fresh(signal)
            if (fact is None or fact.event_id == permit.motion_facts.get(signal)
                    or not permit.motion_ms <= fact.ts_ms <= completion_ms or not predicate(fact.value)):
                return None
            evidence.append(fact)
        if action in {"WEIGH_TARE", "WEIGH_GROSS"}:
            scale = self.facts[sc.SCALE]
            reasons = self._weigh_reasons(scale.value, action)
            if reasons:
                self._record("WEIGHING_HELD", action=action, permit_id=permit.permit_id, evidence=scale.event_id, reasons=reasons)
                return None
        if action == "SECURE_LOADING_TRUCK":
            if self._elapsed("TRUCK_PARKED_5_SECONDS", sc.TRUCK_STATE, self.parked_since, 5_000)["result"] != "PASS":
                return None
            evidence.append(self.parked_since)
        if action in sc.LIFT_ACTIONS and sc.LIFT_ACTIONS[action][1] == "PRELOAD":
            if self._elapsed("PRELOAD_STABLE_3_SECONDS", sc.CRANE, self.preload_since, 3_000, permit.motion_ms)["result"] != "PASS":
                return None
            evidence.append(self.preload_since)
        return tuple({fact.event_id: fact for fact in evidence}.values()) or None

    def _completion_rules(self, permit):
        action = permit.action
        if action in sc.ROADS:
            leg = sc.ROADS[action]
            rules = [(sc.TRUCK_STATE, lambda v: arrived(v, leg, sc.NODES, permit.entered_zone))]
            if action == "EXIT_SITE":
                rules.append((sc.EXIT_LOG, lambda v: v["site_exit_confirmed"] and bool(v["record_id"]) and (v["truck_id"], v["order"], v["seal_id"]) == (sc.TRUCK, sc.ORDER, sc.SEAL_ID)))
            return rules
        if action in sc.GATE_ACTIONS:
            signal, opening = sc.GATE_ACTIONS[action]
            return [(signal, gate_open if opening else lambda v: v["closed_limit"] and not v["moving"])]
        if action in sc.LIFT_ACTIONS:
            lift, phase = sc.LIFT_ACTIONS[action]
            return self._lift_completion(lift, phase)
        return {
            "WEIGH_TARE": [(sc.SCALE, lambda v: self._scale_ready(v, action))],
            "LOCK_OUTBOUND": [(sc.STOCK, lambda v: v["booking_id"] == sc.BOOKING)],
            "SET_LOADING_PROTECTION": [(sc.LOADING, lambda v: v["fenced"] and v["warning_ok"] and not v["work_released"])],
            "OPEN_DOOR": [(sc.DOOR_STATE, door_clearance)], "CLOSE_DOOR": [],
            "SECURE_LOADING_TRUCK": [(sc.TRUCK_STATE, lambda v: at_node(v, "LOADING_BAY") and v["braked"]),
                                     (sc.LOADING, lambda v: v["truck_at_shelter"] and v["companion_at_shelter"] and v["cab_clear"] and v["bed_clear"])],
            "BIND_PICK": [(sc.STOCK, lambda v: v["picked"] == [lift.cargo for lift in sc.LIFTS])],
            "ENTER_TIE": [(sc.LOADING, lambda v: v["worker_at"] == "BED")],
            "CHECK_AND_TIE": [(sc.TIE, self._tie_verified)],
            "EXIT_TIE": [(sc.LOADING, lambda v: v["worker_at"] == "OUTSIDE")],
            "RESET_LOADING": [(sc.LOADING, lambda v: v["work_released"] and not v["fenced"] and not v["warning_ok"]),
                              (sc.CRANE, lambda v: safe_crane(v) and not v["inhibited"])],
            "VERIFY_SEAL": [(sc.SEAL, self._valid_seal)],
            "WEIGH_GROSS": [(sc.SCALE, lambda v: self._scale_ready(v, action))],
        }[action]

    @staticmethod
    def _lift_completion(lift, phase):
        return {
            "GRIP": [(sc.CRANE, lambda v: v["grip_locked"] and v["cargo_id"] == lift.cargo and v["stopped"])],
            "PRELOAD": [(sc.CRANE, lambda v: held_load(v, lift) and v["preload_engaged"] and v["stopped"])],
            "RAISE": [(sc.CRANE, lambda v: held_load(v, lift) and v["raised"] and 1 <= v["height_m"] <= 1.5 and v["stopped"]),
                      (lift.signal, lambda v: v["place"] == "AIR" and not v["supported"])],
            "CROSS": [(sc.CRANE, lambda v: v["place"] == "TRUCK" and v["stopped"])],
            "LOWER": [(sc.CRANE, lambda v: v["place"] == "TRUCK" and v["stopped"] and empty_hoist(v)),
                      (lift.signal, lambda v: cargo_on_truck(v, lift))],
            "RELEASE": [(sc.CRANE, lambda v: v["released"] and v["stopped"])],
            "RETREAT": [(sc.CRANE, lambda v: v["place"] == "PARK_OUT" and v["stopped"] and v["clearance_m"] >= 3)],
            "RETURN": [(sc.CRANE, lambda v: safe_crane(v) and (v["inhibited"] if lift == sc.LIFTS[-1] else not v["inhibited"]))],
        }[phase]

    def _on_completed(self, permit):
        action = permit.action
        if action == "WEIGH_TARE":
            self.tare = self.facts[sc.SCALE]
        if action == "WEIGH_GROSS":
            self.gross = self.facts[sc.SCALE]
        if action == "SECURE_LOADING_TRUCK":
            self.dock_pose = pose(self.facts[sc.TRUCK_STATE].value)
        if action == "VERIFY_SEAL":
            self.seal = self.facts[sc.SEAL]
        if action in sc.LIFT_ACTIONS:
            lift, phase = sc.LIFT_ACTIONS[action]
            if phase == "RAISE":
                self.lift_mass[lift.cargo] = self.facts[sc.CRANE].value["load_kg"]
            if phase == "RETREAT":
                self.loaded[lift.cargo] = self.lift_mass[lift.cargo]

    def _reconcile(self, source, body):
        self._authorize(source, door.PSMS)
        permit = self._permit(body["permit_id"])
        if permit.action not in sc.ROADS:
            return super()._reconcile(source, body)
        if (permit.state != "REVOKED" or self.owners.get(sc.TRUCK) != permit.permit_id
                or body["task_id"] != self.task_id or body["permit_revision"] != permit.revision):
            raise door.ContractError(409, "RECONCILIATION_SCOPE_MISMATCH")
        truck = self._fresh(sc.TRUCK_STATE)
        if (not truck or not permit.stop_reported or self.now_ms < permit.start_until_ms
                or truck.event_id == permit.revocation_facts.get(sc.TRUCK_STATE) or truck.ts_ms < permit.revoked_ms):
            raise door.ContractError(409, "RECONCILIATION_EVIDENCE_MISSING")
        if self._decision(self._conditions(permit.action, permit)) != "PASS" or truck.value["speed_kmh"] != 0:
            raise door.ContractError(409, "SAFE_START_STATE_UNPROVEN")
        self._record("RECONCILED", permit_id=permit.permit_id, evidence=[truck.event_id])
        self._release_resources(permit)
        return {"permit_state": permit.state, "reservation_released": True, "receipt_id": None}

    def _timeline_view(self):
        result = super()._timeline_view()
        completed = {permit.action: receipt for receipt, permit in self.receipts.items()}
        truck = self._fresh(sc.TRUCK_STATE)
        area = self._fresh(sc.LOADING)
        return {**result, "vehicle_id": sc.TRUCK, "dispatch_order": sc.ORDER, "route_resources": list(sc.ROAD_RESOURCES),
                "process_version": self.process_version, "verified_actions": completed,
                "verified_gate_receipts": {key: completed[action] for key, action in sc.GATES.items() if action in completed},
                "loaded_cargo_kg": dict(self.loaded), "tare_ticket": self.tare.value if self.tare else None,
                "gross_ticket": self.gross.value if self.gross else None, "resource_owners": dict(self.owners),
                "truck_footprint_known": truck is not None and truck_bound(truck.value),
                "truck_footprint": sorted(self.truck_resources), "loading_work_released": area.value["work_released"] if area else None,
                "site_exit_verified": "EXIT_SITE" in completed}
