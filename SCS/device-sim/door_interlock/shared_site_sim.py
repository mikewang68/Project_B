"""Serialize shared reservations and retain independently observed station occupancy."""
from copy import deepcopy
from dataclasses import dataclass
from threading import RLock

from . import door_interlock_sim as door
from . import fly_ash_rail_scene as bs
from . import fly_ash_rail_sim as bulk_rail
from . import fly_ash_road_scene as cs
from . import fly_ash_road_sim as bulk_road
from . import steel_rail_sim as gs
from . import steel_road_scene as ts
from . import steel_road_sim as steel_road
from . import shared_site_scene as sc

SAFETY = "sim-site-safety"
SITE_API = f"{door.API}/sites/{door.SITE}"
FACT_TTL_MS = 3000
INVENTORY_TTL_MS = 300_000


@dataclass(frozen=True)
class Claim:
    owner: str
    kind: str
    resources: frozenset[str]
    evidence: str


@dataclass
class Visit:
    token: str
    entry_seq: int
    batch: str | None
    entered_ref: str | None = None


class StationParticipant:
    def __init__(self, site, chain):
        super().__init__()
        self.site = site
        self.chain = chain
        self.id_prefix = f"site-{chain.lower()}"
        self.lock = site.lock
        self.now_ms = site.now_ms
        self.reconciling = False
        self.warehouse_check = None

    def advance(self, milliseconds):
        self.site.advance(milliseconds, self.chain)

    def request(self, method, path, source, payload=None):
        with self.lock:
            self.site.update_utilities()
            result = super().request(method, path, source, payload)
            if method == "POST" and path == f"{door.API}/permit-requests" and result[0] == 200:
                decision = result[1]
                checks = [item for item in decision.get("conditions", ()) if
                          item["condition_key"].startswith(("STATION_", "SUPPLY_", "RECOVERY_", "MOBILE_CRANE_"))]
                if checks:
                    self.site.record("STATION_ASSESSMENT", owner=self.chain, action=payload["requested_action"],
                                     decision=decision["decision"], permit_id=decision["permit_id"], conditions=checks)
            if method != "GET":
                self.site.review()
            return result

    def _conditions(self, action, permit=None):
        conditions = super()._conditions(action, permit)
        if not self.reconciling:
            conditions.extend(self.site.conditions(self.chain, action, permit))
        if self.warehouse_check and self.warehouse_check[0] == action:
            conditions.append(self.warehouse_check[1])
        return conditions

    def _observe_fact(self, signal, previous, current, restarted):
        super()._observe_fact(signal, previous, current, restarted)
        self.site.observe(self, signal, current)

    def _on_completed(self, permit):
        super()._on_completed(permit)
        self.site.complete(self, permit)

    def _reconcile(self, source, body):
        # The local engine still checks fresh physical evidence at the original safe position.
        self.reconciling = True
        try:
            result = super()._reconcile(source, body)
        finally:
            self.reconciling = False
        self.site.reconciled.add(body["permit_id"])
        self.site.record("STATION_RECONCILED", owner=self.chain, permit_id=body["permit_id"])
        return result


class StationSteelRail(StationParticipant, gs.SteelRailSimulation):
    pass


class StationSteelRoad(StationParticipant, steel_road.SteelRoadSimulation):
    pass


class StationAshRail(StationParticipant, bulk_rail.FlyAshRailSimulation):
    def _switch_silo(self, body):
        if self.task_revision == 1 and body.get("new_silo_id") == bs.B and self.switch_pending:
            checks = self.site.conditions(self.chain, "LOCK_SILO", silo=bs.B)
            if self._decision(checks) != "PASS":
                reasons = self._failed_keys(checks)
                self.site.record("SILO_SWITCH_HELD", owner=self.chain, new_silo_id=bs.B, reasons=reasons)
                raise door.ContractError(409, "NEW_SILO_SHARED_RESOURCES_UNAVAILABLE")
        result = super()._switch_silo(body)
        self.site.set_material(self, result["drain_receipt_id"], kind="revision-reservation")
        self.site.record("MATERIAL_REVISION_BOUND", owner=self.chain, task_revision=self.task_revision,
                         silo_id=self.silo, old_drain_receipt=result["drain_receipt_id"])
        return result


