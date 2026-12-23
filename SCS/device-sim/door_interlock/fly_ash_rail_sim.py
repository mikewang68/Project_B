"""B-series safety permits, live feed supervision and revisioned silo transfer."""
from dataclasses import dataclass

from . import door_interlock_sim as door
from . import fly_ash_rail_scene as sc

SCHEMA = sc.frames()


def valid_frame(signal, value):
    if signal == sc.DOOR:
        return door.valid_frame(signal, value)
    if signal == sc.ZONE:
        spans = value.get("spans_m")
        if not isinstance(spans, dict) or set(spans) != set(sc.DOOR_PARTS):
            return False
        return door.valid_frame(signal, {**value, "spans_m": dict(zip(door.COMPONENTS, spans.values()))})
    for key, sample in SCHEMA[signal].items():
        actual = value.get(key)
        if door.number(sample):
            if not door.number(actual) or (actual < 0 and key != "pressure_kpa"):
                return False
        elif type(actual) is not type(sample):
            return False
    if signal == sc.TIP:
        locks = value["lock_points"]
        return set(locks) == set(sc.LOCK_POINTS) and all(type(bit) is bool for bit in locks.values())
    if signal == sc.TOOL:
        return len(value["locks"]) == 4 and all(type(bit) is bool for bit in value["locks"])
    return True


def rail_stopped(v):
    return (v["train_id"], v["wagon_id"]) == (sc.TRAIN, sc.WAGON) and v["speed_kmh"] == 0 and v["braked"] and v["protected"]


def people_out(v):
    return v["others_clear"] and v["cleaner_at"] == v["inspector_at"] == "OUTSIDE"


def tip_stopped(v, place):
    return v["tipper_id"] == sc.TIPPER and v["place"] == place and v["stopped"] and v["aligned"] and v["support"]


def landed(v, place):
    return (v["box_id"], v["batch_id"], v["wagon_id"], v["place"]) == (sc.BOX, sc.BATCH, sc.WAGON, place) and v["supported"] and v["stable"]


def doors_closed(v):
    return v["closed_limit"] and not v["open_limit"] and not v["moving"] and v["available"] and v["power_ok"]


def upright(v):
    return v["phase"] == "UPRIGHT" and v["angle_deg"] == 0 and v["stopped"] and not v["feed_enabled"] and not v["vibrating"]


def secured(v):
    return upright(v) and v["transport_fixed"] and v["spill_sealed"]


def grounded(v):
    return v["connected"] and v["tested"] and 0 <= v["resistance_ohm"] <= 4


def extractor_effective(v):
    return v["running"] and not v["fault"] and (v["airflow_m3_s"] >= 5 or v["differential_kpa"] >= 0.6)


def at_feed_angle(v):
    return v["phase"] == "DISCHARGING" and 45 <= v["angle_deg"] <= 70 and v["feed_enabled"]


def isolated(v):
    return tip_stopped(v, "RECEIVING") and upright(v) and v["energy_isolated"] and v["zero_energy"] and v["movement_inhibited"]


def gantry_parked(v):
    return v["place"] == "PARK" and v["stopped"] and v["load_kg"] == 0 and v["clearance_m"] >= 3


def tool_released(v):
    return v["tool_id"] == sc.SPREADER and v["released"] and not any(v["locks"])


def tool_locked(v):
    return v["tool_id"] == sc.SPREADER and v["compatible"] and v["box_id"] == sc.BOX and not v["released"] and all(v["locks"])


def track_exit(v):
    return v["train_id"] == sc.TRAIN and not v["occupied"] and v["tail_out"] and v["route_clear"]


@dataclass
class Window:
    first: door.Fact
    latest: door.Fact


