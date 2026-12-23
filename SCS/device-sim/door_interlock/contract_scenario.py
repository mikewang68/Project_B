"""Simulated actors and controllable time for offline safety scenarios."""
from itertools import count

from . import door_interlock_sim as door

FAR_FROM_DOOR = {part: [-10.0, -8.0] for part in door.COMPONENTS}
APPROACH = {part: [-4.0, -2.0] for part in door.COMPONENTS}
IN_DOOR = {part: [-0.5, 0.5] for part in door.COMPONENTS}
EXITED = {part: [1.1, 4.0] for part in door.COMPONENTS}
OPEN = dict(open_limit=True, closed_limit=False, moving=False, held_open=True,
            opening_width_m=5.0, opening_height_m=4.5)
CLOSED = dict(open_limit=False, closed_limit=True, moving=False, held_open=False,
              opening_width_m=0.0, opening_height_m=0.0)


def idle_hoist(tool_id, place):
    return dict(tool_id=tool_id, place=place, ready=True, stopped=True, local_protection_ok=True,
                load_valid=True, grip_locked=False, grip_released=True, preload_allowed=True, preload_engaged=False,
                movement_inhibited=False, rail_fouled=False, load_kg=0, limit_kg=5_000, height_m=0, clearance_m=0)


class ContractScenario:
    """Simulated external actors. Completion receipts only come from the API."""

    def __init__(self, simulation, frames, action_scope, event_prefix):
        self.simulation = simulation
        self.action_scope = action_scope
        self.event_prefix = event_prefix
        self.serial = count(1)
        self.sequence = {signal: count(1) for signal in self.simulation.signals}
        self.frames = frames
        self.external_signals: set[str] = set()
        self.receipts: dict[str, str] = {}
        self.exchange("PUT", f"/tasks/{self.simulation.task_id}", payload={
            "site_id": door.SITE, "task_revision": self.simulation.task_revision, "process_version": self.simulation.process_version, "simulated": True,
        })
        self.heartbeat()

    def exchange(self, method, path, source=door.PSMS, payload=None, expected_status=200):
        status, result = self.simulation.request(method, door.API + path, source, payload)
        if status != expected_status:
            raise AssertionError(f"{method} {path}: {status} {result}, expected {expected_status}")
        return result

    def event(self, signal, **overrides):
        source, object_id, _ = self.simulation.signals[signal]
        return {"site_id": door.SITE, "event_id": f"{self.event_prefix}-fact-{next(self.serial):04}", "source_id": source,
                "object_id": object_id, "signal_key": signal, "stream_id": signal,
                "source_session_id": f"{source}-session-1", "seq": next(self.sequence[signal]),
                "ts_event": door.timestamp(self.simulation.now_ms), "quality_code": "GOOD", "simulated": True,
                "cached": False, "value": self.frames[signal], **overrides}

    def ingest(self, event):
        return self.exchange("POST", "/facts/batch", event["source_id"], {"events": [event]})["results"][0]

    def report(self, signal, **values):
        self.frames[signal].update(values)
        result = self.ingest(self.event(signal))
        if not result["accepted"] or not result["usable"]:
            raise AssertionError(f"{signal}: {result}")
        return result

    def heartbeat(self, skip=()):
        for signal in self.frames:
            if signal not in skip and signal not in self.external_signals:
                self.report(signal)

    def external_observation(self, signal, values, quality, source_time=None):
        self.external_signals.add(signal)
        event = self.event(signal, value={**self.frames[signal], **values}, quality_code=quality)
        if source_time is None:
            return self.ingest(event)
        result = self.ingest({**event, "ts_event": source_time})
        if result["usable"]:
            return result
        return self.ingest(self.event(signal, quality_code="UNCERTAIN"))

    def tick(self, seconds=1, skip=()):
        for _ in range(seconds):
            self.simulation.advance(1_000)
            self.heartbeat(skip)

    def request_body(self, action, predecessors=None):
        definition = self.simulation.actions[action]
        if predecessors is None:
            predecessors = [self.receipts[name] for name in self.dependencies(action) if name in self.receipts]
        return {"request_id": f"{self.event_prefix}-req-{next(self.serial):04}", "site_id": door.SITE, "task_id": self.simulation.task_id,
                "task_revision": self.simulation.task_revision, "process_version": self.simulation.process_version, "step_id": definition.step_id,
                "action_instance_id": definition.instance_id, "requested_action": action,
                "requested_time": door.timestamp(self.simulation.now_ms), "predecessor_receipt_ids": list(predecessors),
                **self.action_scope(action)}

    def apply(self, action, predecessors=None):
        return self.exchange("POST", "/permit-requests", payload=self.request_body(action, predecessors))

    def status(self, permit):
        return self.exchange("GET", f"/permits/{permit['permit_id']}")

    def action_event(self, permit, event_type, **values):
        definition = self.simulation.actions[permit["action"]]
        return self.exchange("POST", "/action-events", definition.executor, {
            "task_id": self.simulation.task_id, "permit_id": permit["permit_id"], "start_id": permit["start_id"],
            "action_instance_id": definition.instance_id, "event_id": f"{self.event_prefix}-action-{next(self.serial):04}",
            "event_type": event_type, "ts_event": door.timestamp(self.simulation.now_ms), **values,
        })

    def begin(self, action):
        permit = self.apply(action)
        if permit["decision"] != "PASS":
            raise AssertionError(f"{action}: {permit['decision']} {permit['blocking_reasons']}")
        executor = self.simulation.actions[action].executor
        permit_id = permit["permit_id"]
        for source in (door.PSMS, executor):
            self.exchange("POST", "/acknowledgements", source, {
                "permit_id": permit_id, "message_id": f"{permit_id}:issue", "permit_revision": permit["permit_revision"],
            })
        start = self.exchange("POST", f"/permits/{permit_id}/start", executor, {
            "start_request_id": f"{self.event_prefix}-start-{next(self.serial):04}", "permit_revision": permit["permit_revision"],
            "task_revision": self.simulation.task_revision,
        })
        if not start["may_start"]:
            raise AssertionError(f"{action}: {start}")
        execution = {**permit, "action": action, "start_id": start["start_id"]}
        for event_type in ("command_issued", "command_accepted", "motion_started"):
            self.action_event(execution, event_type)
        return execution

    def finish(self, permit):
        result = self.action_event(permit, "step_completed")
        if not result["receipt_id"]:
            raise AssertionError(f"{permit['action']}: {result}")
        self.receipts[permit["action"]] = result["receipt_id"]
        return result["receipt_id"]

    def perform(self, action, *observations):
        permit = self.begin(action)
        for signal, values in observations:
            self.report(signal, **values)
        return self.finish(permit)

    def dependencies(self, action):
        return self.simulation.actions[action].predecessors

    def timeline(self):
        return self.exchange("GET", f"/tasks/{self.simulation.task_id}/timeline")
