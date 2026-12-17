"""C-series tanker safety checks and simulated evidence verification."""
from collections import deque

from . import door_interlock_sim as door
from . import fly_ash_road_scene as sc
from . import steel_road_scene as road
from .road_evidence import arrived, barrier_checks, gate_open, pose, route_checks, update_footprint, within

SCHEMA = sc.initial_frames()
WEIGHING = {"WEIGH_TARE", "WEIGH_GROSS"}
SEALING = {"ENTER_SEAL", "SEAL_LID", "DISCONNECT_GROUND", "EXIT_SEAL"}
GROUNDING = {"ENTER_GROUND", "CONNECT_GROUND", "EXIT_GROUND"}
PARTIAL_DISCHARGE = {"OPEN_VALVE", "START_FEED"}


def valid_frame(signal, value):
    for key, sample in SCHEMA[signal].items():
        observed = value.get(key)
        if door.number(sample) and key not in {"revision", "tools_out", "tools_back"}:
            if not door.number(observed) or (observed < 0 and key not in {"rear_m", "front_m", "pressure_kpa", "live_net_kg"}):
                return False
        elif type(observed) is not type(sample):
            return False
    if signal == sc.TRUCK_STATE:
        return abs(value["front_m"] - value["rear_m"] - sc.LENGTH_M) <= 0.10 and value["gross_limit_kg"] > 0
    if signal == sc.TRAFFIC:
        return all(set(value[key]) == set(SCHEMA[signal][key]) and all(type(v) is bool for v in value[key].values())
                   for key in ("roads_clear", "nodes_clear"))
    if signal in sc.GATE_SPANS or signal == sc.DISCHARGE:
        if value["open_limit"] and value["closed_limit"]:
            return False
    if signal == sc.DISCHARGE:
        return not (value["feeder_running"] and value["feeder_stopped"]) and (not value["feeding"] or value["feeder_running"])
    if signal == sc.SPOUT:
        return not (value["upper_limit"] and value["lower_limit"]) and not (value["sealed"] and value["detached"])
    return True


def truck_bound(v):
    return (v["truck_id"], v["order"], v["model"]) == (sc.TRUCK, sc.ORDER, "TANKER") and v["roadworthy"]


def at(v, node):
    return within(v, sc.NODES[node]) and v["braked"] and v["speed_kmh"] == 0


def spout_bound(v):
    return (v["spout_id"], v["bay_id"], v["vehicle_id"]) == (sc.SPOUT_ID, sc.BAY, sc.TRUCK)


def aligned(v):
    return spout_bound(v) and v["aligned"] and v["alignment_error_m"] <= 0.10 and v["anti_pinch_ok"]


def spout_up(v):
    return spout_bound(v) and v["upper_limit"] and not v["moving"] and v["detached"] and not v["sealed"]


def spout_docked(v):
    return aligned(v) and v["lower_limit"] and not v["moving"] and v["sealed"] and not v["detached"]


def ground_bound(v):
    return (v["vehicle_id"], v["clamp_id"]) == (sc.TRUCK, sc.GROUND_TOOL)


def grounded(v):
    return ground_bound(v) and v["connected"] and not v["detached"] and v["tested"] and v["resistance_ohm"] <= 4


def ground_detached(v):
    return ground_bound(v) and not v["connected"] and v["detached"]


def effective_dust(v):
    return (v["bay_id"] == sc.BAY and v["running"] and not v["fault"] and not v["maintenance"]
            and v["effective_measurement_valid"] and v["pressure_diff_pa"] >= 600)


def unit_bound(v):
    return (v["silo_id"], v["valve_id"], v["feeder_id"]) == (sc.SILO, sc.VALVE, sc.FEEDER)


def unit_safe(v):
    return (unit_bound(v) and v["closed_limit"] and v["feeder_stopped"] and not v["feeding"]
            and v["flow_kg_s"] == 0 and not v["leak_detected"])


def workers_clear(v):
    return v["others_clear"] and v["worker_at"] == "OUTSIDE" and v["guide_id"] == sc.GUIDE and v["guide_at"] == "SAFE"


def dock_clear(v):
    return workers_clear(v) and v["driver_id"] == sc.DRIVER and v["driver_at"] == "SAFE"


def stock_bound(v):
    return (v["truck_id"], v["order"], v["batch_id"], v["silo_id"], v["bay_id"], v["revision"], v["material"]) == (
        sc.TRUCK, sc.ORDER, sc.BATCH, sc.SILO, sc.BAY, 1, "FLY_ASH")


