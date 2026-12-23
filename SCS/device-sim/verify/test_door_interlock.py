"""QA-02 contract simulation and door resource regression tests."""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import importlib.util
from itertools import count
from pathlib import Path
import sys
from threading import Barrier
import unittest

SIMULATOR = Path(__file__).resolve().parents[1] / "door_interlock" / "door_interlock_sim.py"
spec = importlib.util.spec_from_file_location("door_interlock_sim", SIMULATOR)
sim = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = sim
spec.loader.exec_module(sim)

APPROACH = {part: [-4.0, -2.0] for part in sim.COMPONENTS}
IN_DOOR = {part: [-0.5, 0.5] for part in sim.COMPONENTS}
EXITED = {part: [1.1, 4.0] for part in sim.COMPONENTS}
LOAD_AT_EXIT_LINE = {**EXITED, "load": [1.0, 3.0]}
OPEN_LIMITS = dict(open_limit=True, closed_limit=False, moving=False, held_open=True,
                   opening_width_m=5.0, opening_height_m=4.5)
CLOSED_LIMITS = dict(open_limit=False, closed_limit=True, moving=False, held_open=False,
                     opening_width_m=0.0, opening_height_m=0.0)


class DoorScenario:
    def __init__(self, case: unittest.TestCase):
        self.case = case
        self.simulation = sim.DoorInterlockSimulation()
        self.serial = count(1)
        self.frames = {
            "door.state": {**CLOSED_LIMITS, "available": True, "anti_pinch": True, "power_ok": True},
            "zone.occupancy": {"other_targets_clear": True, "target_bay_available": True, "spans_m": APPROACH},
            "crane.state": {"ready": True, "grip_locked": False, "load_ok": False, "raised": False, "stopped": True},
        }
        self.exchange("PUT", f"/tasks/{sim.TASK}", sim.PSMS, {
            "site_id": sim.SITE, "task_revision": 1, "process_version": sim.PROCESS_VERSION, "simulated": True,
        })
        self.heartbeat()

    def exchange(self, method, path, source=sim.PSMS, payload=None, expected_status=200):
        status, result = self.simulation.request(method, sim.API + path, source, payload)
        self.case.assertEqual(expected_status, status, result)
        return result

    def event(self, signal, **overrides):
        source, object_id, _ = sim.SIGNALS[signal]
        seq = next(self.serial)
        return {"site_id": sim.SITE, "event_id": f"sim-fact-{seq:04}", "source_id": source,
                "object_id": object_id, "signal_key": signal, "stream_id": signal,
                "source_session_id": f"{source}-session-1", "seq": seq,
                "ts_event": sim.timestamp(self.simulation.now_ms), "quality_code": "GOOD",
                "simulated": True, "cached": False, "value": self.frames[signal], **overrides}

    def ingest(self, event):
        return self.exchange("POST", "/facts/batch", event["source_id"], {"events": [event]})["results"][0]

    def report(self, signal, **values):
        self.frames[signal].update(values)
        result = self.ingest(self.event(signal))
        self.case.assertTrue(result["accepted"], result)

    def heartbeat(self, skip=()):
        for signal in self.frames:
            if signal not in skip:
                self.report(signal)

    def tick(self, seconds=1, skip=()):
        for _ in range(seconds):
            self.simulation.advance(1000)
            self.heartbeat(skip)

    def request_body(self, action, predecessors=()):
        device = sim.DOOR if sim.EXECUTOR[action] == sim.FACILITY else sim.CRANE
        return {"request_id": f"sim-req-{next(self.serial):04}", "site_id": sim.SITE, "task_id": sim.TASK,
                "task_revision": 1, "process_version": sim.PROCESS_VERSION,
                "step_id": "G-05" if action == "PICK_UP" else "G-06",
                "action_instance_id": sim.ACTION_INSTANCE[action], "requested_action": action,
                "source_zone_id": sim.TRANSFER, "target_zone_id": sim.BAY, "device_ids": [device],
                "tool_ids": [sim.TOOL], "vehicle_or_material_ids": [sim.LOAD],
                "route_or_door_ids": [sim.DOOR] if action in sim.DOOR_ACTIONS else [],
                "predecessor_receipt_ids": list(predecessors), "requested_time": sim.timestamp(self.simulation.now_ms)}

    def apply(self, action, predecessors=(), decision="PASS", blocked_by=None):
        result = self.exchange("POST", "/permit-requests", payload=self.request_body(action, predecessors))
        self.case.assertEqual(decision, result["decision"], result)
        self.case.assertEqual(decision == "PASS", result["permit_id"] is not None)
        if blocked_by:
            self.case.assertIn(blocked_by, result["blocking_reasons"])
        return result

    def status(self, permit):
        return self.exchange("GET", f"/permits/{permit['permit_id']}")

    def ack(self, permit, source, kind="issue"):
        permit_id = permit["permit_id"]
        return self.exchange("POST", "/acknowledgements", source, {
            "permit_id": permit_id, "permit_revision": permit["permit_revision"], "message_id": f"{permit_id}:{kind}",
        })

    def start(self, permit, executor):
        start_request = {"start_request_id": f"start-{next(self.serial):04}",
                         "permit_revision": permit["permit_revision"], "task_revision": 1}
        result = self.exchange("POST", f"/permits/{permit['permit_id']}/start", executor, start_request)
        self.case.assertTrue(result["may_start"])
        return result["start_id"]

    def action_event(self, permit, event_type, **extra):
        event = {"task_id": sim.TASK, "permit_id": permit["permit_id"],
                 "action_instance_id": sim.ACTION_INSTANCE[permit["action"]], "start_id": permit["start_id"],
                 "event_id": f"sim-action-{next(self.serial):04}", "event_type": event_type,
                 "ts_event": sim.timestamp(self.simulation.now_ms), **extra}
        return self.exchange("POST", "/action-events", sim.EXECUTOR[permit["action"]], event)

    def begin(self, action, predecessors=()):
        permit = self.apply(action, predecessors)
        executor = sim.EXECUTOR[action]
        self.ack(permit, sim.PSMS)
        ready = self.ack(permit, executor)
        self.case.assertEqual("READY", ready["permit_state"])
        execution = {**permit, "action": action, "start_id": self.start(ready, executor)}
        self.action_event(execution, "command_issued")
        self.action_event(execution, "command_accepted")
        self.action_event(execution, "motion_started")
        return execution

    def complete(self, permit):
        response = self.action_event(permit, "step_completed")
        self.case.assertIsNotNone(response["receipt_id"], response)
        return response["receipt_id"]

    def prepare_steel(self):
        pickup = self.begin("PICK_UP")
        self.report("crane.state", grip_locked=True, load_ok=True)
        pickup_receipt = self.complete(pickup)
        raise_permit = self.begin("RAISE", [pickup_receipt])
        self.report("crane.state", raised=True)
        return pickup_receipt, self.complete(raise_permit)

    def open_door(self):
        opening = self.begin("OPEN_DOOR")
        self.report("door.state", closed_limit=False, moving=True)
        self.report("door.state", **OPEN_LIMITS)
        return self.complete(opening)

    def prepared_open_door(self):
        receipts = self.prepare_steel()
        self.open_door()
        return receipts

    def timeline(self):
        return self.exchange("GET", f"/tasks/{sim.TASK}/timeline")


