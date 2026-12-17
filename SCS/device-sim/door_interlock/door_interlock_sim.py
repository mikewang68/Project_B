"""QA-02 isolated G-06 simulation. The REST-shaped dispatcher runs in process."""
from __future__ import annotations

from copy import deepcopy
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from math import isfinite
from threading import RLock

API = "/api/v1/safety"
SITE = "sim-site"
TASK = "sim-rail-steel-01"
DOOR = "sim-steel-door-01"
CRANE = "sim-bridge-crane-01"
ZONE = "sim-door-zone-01"
BAY = "sim-steel-bay-03"
PSMS = "sim-psms"
FACILITY = "sim-facility"
CRANE_CONTROL = "sim-crane-control"
AREA_SENSOR = "sim-area-sensor"
EPOCH = datetime(2026, 11, 21, tzinfo=timezone.utc)
PROCESS_VERSION = "steel-rail-v1"
TRANSFER = "sim-steel-transfer-01"
TOOL = "sim-steel-magnet-01"
LOAD = "sim-steel-bundle-01"
ZONE_ENTRY_M = -1.0
ZONE_EXIT_M = 1.0
# Example dimensions of the inflated load envelope in the simulated scene.
REQUIRED_WIDTH_M = 4.8
REQUIRED_HEIGHT_M = 3.2
COMPONENTS = ("bridge", "tool", "load")

SIGNALS = {
    "door.state": (FACILITY, DOOR, 3000),
    "zone.occupancy": (AREA_SENSOR, ZONE, 2000),
    "crane.state": (CRANE_CONTROL, CRANE, 3000),
}
EXECUTOR = {
    "PICK_UP": CRANE_CONTROL,
    "RAISE": CRANE_CONTROL,
    "OPEN_DOOR": FACILITY,
    "CROSS_DOOR": CRANE_CONTROL,
    "CLOSE_DOOR": FACILITY,
}
ACTION_INSTANCE = {
    "PICK_UP": "G-05-lift-01-pick-up",
    "RAISE": "G-06-lift-01-raise",
    "OPEN_DOOR": "G-06-door-01-open",
    "CROSS_DOOR": "G-06-lift-01-cross-door",
    "CLOSE_DOOR": "G-06-door-01-close",
}
PREDECESSORS = {
    "PICK_UP": (),
    "RAISE": ("PICK_UP",),
    "OPEN_DOOR": (),
    "CROSS_DOOR": ("PICK_UP", "RAISE"),
    "CLOSE_DOOR": (),
}
DOOR_ACTIONS = {"OPEN_DOOR", "CROSS_DOOR", "CLOSE_DOOR"}
ACTIVE_STATES = {"ISSUED", "READY", "START_AUTHORIZED", "IN_PROGRESS"}


def timestamp(ms: int) -> str:
    return (EPOCH + timedelta(milliseconds=ms)).isoformat(timespec="milliseconds")


def source_time_ms(value: str) -> int:
    moment = datetime.fromisoformat(value)
    if moment.utcoffset() is None:
        raise ValueError("source time must have a UTC offset")
    return (moment - EPOCH) // timedelta(milliseconds=1)


def number(value: object) -> bool:
    return type(value) in (int, float) and isfinite(value)


def valid_frame(signal: str, value: dict) -> bool:
    if signal == "door.state":
        switches = ("open_limit", "closed_limit", "moving", "held_open", "available", "anti_pinch", "power_ok")
        dimensions = (value.get("opening_width_m"), value.get("opening_height_m"))
        return (all(type(value.get(key)) is bool for key in switches)
                and all(number(dimension) and dimension >= 0 for dimension in dimensions)
                and not (value["open_limit"] and value["closed_limit"]))
    if signal == "crane.state":
        return all(type(value.get(key)) is bool for key in ("ready", "grip_locked", "load_ok", "raised", "stopped"))
    spans = value.get("spans_m")
    if not isinstance(spans, dict) or set(spans) != set(COMPONENTS):
        return False
    return (all(type(value.get(key)) is bool for key in ("other_targets_clear", "target_bay_available"))
            and all(isinstance(span, list) and len(span) == 2 and all(number(x) for x in span)
                    and span[0] <= span[1] for span in spans.values()))