class FlyAshRailSimulation(door.DoorInterlockSimulation):
    task_id = sc.TASK
    process_version = sc.PROCESS_VERSION
    signals = sc.SIGNALS
    actions = sc.ACTIONS
    _valid_frame = staticmethod(valid_frame)

    def __init__(self):
        super().__init__()
        self.silo = sc.A
        self.windows: dict[str, Window] = {}
        self.owners: dict[str, str] = {}
        self.feed_authorized = False
        self.feed_duration_ms = 0
        self.feed_sample: door.Fact | None = None
        self.switch_pending = False
        self.switch_receipt = None
        self.old_received_kg = 0
        self.box_place = None
        self.gates: dict[str, str] = {}
        self.interlock_reasons: list[str] = []
        self.handover: door.Fact | None = None
        self.rework_required = False

    def _record(self, event, **details):
        super()._record(event, task_revision=self.task_revision, **details)

    def dependencies(self, action):
        if action == "CLOSE_HATCH" and self.rework_required:
            return ("REVERIFY_HANDOVER",)
        if self.task_revision == 2:
            if action == "START_DUST":
                return ("RECHECK_SETUP",)
            if action in {"START_VIBRATION", "CONFIRM_TRIP_STOP"}:
                return ("RESUME_FEED",)
        return self.actions[action].predecessors

    def _predecessors_complete(self, action, predecessors):
        return (len(predecessors) == len(self.dependencies(action))
                and all(key in self.receipts and self.receipts[key].task_revision == self.task_revision for key in predecessors)
                and sorted(self.receipts[key].action for key in predecessors) == sorted(self.dependencies(action)))

    def _validate_action_scope(self, action, body):
        if any(body.get(key) != expected for key, expected in sc.action_scope(action, self.silo).items()):
            raise door.ContractError(409, "ASH_ACTION_SCOPE_MISMATCH")

    def _door_operation(self, action):
        return sc.DOOR_OPERATIONS.get(action, action)

    def _before_door(self, action, zone):
        return door.fully_exited(zone) if action == "MOVE_OUT" else super()._before_door(action, zone)

    def _beyond_door(self, action, zone):
        return super()._before_door(action, zone) if action == "MOVE_OUT" else door.fully_exited(zone)

    def _door_load_required(self, action):
        return False

    def _action_timeout_ms(self, action):
        return 10_000 if action == "START_DUST" else super()._action_timeout_ms(action)

    @staticmethod
    def _resource(action):
        if action.startswith(("UNLOAD_", "RETURN_")):
            return "GANTRY_AND_TRANSFER"
        if action in sc.STOP_ACTIONS:
            return "FEED_STOP"
        if action in {"RAIL_READY", "ENTER_WAGON_CHECK", "CHECK_WAGON", "EXIT_WAGON_CHECK", "SHUNT_TRAIN"}:
            return "RAIL_SECTION"
        return "TIPPER_AND_PATH"

    def _reserve_resources(self, permit):
        super()._reserve_resources(permit)
        self.owners[self._resource(permit.action)] = permit.permit_id

    def _release_resources(self, permit):
        super()._release_resources(permit)
        resource = self._resource(permit.action)
        if self.owners.get(resource) == permit.permit_id:
            del self.owners[resource]

    def _window(self, key, signal, duration_ms, since_ms=0):
        fact = self._fresh(signal)
        window = self.windows.get(key)
        ready = (window is not None and fact == window.latest and self.now_ms - fact.ts_ms <= 1000
                 and fact.ts_ms - max(window.first.ts_ms, since_ms) >= duration_ms) if fact else None
        return self._condition(key, ready, fact)

    def _observe_fact(self, signal, previous, current, restarted):
        super()._observe_fact(signal, previous, current, restarted)
        tests = {sc.RAIL: ("TRAIN_STOPPED_10S", rail_stopped), sc.DUST: ("EXTRACTION_STABLE_3S", extractor_effective),
                 sc.CRANE: ("PRELOAD_STABLE_3S", lambda v: v["preload"] and v["stopped"] and self._load_ok(v)),
                 sc.FLOW: ("LOW_FLOW_5S", lambda v: self._flow_ok(v) and v["kg_s"] <= sc.EXPECTED_FLOW_KG_S * 0.02)}
        good = self._fresh(signal) is not None
        if signal == sc.CRANE:
            self._sample_window("GANTRY_CLEAR_5S", current, good and gantry_parked(current.value), restarted)
        if signal in tests:
            key, predicate = tests[signal]
            self._sample_window(key, current, good and predicate(current.value), restarted)
        if signal in {sc.FLOW, sc.PATH, sc.TIP}:
            flow, path, tip = (self._fresh(key) for key in (sc.FLOW, sc.PATH, sc.TIP))
            draining = (flow and path and tip and self._flow_ok(flow.value) and flow.value["kg_s"] == 0
                        and self._selected(path.value) and not path.value["blocked"] and path.value["retained_kg"] == 0
                        and not tip.value["feed_enabled"] and not tip.value["vibrating"] and tip.value["stopped"])
            if not draining or restarted:
                self.windows.pop("PATH_ZERO_FLOW", None)
            if signal == sc.FLOW:
                self._sample_window("PATH_ZERO_FLOW", current, draining, restarted)
        if signal == sc.TIP and self.feed_authorized:
            active = good and at_feed_angle(current.value)
            if active and self.feed_sample and not restarted and current.seq == self.feed_sample.seq + 1:
                delta = current.ts_ms - self.feed_sample.ts_ms
                if 0 < delta <= 1000:
                    self.feed_duration_ms += delta
            self.feed_sample = current if active else None
        if signal == sc.CARGO and good and self._box_identity(current.value):
            self.box_place = current.value["place"]

    def _sample_window(self, key, current, passing, restarted):
        if not passing:
            self.windows.pop(key, None)
            return
        window = self.windows.get(key)
        if (window is None or restarted or current.seq != window.latest.seq + 1
                or current.ts_ms - window.latest.ts_ms > 1000):
            self.windows[key] = Window(current, current)
        else:
            window.latest = current

    @staticmethod
    def _box_identity(v):
        return (v["box_id"], v["batch_id"], v["wagon_id"]) == (sc.BOX, sc.BATCH, sc.WAGON)

    def _load_ok(self, v):
        cargo = self._fresh(sc.CARGO)
        return (cargo is not None and self._box_identity(cargo.value) and
                abs(v["load_kg"] - (sc.BOX_TARE_KG + cargo.value["remaining_kg"])) <= 50
                and v["load_kg"] <= v["limit_kg"])

    def _selected(self, v):
        return v["selected_silo"] == self.silo and v["distributor_stationary"] and v["distributor_confirmed"]

    def _flow_ok(self, v):
        return v["meter_ok"] and v["silo_id"] == self.silo

    def _stock_bound(self, v):
        return (v["revision"], v["train_id"], v["material"], v["silo_id"], v["path_id"]) == (
            self.task_revision, sc.TRAIN, "FLY_ASH", self.silo, f"path-{self.silo}") and self._box_identity(v)

    def _capacity(self, v, limit):
        return v["silo_id"] == self.silo and v["available"] and v["level_pct"] < limit and -2 <= v["pressure_kpa"] <= 2

    def _projected(self, v):
        return v["current_kg"] + v["in_flight_kg"] + v["expected_kg"] < sc.CAPACITY_KG * 0.85

    def _projected_level(self, silo, stock):
        return silo["level_pct"] + (stock["expected_kg"] + stock["in_flight_kg"]) * 100 / sc.CAPACITY_KG

    @staticmethod
    def _health_key(silo):
        return "path_a_clear" if silo == sc.A else "path_b_clear"

    def _assess(self, checks):
        results = []
        for signal, key, predicate in checks:
            fact = self._fresh(signal)
            results.append(self._condition(key, predicate(fact.value) if fact else None, fact))
        return results

    def _room_checks(self):
        return [(sc.AREA, "ROOM_PROTECTED_AND_CLEAR", lambda v: v["room_clear"] and v["rotation_clear"] and v["fenced"]),
                (sc.PEOPLE, "ROOM_PERSONNEL_CLEAR", people_out), (sc.DOOR, "ROOM_DOOR_CLOSED", doors_closed),
                (sc.HEALTH, "TIPPER_AVAILABLE", lambda v: v["tipper_clear"]),
                (sc.TIP, "TIPPER_ROOM_ALIGNMENT_AND_PROTECTION", lambda v: v["tipper_id"] == sc.TIPPER
                 and v["place"] == "ROOM" and v["aligned"] and v["support"] and v["ready"] and v["protection"]),
                (sc.CARGO, "BOUND_BOX_ON_TIPPER", lambda v: self._box_identity(v) and v["place"] == "TIPPER")]

    def _setup_checks(self):
        return self._room_checks() + [
            (sc.TIP, "ALL_LOCK_POINTS_AND_OUTLET_READY", lambda v: all(v["lock_points"].values()) and v["outlet_ready"]),
            (sc.GROUND, "EFFECTIVE_GROUND", grounded)]

    def _path_checks(self, depth):
        checks = [(sc.PATH, "ACTUAL_DISTRIBUTOR_AT_TARGET", self._selected),
                  (sc.PATH, "SLIDE_RUNNING_WITH_AIR", lambda v: v["slide_running"] and v["air_kpa"] >= 25),
                  (sc.PATH, "ELEVATOR_RUNNING", lambda v: v["elevator_running"]),
                  (sc.PATH, "HOPPER_READY", lambda v: v["hopper_ready"])]
        return checks[:depth] + [(sc.PATH, "NO_PATH_BLOCKAGE", lambda v: not v["blocked"])]

    def _receiving_checks(self, level):
        return [(sc.HEALTH, "MATERIAL_PATH_AVAILABLE", lambda v: v[self._health_key(self.silo)]),
                (sc.MEASUREMENTS[self.silo], "SILO_LEVEL_AND_PRESSURE", lambda v: self._capacity(v, level)),
                (sc.STOCK, "BOUND_WMS_SILO_LOCK", lambda v: self._stock_bound(v) and bool(v["lock_id"]))]

    def _feed_checks(self, level):
        return (self._setup_checks() + self._receiving_checks(level) + self._path_checks(4)
                + [(sc.DUST, "EXTRACTION_EFFECTIVE", extractor_effective), (sc.FLOW, "VALID_BOUND_FLOW", self._flow_ok)])

    def _switch_needed(self):
        stock, silo = self._fresh(sc.STOCK), self._fresh(sc.MEASUREMENTS[self.silo])
        if self.switch_pending:
            return True
        if not stock or not silo or not self._stock_bound(stock.value):
            return None
        projected_level = self._projected_level(silo.value, stock.value)
        return stock.value["switch_requested"] or not self._projected(stock.value) or projected_level >= 85

    def _review(self):
        if self.feed_authorized:
            checks = self._assess(self._feed_checks(95))
            reasons = self._failed_keys(checks)
            tip, cargo = self._fresh(sc.TIP), self._fresh(sc.CARGO)
            stopping = any(p.action in sc.STOP_ACTIONS and p.state == "IN_PROGRESS" for p in self.permits.values())
            if not stopping and (not tip or not at_feed_angle(tip.value)):
                reasons.append("DISCHARGE_PHASE_OR_ANGLE_LOST")
            low = self._window("LOW_FLOW_5S", sc.FLOW, 5000)
            if not stopping and cargo and cargo.value["remaining_kg"] > 0 and low["result"] == "PASS":
                reasons.append("LOW_FLOW_WITH_MATERIAL_REMAINING")
            if self._switch_needed() is True:
                self.switch_pending = True
                reasons.append("SILO_SWITCH_REQUIRED")
            if reasons:
                self.feed_authorized = False
                self.feed_sample = None
                self.interlock_reasons = reasons
                self._record("FEED_AUTHORIZATION_WITHDRAWN", silo_id=self.silo, reasons=reasons,
                             evidence=sorted({c["evidence_ref"] for c in checks if c["evidence_ref"]}))
        super()._review()

    def _conditions(self, action, permit=None):
        running = permit is not None and permit.state == "IN_PROGRESS"
        owner = self.owners.get(self._resource(action))
        checks = [self._condition("RESOURCE_AVAILABLE", owner is None or permit is not None and owner == permit.permit_id)]
        if action in sc.DOOR_OPERATIONS:
            checks.extend(super()._conditions(action, permit))
        if action.startswith(("UNLOAD_", "RETURN_")):
            groups, extra = self._lift_conditions(action, running, permit)
        else:
            groups, extra = self._process_conditions(action, running)
        return checks + self._assess(groups) + extra

    def _rail_work(self):
        return [(sc.RAIL, "BOUND_TRAIN_STOPPED_AND_PROTECTED", rail_stopped),
                (sc.TRACK, "BOUND_TRAIN_ON_TRACK", lambda v: v["train_id"] == sc.TRAIN and v["occupied"] and not v["tail_out"]),
                (sc.AREA, "RAIL_WORK_CLEAR", lambda v: v["rail_clear"])]

    def _lift_conditions(self, action, running, permit):
        direction, stage = action.split("_", 1)
        returning = direction == "RETURN"
        source, target = ("TIPPER", "WAGON") if returning else ("WAGON", "TIPPER")
        start_place, target_place = ("RECEIVING", "WAGON") if returning else ("WAGON", "RECEIVING")
        checks = self._rail_work() + [(sc.AREA, "LIFT_ROUTE_CLEAR", lambda v: v["lift_route_clear"]),
            (sc.PEOPLE, "LIFT_PERSONNEL_CLEAR", people_out), (sc.HEALTH, "GANTRY_AND_TIPPER_AVAILABLE", lambda v: v["gantry_clear"] and v["tipper_clear"]),
            (sc.CRANE, "GANTRY_LOCAL_PROTECTION", lambda v: v["ready"] and v["protection"]),
            (sc.TOOL, "COMPATIBLE_SPREADER", lambda v: v["tool_id"] == sc.SPREADER and v["compatible"]),
            (sc.TIP, "TIPPER_SAFE_FOR_LIFT", lambda v: tip_stopped(v, "RECEIVING") and upright(v)
             and not v["transport_fixed"] and (not returning or v["movement_inhibited"] and v["hatch_closed"] and v["box_door_closed"] and v["outlet_closed"]))]
        if stage in {"PRELOAD", "RAISE", "TRAVEL", "LAND"} or stage == "RELEASE" and not running:
            checks.append((sc.TOOL, "ALL_SPREADER_LOCKS", tool_locked))
        if stage in {"GRIP", "PRELOAD"} or stage == "RAISE" and not running:
            checks.append((sc.CARGO, "BOUND_BOX_AT_PICKUP", lambda v: landed(v, source) and (not returning or v["remaining_kg"] == 0)))
        if stage in {"RAISE", "TRAVEL"} or stage == "LAND" and not running:
            checks.append((sc.CRANE, "MEASURED_LOAD_IN_LIMIT", self._load_ok))
        if stage == "LAND" and running:
            cargo = self._fresh(sc.CARGO)
            checks.append((sc.CRANE, "LOAD_SUPPORTED_BEFORE_UNLOADING", lambda v: self._load_ok(v) or
                           v["load_kg"] == 0 and cargo is not None and landed(cargo.value, target)))
        if stage in {"TRAVEL", "LAND"} and not (stage == "LAND" and running):
            checks.append((sc.CARGO, "BOUND_BOX_SUSPENDED", lambda v: self._box_identity(v) and v["place"] == "AIR" and not v["supported"]))
            checks.append((sc.CRANE, "TRAVEL_HEIGHT", lambda v: v["height_m"] >= 1))
        if stage in {"RELEASE", "RETREAT"}:
            checks.extend(((sc.CARGO, "BOUND_BOX_LANDED", lambda v: landed(v, target)),
                           (sc.CRANE, "SPREADER_UNLOADED", lambda v: v["load_kg"] == 0)))
        if stage in {"RETREAT", "APPROACH"} or stage == "GRIP" and not running:
            checks.append((sc.TOOL, "SPREADER_RELEASED", tool_released))
        if not running:
            place = {"GRIP": start_place, "PRELOAD": start_place, "RAISE": start_place, "TRAVEL": start_place,
                     "LAND": target_place, "RELEASE": target_place, "RETREAT": target_place, "APPROACH": "PARK"}[stage]
            checks.append((sc.CRANE, "GANTRY_AT_ACTION_START", lambda v: v["stopped"] and v["place"] == place))
        if not returning and stage in {"GRIP", "PRELOAD", "RAISE", "TRAVEL"}:
            checks.append((sc.AREA, "RECEIVING_POSITION_CLEAR", lambda v: v["receiving_clear"]))
        extra = []
        if stage == "RAISE" and not running:
            extra.append(self._window("PRELOAD_STABLE_3S", sc.CRANE, 3000))
        return checks, extra

    def _process_conditions(self, action, running):
        checks, extra = [], []
        if action == "LOCK_SILO":
            cargo, stock, silo = (self._fresh(signal) for signal in (sc.CARGO, sc.STOCK, sc.MEASUREMENTS[self.silo]))
            checks = [(sc.STOCK, "WMS_SCOPE_AND_PROJECTED_CAPACITY", lambda v: self._stock_bound(v) and self._projected(v)),
                      (sc.MEASUREMENTS[self.silo], "SILO_LEVEL_AND_PRESSURE", lambda v: self._capacity(v, 85)),
                      (sc.HEALTH, "MATERIAL_PATH_AVAILABLE", lambda v: v[self._health_key(self.silo)]),
                      (sc.CARGO, "BOUND_BOX_AND_REMAINING_WEIGHT", lambda v: self._box_identity(v) and 0 < v["remaining_kg"] <= sc.PAYLOAD_KG)]
            extra.append(self._condition("WMS_QUANTITY_MATCHES_BOX", stock.value["expected_kg"] == cargo.value["remaining_kg"]
                           if cargo and stock else None, cargo))
            extra.append(self._condition("MEASURED_LEVEL_WITH_IN_FLIGHT_AND_EXPECTED", self._projected_level(silo.value, stock.value) < 85
                           if silo and stock else None, silo))
        elif action == "RAIL_READY":
            checks = self._rail_work() + self._receiving_checks(85) + [
                (sc.AREA, "RECEIVING_AND_LIFT_ZONE_CLEAR", lambda v: v["receiving_clear"] and v["lift_route_clear"]),
                (sc.PEOPLE, "LIFT_PERSONNEL_CLEAR", people_out),
                (sc.CRANE, "CRANE_READY", lambda v: v["ready"] and v["stopped"] and v["protection"]),
                (sc.TOOL, "MATCHING_TOOL", lambda v: v["tool_id"] == sc.SPREADER and v["compatible"] and tool_released(v)),
                (sc.TIP, "RECEIVING_POSITION_STILL_AND_SUPPORTED", lambda v: tip_stopped(v, "RECEIVING") and v["ready"] and v["protection"]),
                (sc.HEALTH, "GANTRY_AND_TIPPER_AVAILABLE", lambda v: v["gantry_clear"] and v["tipper_clear"]),
                (sc.CARGO, "BOUND_BOX_ON_WAGON", lambda v: landed(v, "WAGON"))]
            extra.append(self._window("TRAIN_STOPPED_10S", sc.RAIL, 10_000))
        elif action in {"SECURE_TRAVEL", *sc.DOOR_OPERATIONS}:
            checks = self._travel_checks(action, running)
        elif action in {"LOCK_BOX", "BOND_GROUND", "RECHECK_SETUP", "START_DUST"}:
            checks = self._room_checks() if action in {"LOCK_BOX", "BOND_GROUND"} else self._setup_checks()
            checks.extend(((sc.CARGO, "BOX_SUPPORTED_IN_ROOM", lambda v: landed(v, "TIPPER")),
                           (sc.TIP, "TIPPER_STATIONARY_IN_ROOM", lambda v: v["stopped"] and not v["feed_enabled"])))
            if action == "BOND_GROUND":
                checks.append((sc.TIP, "ALL_LOCK_POINTS_AND_OUTLET_READY", lambda v: all(v["lock_points"].values()) and v["outlet_ready"]))
            if action == "RECHECK_SETUP":
                extra.append(self._condition("NEW_REVISION_WITH_OLD_PATH_RECEIPT", self.task_revision == 2 and self.switch_receipt is not None))
                checks.extend(((sc.PATH, "OLD_PATH_DRAINED", lambda v: v["selected_silo"] == sc.A and v["retained_kg"] == 0 and not v["blocked"]),
                               (sc.FLOW, "OLD_METER_AT_ZERO", lambda v: v["silo_id"] == sc.A and v["meter_ok"] and v["kg_s"] == 0)))
        elif action in {"SET_DISTRIBUTOR", "START_SLIDE", "START_ELEVATOR", "READY_HOPPER"}:
            depth = ("SET_DISTRIBUTOR", "START_SLIDE", "START_ELEVATOR", "READY_HOPPER").index(action)
            checks = self._setup_checks() + self._receiving_checks(90) + self._path_checks(depth)
            checks.extend(((sc.DUST, "EXTRACTION_EFFECTIVE", extractor_effective),
                           (sc.TIP, "FEED_STOPPED_WHILE_PREPARING_PATH", lambda v: not v["feed_enabled"] and not v["vibrating"])))
            if action == "SET_DISTRIBUTOR":
                checks.extend(((sc.PATH, "NO_RETAINED_MATERIAL_BEFORE_SWITCH", lambda v: v["retained_kg"] == 0
                                and not v["slide_running"] and not v["elevator_running"] and not v["hopper_ready"]),
                               (sc.FLOW, "NO_FLOW_DURING_DISTRIBUTOR_START", lambda v: v["kg_s"] == 0 and v["meter_ok"])))
        elif action in sc.FEED_STARTS | {"START_VIBRATION", "VERIFY_EMPTY"}:
            checks = self._feed_checks(95 if running or action not in sc.FEED_STARTS else 90)
            extra.append(self._condition("NO_PENDING_SILO_SWITCH", self._switch_needed() is False))
            if action not in sc.FEED_STARTS:
                checks.append((sc.TIP, "DISCHARGE_PHASE_AND_ANGLE", at_feed_angle))
                extra.append(self._condition("FEED_AUTHORIZATION_LIVE", self.feed_authorized))
            else:
                extra.append(self._condition("FEED_ACTION_MATCHES_REVISION", (action == "RESUME_FEED") == (self.task_revision == 2)))
                if running:
                    checks.append((sc.TIP, "TIPPER_INSIDE_ROTATION_ENVELOPE", lambda v: 0 <= v["angle_deg"] <= 70))
                else:
                    checks.append((sc.TIP, "TIPPER_STOPPED_BEFORE_FEED", lambda v: v["stopped"] and not v["feed_enabled"] and not v["vibrating"]))
            if action == "VERIFY_EMPTY":
                checks.extend(((sc.TIP, "VIBRATION_CONFIRMED", lambda v: v["vibrating"]),
                               (sc.PEOPLE, "EMPTY_CHECK_OPERATOR_AUTHORIZED", lambda v: v["operator_authorized"])))
                extra.extend((self._condition("CUMULATIVE_TIPPING_60S", self.feed_duration_ms >= 60_000),
                              self._window("LOW_FLOW_5S", sc.FLOW, 5000)))
        elif action in sc.STOP_ACTIONS | {"DRAIN_OLD_PATH", "DRAIN_PATH", "UPRIGHT", "UNLOCK_BOX", "REMOVE_GROUND"}:
            checks, extra = self._stop_checks(action, running)
        else:
            checks = self._handover_checks(action, running)
        return checks, extra

    def _travel_checks(self, action, running):
        checks = [(sc.PEOPLE, "TRAVEL_PERSONNEL_CLEAR", people_out),
                  (sc.AREA, "TIPPER_TRAVEL_AND_ROOM_CLEAR", lambda v: v["travel_clear"] and v["room_clear"] and v["fenced"]),
                  (sc.CRANE, "GANTRY_CLEAR_3M", gantry_parked),
                  (sc.CARGO, "BOUND_BOX_SUPPORTED", lambda v: landed(v, "TIPPER")),
                  (sc.HEALTH, "TIPPER_AVAILABLE", lambda v: v["tipper_clear"])]
        if action in {"MOVE_IN", "MOVE_OUT"}:
            start = "ROOM" if action == "MOVE_OUT" else "RECEIVING"
            checks.append((sc.TIP, "TRANSPORT_FIXED_AND_SPILL_PROOF", lambda v: v["tipper_id"] == sc.TIPPER and v["ready"] and v["protection"]
                           and v["transport_fixed"] and v["spill_sealed"] and v["angle_deg"] == 0 and not v["feed_enabled"] and not v["vibrating"]))
            checks.append((sc.GROUND, "GROUND_DISCONNECTED_FOR_TRAVEL", lambda v: not v["connected"]))
            if not running:
                checks.append((sc.TIP, "TIPPER_AT_CROSSING_START", lambda v: tip_stopped(v, start)))
        else:
            place = "ROOM" if action in {"CLOSE_IN", "OPEN_OUT"} else "RECEIVING"
            checks.append((sc.TIP, "TIPPER_STILL_AND_ALIGNED", lambda v: tip_stopped(v, place) and upright(v)))
        return checks

    def _stop_checks(self, action, running):
        if action in sc.STOP_ACTIONS:
            checks = [(sc.TIP, "BOUND_TIPPER_IN_ROOM", lambda v: v["tipper_id"] == sc.TIPPER and v["place"] == "ROOM")]
            extra = []
            if action == "STOP_FOR_SWITCH":
                extra.extend((self._condition("SWITCH_REQUIRED", self._switch_needed()),
                              self._condition("SWITCH_AVAILABLE_ON_INITIAL_ROUTE", self.task_revision == 1)))
            if action == "CONFIRM_TRIP_STOP":
                extra.append(self._condition("FEED_AUTHORIZATION_WITHDRAWN", bool(self.interlock_reasons) and not self.feed_authorized))
            return checks, extra
        checks = self._room_checks()
        checks.append((sc.TIP, "ACTUAL_FEED_AND_VIBRATION_STOPPED", lambda v: not v["feed_enabled"] and not v["vibrating"]))
        if action in {"DRAIN_OLD_PATH", "DRAIN_PATH", "UPRIGHT"}:
            checks.extend(self._path_checks(1) + [(sc.FLOW, "VALID_BOUND_FLOW", self._flow_ok),
                          (sc.DUST, "EXTRACTION_EFFECTIVE", extractor_effective), (sc.GROUND, "EFFECTIVE_GROUND", grounded),
                          (sc.TIP, "ALL_LOCK_POINTS", lambda v: all(v["lock_points"].values()))])
        if action in {"UNLOCK_BOX", "REMOVE_GROUND"}:
            checks.append((sc.TIP, "UPRIGHT_TRANSPORT_FIXED_AND_SEALED", secured))
        if action == "REMOVE_GROUND":
            checks.append((sc.TIP, "UNLOADING_LOCKS_RELEASED", lambda v: not any(v["lock_points"].values())))
        if action == "UNLOCK_BOX" or action == "REMOVE_GROUND" and not running:
            checks.append((sc.GROUND, "EFFECTIVE_GROUND", grounded))
        return checks, []

    def _handover_checks(self, action, running):
        if action in {"ENTER_WAGON_CHECK", "CHECK_WAGON", "EXIT_WAGON_CHECK", "SHUNT_TRAIN"}:
            return self._rail_checks(action, running)
        checks = [(sc.AREA, "CLEANING_AREA_PROTECTED", lambda v: v["receiving_clear"] and v["ventilation_ok"] and v["dust_safe"] and v["fenced"]),
                  (sc.CARGO, "EMPTY_BOX_SUPPORTED", lambda v: landed(v, "TIPPER") and v["remaining_kg"] == 0),
                  (sc.CRANE, "GANTRY_CLEAR_3M", gantry_parked)]
        if action not in {"ISOLATE", "RELEASE_TO_CRANE"} or action == "RELEASE_TO_CRANE" and not running:
            checks.append((sc.TIP, "ISOLATED_WITH_ZERO_ENERGY", isolated))
        if action == "ISOLATE":
            checks.append((sc.TIP, "RECEIVING_POSITION_STILL_AND_SUPPORTED", lambda v: tip_stopped(v, "RECEIVING") and secured(v)))
        if action in sc.ENTRY_CLEANING | sc.CLEANING | sc.EXIT_CLEANING:
            expected = {"OUTSIDE"} if action in sc.ENTRY_CLEANING else {"INSIDE"}
            if running and action not in sc.CLEANING:
                expected = {"OUTSIDE", "INSIDE"}
            checks.append((sc.PEOPLE, "CLEANER_AUTHORIZED_AND_SUPERVISED", lambda v: v["cleaner_id"] == sc.CLEANER and v["cleaner_authorized"]
                           and v["ppe"] and v["monitor"] and v["others_clear"] and v["inspector_at"] == "OUTSIDE" and v["cleaner_at"] in expected))
        else:
            checks.append((sc.PEOPLE, "PERSONNEL_OUTSIDE", people_out))
        if action == "ENTER_REWORK":
            checks.append((sc.LOG, "REWORK_REQUIRED", lambda v: self.handover is not None and not self._handover_ok(self.handover.value)))
        if action in {"CLOSE_HATCH", "RELEASE_TO_CRANE"}:
            checks.append((sc.LOG, "HANDOVER_ACCEPTED", lambda v: self.handover is not None
                           and self._handover_ok(self.handover.value) and v["handover_record"] == self.handover.value["handover_record"]
                           and self._handover_ok(v)))
        if action == "RELEASE_TO_CRANE":
            checks.append((sc.TIP, "HATCH_AND_BOX_DOOR_CLOSED", lambda v: v["hatch_closed"] and v["box_door_closed"] and v["outlet_closed"] and v["movement_inhibited"]))
        return checks

    def _rail_checks(self, action, running):
        checks = [(sc.CRANE, "GANTRY_CLEAR_3M", gantry_parked), (sc.TOOL, "SPREADER_RELEASED", tool_released),
                  (sc.CARGO, "EMPTY_BOX_RETURNED_TO_BOUND_WAGON", lambda v: landed(v, "WAGON") and v["remaining_kg"] == 0),
                  (sc.AREA, "RAIL_WORK_CLEAR", lambda v: v["rail_clear"])]
        if action == "SHUNT_TRAIN":
            checks.extend(((sc.PEOPLE, "PERSONNEL_OUTSIDE", people_out),
                           (sc.LOG, "WAGON_CHECK_VERIFIED", self._wagon_ok),
                           (sc.TRACK, "ROUTE_CROSSING_AND_SWEEP_CLEAR", lambda v: v["train_id"] == sc.TRAIN and v["route_clear"]
                            and v["crossing_clear"] and v["encroachment_clear"]),
                           (sc.RAIL, "BOUND_SHUNT_AUTHORITY", lambda v: v["train_id"] == sc.TRAIN and v["wagon_id"] == sc.WAGON and v["shunt_authority"])))
            if not running:
                checks.extend(self._rail_work())
            return checks
        checks.extend(self._rail_work())
        expected = {"WAGON"} if action != "ENTER_WAGON_CHECK" else {"OUTSIDE"}
        if running and action != "CHECK_WAGON":
            expected = {"OUTSIDE", "WAGON"}
        checks.append((sc.PEOPLE, "WAGON_INSPECTOR_PROTECTED", lambda v: v["others_clear"] and v["cleaner_at"] == "OUTSIDE"
                       and v["inspector_id"] == sc.INSPECTOR and v["inspector_authorized"] and v["ppe"] and v["inspector_at"] in expected))
        return checks

    @staticmethod
    def _clean_ok(v):
        return v["box_id"] == sc.BOX and bool(v["clean_record"]) and v["cleaned"] and v["tools_out"] == v["tools_back"] and v["tools_out"] > 0

    def _handover_inspected(self, v):
        return self._clean_ok(v) and bool(v["handover_record"])

    def _handover_ok(self, v):
        return self._handover_inspected(v) and v["handover_ok"] and v["residue_clear"] and v["spillage_clear"]

    @staticmethod
    def _wagon_ok(v):
        return v["wagon_id"] == sc.WAGON and v["returned_box_id"] == sc.BOX and bool(v["wagon_record"]) and v["wagon_checked"]

    def _lift_completion(self, action):
        direction, stage = action.split("_", 1)
        start, end, target = ("WAGON", "RECEIVING", "TIPPER") if direction == "UNLOAD" else ("RECEIVING", "WAGON", "WAGON")
        at = lambda place: lambda v: v["stopped"] and v["place"] == place
        return {
            "APPROACH": [(sc.CRANE, at(start)), (sc.CARGO, lambda v: landed(v, "TIPPER"))],
            "GRIP": [(sc.TOOL, tool_locked)],
            "PRELOAD": [(sc.CRANE, lambda v: at(start)(v) and v["preload"] and self._load_ok(v))],
            "RAISE": [(sc.CRANE, lambda v: at(start)(v) and v["height_m"] >= 1 and self._load_ok(v)),
                      (sc.CARGO, lambda v: self._box_identity(v) and v["place"] == "AIR" and not v["supported"])],
            "TRAVEL": [(sc.CRANE, at(end))],
            "LAND": [(sc.CARGO, lambda v: landed(v, target)), (sc.CRANE, lambda v: at(end)(v) and v["load_kg"] == 0)],
            "RELEASE": [(sc.TOOL, tool_released)],
            "RETREAT": [(sc.CRANE, gantry_parked)],
        }[stage]

    def _completion_rules(self, action):
        if action.startswith(("UNLOAD_", "RETURN_")):
            return self._lift_completion(action)
        if action in {"MOVE_IN", "MOVE_OUT"}:
            place = "ROOM" if action == "MOVE_IN" else "RECEIVING"
            return [(sc.TIP, lambda v: tip_stopped(v, place) and secured(v))]
        if action in sc.DOOR_OPERATIONS:
            return []
        return {
            "LOCK_SILO": [(sc.STOCK, lambda v: self._stock_bound(v) and bool(v["lock_id"]))],
            "RAIL_READY": [(sc.RAIL, rail_stopped)],
            "SECURE_TRAVEL": [(sc.TIP, secured)],
            "LOCK_BOX": [(sc.TIP, lambda v: all(v["lock_points"].values()) and v["outlet_ready"])],
            "BOND_GROUND": [(sc.GROUND, grounded)],
            "RECHECK_SETUP": [(sc.CARGO, lambda v: landed(v, "TIPPER")), (sc.TIP, lambda v: tip_stopped(v, "ROOM")), (sc.GROUND, grounded)],
            "START_DUST": [(sc.DUST, extractor_effective)],
            "SET_DISTRIBUTOR": [(sc.PATH, self._selected), (sc.FLOW, lambda v: self._flow_ok(v) and v["kg_s"] == 0)],
            "START_SLIDE": [(sc.PATH, lambda v: v["slide_running"] and v["air_kpa"] >= 25)],
            "START_ELEVATOR": [(sc.PATH, lambda v: v["elevator_running"])],
            "READY_HOPPER": [(sc.PATH, lambda v: v["hopper_ready"])],
            "TIP_FEED": [(sc.TIP, at_feed_angle)],
            "RESUME_FEED": [(sc.TIP, at_feed_angle)],
            "START_VIBRATION": [(sc.TIP, lambda v: v["vibrating"])],
            "VERIFY_EMPTY": [(sc.LOG, lambda v: v["box_id"] == sc.BOX and bool(v["empty_record"]) and v["empty_confirmed"]),
                             (sc.CARGO, lambda v: self._box_identity(v) and v["remaining_kg"] == 0)],
            "STOP_FOR_SWITCH": [(sc.TIP, self._feed_stopped)],
            "DRAIN_OLD_PATH": [(sc.PATH, lambda v: self._selected(v) and v["retained_kg"] == 0
                                             and not v["hopper_ready"] and not v["elevator_running"] and not v["slide_running"]),
                               (sc.CARGO, lambda v: landed(v, "TIPPER") and 0 < v["remaining_kg"] < sc.PAYLOAD_KG)],
            "STOP_FEED": [(sc.TIP, self._feed_stopped)],
            "CONFIRM_TRIP_STOP": [(sc.TIP, self._feed_stopped)],
            "DRAIN_PATH": [(sc.PATH, lambda v: self._selected(v) and v["retained_kg"] == 0
                                             and not v["hopper_ready"] and not v["elevator_running"] and not v["slide_running"]),
                           (sc.CARGO, lambda v: landed(v, "TIPPER") and v["remaining_kg"] == 0)],
            "UPRIGHT": [(sc.TIP, secured)],
            "UNLOCK_BOX": [(sc.TIP, lambda v: not any(v["lock_points"].values()) and secured(v))],
            "REMOVE_GROUND": [(sc.GROUND, lambda v: not v["connected"])],
            "ISOLATE": [(sc.TIP, isolated)],
            "ENTER_CLEAN": [(sc.PEOPLE, lambda v: v["cleaner_at"] == "INSIDE")],
            "CLEAN_BOX": [(sc.LOG, self._clean_ok)],
            "EXIT_CLEAN": [(sc.PEOPLE, people_out), (sc.LOG, self._clean_ok)],
            "VERIFY_HANDOVER": [(sc.LOG, self._handover_inspected)],
            "ENTER_REWORK": [(sc.PEOPLE, lambda v: v["cleaner_at"] == "INSIDE")],
            "CLEAN_REWORK": [(sc.LOG, lambda v: self._clean_ok(v) and v["clean_record"] != self.handover.value["clean_record"])],
            "EXIT_REWORK": [(sc.PEOPLE, people_out), (sc.LOG, self._clean_ok)],
            "REVERIFY_HANDOVER": [(sc.LOG, lambda v: self._handover_ok(v) and v["handover_record"] != self.handover.value["handover_record"])],
            "CLOSE_HATCH": [(sc.TIP, lambda v: v["hatch_closed"] and v["box_door_closed"] and v["outlet_closed"])],
            "RELEASE_TO_CRANE": [(sc.TIP, lambda v: tip_stopped(v, "RECEIVING") and upright(v) and v["movement_inhibited"]
                                 and not v["transport_fixed"] and not v["energy_isolated"])],
            "ENTER_WAGON_CHECK": [(sc.PEOPLE, lambda v: v["inspector_at"] == "WAGON")],
            "CHECK_WAGON": [(sc.LOG, self._wagon_ok)],
            "EXIT_WAGON_CHECK": [(sc.PEOPLE, people_out)],
            "SHUNT_TRAIN": [(sc.TRACK, track_exit), (sc.RAIL, lambda v: v["train_id"] == sc.TRAIN and v["speed_kmh"] == 0 and v["braked"])],
        }[action]

    @staticmethod
    def _feed_stopped(v):
        return v["stopped"] and not v["feed_enabled"] and not v["vibrating"]

    def _completion_facts(self, permit, completion_ms):
        action = permit.action
        evidence = []
        if action in sc.DOOR_OPERATIONS:
            proof = super()._completion_facts(permit, completion_ms)
            if proof is None:
                return None
            evidence.extend(proof)
        for signal, predicate in self._completion_rules(action):
            fact = self._fresh(signal)
            if (fact is None or fact.event_id == permit.motion_facts.get(signal) or
                    not permit.motion_ms <= fact.ts_ms <= completion_ms or not predicate(fact.value)):
                return None
            evidence.append(fact)
        windows = {"START_DUST": ("EXTRACTION_STABLE_3S", sc.DUST, 3000),
                   "DRAIN_OLD_PATH": ("PATH_ZERO_FLOW", sc.FLOW, 5000), "DRAIN_PATH": ("PATH_ZERO_FLOW", sc.FLOW, 30_000),
                   "VERIFY_EMPTY": ("LOW_FLOW_5S", sc.FLOW, 5000)}
        if action.endswith("_RETREAT"):
            windows[action] = ("GANTRY_CLEAR_5S", sc.CRANE, 5000)
        if action.endswith("_PRELOAD"):
            windows[action] = ("PRELOAD_STABLE_3S", sc.CRANE, 3000)
        if action in windows:
            key, signal, duration = windows[action]
            since = 0 if action == "VERIFY_EMPTY" else permit.motion_ms
            if self._window(key, signal, duration, since)["result"] != "PASS":
                return None
            window = self.windows[key]
            if window.latest.ts_ms > completion_ms:
                return None
            evidence.extend((window.first, window.latest))
        if action in {"DRAIN_OLD_PATH", "DRAIN_PATH"}:
            balance = self._balance()
            if balance is None:
                return None
            evidence.extend(balance)
        if action == "RECHECK_SETUP":
            evidence.extend(self._fresh(signal) for signal in (sc.PATH, sc.FLOW, sc.DOOR, sc.AREA, sc.PEOPLE, sc.HEALTH))
        return tuple({fact.event_id: fact for fact in evidence}.values())

    def _balance(self):
        cargo, a, b = (self._fresh(signal) for signal in (sc.CARGO, sc.SILO_A, sc.SILO_B))
        if not cargo or not a or not b or not self._box_identity(cargo.value):
            return None
        if (a.value["silo_id"], b.value["silo_id"]) != (sc.A, sc.B):
            return None
        if abs(a.value["task_received_kg"] + b.value["task_received_kg"] + cargo.value["remaining_kg"] - sc.PAYLOAD_KG) > 1:
            return None
        if self.task_revision == 1 and b.value["task_received_kg"] != 0:
            return None
        if self.switch_receipt and a.value["task_received_kg"] != self.old_received_kg:
            return None
        return cargo, a, b

    def _on_completed(self, permit):
        action = permit.action
        gate = self.actions[action].step_id
        if sc.GATE_ACTIONS[gate] == action:
            self.gates[gate] = permit.receipt_id
        if action in sc.HANDOVER_CHECKS:
            self.handover = self.facts[sc.LOG]
            accepted = self._handover_ok(self.handover.value)
            if action == "VERIFY_HANDOVER":
                self.rework_required = not accepted
            self._record("HANDOVER_INSPECTED", accepted=accepted,
                         receipt_id=permit.receipt_id, evidence=[self.handover.event_id])
        if action in sc.FEED_STARTS:
            self.windows.pop("LOW_FLOW_5S", None)
            self.feed_authorized = True
            self.feed_sample = self._fresh(sc.TIP)
            self.interlock_reasons = []
            resumed = action == "RESUME_FEED"
            self._record("FEED_AUTHORIZED", silo_id=self.silo, resumed=resumed, receipt_id=permit.receipt_id)
        if action in sc.STOP_ACTIONS:
            self.feed_authorized = False
            self.feed_sample = None
            self.switch_pending = self.switch_pending or action == "STOP_FOR_SWITCH"
            self._record("PHYSICAL_FEED_STOP_VERIFIED", silo_id=self.silo, receipt_id=permit.receipt_id)
        if action in {"DRAIN_OLD_PATH", "DRAIN_PATH"}:
            balance = self._balance()
            self._record("MATERIAL_PATH_DRAINED", silo_id=self.silo, receipt_id=permit.receipt_id,
                         remaining_kg=balance[0].value["remaining_kg"], old_silo_received_kg=balance[1].value["task_received_kg"],
                         new_silo_received_kg=balance[2].value["task_received_kg"])

    def _dispatch(self, method, path, source, body):
        if method == "POST" and path == f"{door.API}/tasks/{self.task_id}/silo-switch":
            self._authorize(source, door.PSMS)
            self._review()
            return self._switch_silo(body)
        return super()._dispatch(method, path, source, body)

    def _switch_silo(self, body):
        receipt = body["drain_receipt_id"]
        if (body["task_revision"], body["new_silo_id"]) != (1, sc.B) or self.task_revision != 1:
            raise door.ContractError(409, "SILO_SWITCH_SCOPE_MISMATCH")
        if self.owners or self.door_owner or self.feed_authorized:
            raise door.ContractError(409, "ACTIVE_OR_UNRECONCILED_RESOURCES")
        drain = self.receipts.get(receipt)
        if drain is None or drain.action != "DRAIN_OLD_PATH" or not self.switch_pending:
            raise door.ContractError(409, "OLD_PATH_RECEIPT_REQUIRED")
        balance = self._balance()
        checks = self._assess(self._setup_checks() + [(sc.PATH, "OLD_PATH_EMPTY", lambda v: self._selected(v) and v["retained_kg"] == 0
                              and not v["blocked"] and not v["hopper_ready"]), (sc.TIP, "FEED_STOPPED", self._feed_stopped),
                             (sc.SILO_B, "NEW_SILO_AVAILABLE", lambda v: v["silo_id"] == sc.B and v["available"] and v["level_pct"] < 85
                              and -2 <= v["pressure_kpa"] <= 2), (sc.HEALTH, "NEW_PATH_AVAILABLE", lambda v: v["path_b_clear"])])
        checks.append(self._window("PATH_ZERO_FLOW", sc.FLOW, 5000))
        if balance is None or self._decision(checks) != "PASS":
            raise door.ContractError(409, "SWITCH_PHYSICAL_EVIDENCE_UNPROVEN")
        self.switch_receipt = receipt
        self.old_received_kg = balance[1].value["task_received_kg"]
        self.task_revision = 2
        self.silo = sc.B
        self.switch_pending = False
        self.windows.pop("PATH_ZERO_FLOW", None)
        self.windows.pop("LOW_FLOW_5S", None)
        self._record("SILO_TARGET_REVISED", old_silo=sc.A, new_silo=sc.B, drain_receipt_id=receipt,
                     evidence=sorted({check["evidence_ref"] for check in checks if check["evidence_ref"]}))
        return {"task_revision": self.task_revision, "silo_id": self.silo, "drain_receipt_id": receipt}

    def _reconcile(self, source, body):
        self._authorize(source, door.PSMS)
        permit = self._permit(body["permit_id"])
        resource = self._resource(permit.action)
        if (permit.state != "REVOKED" or self.owners.get(resource) != permit.permit_id or body["task_id"] != self.task_id
                or body["permit_revision"] != permit.revision):
            raise door.ContractError(409, "RECONCILIATION_SCOPE_MISMATCH")
        if not permit.stop_reported or self.now_ms < permit.start_until_ms:
            raise door.ContractError(409, "RECONCILIATION_EVIDENCE_MISSING")
        if permit.action in {"MOVE_IN", "MOVE_OUT"}:
            place = "RECEIVING" if permit.action == "MOVE_IN" else "ROOM"
            checks = [(sc.TIP, "TIPPER_STOPPED_AT_ORIGIN", lambda v: tip_stopped(v, place) and secured(v)),
                      (sc.ZONE, "TIPPER_AND_BOX_CLEAR_OF_DOOR", lambda v: v["other_targets_clear"] and self._before_door(permit.action, v))]
        elif permit.action in sc.FEED_STARTS | {"START_VIBRATION", "VERIFY_EMPTY"}:
            checks = [(sc.TIP, "FEED_AND_VIBRATION_STOPPED", self._feed_stopped),
                      (sc.CARGO, "BOUND_BOX_SUPPORTED", lambda v: landed(v, "TIPPER"))]
        else:
            checks = []
        proof = self._assess(checks)
        if not proof or self._decision(proof) != "PASS" or any(self.facts[signal].event_id == permit.revocation_facts.get(signal)
                                                               for signal, _, _ in checks):
            raise door.ContractError(409, "SAFE_PHYSICAL_STATE_UNPROVEN")
        self._record("RECONCILED", permit_id=permit.permit_id, evidence=[entry["evidence_ref"] for entry in proof])
        self._release_resources(permit)
        return {"permit_state": permit.state, "reservation_released": True, "receipt_id": None}

    def _timeline_view(self):
        records = [{"action": permit.action, "task_revision": permit.task_revision, "receipt_id": receipt}
                   for receipt, permit in self.receipts.items()]
        balance = self._balance()
        cargo = self._fresh(sc.CARGO)
        return {**super()._timeline_view(), "task_revision": self.task_revision, "silo_id": self.silo,
                "verified_gate_receipts": {gate: self.gates[gate] for gate in sc.GATE_ACTIONS if gate in self.gates},
                "verified_actions": records, "resource_owners": dict(self.owners), "box_place": self.box_place,
                "box_place_confirmed": cargo is not None and self._box_identity(cargo.value),
                "feed_authorized": self.feed_authorized, "tipping_ms": self.feed_duration_ms, "interlock_reasons": self.interlock_reasons,
                "received_kg": {sc.A: balance[1].value["task_received_kg"], sc.B: balance[2].value["task_received_kg"]} if balance else None,
                "train_exit_verified": "B-15" in self.gates}