class DoorInterlockTest(unittest.TestCase):
    def setUp(self):
        self.scenario = DoorScenario(self)

    def test_normal_cycle_requires_tail_exit_and_continuous_clear_window(self):
        s = self.scenario
        receipts = s.prepared_open_door()
        cross = s.begin("CROSS_DOOR", receipts)
        s.report("zone.occupancy", spans_m=IN_DOOR)
        s.report("zone.occupancy", spans_m=LOAD_AT_EXIT_LINE)
        self.assertIsNone(s.action_event(cross, "step_completed")["receipt_id"])
        s.apply("CLOSE_DOOR", decision="HOLD", blocked_by="DOOR_SWEEP_CLEAR")
        self.assertEqual(cross["permit_id"], s.timeline()["door_owner"])
        s.report("zone.occupancy", spans_m=EXITED)
        s.complete(cross)
        s.tick(4)
        s.apply("CLOSE_DOOR", decision="HOLD", blocked_by="DOOR_CLEAR_FOR_5_SECONDS")
        s.tick()
        closing = s.begin("CLOSE_DOOR")
        s.report("door.state", open_limit=False, moving=True, held_open=False)
        self.assertIsNone(s.action_event(closing, "step_completed")["receipt_id"])
        s.report("door.state", **CLOSED_LIMITS)
        s.complete(closing)
        trace = s.timeline()
        actions = [e["action"] for e in trace["events"] if e["event"] == "COMPLETED"]
        self.assertEqual(["PICK_UP", "RAISE", "OPEN_DOOR", "CROSS_DOOR", "CLOSE_DOOR"], actions)
        self.assertIsNone(trace["door_owner"])
        self.assertFalse(trace["door_zone_occupied"])

    def test_closed_or_partially_open_door_blocks_crossing(self):
        s = self.scenario
        receipts = s.prepare_steel()
        s.apply("CROSS_DOOR", receipts, "HOLD", "DOOR_OPEN_LIMIT")
        s.report("door.state", closed_limit=False, opening_width_m=5.0, opening_height_m=4.5, held_open=True)
        s.apply("CROSS_DOOR", receipts, "HOLD", "DOOR_OPEN_LIMIT")

    def test_person_at_door_or_insufficient_opening_blocks_crossing(self):
        s = self.scenario
        receipts = s.prepared_open_door()
        s.report("zone.occupancy", other_targets_clear=False)
        s.apply("CROSS_DOOR", receipts, "HOLD", "ZONE_COVERAGE_CLEAR")
        s.report("zone.occupancy", other_targets_clear=True)
        s.report("door.state", opening_width_m=sim.REQUIRED_WIDTH_M - 0.1)
        s.apply("CROSS_DOOR", receipts, "HOLD", "DOOR_CLEARANCE")
        s.report("door.state", opening_width_m=5.0, opening_height_m=sim.REQUIRED_HEIGHT_M - 0.1)
        s.apply("CROSS_DOOR", receipts, "HOLD", "DOOR_CLEARANCE")

    def test_live_hold_signal_invalidates_an_existing_issued_permission(self):
        s = self.scenario
        receipts = s.prepared_open_door()
        cross = s.apply("CROSS_DOOR", receipts)
        s.ack(cross, sim.PSMS)
        s.ack(cross, sim.CRANE_CONTROL)
        s.report("door.state", held_open=False)
        revoked = s.status(cross)
        self.assertEqual("REVOKED", revoked["permit_state"])
        self.assertIn("DOOR_HELD_OPEN", revoked["blocking_reasons"])
        result = s.exchange("POST", f"/permits/{cross['permit_id']}/start", sim.CRANE_CONTROL, {
            "start_request_id": "after-revocation", "permit_revision": revoked["permit_revision"], "task_revision": 1,
        }, expected_status=409)
        self.assertEqual("PERMIT_NOT_READY", result["reason_code"])

    def test_door_signal_dropout_revokes_and_preserves_occupancy_until_reconciled(self):
        s = self.scenario
        cross = s.begin("CROSS_DOOR", s.prepared_open_door())
        s.report("zone.occupancy", spans_m=IN_DOOR)
        s.tick(3, skip=("door.state",))
        self.assertEqual("IN_PROGRESS", s.status(cross)["permit_state"])
        s.tick(skip=("door.state",))
        revoked = s.status(cross)
        self.assertEqual("REVOKED", revoked["permit_state"])
        self.assertIn("DOOR_STATE_AVAILABLE", revoked["blocking_reasons"])
        self.assertEqual(cross["permit_id"], s.timeline()["door_owner"])
        s.ack(revoked, sim.CRANE_CONTROL, kind="revoke")
        s.report("door.state", **OPEN_LIMITS)
        s.action_event(cross, "physical_state", physical_state="STOPPED")
        s.report("crane.state", stopped=True)
        s.apply("CLOSE_DOOR", decision="HOLD", blocked_by="DOOR_RESOURCE_AVAILABLE")
        reconcile = {"permit_id": cross["permit_id"], "task_id": sim.TASK, "permit_revision": revoked["permit_revision"]}
        s.exchange("POST", "/reconciliations", payload=reconcile, expected_status=409)
        s.report("zone.occupancy", spans_m=LOAD_AT_EXIT_LINE)
        s.exchange("POST", "/reconciliations", payload=reconcile, expected_status=409)
        s.report("zone.occupancy", spans_m=EXITED)
        self.assertEqual(cross["permit_id"], s.timeline()["door_owner"])
        result = s.exchange("POST", "/reconciliations", payload=reconcile)
        self.assertIsNone(result["receipt_id"])
        self.assertTrue(result["reservation_released"])
        self.assertIsNone(s.action_event(cross, "step_completed")["receipt_id"])
        s.tick(5)
        closing = s.begin("CLOSE_DOOR")
        s.report("door.state", **CLOSED_LIMITS)
        s.complete(closing)
        self.assertEqual("REVOKED", s.status(cross)["permit_state"])

    def test_same_batch_recovery_does_not_erase_a_gate_failure(self):
        s = self.scenario
        cross = s.begin("CROSS_DOOR", s.prepared_open_door())
        s.report("zone.occupancy", spans_m=IN_DOOR)
        down = s.event("door.state", quality_code="BAD")
        restored = s.event("door.state")
        s.exchange("POST", "/facts/batch", sim.FACILITY, {"events": [down, restored]})
        result = s.status(cross)
        self.assertEqual("REVOKED", result["permit_state"])
        self.assertIn("DOOR_STATE_AVAILABLE", result["blocking_reasons"])
        self.assertEqual(cross["permit_id"], s.timeline()["door_owner"])

    def test_conflicting_door_limits_and_cached_samples_do_not_authorize(self):
        s = self.scenario
        receipts = s.prepared_open_door()
        s.report("door.state", closed_limit=True)
        s.apply("CROSS_DOOR", receipts, "UNKNOWN", "DOOR_STATE_AVAILABLE")
        event = s.event("door.state", cached=True, value={**s.frames["door.state"], **OPEN_LIMITS})
        self.assertFalse(s.ingest(event)["accepted"])
        s.apply("CROSS_DOOR", receipts, "UNKNOWN", "DOOR_STATE_AVAILABLE")

    def test_missing_receipt_and_mismatched_objects_are_blocked(self):
        s = self.scenario
        pickup, raised = s.prepared_open_door()
        s.apply("CROSS_DOOR", [pickup], "HOLD", "PREDECESSOR_NOT_COMPLETE")
        request = s.request_body("CROSS_DOOR", [pickup, raised])
        request["task_revision"] = 2
        s.exchange("POST", "/permit-requests", payload=request, expected_status=409)
        request["task_revision"] = 1
        request["tool_ids"] = ["unbound-tool"]
        s.exchange("POST", "/permit-requests", payload=request, expected_status=409)

    def test_command_acknowledgement_does_not_confirm_opening(self):
        s = self.scenario
        opening = s.begin("OPEN_DOOR")
        response = s.action_event(opening, "step_completed")
        self.assertIsNone(response["receipt_id"])
        self.assertEqual("PHYSICAL_COMPLETION_UNPROVEN", response["reason_code"])
        self.assertEqual("IN_PROGRESS", s.status(opening)["permit_state"])
        s.report("door.state", **OPEN_LIMITS)
        s.complete(opening)

    def test_only_one_of_concurrent_crossing_and_closing_can_reserve_the_door(self):
        s = self.scenario
        receipts = s.prepared_open_door()
        s.tick(5)
        requests = [s.request_body("CROSS_DOOR", receipts), s.request_body("CLOSE_DOOR")]
        barrier = Barrier(2)

        def submit(body):
            barrier.wait(timeout=3)
            return s.exchange("POST", "/permit-requests", payload=body)

        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(submit, requests))
        self.assertCountEqual(["PASS", "HOLD"], [result["decision"] for result in results])
        self.assertIn("DOOR_RESOURCE_AVAILABLE", next(result for result in results if result["decision"] == "HOLD")["blocking_reasons"])

    def test_start_requires_both_acknowledgements_and_is_single_use(self):
        s = self.scenario
        opening = s.apply("OPEN_DOOR")
        s.ack(opening, sim.PSMS)
        path = f"/permits/{opening['permit_id']}/start"
        body = {"start_request_id": "one-start", "permit_revision": opening["permit_revision"], "task_revision": 1}
        s.exchange("POST", path, sim.FACILITY, body, expected_status=409)
        s.ack(opening, sim.FACILITY)
        s.exchange("POST", path, sim.CRANE_CONTROL, body, expected_status=403)
        self.assertTrue(s.exchange("POST", path, sim.FACILITY, body)["may_start"])
        repeated = s.exchange("POST", path, sim.FACILITY, body)
        self.assertFalse(repeated["may_start"])
        self.assertNotIn("start_id", repeated)

    def test_close_clear_window_restarts_after_sensor_gap(self):
        s = self.scenario
        s.open_door()
        s.tick(4)
        s.tick(skip=("zone.occupancy",))
        s.apply("CLOSE_DOOR", decision="HOLD", blocked_by="DOOR_CLEAR_FOR_5_SECONDS")
        s.tick()
        s.apply("CLOSE_DOOR", decision="HOLD", blocked_by="DOOR_CLEAR_FOR_5_SECONDS")
        s.tick(5)
        s.apply("CLOSE_DOOR")

    def test_person_enters_while_door_is_closing_and_revokes_permission(self):
        s = self.scenario
        s.open_door()
        s.tick(5)
        closing = s.begin("CLOSE_DOOR")
        s.report("door.state", open_limit=False, moving=True, held_open=False)
        s.report("zone.occupancy", other_targets_clear=False)
        result = s.status(closing)
        self.assertEqual("REVOKED", result["permit_state"])
        self.assertIn("DOOR_SWEEP_CLEAR", result["blocking_reasons"])
        self.assertEqual(closing["permit_id"], s.timeline()["door_owner"])

    def test_start_confirmation_expires_without_releasing_an_uncertain_execution(self):
        s = self.scenario
        opening = s.apply("OPEN_DOOR")
        s.ack(opening, sim.PSMS)
        ready = s.ack(opening, sim.FACILITY)
        s.start(ready, sim.FACILITY)
        s.tick(2)
        result = s.status(opening)
        self.assertEqual("REVOKED", result["permit_state"])
        self.assertIn("AUTHORIZATION_EXPIRED", result["blocking_reasons"])
        self.assertEqual(opening["permit_id"], s.timeline()["door_owner"])

    def test_late_ack_cannot_restore_a_timed_out_permit(self):
        s = self.scenario
        opening = s.apply("OPEN_DOOR")
        s.ack(opening, sim.PSMS)
        s.tick(6)
        result = s.ack(opening, sim.FACILITY)
        self.assertEqual("REVOKED", result["permit_state"])
        self.assertIn("RECIPIENT_ACK_TIMEOUT", result["blocking_reasons"])
        attempts = [e["attempt"] for e in s.timeline()["events"] if e["event"] == "PERMIT_NOTICE"]
        self.assertEqual([1, 2, 3], attempts)


if __name__ == "__main__":
    unittest.main()