def in_door(zone: dict) -> bool:
    return any(tail <= ZONE_EXIT_M and head >= ZONE_ENTRY_M for tail, head in zone["spans_m"].values())


def fully_exited(zone: dict) -> bool:
    return all(tail > ZONE_EXIT_M for tail, _ in zone["spans_m"].values())


class ContractError(Exception):
    def __init__(self, status: int, reason: str):
        self.status = status
        self.reason = reason


@dataclass(frozen=True)
class Fact:
    value: dict
    ts_ms: int
    fresh_until_ms: int
    event_id: str
    seq: int
    usable: bool


@dataclass(frozen=True)
class Action:
    step_id: str
    instance_id: str
    executor: str
    predecessors: tuple[str, ...]


@dataclass
class Permit:
    permit_id: str
    request_id: str
    action: str
    action_instance_id: str
    executor: str
    issued_ms: int
    condition_results: list[dict]
    state: str = "ISSUED"
    revision: int = 1
    task_revision: int = 1
    accepted_by: set[str] = field(default_factory=set)
    sent_attempts: int = 0
    start_id: str | None = None
    start_registered_ms: int | None = None
    start_until_ms: int | None = None
    revoked_ms: int | None = None
    revocation_reasons: list[str] = field(default_factory=list)
    start_facts: dict[str, str] = field(default_factory=dict)
    motion_facts: dict[str, str] = field(default_factory=dict)
    revocation_facts: dict[str, str] = field(default_factory=dict)
    motion_ms: int | None = None
    entered_zone: bool = False
    stop_reported: bool = False
    receipt_id: str | None = None

    @property
    def valid_until_ms(self) -> int:
        return self.issued_ms + 120_000