class StationAshRoad(StationParticipant, bulk_road.FlyAshRoadSimulation):
    pass


class SharedSite:
    def __init__(self, *, separate_paths=False):
        self.lock = RLock()
        self.now_ms = 0
        self.separate_paths = separate_paths
        self.events = []
        self.facts = {}
        self.holds: dict[tuple[str, str], Claim] = {}
        self.reconciled = set()
        self.tripped = {}
        self.visits = {}
        self.gates = {}
        self.inventory_confirmation = {}
        self.inventory_required = set()
        self.actuators = {}
        self.clock_observer = None
        self.engines = {chain: model(self, chain) for chain, model in (
            ("G", StationSteelRail), ("T", StationSteelRoad), ("B", StationAshRail), ("C", StationAshRoad))}

    def record(self, event, **fields):
        self.events.append({"event_id": f"site-event-{len(self.events) + 1:04}", "event": event,
                            "ts": door.timestamp(self.now_ms), **fields})
        return self.events[-1]["event_id"]

    def verified(self, gate, **fields):
        proof = self.record("SHARED_GATE_VERIFIED", gate=gate, **fields)
        self.gates.setdefault(gate, []).append(proof)
        return proof

    def hold(self, owner, key, resources, proof, *, kind="observed"):
        index = owner, key
        old = self.holds.get(index)
        if not resources:
            if old:
                del self.holds[index]
                self.record("SHARED_CLAIM_RELEASED", owner=owner, claim=key, resources=sorted(old.resources), evidence=proof)
            return
        if old and old.resources == resources and old.kind == kind:
            return
        self.holds[index] = Claim(owner, kind, frozenset(resources), proof)
        self.record("SHARED_CLAIM_HELD", owner=owner, claim=key, kind=kind, resources=sorted(resources), evidence=proof)

    def release(self, owner, key, proof):
        self.hold(owner, key, set(), proof)

    def requirements(self, chain, action, silo=None):
        silo = silo or getattr(self.engines[chain], "silo", bs.A)
        return sc.resource_requirements(chain, action, silo, self.separate_paths)

    def set_material(self, sim, proof, *, kind="planned-material"):
        resources = sc.material_resources(getattr(sim, "silo", bs.A), self.separate_paths)
        self.hold(sim.chain, "material", resources, proof, kind=kind)

    def current_claims(self):
        yield from self.holds.values()
        for chain, sim in self.engines.items():
            for permit in sim.permits.values():
                active = permit.state in door.ACTIVE_STATES
                uncertain = permit.state == "REVOKED" and permit.start_id and permit.permit_id not in self.reconciled
                if not (active or uncertain):
                    continue
                resources = self.requirements(chain, permit.action)[0]
                if permit.action in sc.SAFE_STOP_ACTIONS.get(chain, ()):
                    resources = set()
                if resources:
                    yield Claim(chain, "permit" if active else "unreconciled", frozenset(resources), permit.permit_id)

    def conflicts(self, owner, resources):
        return [dict(owner=claim.owner, kind=claim.kind, resources=sorted(claim.resources & resources), evidence=claim.evidence)
                for claim in self.current_claims() if claim.owner != owner and claim.resources & resources]

    def fresh(self, key):
        fact = self.facts.get(key)
        if fact and fact.usable and self.now_ms <= fact.fresh_until_ms:
            return fact
        return None

    def _shared_conditions(self, owner, resources, supplies):
        checks = []
        conflicting = self.conflicts(owner, resources) if resources else []
        if resources:
            checks.append({**door.DoorInterlockSimulation._condition("STATION_SHARED_RESOURCE_AVAILABLE", not conflicting),
                           "shared_resources": sorted(resources), "conflicting_claims": conflicting})
        if sc.CROSSING in resources and owner != "mobile":
            mobile = self.fresh("mobile")
            clear = (mobile.value["clear"] and mobile.value["tail_out"] and mobile.value["parked"]) if mobile else None
            checks.append(door.DoorInterlockSimulation._condition("MOBILE_CRANE_CROSSING_CLEAR", clear, mobile))
        utility = self.fresh("utilities")
        for supply in sorted(supplies):
            fact_value = utility.value.get(supply) if utility else None
            checks.append(door.DoorInterlockSimulation._condition(f"SUPPLY_{supply.upper()}", fact_value, utility))
            checks.append(door.DoorInterlockSimulation._condition(f"RECOVERY_{supply.upper()}_CONFIRMED", supply not in self.tripped))
        return checks

    def conditions(self, chain, action, permit=None, *, silo=None):
        if action in sc.SAFE_STOP_ACTIONS.get(chain, ()):
            return []
        resources, supplies = self.requirements(chain, action, silo)
        checks = self._shared_conditions(chain, resources, supplies) + self._actuator_checks(chain, action)
        if chain == "T" and ts.BATCH in self.inventory_required and (action in {"LOCK_OUTBOUND", "BIND_PICK"} or action.startswith("GRIP_LIFT_")):
            fact = self.inventory_confirmation.get(ts.BATCH)
            verified = fact is not None and self.now_ms <= fact.ts_ms + INVENTORY_TTL_MS
            checks.append(door.DoorInterlockSimulation._condition("STATION_INVENTORY_VERIFIED", verified, fact))
            if verified:
                checks[-1]["fresh_until_ms"] = fact.ts_ms + INVENTORY_TTL_MS
        return checks

    def _actuator_checks(self, chain, action):
        signal = None
        if chain in {"C", "T"} and action in {"ENTER_TARE", "EXIT_SITE"}:
            signal = ts.ROADS[action].gate
            predicate = steel_road.gate_open
        if (chain == "G" and action == "CROSS_DOOR") or (chain == "T" and (
                action in {"USE_STEEL_LANE", "ENTER_LOADING_BAY"} or action.startswith(("CROSS_LIFT_", "RETURN_LIFT_")))):
            signal = "door.state"
            predicate = lambda v: (v["open_limit"] and v["held_open"] and not v["moving"] and v["available"]
                                   and v["power_ok"] and v["anti_pinch"] and steel_road.door_clearance(v))
        if signal is None:
            return []
        fact = self.actuators.get(signal)
        usable = fact is not None and fact.usable and self.now_ms <= fact.fresh_until_ms
        return [door.DoorInterlockSimulation._condition("STATION_SHARED_ACTUATOR_OPEN", predicate(fact.value) if usable else None,
                                                        fact if usable else None)]

    def observe(self, sim, signal, fact):
        common = ((sim.chain in {"G", "T"} and signal == "door.state")
                  or (sim.chain in {"T", "C"} and signal in ts.GATE_SPANS))
        if common and (signal not in self.actuators or fact.ts_ms >= self.actuators[signal].ts_ms):
            self.actuators[signal] = fact
        self.observe_material(sim, signal, fact)
        if sim.chain in {"T", "C"}:
            scene = ts if sim.chain == "T" else cs
            if signal == scene.TRUCK_STATE and sim._fresh(signal):
                bound = steel_road.truck_bound if sim.chain == "T" else bulk_road.truck_bound
                if bound(fact.value):
                    footprint = set(sim.truck_resources) & sc.ROAD_COMMON
                    if any(leg.crossing and leg.resource in sim.truck_resources for leg in scene.ROADS.values()):
                        footprint.add(sc.CROSSING)
                    self.hold(sim.chain, "vehicle-footprint", footprint, fact.event_id)
        if sim.chain in {"G", "T"} and signal == "zone.occupancy" and sim._fresh(signal):
            occupied = door.in_door(fact.value) or not fact.value["other_targets_clear"]
            self.hold(sim.chain, "warehouse-sweep", {door.DOOR} if occupied else set(), fact.event_id)
        if sim.chain == "G" and signal == gs.CARGO_STATE and sim.transfer_occupant:
            self.hold("G", "transfer-cargo", {door.TRANSFER}, fact.event_id)

    def observe_material(self, sim, signal, fact):
        if not sim._fresh(signal):
            return
        v = fact.value
        if sim.chain == "B":
            silo = None
            if signal == bs.PATH and (v["retained_kg"] > 0 or v["slide_running"] or v["elevator_running"] or v["hopper_ready"]):
                silo = v["selected_silo"]
            if signal == bs.FLOW and v["meter_ok"] and v["kg_s"] > 0:
                silo = v["silo_id"]
            if silo is not None:
                self._hold_actual_material(sim.chain, silo, fact)
        if sim.chain == "C" and signal == cs.DISCHARGE and (v["open_limit"] or v["feeder_running"] or v["feeding"] or v["flow_kg_s"] > 0):
            self._hold_actual_material(sim.chain, v["silo_id"], fact)

    def _hold_actual_material(self, chain, silo, fact):
        if silo in {bs.A, bs.B}:
            resources = sc.material_resources(silo, self.separate_paths)
        else:
            resources = {bs.A, bs.B, sc.BULK_HEADER, f"rail-path-{bs.B}"}
        self.hold(chain, f"actual-material:{silo}", resources, fact.event_id, kind="observed-material")

    def _release_material(self, sim, proof):
        self.release(sim.chain, "material", proof)
        self.release(sim.chain, f"actual-material:{getattr(sim, 'silo', bs.A)}", proof)

    def complete(self, sim, permit):
        chain, action, proof = sim.chain, permit.action, permit.receipt_id
        if chain == "G":
            if action == "LOCK_INTAKE":
                self.hold(chain, "warehouse-work", {door.BAY, door.TRANSFER}, proof, kind="planned-work")
            if action == "GANTRY_GRIP":
                self.hold(chain, "gantry-work", {sc.GANTRY_ENVELOPE}, proof)
            if action == "GANTRY_RETREAT":
                self.release(chain, "gantry-work", proof)
            if action == "RAISE":
                self.release(chain, "transfer-cargo", proof)
            if action in gs.POSTINGS:
                self.release(chain, "warehouse-work", proof)
                if action == "QUARANTINE_STEEL":
                    self.hold("quarantine", gs.BATCH, {door.BAY}, proof, kind="quarantine")
        if chain == "T":
            if action == "LOCK_OUTBOUND":
                self.hold(chain, "warehouse-work", sc.STEEL_ZONE, proof, kind="planned-work")
            if action == "RESET_LOADING":
                self.release(chain, "warehouse-work", proof)
        if chain == "B":
            if action == "LOCK_SILO":
                self.set_material(sim, proof)
            if action in {"UNLOAD_GRIP", "RETURN_GRIP"}:
                self.hold(chain, "gantry-work", {sc.GANTRY_ENVELOPE}, proof)
            if action in {"UNLOAD_RETREAT", "RETURN_RETREAT"}:
                self.release(chain, "gantry-work", proof)
            if action == "UNLOAD_LAND":
                self.hold(chain, "container-on-tipper", {sc.TIPPER_AREA}, proof)
            if action == "RETURN_RAISE":
                self.release(chain, "container-on-tipper", proof)
            if action in sc.DRY_DRAIN:
                self._release_material(sim, proof)
                self.verified("W-04", owner=chain, action=action, receipt_id=proof, silo_id=sim.silo)
            if action == "RESUME_FEED":
                self.verified("W-05", owner=chain, receipt_id=proof, task_revision=sim.task_revision, silo_id=sim.silo)
        if chain == "C":
            if action == "LOCK_LOADING":
                self.set_material(sim, proof)
            if action == "VERIFY_NO_DRIP":
                self._release_material(sim, proof)
                self.verified("W-04", owner=chain, action=action, receipt_id=proof, silo_id=bs.A)
        if action in {"SHUNT_TRAIN", "EXIT_SITE"}:
            self.verified("W-06", owner=chain, action=action, receipt_id=proof)

    def update_utilities(self):
        fact = self.fresh("utilities")
        for key in sc.SUPPLIES:
            if (fact is None or fact.value.get(key) is not True) and key not in self.tripped:
                self.tripped[key] = self.record("UTILITY_INTERLOCK_TRIPPED", supply=key, evidence=fact.event_id if fact else None)

    def _running_processes(self):
        b, c = self.engines["B"], self.engines["C"]
        if b.feed_authorized:
            action = "RESUME_FEED" if b.task_revision == 2 else "TIP_FEED"
            checks = self.conditions("B", action)
            reasons = b._failed_keys(checks)
            if reasons:
                b.feed_authorized = False
                b.feed_sample = None
                b.interlock_reasons = reasons
                b._record("FEED_AUTHORIZATION_WITHDRAWN", silo_id=b.silo, reasons=reasons, shared_conditions=checks)
        if c.valve_guarded and not c.stop_reasons:
            checks = self.conditions("C", "START_FEED")
            if reasons := c._failed_keys(checks):
                c._require_stop(reasons, checks, fault=True)

    def review(self):
        self.update_utilities()
        self._running_processes()
        for sim in self.engines.values():
            sim._review()

    def advance(self, milliseconds, origin=None):
        if type(milliseconds) is not int or milliseconds < 0:
            raise ValueError("advance requires a nonnegative integer")
        with self.lock:
            self.now_ms += milliseconds
            for sim in self.engines.values():
                sim.now_ms = self.now_ms
            self.review()
            if self.clock_observer:
                self.clock_observer(origin)

    def request(self, method, path, source, payload=None):
        with self.lock:
            body = deepcopy(payload or {})
            try:
                status = 200
                if method == "PUT" and path.startswith(SITE_API + "/observations/"):
                    result = self._ingest(path.rsplit("/", 1)[1], source, body)
                else:
                    door.DoorInterlockSimulation._authorize(source, SAFETY)
                    self.review()
                    if method == "GET" and path == SITE_API + "/timeline":
                        result = self.timeline()
                    elif method == "POST" and path == SITE_API + "/recoveries":
                        result = self._recover(body)
                    elif method == "POST" and path.startswith(SITE_API + "/visits/"):
                        kind, _, operation = path[len(SITE_API + "/visits/"):].partition("/")
                        if operation == "enter":
                            result = self._enter(kind)
                        elif operation == "release":
                            result = self._release_visit(kind, body)
                        else:
                            raise door.ContractError(404, "UNKNOWN_STATION_ROUTE")
                    elif method == "POST" and path == SITE_API + "/quarantine/review":
                        result = self._review_quarantine()
                    else:
                        raise door.ContractError(404, "UNKNOWN_STATION_ROUTE")
                return status, deepcopy(result)
            except door.ContractError as error:
                return error.status, {"reason_code": error.reason}
            except (KeyError, TypeError, ValueError, OverflowError):
                return 400, {"reason_code": "INVALID_STATION_PAYLOAD"}

    def _ingest(self, key, source, body):
        door.DoorInterlockSimulation._authorize(source, sc.OBSERVERS[key])
        ts = door.source_time_ms(body["ts_event"])
        seq = body["seq"]
        if body.get("simulated") is not True or body.get("cached") is not False or type(seq) is not int or seq < 1 or not 0 <= ts <= self.now_ms:
            raise door.ContractError(400, "INVALID_STATION_OBSERVATION")
        prev = self.facts.get(key)
        if prev and (seq <= prev.seq or ts < prev.ts_ms):
            raise door.ContractError(409, "OLD_STATION_OBSERVATION")
        value = body["value"]
        if not isinstance(value, dict):
            raise door.ContractError(400, "INVALID_OBSERVATION_VALUE")
        usable = body["quality_code"] == "GOOD"
        if key == "utilities":
            usable = usable and set(value) == set(sc.SUPPLIES) and all(type(v) is bool for v in value.values())
        if key == "mobile":
            usable = usable and all(type(value.get(key)) is bool for key in ("clear", "tail_out", "parked"))
        event_id = self.record("STATION_OBSERVATION", signal=key, source=source, usable=usable, seq=seq,
                               source_time=body["ts_event"], value=value)
        self.facts[key] = door.Fact(value, ts, ts + FACT_TTL_MS, event_id, seq, usable)
        if key in sc.VISITS and key != "mobile" and self.fresh(key):
            self._observe_visit(key, value, event_id)
        if key == "mobile" and self.fresh(key):
            if value["clear"] is not True:
                self.hold("mobile", "actual-envelope", {sc.CROSSING}, event_id)
            elif value.get("tail_out") is True and value.get("parked") is True:
                self.release("mobile", "actual-envelope", event_id)
        if key == "mobile" and self.fresh(key) and value.get("outside") is False:
            visit = self.visits.get(key)
            if visit and value.get("visit_id") == visit.token and value.get("person_id") == sc.VISITS[key][1]:
                visit.entered_ref = event_id
        self.review()
        return {"accepted": True, "usable": usable, "event_id": event_id}

    def _observe_visit(self, key, value, evidence):
        resources, person = sc.VISITS[key]
        if value.get("person_id") != person or set(value.get("resources", ())) != resources:
            return
        if value.get("outside") is False:
            self.hold(key, "observed-person", resources, evidence, kind="observed-person")
            visit = self.visits.get(key)
            if visit and value.get("visit_id") == visit.token:
                visit.entered_ref = evidence
        elif value.get("outside") is True and value.get("all_out") is True and value.get("protective_restored") is True:
            self.release(key, "observed-person", evidence)

    def _recover(self, body):
        supply = body["supply"]
        trip = self.tripped.get(supply)
        facts, utility = self.fresh("recovery"), self.fresh("utilities")
        if (not trip or not facts or not utility or utility.value.get(supply) is not True or
                facts.value.get("trip_ref") != trip or facts.value.get("supply") != supply):
            raise door.ContractError(409, "FRESH_UTILITY_RECOVERY_PROOF_REQUIRED")
        devices = facts.value.get("devices")
        if (not isinstance(devices, dict) or set(devices) != sc.SUPPLIES[supply] or
                any(item != {"protected": True, "safe_actual_mode": True} for item in devices.values())):
            raise door.ContractError(409, "DEVICE_PROTECTION_AND_MODE_UNPROVEN")
        del self.tripped[supply]
        proof = self.verified("W-08", supply=supply, trip_ref=trip, evidence=[utility.event_id, facts.event_id])
        return {"restored": True, "receipt_id": proof}

    def _visit_fact(self, kind):
        resources, person = sc.VISITS[kind]
        fact = self.fresh(kind)
        if not fact or fact.value.get("person_id") != person or set(fact.value.get("resources", ())) != resources:
            raise door.ContractError(409, "BOUND_VISIT_OBSERVATION_REQUIRED")
        return fact

    def _enter(self, kind):
        resources, _ = sc.VISITS[kind]
        fact = self._visit_fact(kind)
        v = fact.value
        occupied = (kind, "observed-person") in self.holds or (kind, "actual-envelope") in self.holds
        if kind in self.visits or occupied or self.conflicts(kind, resources):
            raise door.ContractError(409, "VISIT_RESOURCE_OCCUPIED")
        if not all(v.get(k) is True for k in ("authorized", "ppe", "monitored", "outside", "equipment_stopped", "anti_restart")):
            raise door.ContractError(409, "VISIT_PROTECTION_UNPROVEN")
        if kind == "maintenance" and not (v.get("isolated") is True and v.get("zero_energy") is True and v.get("isolation_id") == "sim-bulk-loto"):
            raise door.ContractError(409, "MAINTENANCE_ISOLATION_UNPROVEN")
        if kind == "inventory":
            if v.get("batch_id") not in {gs.BATCH, ts.BATCH}:
                raise door.ContractError(409, "INVENTORY_BATCH_UNBOUND")
            self.inventory_required.add(v["batch_id"])
        token = self.record("SHARED_VISIT_AUTHORIZED", kind=kind, person_id=v["person_id"], evidence=fact.event_id)
        self.visits[kind] = Visit(token, fact.seq, v.get("batch_id"))
        self.hold(kind, "visit", resources, token, kind="visit")
        return {"visit_id": token}

    def _release_visit(self, kind, body):
        fact = self._visit_fact(kind)
        state = self.visits.get(kind)
        if not state or body["visit_id"] != state.token:
            raise door.ContractError(409, "VISIT_SCOPE_MISMATCH")
        token, batch = state.token, state.batch
        v = fact.value
        if (fact.seq <= state.entry_seq or not state.entered_ref or v.get("visit_id") != token or not all(v.get(k) is True for k in
                ("entered_observed", "all_out", "outside", "protective_restored", "equipment_stopped")) or not v.get("record_id")):
            raise door.ContractError(409, "VISIT_EXIT_AND_RESTORATION_UNPROVEN")
        gate = {"inventory": "W-01", "inspection": "W-02", "maintenance": "W-07", "mobile": "W-06"}[kind]
        if kind == "inventory":
            if v.get("batch_id") != batch or v.get("physical_verified") is not True:
                raise door.ContractError(409, "INVENTORY_PHYSICAL_IDENTITY_UNPROVEN")
            if v.get("rfid_status") == "CONFLICT":
                self.hold("quarantine", batch, {door.BAY}, fact.event_id, kind="quarantine")
                self.inventory_confirmation.pop(batch, None)
            elif v.get("rfid_status") == "READ_FAILED":
                if (v.get("verifier_id"), v.get("safety_reviewer_id")) != ("sim-inventory-verifier", "sim-inventory-reviewer") or not v.get("photo_ref"):
                    raise door.ContractError(409, "TWO_PERSON_RFID_FALLBACK_REQUIRED")
                self.inventory_confirmation[batch] = fact
            elif v.get("rfid_status") == "MATCH":
                self.inventory_confirmation[batch] = fact
            else:
                raise door.ContractError(409, "RFID_VERDICT_UNKNOWN")
        if kind == "maintenance" and (type(v.get("tools_out")) is not int or v.get("tools_out", 0) <= 0 or
                v.get("tools_out") != v.get("tools_back") or v.get("isolation_reconciled") is not True or v.get("safe_mode") is not True):
            raise door.ContractError(409, "TOOLS_AND_ENERGY_HANDOVER_UNPROVEN")
        if kind == "mobile" and not all(v.get(k) is True for k in ("clear", "tail_out", "parked")):
            raise door.ContractError(409, "MOBILE_CRANE_EXIT_UNPROVEN")
        del self.visits[kind]
        proof = self.verified(gate, visit_id=token, evidence=[state.entered_ref, fact.event_id], kind=kind)
        self.release(kind, "visit", proof)
        return {"released": True, "receipt_id": proof}

    def _review_quarantine(self):
        fact = self.fresh("quarantine")
        batch = fact.value.get("batch_id") if fact else None
        claim = self.holds.get(("quarantine", batch))
        if (not claim or fact.value.get("hold_evidence") != claim.evidence or
                not all(fact.value.get(key) is True for key in ("physical_verified", "area_clear", "wms_agrees", "pickable")) or
                not fact.value.get("review_ref")):
            raise door.ContractError(409, "PHYSICAL_AND_WMS_QUARANTINE_REVIEW_REQUIRED")
        self.inventory_confirmation[batch] = fact
        proof = self.verified("W-03", batch_id=batch, evidence=[claim.evidence, fact.event_id])
        self.release("quarantine", batch, proof)
        return {"released": True, "receipt_id": proof}

    def timeline(self):
        return {"site_id": door.SITE, "simulated": True, "separate_paths": self.separate_paths,
                "verified_shared_gates": {key: self.gates[key] for key in sorted(self.gates)},
                "claims": [dict(owner=c.owner, kind=c.kind, resources=sorted(c.resources), evidence=c.evidence) for c in self.current_claims()],
                "tripped_utilities": dict(self.tripped), "events": list(self.events)}