class FlyAshRoadSimulation(door.DoorInterlockSimulation):
    task_id = sc.TASK
    process_version = sc.PROCESS_VERSION
    signals = sc.SIGNALS
    actions = sc.ACTIONS
    _valid_frame = staticmethod(valid_frame)

    def __init__(self):
        super().__init__()
        self.owners = {}
        self.truck_resources = set()
        self.windows = {}
        self.flow_samples = deque()
        self.tare = self.gross = self.plan = self.seal = self.final_weight = None
        self.dock_pose = None
        self.work_locked = False
        self.valve_guarded = self.fill_live = False
        self.extraction_guarded = self.spout_guarded = False
        self.preparation_losses = ()
        self.feedback_warnings = set()
        self.stop_reasons = []
        self.stop_fault = False
        self.reduction_due = False

    def _validate_action_scope(self, action, body):
        if any(body.get(key) != value for key, value in sc.action_scope(action).items()):
            raise door.ContractError(409, "TANKER_ACTION_SCOPE_MISMATCH")

    def dependencies(self, action):
        if action == "CONFIRM_FEED_STOP" and "START_FEED" not in self._completed():
            return ("OPEN_VALVE",) if "OPEN_VALVE" in self._completed() else ()
        return self.actions[action].predecessors

    def _predecessors_complete(self, action, predecessors):
        completed = self._completed()
        expected = [completed.get(name) for name in self.dependencies(action)]
        return None not in expected and len(predecessors) == len(expected) and set(predecessors) == set(expected)

    def _completed(self):
        return {permit.action: receipt for receipt, permit in self.receipts.items()}

    def _resources(self, action):
        if action in sc.ROADS:
            leg = sc.ROADS[action]
            return (sc.TRUCK, leg.resource, leg.origin, leg.target) + ((leg.gate,) if leg.gate else ()) + (("shared-crossing",) if leg.crossing else ())
        if action in sc.GATES:
            return (sc.GATES[action][0],)
        if action in WEIGHING:
            return sc.TRUCK, "TARE_SCALE" if action == "WEIGH_TARE" else "GROSS_SCALE"
        if action in sc.STOP_ACTIONS:
            return ("LOADER_PROTECTIVE_STOP",)
        if action == "LOCK_LOADING":
            return sc.TRUCK, sc.BAY, sc.SILO
        return sc.TRUCK, sc.BAY, sc.SPOUT_ID

    def _reserve_resources(self, permit):
        resources = self._resources(permit.action)
        self.owners.update({key: permit.permit_id for key in resources})
        self._record("RESOURCE_RESERVATION", permit_id=permit.permit_id, resources=list(resources))

    def _release_resources(self, permit):
        released = [key for key in self._resources(permit.action) if self.owners.get(key) == permit.permit_id]
        for key in released:
            del self.owners[key]
        if released:
            self._record("RESOURCE_RELEASED", permit_id=permit.permit_id, resources=released)

    def _sample_window(self, key, fact, passes, restarted):
        if not passes:
            self.windows.pop(key, None)
            return
        first, last = self.windows.get(key, (fact, fact))
        if restarted or fact.seq != last.seq + 1 or fact.ts_ms - last.ts_ms > 1000:
            first = fact
        self.windows[key] = first, fact

    def _window(self, key, signal, duration, since=0):
        fact = self._fresh(signal)
        first, latest = self.windows.get(key, (None, None))
        value = (latest == fact and first is not None and self.now_ms - fact.ts_ms <= 1000
                 and fact.ts_ms - max(first.ts_ms, since) >= duration) if fact else None
        return self._condition(key, value, fact)

    def _docked(self, v):
        return truck_bound(v) and at(v, sc.BAY) and not v["driver_at_controls"] and (self.dock_pose is None or pose(v) == self.dock_pose)

    def _observe_fact(self, signal, previous, current, restarted):
        good = self._fresh(signal) is not None
        if signal == sc.TRUCK_STATE:
            stable = good and truck_bound(current.value) and current.value["braked"] and current.value["speed_kmh"] == 0
            still = previous is not None and previous.usable and pose(previous.value) == pose(current.value)
            self._sample_window("TRUCK_STOPPED_5S", current, stable, restarted or not still)
            if good and truck_bound(current.value):
                update_footprint(self, current, sc.NODES, sc.GATE_SPANS, sc.ROADS)
            if not good or not self._docked(current.value):
                self.windows.pop("VALID_METER_5S", None)
        if signal == sc.DUST:
            self._sample_window("EXTRACTION_STABLE_3S", current, good and effective_dust(current.value), restarted)
        if signal == sc.WEIGHT:
            truck = self._fresh(sc.TRUCK_STATE)
            empty = good and self._valid_weight(current.value) and current.value["stable"] and abs(current.value["live_net_kg"]) <= 20 and current.value["flow_kg_s"] == 0
            self._sample_window("VALID_METER_5S", current, empty and truck is not None and self._docked(truck.value), restarted)
            if self.fill_live and good and self._valid_weight(current.value):
                if restarted or previous is None or current.seq != previous.seq + 1 or current.ts_ms - previous.ts_ms > 1000:
                    self.flow_samples.clear()
                if self.flow_samples and self.flow_samples[-1].ts_ms == current.ts_ms:
                    self.flow_samples.pop()
                self.flow_samples.append(current)
                cutoff = current.ts_ms - 10_000
                while len(self.flow_samples) > 1 and self.flow_samples[1].ts_ms <= cutoff:
                    self.flow_samples.popleft()
            elif not good:
                self.flow_samples.clear()
        if signal in {sc.SPOUT, sc.DISCHARGE, sc.WEIGHT, sc.DUST}:
            spout, unit, weight, dust = (self._fresh(key) for key in (sc.SPOUT, sc.DISCHARGE, sc.WEIGHT, sc.DUST))
            dry = (spout and unit and weight and dust and spout_up(spout.value) and not spout.value["drip_detected"] and unit_safe(unit.value)
                   and self._valid_weight(weight.value) and weight.value["flow_kg_s"] == 0 and not dust.value["running"] and not dust.value["fault"])
            if not dry or restarted:
                self.windows.pop("NO_DRIP_10S", None)
            if signal == sc.SPOUT:
                self._sample_window("NO_DRIP_10S", current, dry, restarted)

    def _valid_weight(self, v):
        return (self.tare is not None and (v["vehicle_id"], v["bay_id"], v["scale_id"], v["tare_ticket_id"]) ==
                (sc.TRUCK, sc.BAY, sc.METER, self.tare.value["ticket_id"]) and v["meter_valid"] and v["zero_valid"]
                and v["tare_reference_kg"] == self.tare.value["kg"] and 0 < v["live_gross_kg"] <= v["capacity_kg"]
                and v["live_net_kg"] >= -20 and abs(v["live_gross_kg"] - v["tare_reference_kg"] - v["live_net_kg"]) <= 10
                and v["flow_kg_s"] <= sc.FLOW_BOUND_KG_S)

    def _flow_estimate(self):
        if len(self.flow_samples) < 2 or self.flow_samples[-1].ts_ms - self.flow_samples[0].ts_ms < 10_000:
            return sc.FLOW_BOUND_KG_S, "configured_upper_bound"
        cutoff = self.flow_samples[-1].ts_ms - 10_000
        kg_ms = sum(previous.value["flow_kg_s"] * (current.ts_ms - max(previous.ts_ms, cutoff))
                    for previous, current in zip(self.flow_samples, list(self.flow_samples)[1:]))
        return kg_ms / 10_000, "average_10s"

    def _prediction(self, weight):
        flow, source = self._flow_estimate()
        target = self.plan.value["planned_kg"]
        net = weight["live_net_kg"]
        return dict(net_kg=net, target_kg=target, estimated_kg_s=flow, flow_source=source,
                    pre_stop_kg=target - max(50, flow * sc.STOP_LAG_S), seconds_to_target=(target - net) / flow if flow > 0 else None)

    def _action_timeout_ms(self, action):
        if action == "START_DUST":
            return 13_001
        if action in {"LOWER_SPOUT", "RAISE_SPOUT", "OPEN_VALVE", "CONFIRM_VALVE_CLOSED"} or action in sc.GATES:
            return 15_001
        return super()._action_timeout_ms(action)

    def _review(self):
        self._watch_feedback()
        self._watch_preparation()
        if self.valve_guarded and not self.stop_reasons:
            checks = []
            self._live_checks(lambda signal, key, predicate: checks.append(self._check(signal, key, predicate)))
            checks.append(self._check(sc.DISCHARGE, "BOUND_VALVE_OPEN", lambda v: unit_bound(v) and v["open_limit"]))
            if self.fill_live:
                checks.append(self._check(sc.DISCHARGE, "FEEDING_CONFIRMED", lambda v: v["feeder_running"] and v["feeding"]))
            elif not any(p.action == "START_FEED" and p.state == "IN_PROGRESS" for p in self.permits.values()):
                checks.append(self._check(sc.DISCHARGE, "NO_UNAUTHORIZED_FEEDING", lambda v: not v["feeding"]))
            reasons = self._failed_keys(checks)
            last_weight = self.facts.get(sc.WEIGHT)
            if last_weight and self.now_ms - last_weight.ts_ms > 1000:
                reasons.append("LIVE_WEIGHT_STALE_OVER_1S")
            weight, truck = self._fresh(sc.WEIGHT), self._fresh(sc.TRUCK_STATE)
            prediction = self._prediction(weight.value) if weight and self._valid_weight(weight.value) else None
            if prediction is not None:
                if truck and weight.value["live_gross_kg"] >= self._gross_limit(truck.value):
                    reasons.append("GROSS_LIMIT_REACHED")
                if prediction["net_kg"] >= prediction["target_kg"]:
                    reasons.append("TARGET_NET_REACHED")
                if reasons:
                    self._require_stop(reasons, checks, prediction, fault=True)
                elif prediction["net_kg"] >= prediction["pre_stop_kg"]:
                    self._require_stop(["PREDICTED_CUTOFF_REACHED"], checks, prediction)
                elif not self.reduction_due and prediction["seconds_to_target"] is not None and prediction["seconds_to_target"] <= 3:
                    self.reduction_due = True
                    self._record("REDUCE_FEED_DUE", evidence=[weight.event_id], **prediction)
            elif reasons:
                self._require_stop(reasons, checks, prediction, fault=True)
        super()._review()

    def _watch_feedback(self):
        for permit in self.permits.values():
            action = permit.action
            if permit.state != "IN_PROGRESS" or self._action_timeout_ms(action) > 15_001:
                continue
            age = self.now_ms - permit.motion_ms
            if age <= 5000:
                continue
            feedback_pending = any(self._motion_evidence(permit, signal, predicate, self.now_ms) is None
                                   for signal, predicate in self._completion_rules(permit))
            if feedback_pending and permit.permit_id not in self.feedback_warnings:
                self.feedback_warnings.add(permit.permit_id)
                self._record("PHYSICAL_FEEDBACK_DELAYED", permit_id=permit.permit_id, action=action, elapsed_ms=age)
            if action == "START_DUST" and age > 10_000:
                first, _ = self.windows.get("EXTRACTION_STABLE_3S", (None, None))
                if first is None or first.ts_ms > permit.motion_ms + 10_000:
                    self._revoke(permit, ["EXTRACTION_FEEDBACK_TIMEOUT"])

    def _watch_preparation(self):
        if not self.extraction_guarded or self.valve_guarded:
            return
        checks = [self._check(sc.DUST, "EXTRACTION_EFFECTIVE", effective_dust),
                  self._check(sc.GROUND, "GROUND_EFFECTIVE", grounded),
                  self._check(sc.TRUCK_STATE, "TANKER_STILL_AT_SAVED_DOCK", self._docked),
                  self._check(sc.PEOPLE, "LOADING_PERSONNEL_CLEAR", dock_clear),
                  self._check(sc.AREA, "WORK_AREA_PROTECTED", self._area_clear)]
        raising = any(permit.action == "RAISE_SPOUT" and permit.state == "IN_PROGRESS" for permit in self.permits.values())
        if self.spout_guarded and not raising:
            checks.append(self._check(sc.SPOUT, "SPOUT_LOWERED_AND_SEALED", spout_docked))
        reasons = tuple(self._failed_keys(checks))
        if reasons and reasons != self.preparation_losses:
            self._record("LOADING_PREPARATION_CONDITIONS_LOST", reasons=list(reasons),
                         evidence=sorted({check["evidence_ref"] for check in checks if check["evidence_ref"]}))
        self.preparation_losses = reasons

    def _require_stop(self, reasons, checks, prediction=None, *, fault=False):
        if self.stop_reasons:
            return
        self.stop_reasons = reasons
        self.stop_fault = fault
        self.fill_live = False
        self._record("FEED_AUTHORIZATION_WITHDRAWN", reasons=reasons, fault=fault, prediction=prediction,
                     evidence=sorted({check["evidence_ref"] for check in checks if check["evidence_ref"]}))

    def _revoke(self, permit, reasons):
        if permit.action in PARTIAL_DISCHARGE and permit.motion_ms is not None:
            self._require_stop(reasons, self._conditions(permit.action, permit), fault=True)
        super()._revoke(permit, reasons)

    def _check(self, signal, key, predicate):
        fact = self._fresh(signal)
        return self._condition(key, bool(predicate(fact.value)) if fact else None, fact)

    def _gross_limit(self, truck):
        return min(truck["gross_limit_kg"], sc.GROSS_LIMIT_KG, road.SCALE_LIMIT_KG)

    def _plan_fits(self, planned, truck, tare, silo_kg):
        return 0 < planned <= min(self._gross_limit(truck) - tare, sc.TANK_LIMIT_KG, silo_kg)

    def _area_clear(self, v):
        return v["bay_id"] == sc.BAY and v["fenced"] and v["warning"] and v["route_clear"] and v["pinch_clear"]

    def _source_checks(self, check, *, locked):
        def stock_ok(v):
            if not stock_bound(v) or not 0 < v["planned_kg"] <= v["available_kg"]:
                return False
            return not locked or (self.plan is not None and v["lock_id"] == sc.BOOKING and v["planned_kg"] == self.plan.value["planned_kg"])
        check(sc.STOCK, "BOUND_STOCK_AND_PLAN", stock_ok)
        check(sc.SILO_STATE, "BOUND_SILO_MATERIAL_AND_PRESSURE", lambda v: v["silo_id"] == sc.SILO and v["material"] == "FLY_ASH"
              and v["available"] and -2 <= v["pressure_kpa"] <= 2 and v["withdrawable_kg"] > 0)
        check(sc.PATH, "SHARED_SILO_AND_ROUTE_AVAILABLE", lambda v: v["silo_id"] == sc.SILO and v["shared_silo_clear"]
              and v["shared_path_clear"] and v["health_ok"] and not v["maintenance"])

    def _live_checks(self, check):
        self._source_checks(check, locked=True)
        check(sc.TRUCK_STATE, "TANKER_STILL_AT_SAVED_DOCK", self._docked)
        check(sc.AREA, "WORK_AREA_PROTECTED", self._area_clear)
        check(sc.PEOPLE, "LOADING_PERSONNEL_CLEAR", dock_clear)
        check(sc.GROUND, "GROUND_EFFECTIVE", grounded)
        check(sc.DUST, "EXTRACTION_EFFECTIVE", effective_dust)
        check(sc.SPOUT, "SPOUT_LOWERED_AND_SEALED", spout_docked)
        check(sc.WEIGHT, "LIVE_WEIGHT_AND_TARE_VALID", self._valid_weight)
        check(sc.DISCHARGE, "DISCHARGE_CLEAR_OF_BLOCKAGE_AND_LEAK", lambda v: unit_bound(v) and not v["blocked"]
              and not v["leak_detected"] and v["flow_kg_s"] <= sc.FLOW_BOUND_KG_S)

    def _conditions(self, action, permit=None):
        running = permit is not None and permit.state == "IN_PROGRESS"
        checks = []

        def check(signal, key, predicate):
            checks.append(self._check(signal, key, predicate))

        for key in self._resources(action):
            owner = self.owners.get(key)
            checks.append({**self._condition("RESOURCE_AVAILABLE", owner is None or permit is not None and owner == permit.permit_id), "resource_id": key})
        if action not in sc.STOP_ACTIONS:
            check(sc.TRUCK_STATE, "TANKER_AND_ORDER_MATCH", truck_bound)
        if action in sc.ROADS or action in sc.GATES or action in WEIGHING:
            self._transport_checks(action, running, check, checks)
        elif action == "LOCK_LOADING":
            self._lock_checks(running, check, checks)
        elif action in sc.STOP_ACTIONS:
            self._stop_checks(action, running, check, checks)
        else:
            self._loading_checks(action, running, check, checks)
        return checks

    def _transport_checks(self, action, running, check, checks):
        if action in sc.ROADS:
            route_checks(sc.ROADS[action], sc.NODES, running, sc.TRUCK_STATE, sc.TRAFFIC, check)
            check(sc.PEOPLE, "AUTHORIZED_DRIVER_AND_CLEAR_LANE", lambda v: v["driver_id"] == sc.DRIVER and v["driver_authorized"]
                  and v["driver_at"] == "CAB" and workers_clear(v))
            check(sc.AREA, "ROAD_PERSONNEL_CLEAR", lambda v: v["road_people_clear"])
        if action in sc.GATES:
            gate, opening = sc.GATES[action]
            barrier_checks(gate, opening, sc.GATE_SPANS[gate], running, sc.TRUCK_STATE, check)
        if action in {"USE_ASH_LANE", "ENTER_LOADING_BAY"}:
            self._source_checks(check, locked=True)
            check(sc.AREA, "LOADING_APPROACH_PROTECTED", self._area_clear)
            check(sc.DISCHARGE, "NO_LOADING_DURING_APPROACH", unit_safe)
            check(sc.SPOUT, "SPOUT_PARKED_FOR_APPROACH", lambda v: spout_up(v) and v["movement_inhibited"])
        if action in WEIGHING:
            node = "TARE_SCALE" if action == "WEIGH_TARE" else "GROSS_SCALE"
            check(sc.TRUCK_STATE, "TANKER_ON_BOUND_SCALE", lambda v: at(v, node))
            check(sc.TRAFFIC, "SCALE_SINGLE_TRUCK_SPACE", lambda v: v["nodes_clear"][node])
            check(sc.SCALE, "SCALE_BOUND_AND_CALIBRATED", lambda v: self._scale_ready(v, action))
            checks.append(self._window("TRUCK_STOPPED_5S", sc.TRUCK_STATE, 5000))
        if action == "WEIGH_TARE":
            check(sc.TRUCK_STATE, "TANKER_CONFIRMED_EMPTY", lambda v: v["empty_verified"])
        if self.actions[action].step_id == "C-13":
            check(sc.LOG, "SAME_SEAL_INTACT", self._verified_seal)
            check(sc.GROUND, "GROUND_CLAMP_PHYSICALLY_DETACHED", ground_detached)
            check(sc.SPOUT, "SPOUT_UP_AND_DISCONNECTED", lambda v: spout_up(v) and v["movement_inhibited"])
            check(sc.DISCHARGE, "DISCHARGE_STOPPED_WITH_VALVE_CLOSED", unit_safe)
        if action in {"MOVE_TO_EXIT_QUEUE", "OPEN_EXIT_GATE", "EXIT_SITE", "CLOSE_EXIT_GATE"}:
            checks.append(self._condition("GROSS_TICKET_VERIFIED", self.gross is not None))
            if self.gross is not None:
                check(sc.TRUCK_STATE, "VERIFIED_GROSS_WITHIN_CURRENT_LIMIT", lambda v: self.gross.value["kg"] <= self._gross_limit(v))
        if action == "EXIT_SITE" and not running:
            check(sc.EXIT, "EXIT_PASSAGE_PENDING", lambda v: not v["record_id"])

    def _lock_checks(self, running, check, checks):
        self._source_checks(check, locked=False)
        check(sc.STOCK, "MATERIAL_LOCK_AVAILABLE", lambda v: v["lock_id"] in ({"", sc.BOOKING} if running else {""}))
        check(sc.TRUCK_STATE, "TANKER_AT_WAIT", lambda v: at(v, "WAIT"))
        check(sc.TRAFFIC, "LOADING_BAY_AVAILABLE", lambda v: v["nodes_clear"][sc.BAY])
        check(sc.AREA, "LOADING_APPROACH_PROTECTED", self._area_clear)
        check(sc.SPOUT, "SPOUT_PARKED", lambda v: spout_up(v) and v["movement_inhibited"])
        check(sc.DISCHARGE, "DISCHARGE_IDLE", unit_safe)
        stock, truck, silo = (self._fresh(key) for key in (sc.STOCK, sc.TRUCK_STATE, sc.SILO_STATE))
        fits = (self._plan_fits(stock.value["planned_kg"], truck.value, self.tare.value["kg"],
                                min(stock.value["available_kg"], silo.value["withdrawable_kg"])) if stock and truck and silo and self.tare else None)
        checks.append(self._condition("WHOLE_TANKER_LOAD_AVAILABLE_AND_IN_LIMIT", fits, stock))

    def _loading_checks(self, action, running, check, checks):
        if action in PARTIAL_DISCHARGE or action == "VERIFY_METER":
            self._live_checks(check)
            checks.append(self._condition("NO_STOP_DISPOSITION", not self.stop_reasons))
            if action == "START_FEED":
                check(sc.DISCHARGE, "BOUND_VALVE_OPEN", lambda v: unit_bound(v) and v["open_limit"])
            if action in PARTIAL_DISCHARGE and not running:
                checks.append(self._window("VALID_METER_5S", sc.WEIGHT, 5000))
                weight, truck = self._fresh(sc.WEIGHT), self._fresh(sc.TRUCK_STATE)
                prediction = self._prediction(weight.value) if self.plan and weight and self._valid_weight(weight.value) else None
                feasible = 0 <= max(0, prediction["net_kg"]) < prediction["pre_stop_kg"] if prediction else None
                checks.append(self._condition("SAFE_STOP_MARGIN", feasible, weight))
                capacity = self.plan.value["planned_kg"] + self.tare.value["kg"] <= min(
                    weight.value["capacity_kg"], self._gross_limit(truck.value)) if prediction and truck else None
                checks.append(self._condition("LOAD_WITHIN_TANKER_AND_LIVE_SCALE_LIMITS", capacity, weight))
            if action == "OPEN_VALVE":
                check(sc.DISCHARGE, "FEEDER_STOPPED_DURING_VALVE_OPEN", lambda v: v["feeder_stopped"] and not v["feeding"])
            if (action == "OPEN_VALVE" and not running) or action == "VERIFY_METER":
                check(sc.DISCHARGE, "VALVE_CLOSED_AND_FEEDER_STOPPED", unit_safe)
            return
        check(sc.TRUCK_STATE, "TANKER_STILL_AT_SAVED_DOCK", self._docked)
        check(sc.AREA, "WORK_AREA_PROTECTED", self._area_clear)
        checks.append(self._condition("LOADING_POSITION_LOCKED", self.work_locked))
        if action in GROUNDING | SEALING:
            self._person_checks(action, running, check, checks)
        else:
            check(sc.PEOPLE, "LOADING_PERSONNEL_CLEAR", dock_clear)
        if action == "SECURE_TRUCK":
            self._source_checks(check, locked=True)
            check(sc.SPOUT, "TANK_OPENING_ALIGNED", lambda v: aligned(v) and spout_up(v))
            checks.append(self._window("TRUCK_STOPPED_5S", sc.TRUCK_STATE, 5000))
        if action in {"START_DUST", "LOWER_SPOUT"}:
            self._source_checks(check, locked=True)
            check(sc.DISCHARGE, "VALVE_CLOSED_AND_FEEDER_STOPPED", unit_safe)
            check(sc.GROUND, "GROUND_EFFECTIVE", grounded)
        if action == "START_DUST":
            check(sc.DUST, "EXTRACTOR_AVAILABLE", lambda v: v["bay_id"] == sc.BAY and not v["fault"] and not v["maintenance"])
            check(sc.SPOUT, "SPOUT_UP", spout_up)
        if action == "LOWER_SPOUT":
            check(sc.DUST, "EXTRACTION_EFFECTIVE", effective_dust)
            check(sc.SPOUT, "TANK_OPENING_ALIGNED", aligned)
            if not running:
                check(sc.SPOUT, "START_AT_UPPER_LIMIT", spout_up)
        if action in {"RAISE_SPOUT", "VERIFY_NO_DRIP"}:
            check(sc.DISCHARGE, "DISCHARGE_STOPPED_WITH_VALVE_CLOSED", unit_safe)
            check(sc.WEIGHT, "RECONCILED_WEIGHT_WITHOUT_FLOW", self._settled_weight)
            check(sc.GROUND, "GROUND_EFFECTIVE", grounded)
            check(sc.SPOUT, "SPOUT_PATH_PROTECTED", lambda v: spout_bound(v) and v["anti_pinch_ok"])
            checks.append(self._condition("STOPPED_WORK_RECONCILED", not self.valve_guarded and not self.fill_live))
            if action == "RAISE_SPOUT":
                check(sc.DUST, "EXTRACTION_EFFECTIVE_DURING_RAISE", effective_dust)
                if not running:
                    check(sc.SPOUT, "START_AT_TANK_OPENING", spout_docked)
            if action == "VERIFY_NO_DRIP":
                check(sc.SPOUT, "SPOUT_UP_AND_DISCONNECTED", lambda v: spout_up(v) and v["movement_inhibited"])

    def _person_checks(self, action, running, check, checks):
        check(sc.SPOUT, "SPOUT_INHIBITED_AND_DISCONNECTED", lambda v: spout_up(v) and v["movement_inhibited"])
        check(sc.DISCHARGE, "DISCHARGE_STOPPED_WITH_VALVE_CLOSED", unit_safe)
        inside = "GROUND_POINT" if action in GROUNDING else "TANK_TOP"
        positions = {"OUTSIDE"} if action.startswith("ENTER_") else {inside}
        if running and action.startswith(("ENTER_", "EXIT_")):
            positions = {"OUTSIDE", inside}
        check(sc.PEOPLE, "AUTHORIZED_PERSON_AND_SUPERVISION", lambda v: v["worker_id"] == sc.WORKER and v["worker_authorized"]
              and v["ppe"] and v["monitored"] and v["driver_id"] == sc.DRIVER and v["guide_id"] == sc.GUIDE
              and v["driver_at"] == v["guide_at"] == "SAFE" and v["others_clear"] and v["worker_at"] in positions
              and (action not in SEALING or v["fall_protection"]))
        if action == "ENTER_GROUND":
            check(sc.GROUND, "GROUND_CLAMP_PHYSICALLY_DETACHED", ground_detached)
        if action in {"EXIT_GROUND", "ENTER_SEAL", "SEAL_LID"} or (action == "DISCONNECT_GROUND" and not running):
            check(sc.GROUND, "GROUND_EFFECTIVE", grounded)
        if action in SEALING:
            checks.append(self._window("NO_DRIP_10S", sc.SPOUT, 10_000))
            check(sc.SPOUT, "SPOUT_WITHOUT_DRIP", lambda v: not v["drip_detected"])
            check(sc.DUST, "EXTRACTOR_STOPPED", lambda v: v["bay_id"] == sc.BAY and not v["running"] and not v["fault"])
            check(sc.WEIGHT, "RECONCILED_WEIGHT_WITHOUT_FLOW", self._settled_weight)
        if action == "EXIT_SEAL":
            check(sc.GROUND, "GROUND_CLAMP_PHYSICALLY_DETACHED", ground_detached)
        if action in {"DISCONNECT_GROUND", "EXIT_SEAL"}:
            check(sc.LOG, "LID_SEALED_SAME_TANKER", self._verified_seal)

    def _stop_checks(self, action, running, check, checks):
        checks.append(self._condition("STOP_REQUIRED_AND_BAY_RETAINED", bool(self.stop_reasons) and self.work_locked))
        check(sc.DISCHARGE, "BOUND_DISCHARGE_UNIT", unit_bound)
        if action in {"CONFIRM_VALVE_CLOSED", "CONFIRM_FEEDER_STOPPED"}:
            check(sc.DISCHARGE, "FEEDING_ACTUALLY_STOPPED", lambda v: not v["feeding"])
        if action == "CONFIRM_FEEDER_STOPPED":
            check(sc.DISCHARGE, "BOTTOM_VALVE_ACTUALLY_CLOSED", lambda v: v["closed_limit"])

    def _settled_weight(self, v):
        truck = self._fresh(sc.TRUCK_STATE)
        return (self._valid_weight(v) and v["stable"] and v["flow_kg_s"] == 0 and truck is not None
                and v["live_gross_kg"] <= self._gross_limit(truck.value))

    @staticmethod
    def _seal_valid(v):
        return (v["truck_id"], v["order"], v["worker_id"], v["seal_id"]) == (sc.TRUCK, sc.ORDER, sc.WORKER, sc.SEAL_ID) and bool(v["record_id"]) and v["seal_intact"] and v["lid_closed"]

    def _verified_seal(self, v):
        return self.seal is not None and self._seal_valid(v) and v["record_id"] == self.seal.value["record_id"]

    def _passage(self, v, gate):
        return (v["truck_id"], v["order"], v["gate_id"], v["task_id"], v["revision"]) == (sc.TRUCK, sc.ORDER, gate, sc.TASK, self.task_revision) and bool(v["record_id"])

    @staticmethod
    def _scale_ready(v, action):
        scale = road.TARE_SCALE_ID if action == "WEIGH_TARE" else road.GROSS_SCALE_ID
        return (v["truck_id"], v["scale_id"]) == (sc.TRUCK, scale) and v["single_vehicle"] and v["calibrated"] and 0 < v["capacity_kg"] <= road.SCALE_LIMIT_KG

    def _weighing_issues(self, v, action):
        truck = self._fresh(sc.TRUCK_STATE).value
        stock = self._fresh(sc.STOCK)
        kind = "TARE" if action == "WEIGH_TARE" else "GROSS"
        issues = []
        if v["kind"] != kind or not v["ticket_id"] or not v["stable"]:
            issues.append("STABLE_WEIGH_TICKET_MISSING")
        if not 0 < v["kg"] <= min(v["capacity_kg"], self._gross_limit(truck)):
            issues.append("GROSS_OR_SCALE_LIMIT_EXCEEDED")
        if kind == "TARE":
            limit = min(sc.TANK_LIMIT_KG, v["capacity_kg"] - v["kg"])
            if stock is None or not stock_bound(stock.value) or not self._plan_fits(stock.value["planned_kg"], truck, v["kg"], limit):
                issues.append("PLANNED_NET_EXCEEDS_SAFE_CAPACITY")
        else:
            target = self.plan.value["planned_kg"]
            tolerance = min(target * 0.005, 100)
            net = v["kg"] - self.tare.value["kg"]
            if v["ticket_id"] == self.tare.value["ticket_id"]:
                issues.append("WEIGH_TICKET_ALREADY_USED")
            if abs(net - target) > tolerance:
                issues.append("GROSS_NET_OUTSIDE_PLAN_TOLERANCE")
            if self.final_weight is None or abs(net - self.final_weight.value["live_net_kg"]) > tolerance:
                issues.append("GROSS_NET_DIFFERS_FROM_LOADING_METER")
        return issues

    def _completion_rules(self, permit):
        action = permit.action
        if action in sc.ROADS:
            leg = sc.ROADS[action]
            rules = [(sc.TRUCK_STATE, lambda v: arrived(v, leg, sc.NODES, permit.entered_zone))]
            if action == "ENTER_TARE":
                rules.append((sc.ENTRY, lambda v: self._passage(v, sc.ENTRY_GATE)))
            if action == "EXIT_SITE":
                rules.append((sc.EXIT, lambda v: self._passage(v, sc.EXIT_GATE) and v["seal_id"] == self.seal.value["seal_id"]))
            return rules
        if action in sc.GATES:
            gate, opening = sc.GATES[action]
            return [(gate, gate_open if opening else lambda v: v["closed_limit"] and not v["moving"])]
        if action in WEIGHING:
            return [(sc.SCALE, lambda v: self._scale_ready(v, action))]
        return {
            "LOCK_LOADING": [(sc.STOCK, lambda v: stock_bound(v) and v["lock_id"] == sc.BOOKING)],
            "SECURE_TRUCK": [(sc.TRUCK_STATE, self._docked), (sc.SPOUT, aligned), (sc.PEOPLE, dock_clear)],
            "ENTER_GROUND": [(sc.PEOPLE, lambda v: v["worker_at"] == "GROUND_POINT")],
            "CONNECT_GROUND": [(sc.GROUND, grounded)],
            "EXIT_GROUND": [(sc.PEOPLE, dock_clear)],
            "START_DUST": [(sc.DUST, effective_dust)],
            "LOWER_SPOUT": [(sc.SPOUT, spout_docked)],
            "VERIFY_METER": [(sc.WEIGHT, self._valid_weight)],
            "OPEN_VALVE": [(sc.DISCHARGE, lambda v: unit_bound(v) and v["open_limit"] and v["feeder_stopped"] and not v["feeding"])],
            "START_FEED": [(sc.DISCHARGE, lambda v: unit_bound(v) and v["open_limit"] and v["feeding"] and v["feeder_running"] and v["flow_kg_s"] > 0),
                           (sc.WEIGHT, lambda v: self._valid_weight(v) and v["flow_kg_s"] > 0)],
            "CONFIRM_FEED_STOP": [(sc.DISCHARGE, lambda v: unit_bound(v) and not v["feeding"])],
            "CONFIRM_VALVE_CLOSED": [(sc.DISCHARGE, lambda v: unit_bound(v) and v["closed_limit"] and not v["feeding"])],
            "CONFIRM_FEEDER_STOPPED": [(sc.DISCHARGE, unit_safe)],
            "RAISE_SPOUT": [(sc.SPOUT, lambda v: spout_up(v) and v["movement_inhibited"])],
            "VERIFY_NO_DRIP": [(sc.SPOUT, lambda v: spout_up(v) and not v["drip_detected"]),
                               (sc.DUST, lambda v: v["bay_id"] == sc.BAY and not v["running"] and not v["fault"])],
            "ENTER_SEAL": [(sc.PEOPLE, lambda v: v["worker_at"] == "TANK_TOP")],
            "SEAL_LID": [(sc.LOG, lambda v: self._seal_valid(v) and v["tools_out"] > 0)],
            "DISCONNECT_GROUND": [(sc.GROUND, ground_detached)],
            "EXIT_SEAL": [(sc.PEOPLE, dock_clear), (sc.LOG, lambda v: self._verified_seal(v) and v["tools_out"] == v["tools_back"] and v["tools_out"] > 0)],
        }[action]

    def _motion_evidence(self, permit, signal, predicate, completion_ms):
        fact = self._fresh(signal)
        if (fact and fact.event_id != permit.motion_facts.get(signal)
                and permit.motion_ms <= fact.ts_ms <= completion_ms and predicate(fact.value)):
            return fact
        return None

    def _completion_facts(self, permit, completion_ms):
        action = permit.action
        proof = []
        for signal, predicate in self._completion_rules(permit):
            fact = self._motion_evidence(permit, signal, predicate, completion_ms)
            if fact is None:
                return None
            proof.append(fact)
        if action in WEIGHING:
            issues = self._weighing_issues(proof[0].value, action)
            if issues:
                self._record("WEIGHING_HELD", action=action, permit_id=permit.permit_id, evidence=[proof[0].event_id], reasons=issues)
                return None
        windows = {"START_DUST": ("EXTRACTION_STABLE_3S", sc.DUST, 3000),
                   "VERIFY_METER": ("VALID_METER_5S", sc.WEIGHT, 5000),
                   "VERIFY_NO_DRIP": ("NO_DRIP_10S", sc.SPOUT, 10_000),
                   "SECURE_TRUCK": ("TRUCK_STOPPED_5S", sc.TRUCK_STATE, 5000)}
        if action in windows:
            key, signal, duration = windows[action]
            since = permit.motion_ms if action in {"START_DUST", "VERIFY_METER"} else 0
            if self._window(key, signal, duration, since)["result"] != "PASS":
                return None
            first, last = self.windows[key]
            if last.ts_ms > completion_ms:
                return None
            proof.extend((first, last))
        if action == "EXIT_SEAL":
            weight = self._fresh(sc.WEIGHT)
            if weight is None or not self._settled_weight(weight.value):
                return None
            proof.append(weight)
        return tuple({fact.event_id: fact for fact in proof}.values())

    def _on_completed(self, permit):
        action = permit.action
        if action == "WEIGH_TARE":
            self.tare = self.facts[sc.SCALE]
        if action == "WEIGH_GROSS":
            self.gross = self.facts[sc.SCALE]
        if action == "LOCK_LOADING":
            self.plan = self.facts[sc.STOCK]
            self.work_locked = True
            self._record("LOADING_POSITION_LOCKED", silo_id=sc.SILO, bay_id=sc.BAY, receipt_id=permit.receipt_id)
        if action == "SECURE_TRUCK":
            self.dock_pose = pose(self.facts[sc.TRUCK_STATE].value)
        if action == "START_DUST":
            self.extraction_guarded = True
        if action == "LOWER_SPOUT":
            self.spout_guarded = True
        if action == "OPEN_VALVE":
            self.valve_guarded = True
        if action == "START_FEED":
            self.fill_live = True
            self.flow_samples.append(self.facts[sc.WEIGHT])
            self._record("FEED_AUTHORIZED", bay_id=sc.BAY, receipt_id=permit.receipt_id)
        if action in sc.STOP_ACTIONS:
            self._record("PHYSICAL_STOP_EVIDENCE", action=action, receipt_id=permit.receipt_id, evidence=[self.facts[sc.DISCHARGE].event_id])
        if action == "CONFIRM_FEEDER_STOPPED":
            self.valve_guarded = False
        if action == "RAISE_SPOUT":
            self.extraction_guarded = self.spout_guarded = False
            self.windows.pop("NO_DRIP_10S", None)
        if action == "SEAL_LID":
            self.seal = self.facts[sc.LOG]
        if action == "EXIT_SEAL":
            self.final_weight = self.facts[sc.WEIGHT]
        if action == "MOVE_TO_GROSS":
            self.work_locked = False
            self._record("LOADING_POSITION_RELEASED", receipt_id=permit.receipt_id, bay_id=sc.BAY, silo_id=sc.SILO)

    def _reconcile(self, source, body):
        self._authorize(source, door.PSMS)
        permit = self._permit(body["permit_id"])
        if (permit.state != "REVOKED" or body["task_id"] != self.task_id or body["permit_revision"] != permit.revision
                or not any(self.owners.get(key) == permit.permit_id for key in self._resources(permit.action))):
            raise door.ContractError(409, "RECONCILIATION_SCOPE_MISMATCH")
        if not permit.stop_reported or self.now_ms < permit.start_until_ms:
            raise door.ContractError(409, "RECONCILIATION_EVIDENCE_MISSING")
        if permit.action in sc.ROADS:
            signal = sc.TRUCK_STATE
            ready = self._decision(self._conditions(permit.action, permit)) == "PASS"
        elif permit.action in PARTIAL_DISCHARGE:
            signal = sc.DISCHARGE
            ready = "CONFIRM_FEEDER_STOPPED" in self._completed()
        else:
            raise door.ContractError(409, "RECONCILIATION_PROCEDURE_UNAVAILABLE")
        fact = self._fresh(signal)
        if (not ready or not fact or fact.event_id == permit.revocation_facts.get(signal) or fact.ts_ms < permit.revoked_ms or
                (not unit_safe(fact.value) if signal == sc.DISCHARGE else not at(fact.value, sc.ROADS[permit.action].origin))):
            raise door.ContractError(409, "SAFE_PHYSICAL_STATE_UNPROVEN")
        self._record("RECONCILED", permit_id=permit.permit_id, evidence=[fact.event_id])
        self._release_resources(permit)
        return {"reservation_released": True, "receipt_id": None, "permit_state": permit.state}

    def _timeline_view(self):
        completed = self._completed()
        truck, weight, unit = (self._fresh(key) for key in (sc.TRUCK_STATE, sc.WEIGHT, sc.DISCHARGE))
        return {**super()._timeline_view(), "process_version": self.process_version, "verified_actions": completed,
                "verified_gate_receipts": {gate: completed[action] for gate, action in sc.GATE_RECEIPTS.items() if action in completed},
                "tare_ticket": self.tare.value if self.tare else None, "gross_ticket": self.gross.value if self.gross else None,
                "target_kg": self.plan.value["planned_kg"] if self.plan else None,
                "loading_net_kg": self.final_weight.value["live_net_kg"] if self.final_weight else None,
                "live_weight_usable": weight is not None and self._valid_weight(weight.value),
                "work_position_locked": self.work_locked, "truck_footprint": sorted(self.truck_resources),
                "truck_footprint_known": truck is not None and truck_bound(truck.value), "resource_owners": dict(self.owners),
                "fill_authorized": self.fill_live, "physical_feeding": unit.value["feeding"] if unit else None,
                "stop_reasons": self.stop_reasons, "stop_fault": self.stop_fault, "site_exit_verified": "EXIT_SITE" in completed}