class DoorInterlockSimulation:
    """One simulated door, one steel lift and separate facility/crane actors."""

    process_version = PROCESS_VERSION
    id_prefix = "sim"
    task_id = TASK
    signals = SIGNALS
    actions = {
        action: Action(instance[:4], instance, EXECUTOR[action], PREDECESSORS[action])
        for action, instance in ACTION_INSTANCE.items()
    }
    _valid_frame = staticmethod(valid_frame)

    def __init__(self):
        self.now_ms = 0
        self.task_revision = 1
        self.task_registered = False
        self.facts: dict[str, Fact] = {}
        self.latest_event_ids: set[str] = set()
        self.streams: dict[str, tuple[str, int, int]] = {}
        self.retired_sessions: set[tuple[str, str]] = set()
        self.zone_clear_since_ms: int | None = None
        self.permits: dict[str, Permit] = {}
        self.requests: dict[tuple[str, str], tuple[dict, dict]] = {}
        self.receipts: dict[str, Permit] = {}
        self.action_event_results: dict[tuple[str, str], tuple[dict, dict]] = {}
        self.door_owner: str | None = None
        self.timeline: list[dict] = []
        self.lock = RLock()

    def advance(self, milliseconds: int) -> None:
        if type(milliseconds) is not int or milliseconds < 0:
            raise ValueError("simulation time must move forward in integer milliseconds")
        with self.lock:
            self.now_ms += milliseconds
            self._review()

    def request(self, method: str, path: str, source: str, payload: dict | None = None) -> tuple[int, dict]:
        """Exchange the simulated subset of the V1.0 JSON contract, without sockets."""
        with self.lock:
            try:
                return 200, deepcopy(self._dispatch(method, path, source, deepcopy(payload or {})))
            except ContractError as error:
                return error.status, {"reason_code": error.reason}
            except (KeyError, TypeError, ValueError, OverflowError):
                return 400, {"reason_code": "INVALID_PAYLOAD"}

    def _dispatch(self, method: str, path: str, source: str, body: dict) -> dict:
        if method == "PUT" and path == f"{API}/tasks/{self.task_id}":
            self._authorize(source, PSMS)
            if (body["site_id"], body["task_revision"], body["process_version"], body["simulated"]) != (
                    SITE, self.task_revision, self.process_version, True):
                raise ContractError(409, "TASK_SCOPE_MISMATCH")
            if not self.task_registered:
                self.task_registered = True
                self._record("TASK_REGISTERED", source=source, process_version=self.process_version)
            return {"task_id": self.task_id, "task_revision": self.task_revision, "simulated": True}
        if method == "POST" and path == f"{API}/facts/batch":
            results = []
            for item in body["events"]:
                results.append(self._ingest(source, item))
                self._review()
            return {"results": results}
        self._review()
        if method == "POST" and path == f"{API}/permit-requests":
            return self._apply(source, body)
        if method == "POST" and path == f"{API}/acknowledgements":
            return self._acknowledge(source, body)
        if method == "POST" and path == f"{API}/action-events":
            return self._action_event(source, body)
        if method == "POST" and path == f"{API}/reconciliations":
            return self._reconcile(source, body)
        if method == "GET" and path == f"{API}/tasks/{self.task_id}/timeline":
            self._authorize(source, PSMS)
            return self._timeline_view()
        prefix = f"{API}/permits/"
        if path.startswith(prefix):
            permit_id, _, operation = path[len(prefix):].partition("/")
            permit = self._permit(permit_id)
            if method == "GET" and not operation:
                self._authorize(source, PSMS, permit.executor)
                return self._permit_view(permit)
            if method == "POST" and operation == "start":
                return self._start(source, permit, body)
        raise ContractError(404, "UNKNOWN_SIMULATION_ROUTE")

    @staticmethod
    def _authorize(source: str, *allowed: str) -> None:
        if source not in allowed:
            raise ContractError(403, "SOURCE_OUT_OF_SCOPE")

    def _timeline_view(self) -> dict:
        zone = self._fresh("zone.occupancy")
        occupied = None if zone is None else in_door(zone.value) or not zone.value["other_targets_clear"]
        return {"task_id": self.task_id, "simulated": True, "door_owner": self.door_owner,
                "door_zone_occupied": occupied, "events": list(self.timeline)}

    def _record(self, event: str, **details) -> None:
        self.timeline.append({"event": event, "ts": timestamp(self.now_ms), **details})

    def _ingest(self, source: str, event: dict) -> dict:
        signal = event["signal_key"]
        owner, object_id, max_age = self.signals[signal]
        self._authorize(source, owner)
        event_id = event["event_id"]
        result = {"event_id": event_id}
        if (event["site_id"], event["object_id"], event["source_id"], event["stream_id"]) != (
                SITE, object_id, source, signal) or event["simulated"] is not True:
            raise ContractError(409, "FACT_SCOPE_MISMATCH")
        if event["cached"] or event_id in self.latest_event_ids:
            return {**result, "accepted": False, "reason_code": "HISTORICAL_OR_DUPLICATE"}
        ts_ms = source_time_ms(event["ts_event"])
        seq, session = event["seq"], event["source_session_id"]
        if type(seq) is not int or seq < 1 or not isinstance(session, str) or not session or not 0 <= ts_ms <= self.now_ms:
            raise ContractError(400, "INVALID_FACT_SEQUENCE_OR_TIME")
        previous_stream = self.streams.get(signal)
        restarted = False
        if previous_stream:
            previous_session, previous_seq, previous_time = previous_stream
            if ((signal, session) in self.retired_sessions or ts_ms < previous_time
                    or (session == previous_session and seq <= previous_seq)):
                return {**result, "accepted": False, "reason_code": "OUT_OF_ORDER"}
            if session != previous_session:
                if event.get("full_snapshot") is not True or ts_ms <= previous_time:
                    return {**result, "accepted": False, "reason_code": "NEW_SESSION_NEEDS_SNAPSHOT"}
                self.retired_sessions.add((signal, previous_session))
                restarted = True
        value = event["value"]
        usable = event["quality_code"] == "GOOD" and isinstance(value, dict) and self._valid_frame(signal, value)
        fact = Fact(value, ts_ms, ts_ms + max_age, event_id, seq, usable)
        previous = self.facts.get(signal)
        self.latest_event_ids.add(event_id)
        self.streams[signal] = (session, seq, ts_ms)
        self.facts[signal] = fact
        self._observe_fact(signal, previous, fact, restarted)
        self._record("FACT", signal=signal, event_id=event_id, source=source, usable=usable, seq=seq,
                     source_session_id=session, quality=event["quality_code"], source_time=event["ts_event"], value=value)
        return {**result, "accepted": True, "usable": usable}

    def _observe_fact(self, signal: str, previous: Fact | None, current: Fact, restarted: bool) -> None:
        if signal == "zone.occupancy":
            if restarted:
                self.zone_clear_since_ms = None
            self._update_clear_window(previous, current)

    def _update_clear_window(self, previous: Fact | None, current: Fact) -> None:
        good = current.usable and self.now_ms <= current.fresh_until_ms
        if not good or not current.value["other_targets_clear"] or in_door(current.value):
            self.zone_clear_since_ms = None
            return
        if self.zone_clear_since_ms is None or previous is None or current.ts_ms - previous.ts_ms > 1000:
            self.zone_clear_since_ms = current.ts_ms

    def _fresh(self, signal: str) -> Fact | None:
        fact = self.facts.get(signal)
        if fact and fact.usable and self.now_ms <= fact.fresh_until_ms:
            return fact
        return None

    @staticmethod
    def _condition(key: str, value: bool | None, fact: Fact | None = None) -> dict:
        result = "UNKNOWN" if value is None else "PASS" if value else "FAIL"
        return {"condition_key": key, "required": True, "result": result,
                "evidence_ref": fact.event_id if fact else None,
                "observed": value, "fresh_until_ms": fact.fresh_until_ms if fact else None}

    def _door_operation(self, action: str) -> str:
        return action

    def _before_door(self, action: str, zone: dict) -> bool:
        return all(head < ZONE_ENTRY_M for _, head in zone["spans_m"].values())

    def _beyond_door(self, action: str, zone: dict) -> bool:
        return fully_exited(zone)

    def _door_load_required(self, action: str) -> bool:
        return True

    def _conditions(self, action: str, permit: Permit | None = None) -> list[dict]:
        conditions = []

        def check(key: str, value: bool | None, fact: Fact | None = None) -> None:
            conditions.append(self._condition(key, value, fact))

        running = permit is not None and permit.state == "IN_PROGRESS"
        zone = self._fresh("zone.occupancy")
        check("ZONE_COVERAGE_CLEAR", zone.value["other_targets_clear"] if zone else None, zone)
        operation = self._door_operation(action)
        if operation in DOOR_ACTIONS:
            door = self._fresh("door.state")
            check("DOOR_STATE_AVAILABLE", True if door else None, door)
            check("DOOR_RESOURCE_AVAILABLE", self.door_owner is None
                  or (permit is not None and self.door_owner == permit.permit_id))
            if door:
                value = door.value
                check("DOOR_PROTECTION_READY", value["available"] and value["anti_pinch"] and value["power_ok"], door)
                if operation == "CROSS_DOOR" or not running:
                    check("DOOR_STATIONARY", not value["moving"], door)
                if operation == "CROSS_DOOR" or (operation == "CLOSE_DOOR" and not running):
                    check("DOOR_OPEN_LIMIT", value["open_limit"] and not value["closed_limit"], door)
                    check("DOOR_HELD_OPEN", value["held_open"], door)
                if operation == "CROSS_DOOR":
                    check("DOOR_CLEARANCE", value["opening_width_m"] >= REQUIRED_WIDTH_M
                          and value["opening_height_m"] >= REQUIRED_HEIGHT_M, door)
            if operation in {"OPEN_DOOR", "CLOSE_DOOR"}:
                clear = zone is not None and zone.value["other_targets_clear"] and not in_door(zone.value)
                check("DOOR_SWEEP_CLEAR", clear if zone else None, zone)
                if operation == "CLOSE_DOOR" and not running:
                    since = self.zone_clear_since_ms
                    check("DOOR_CLEAR_FOR_5_SECONDS", clear and since is not None and zone.ts_ms - since >= 5000
                          and self.now_ms - zone.ts_ms <= 1000 if zone else None, zone)
            elif zone:
                check("TARGET_BAY_AVAILABLE", zone.value["target_bay_available"], zone)
                if not running:
                    check("APPROACH_BEFORE_DOOR", self._before_door(action, zone.value), zone)
        if operation in {"PICK_UP", "RAISE", "CROSS_DOOR"}:
            crane = self._fresh("crane.state")
            check("CRANE_READY", crane.value["ready"] if crane else None, crane)
            if crane and operation in {"RAISE", "CROSS_DOOR"} and self._door_load_required(action):
                check("LOAD_SECURED", crane.value["grip_locked"] and crane.value["load_ok"], crane)
                if operation == "CROSS_DOOR":
                    check("LOAD_RAISED", crane.value["raised"], crane)
        return conditions

    @staticmethod
    def _decision(conditions: list[dict]) -> str:
        results = {item["result"] for item in conditions}
        if "FAIL" in results:
            return "HOLD"
        return "UNKNOWN" if "UNKNOWN" in results else "PASS"

    def _validate_action_scope(self, action: str, body: dict) -> None:
        device = DOOR if self.actions[action].executor == FACILITY else CRANE
        if body["device_ids"] != [device]:
            raise ContractError(409, "DEVICE_SCOPE_MISMATCH")
        if action in DOOR_ACTIONS and body["route_or_door_ids"] != [DOOR]:
            raise ContractError(409, "DOOR_SCOPE_MISMATCH")
        if action == "CROSS_DOOR" and (body["source_zone_id"], body["target_zone_id"], body["tool_ids"],
                                      body["vehicle_or_material_ids"]) != (TRANSFER, BAY, [TOOL], [LOAD]):
            raise ContractError(409, "CROSSING_SCOPE_MISMATCH")

    def _predecessors_complete(self, action: str, predecessors: list[str]) -> bool:
        expected = self.actions[action].predecessors
        return (len(predecessors) == len(expected) and all(receipt in self.receipts for receipt in predecessors)
                and sorted(self.receipts[receipt].action for receipt in predecessors) == sorted(expected))

    def _apply(self, source: str, body: dict) -> dict:
        action = body["requested_action"]
        definition = self.actions[action]
        self._authorize(source, PSMS, definition.executor)
        if not self.task_registered or (body["site_id"], body["task_id"], body["task_revision"], body["process_version"]) != (
                SITE, self.task_id, self.task_revision, self.process_version):
            raise ContractError(409, "TASK_SCOPE_MISMATCH")
        if (body["step_id"], body["action_instance_id"]) != (definition.step_id, definition.instance_id):
            raise ContractError(409, "ACTION_STEP_MISMATCH")
        self._validate_action_scope(action, body)
        request_key = (source, body["request_id"])
        existing = self.requests.get(request_key)
        if existing:
            previous_body, response = existing
            if previous_body != body:
                raise ContractError(409, "REQUEST_ID_CONFLICT")
            return self._permit_view(self._permit(response["permit_id"])) if response["permit_id"] else response
        conditions = self._conditions(action)
        receipt_ids = body["predecessor_receipt_ids"]
        if not isinstance(receipt_ids, list):
            raise ContractError(400, "INVALID_PREDECESSORS")
        if not self._predecessors_complete(action, receipt_ids):
            conditions.append(self._condition("PREDECESSOR_NOT_COMPLETE", False))
        if any(p.action_instance_id == definition.instance_id and p.task_revision == self.task_revision
               and p.state in ACTIVE_STATES | {"COMPLETED"}
               for p in self.permits.values()):
            conditions.append(self._condition("ACTION_ALREADY_AUTHORIZED", False))
        decision = self._decision(conditions)
        response = {"request_id": body["request_id"], "permit_id": None, "decision": decision, "conditions": conditions,
                    "blocking_reasons": self._failed_keys(conditions)}
        if decision == "PASS":
            permit_id = f"{self.id_prefix}-permit-{len(self.permits) + 1:03}"
            permit = Permit(permit_id, body["request_id"], action, definition.instance_id,
                            definition.executor, self.now_ms, conditions, task_revision=self.task_revision)
            self.permits[permit_id] = permit
            self._reserve_resources(permit)
            response = self._permit_view(permit)
        self.requests[request_key] = (body, response)
        self._record("ASSESSMENT", action=action, step_id=definition.step_id, action_instance_id=definition.instance_id,
                     predecessor_receipt_ids=receipt_ids, request_id=body["request_id"], decision=decision,
                     permit_id=response["permit_id"], reasons=response["blocking_reasons"], conditions=conditions)
        if response["permit_id"]:
            self._send_notice(self._permit(response["permit_id"]))
        return response

    def _reserve_resources(self, permit: Permit) -> None:
        if self._door_operation(permit.action) in DOOR_ACTIONS:
            self.door_owner = permit.permit_id

    def _permit(self, permit_id: str) -> Permit:
        permit = self.permits.get(permit_id)
        if permit is None:
            raise ContractError(404, "UNKNOWN_PERMIT")
        return permit

    def _permit_view(self, permit: Permit) -> dict:
        return {"request_id": permit.request_id, "permit_id": permit.permit_id, "permit_revision": permit.revision,
                "permit_state": permit.state, "task_revision": permit.task_revision, "decision": "REVOKED" if permit.state == "REVOKED" else "PASS",
                "issued_at": timestamp(permit.issued_ms), "valid_until": timestamp(permit.valid_until_ms),
                "recipient_ack_status": {source: source in permit.accepted_by for source in (PSMS, permit.executor)},
                "conditions": permit.condition_results, "blocking_reasons": permit.revocation_reasons,
                "receipt_id": permit.receipt_id, "simulated": True}

    def _send_notice(self, permit: Permit) -> None:
        permit.sent_attempts += 1
        self._record("PERMIT_NOTICE", permit_id=permit.permit_id, message_id=f"{permit.permit_id}:issue",
                     attempt=permit.sent_attempts, recipients=sorted({PSMS, permit.executor} - permit.accepted_by))

    def _acknowledge(self, source: str, body: dict) -> dict:
        permit = self._permit(body["permit_id"])
        self._authorize(source, PSMS, permit.executor)
        if body["message_id"] == f"{permit.permit_id}:revoke" and permit.state == "REVOKED":
            if body["permit_revision"] != permit.revision:
                raise ContractError(409, "PERMIT_REVISION_MISMATCH")
            self._record("REVOCATION_RECEIVED", permit_id=permit.permit_id, source=source)
            return self._permit_view(permit)
        if body["message_id"] != f"{permit.permit_id}:issue":
            raise ContractError(409, "MESSAGE_SCOPE_MISMATCH")
        if permit.state not in ACTIVE_STATES:
            self._record("LATE_ACK", permit_id=permit.permit_id, source=source, state=permit.state)
            return self._permit_view(permit)
        if body["permit_revision"] != permit.revision:
            raise ContractError(409, "PERMIT_REVISION_MISMATCH")
        if source not in permit.accepted_by:
            permit.accepted_by.add(source)
            self._record("PERMIT_RECEIVED", permit_id=permit.permit_id, source=source)
        if permit.state == "ISSUED" and {PSMS, permit.executor} <= permit.accepted_by:
            permit.state = "READY"
        return self._permit_view(permit)

    def _start(self, source: str, permit: Permit, body: dict) -> dict:
        self._authorize(source, permit.executor)
        if (body["permit_revision"] != permit.revision
                or body["task_revision"] != permit.task_revision or permit.task_revision != self.task_revision):
            raise ContractError(409, "PERMIT_REVISION_MISMATCH")
        if permit.start_id:
            return {"start_registered": True, "permit_state": permit.state, "may_start": False}
        if permit.state != "READY":
            raise ContractError(409, "PERMIT_NOT_READY")
        conditions = self._conditions(permit.action, permit)
        if self._decision(conditions) != "PASS":
            self._revoke(permit, self._failed_keys(conditions))
            raise ContractError(409, "START_RECHECK_FAILED")
        deadlines = [item["fresh_until_ms"] for item in conditions if item["fresh_until_ms"] is not None]
        deadline = min(self.now_ms + 2000, permit.valid_until_ms, *deadlines)
        if deadline <= self.now_ms:
            raise ContractError(409, "START_EVIDENCE_EXPIRING")
        start_request_id = body["start_request_id"]
        if not isinstance(start_request_id, str) or not start_request_id:
            raise ContractError(400, "INVALID_START_REQUEST_ID")
        permit.start_id = f"{permit.permit_id}:{start_request_id}"
        permit.start_registered_ms = self.now_ms
        permit.start_until_ms = deadline
        permit.start_facts = {signal: fact.event_id for signal, fact in self.facts.items()}
        permit.state = "START_AUTHORIZED"
        self._record("START_AUTHORIZED", permit_id=permit.permit_id, start_id=permit.start_id)
        return {"start_id": permit.start_id, "valid_until": timestamp(deadline), "may_start": True}

    @staticmethod
    def _failed_keys(conditions: list[dict]) -> list[str]:
        return [item["condition_key"] for item in conditions if item["result"] != "PASS"]

    def _review(self) -> None:
        for permit in self.permits.values():
            if permit.state not in ACTIVE_STATES:
                continue
            if permit.state == "ISSUED" and self.now_ms >= permit.issued_ms + 6000:
                self._revoke(permit, ["RECIPIENT_ACK_TIMEOUT"])
                continue
            while (permit.state == "ISSUED" and permit.sent_attempts < 3
                   and self.now_ms >= permit.issued_ms + 2000 * permit.sent_attempts):
                self._send_notice(permit)
            if self.now_ms >= permit.valid_until_ms and not permit.start_id:
                permit.state = "EXPIRED"
                self._release_resources(permit)
                self._record("EXPIRED", permit_id=permit.permit_id)
                continue
            if (self.now_ms >= permit.valid_until_ms or
                    (permit.state == "START_AUTHORIZED" and self.now_ms >= permit.start_until_ms)):
                self._revoke(permit, ["AUTHORIZATION_EXPIRED"])
                continue
            action_deadline = self._action_timeout_ms(permit.action)
            if permit.motion_ms is not None and self.now_ms >= permit.motion_ms + action_deadline:
                self._revoke(permit, ["ACTION_TIMEOUT"])
                continue
            conditions = self._conditions(permit.action, permit)
            reasons = self._failed_keys(conditions)
            if reasons:
                self._revoke(permit, reasons)
                continue
            zone = self._fresh("zone.occupancy")
            if permit.state == "IN_PROGRESS" and self._door_operation(permit.action) == "CROSS_DOOR" and zone and in_door(zone.value):
                permit.entered_zone = True

    def _action_timeout_ms(self, action: str) -> int:
        return 15_000 if self._door_operation(action) in {"OPEN_DOOR", "CLOSE_DOOR"} else 60_000

    def _revoke(self, permit: Permit, reasons: list[str]) -> None:
        permit.state = "REVOKED"
        permit.revoked_ms = self.now_ms
        permit.revocation_facts = {signal: fact.event_id for signal, fact in self.facts.items()}
        permit.revocation_reasons = reasons
        permit.revision += 1
        if not permit.start_id:
            self._release_resources(permit)
        self._record("REVOKED", permit_id=permit.permit_id, reasons=reasons,
                     message_id=f"{permit.permit_id}:revoke", door_owner=self.door_owner)

    def _release_resources(self, permit: Permit) -> None:
        if self.door_owner == permit.permit_id:
            self.door_owner = None
            self._record("DOOR_RESERVATION_RELEASED", permit_id=permit.permit_id)

    def _action_event(self, source: str, body: dict) -> dict:
        permit = self._permit(body["permit_id"])
        self._authorize(source, permit.executor)
        if (body["task_id"], body["action_instance_id"], body["start_id"]) != (
                self.task_id, permit.action_instance_id, permit.start_id) or permit.start_id is None:
            raise ContractError(409, "ACTION_SCOPE_MISMATCH")
        event_id = body["event_id"]
        key = (source, event_id)
        prior = self.action_event_results.get(key)
        if prior:
            if body != prior[0]:
                raise ContractError(409, "EVENT_ID_CONFLICT")
            return prior[1]
        event_type = body["event_type"]
        at = source_time_ms(body["ts_event"])
        if not permit.issued_ms <= at <= self.now_ms:
            raise ContractError(400, "INVALID_ACTION_TIME")
        result = {"recorded": True, "event_type": event_type, "receipt_id": None}
        if event_type in {"command_issued", "command_accepted"}:
            pass
        elif event_type == "motion_started":
            if permit.state != "START_AUTHORIZED" or not permit.start_registered_ms <= at < permit.start_until_ms:
                raise ContractError(409, "START_NOT_AUTHORIZED")
            permit.motion_ms = at
            permit.motion_facts = {signal: fact.event_id for signal, fact in self.facts.items()}
            permit.state = "IN_PROGRESS"
            self._review()
        elif event_type == "physical_state":
            if (permit.state == "REVOKED" and body["physical_state"] == "STOPPED"
                    and permit.revoked_ms <= at <= self.now_ms):
                permit.stop_reported = True
        elif event_type == "step_completed":
            if permit.state != "IN_PROGRESS" or at < permit.motion_ms:
                self._record("COMPLETION_NOT_CONFIRMED", permit_id=permit.permit_id, event_id=event_id,
                             reason="MOTION_NOT_CONFIRMED", state=permit.state)
                result["reason_code"] = "MOTION_NOT_CONFIRMED"
            else:
                facts = self._completion_facts(permit, at)
                if facts is None:
                    self._record("COMPLETION_NOT_CONFIRMED", permit_id=permit.permit_id, event_id=event_id,
                                 reason="PHYSICAL_COMPLETION_UNPROVEN")
                    result["reason_code"] = "PHYSICAL_COMPLETION_UNPROVEN"
                else:
                    permit.receipt_id = f"{self.id_prefix}-receipt-{len(self.receipts) + 1:03}"
                    self.receipts[permit.receipt_id] = permit
                    permit.state = "COMPLETED"
                    self._release_resources(permit)
                    self._record("COMPLETED", permit_id=permit.permit_id, action=permit.action,
                                 step_id=self.actions[permit.action].step_id, receipt_id=permit.receipt_id,
                                 evidence=[fact.event_id for fact in facts])
                    self._on_completed(permit)
                    result["receipt_id"] = permit.receipt_id
        elif event_type in {"failed", "timeout", "rejected"}:
            if permit.state in ACTIVE_STATES:
                self._revoke(permit, [event_type.upper()])
        else:
            raise ContractError(400, "UNKNOWN_ACTION_EVENT")
        self._record("ACTION_EVENT", permit_id=permit.permit_id, event_id=event_id,
                     event_type=event_type, source=source, state=permit.state, source_time=body["ts_event"])
        self.action_event_results[key] = (body, result)
        return result

    def _on_completed(self, permit: Permit) -> None:
        """Record any scene-specific result that accompanies a verified receipt."""

    def _completion_facts(self, permit: Permit, completion_ms: int) -> tuple[Fact, ...] | None:
        operation = self._door_operation(permit.action)
        if operation == "CROSS_DOOR":
            signal = "zone.occupancy"
        elif operation in {"OPEN_DOOR", "CLOSE_DOOR"}:
            signal = "door.state"
        else:
            signal = "crane.state"
        fact = self._fresh(signal)
        if (fact is None or fact.event_id == permit.start_facts.get(signal)
                or not permit.motion_ms <= fact.ts_ms <= completion_ms):
            return None
        value = fact.value
        if operation == "OPEN_DOOR":
            complete = value["open_limit"] and not value["moving"] and value["held_open"]
        elif operation == "CLOSE_DOOR":
            complete = value["closed_limit"] and not value["moving"]
        elif operation == "CROSS_DOOR":
            complete = permit.entered_zone and self._beyond_door(permit.action, value)
        elif operation == "PICK_UP":
            complete = value["grip_locked"] and value["load_ok"]
        else:
            complete = value["raised"] and value["grip_locked"] and value["load_ok"]
        return (fact,) if complete else None

    def _reconcile(self, source: str, body: dict) -> dict:
        self._authorize(source, PSMS)
        permit = self._permit(body["permit_id"])
        if (permit.state != "REVOKED" or self.door_owner != permit.permit_id
                or body["task_id"] != self.task_id or body["permit_revision"] != permit.revision):
            raise ContractError(409, "RECONCILIATION_SCOPE_MISMATCH")
        zone = self._fresh("zone.occupancy")
        signal = "crane.state" if self._door_operation(permit.action) == "CROSS_DOOR" else "door.state"
        state = self._fresh(signal)
        if not permit.stop_reported or not zone or not state or self.now_ms < permit.start_until_ms:
            raise ContractError(409, "RECONCILIATION_EVIDENCE_MISSING")
        stopped = state.value["stopped"] if signal == "crane.state" else not state.value["moving"]
        clear = zone.value["other_targets_clear"] and not in_door(zone.value)
        if not stopped or not clear or min(zone.ts_ms, state.ts_ms) < permit.revoked_ms:
            raise ContractError(409, "PHYSICAL_EXIT_UNPROVEN")
        self._record("RECONCILED", permit_id=permit.permit_id, evidence=[zone.event_id, state.event_id])
        self._release_resources(permit)
        return {"permit_state": permit.state, "reservation_released": True, "receipt_id": None}
