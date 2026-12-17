"""Steel rail integration checks through the same simulated API as the demo."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import door_interlock_sim as door
from door_interlock import steel_rail_sim as rail
from door_interlock.steel_rail_demo import IN_DOOR, EXITED, OPEN, SteelRailScenario


class SteelRailTest(unittest.TestCase):
    def blocked(self, scenario, action, *reasons, decision="HOLD"):
        result = scenario.apply(action)
        self.assertEqual(decision, result["decision"], result)
        self.assertIsNone(result["permit_id"])
        for reason in reasons:
            self.assertIn(reason, result["blocking_reasons"])
        return result

    def completion_unproven(self, scenario, permit):
        result = scenario.action_event(permit, "step_completed")
        self.assertIsNone(result["receipt_id"])
        self.assertEqual("PHYSICAL_COMPLETION_UNPROVEN", result["reason_code"])

    def transferred_to_bay(self):
        s = SteelRailScenario()
        s.prepare_gantry()
        s.lift_gantry()
        s.land_on_transfer()
        s.handoff()
        s.prepare_bridge_and_open_door()
        s.cross_door()
        s.land_in_bay()
        s.close_door()
        return s

    def warehouse_posted(self):
        s = self.transferred_to_bay()
        s.inspect_steel()
        s.exit_bay_inspection()
        s.post_warehouse_disposition()
        return s

    def test_complete_normal_chain_uses_verified_handoff_and_exit_receipts(self):
        result = SteelRailScenario().run()
        self.assertEqual([f"G-{n:02}" for n in range(1, 9)], list(result["verified_gate_receipts"]))
        completed = [event for event in result["events"] if event["event"] == "COMPLETED"]
        self.assertEqual(29, len(completed))
        self.assertEqual(set(rail.ACTIONS) - {"QUARANTINE_STEEL"}, {event["action"] for event in completed})
        self.assertEqual("STORED", result["wms_posting"])
        self.assertTrue(result["available_for_picking"])
        self.assertTrue(result["task_exit_verified"])
        self.assertFalse(result["door_zone_occupied"])
        self.assertIsNone(result["door_owner"])
        self.assertIsNone(result["transfer_occupied_by"])
        self.assertEqual({}, result["resource_owners"])
        pickup = next(e for e in result["events"] if e["event"] == "ASSESSMENT" and e["action"] == "PICK_UP")
        self.assertEqual([result["verified_receipts"]["GANTRY_RETREAT"]], pickup["predecessor_receipt_ids"])
        self.assertEqual("SHUNT_TRAIN", completed[-1]["action"])
        facts = {e["event_id"]: e for e in result["events"] if e["event"] == "FACT"}
        evidence = [facts[ref] for ref in completed[-1]["evidence"]]
        self.assertEqual({rail.RAIL_STATE, rail.AREA_STATE}, {fact["signal"] for fact in evidence})
        self.assertTrue(all(fact["usable"] for fact in evidence))

    def test_booking_checks_assigned_wagon_bay_version_capacity_and_conflicts(self):
        s = SteelRailScenario()
        body = s.request_body("LOCK_INTAKE")
        body["target_zone_id"] = "sim-steel-bay-14"
        rejected = s.exchange("POST", "/permit-requests", payload=body, expected_status=409)
        self.assertEqual("RAIL_ACTION_SCOPE_MISMATCH", rejected["reason_code"])
        s.report(rail.WMS_STATE, bay_id="sim-steel-bay-04", plan_version=2, bearing_limit_kg=1_900,
                 maintenance_clear=False)
        s.report(rail.RAIL_STATE, wagon_id="sim-other-wagon")
        s.report(rail.AREA_STATE, transfer_others_clear=False)
        self.blocked(s, "LOCK_INTAKE", "WMS_TASK_AND_VERSION_MATCH", "BAY_CAPACITY_AND_BEARING",
                     "BAY_AVAILABLE_WITHOUT_CONFLICT", "WAGON_AT_ASSIGNED_WORK_SEGMENT", "TRANSFER_SUPPORT_READY")
        s.report(rail.WMS_STATE, bay_id=door.BAY, plan_version=rail.PLAN_VERSION, bearing_limit_kg=6_000,
                 maintenance_clear=True)
        s.report(rail.RAIL_STATE, wagon_id=rail.WAGON)
        s.report(rail.AREA_STATE, transfer_others_clear=True)
        missing_version = {key: val for key, val in s.frames[rail.WMS_STATE].items() if key != "plan_version"}
        self.assertFalse(s.ingest(s.event(rail.WMS_STATE, value=missing_version))["usable"])
        self.blocked(s, "LOCK_INTAKE", "WMS_TASK_AND_VERSION_MATCH", decision="UNKNOWN")
        s.report(rail.WMS_STATE)
        booking = s.begin("LOCK_INTAKE")
        self.completion_unproven(s, booking)
        s.report(rail.WMS_STATE, booking_id=rail.BOOKING)
        s.finish(booking)

    def test_train_standstill_restarts_after_movement_and_sequence_gap(self):
        s = SteelRailScenario()
        s.lock_intake()
        s.tick(9)
        self.blocked(s, "CONFIRM_RAIL_READY", rail.TRAIN_WINDOW)
        s.report(rail.RAIL_STATE, speed_kmh=0.3, braked=False)
        self.blocked(s, "CONFIRM_RAIL_READY", "WAGON_SECURED_AND_PROTECTED")
        s.report(rail.RAIL_STATE, speed_kmh=0, braked=True)
        s.tick(9)
        s.event(rail.RAIL_STATE)  # Simulate losing one source sequence before the next heartbeat.
        s.tick()
        self.blocked(s, "CONFIRM_RAIL_READY", rail.TRAIN_WINDOW)
        s.tick(10)
        s.report(rail.HEALTH_STATE, gantry_unrestricted=False)
        self.blocked(s, "CONFIRM_RAIL_READY", "GANTRY_HEALTH_CLEAR")
        s.report(rail.HEALTH_STATE, gantry_unrestricted=True)
        s.perform("CONFIRM_RAIL_READY", (rail.RAIL_STATE, {}))

    def test_main_hoist_waits_for_measured_three_second_load_window(self):
        s = SteelRailScenario()
        s.prepare_gantry()
        s.perform("GANTRY_GRIP", (rail.GANTRY_STATE, dict(grip_locked=True, grip_released=False)))
        preload = s.begin("GANTRY_PRELOAD")
        s.report(rail.GANTRY_STATE, preload_engaged=True, load_kg=2_000)
        s.tick(2)
        self.completion_unproven(s, preload)
        s.report(rail.GANTRY_STATE, load_kg=2_070)  # Within permitted weight, but a jump resets stability.
        s.tick(2)
        self.completion_unproven(s, preload)
        self.blocked(s, "GANTRY_RAISE", "PREDECESSOR_NOT_COMPLETE", rail.GANTRY_WINDOW)
        s.tick()
        s.finish(preload)
        s.report(rail.GANTRY_STATE, load_kg=0)
        self.blocked(s, "GANTRY_RAISE", "GRIP_AND_CARRYING_LOAD_VALID")

    def test_in_motion_rail_protection_loss_retains_reservation_until_reconciled(self):
        s = SteelRailScenario()
        s.prepare_gantry()
        s.lift_gantry()
        travel = s.begin("GANTRY_TRAVEL")
        s.report(rail.RAIL_STATE, protected=False, speed_kmh=0.3)
        revoked = s.status(travel)
        self.assertEqual("REVOKED", revoked["permit_state"])
        self.assertIn("WAGON_SECURED_AND_PROTECTED", revoked["blocking_reasons"])
        self.assertEqual(travel["permit_id"], s.timeline()["resource_owners"][rail.RAIL_SEGMENT])
        s.action_event(travel, "physical_state", physical_state="STOPPED")
        s.report(rail.RAIL_STATE, protected=True, speed_kmh=0)
        s.tick()
        self.blocked(s, "GANTRY_TRAVEL", "WORK_RESOURCE_AVAILABLE")
        command = {"permit_id": travel["permit_id"], "task_id": door.TASK, "permit_revision": revoked["permit_revision"]}
        response = s.exchange("POST", "/reconciliations", payload=command, expected_status=409)
        self.assertEqual("SAFE_START_STATE_UNPROVEN", response["reason_code"])
        s.tick(9)
        response = s.exchange("POST", "/reconciliations", payload=command)
        self.assertTrue(response["reservation_released"])
        self.assertIsNone(response["receipt_id"])
        retry = s.begin("GANTRY_TRAVEL")
        self.assertNotEqual(travel["permit_id"], retry["permit_id"])
        s.report(rail.GANTRY_STATE, place="TRANSFER")
        s.finish(retry)

    def test_load_cannot_go_to_zero_before_landing_is_physically_confirmed(self):
        s = SteelRailScenario()
        s.prepare_gantry()
        s.lift_gantry()
        s.perform("GANTRY_TRAVEL", (rail.GANTRY_STATE, dict(place="TRANSFER")))
        lowering = s.begin("GANTRY_LOWER")
        s.report(rail.GANTRY_STATE, load_kg=0)
        status = s.status(lowering)
        self.assertEqual("REVOKED", status["permit_state"])
        self.assertIn("GRIP_AND_CARRYING_LOAD_VALID", status["blocking_reasons"])
        self.blocked(s, "GANTRY_RELEASE", "PREDECESSOR_NOT_COMPLETE", "CARGO_SUPPORTED_FOR_RELEASE")

    def test_handoff_requires_clearance_dwell_and_live_same_batch(self):
        s = SteelRailScenario()
        s.prepare_gantry()
        s.lift_gantry()
        s.land_on_transfer()
        self.blocked(s, "PICK_UP", "PREDECESSOR_NOT_COMPLETE", "GANTRY_CLEAR_OF_HANDOFF")
        retreat = s.begin("GANTRY_RETREAT")
        s.report(rail.GANTRY_STATE, place="PARK", clearance_m=1.9, movement_inhibited=True)
        s.tick(5)
        self.completion_unproven(s, retreat)
        s.report(rail.GANTRY_STATE, clearance_m=2.0)
        s.report(rail.CARGO_STATE)
        s.tick(4)
        self.completion_unproven(s, retreat)
        s.tick()
        s.finish(retreat)
        s.report(rail.CARGO_STATE, batch_id="sim-other-batch")
        self.blocked(s, "PICK_UP", "CARGO_AT_PICKUP", rail.HANDOFF_WINDOW)
        self.assertEqual(rail.BATCH, s.timeline()["transfer_occupied_by"])
        s.report(rail.CARGO_STATE, batch_id=rail.BATCH)
        s.tick(5)
        s.tick(3, skip=(rail.CARGO_STATE,))
        self.blocked(s, "PICK_UP", rail.HANDOFF_WINDOW, decision="UNKNOWN")
        state = s.timeline()
        self.assertFalse(state["transfer_occupancy_known"])
        self.assertEqual(rail.BATCH, state["transfer_occupied_by"])
        s.report(rail.CARGO_STATE)
        s.tick(5)
        s.report("door.state", available=False)
        self.blocked(s, "PICK_UP", "BOUND_DOOR_SERVICEABLE")
        s.report("door.state", available=True)
        self.assertEqual("PASS", s.apply("PICK_UP")["decision"])

    def test_crossing_requires_live_open_limit_and_reconciliation_does_not_complete_it(self):
        s = SteelRailScenario()
        s.prepare_gantry()
        s.lift_gantry()
        s.land_on_transfer()
        s.handoff()
        s.prepare_bridge_and_open_door()
        s.report("door.state", open_limit=False)
        self.blocked(s, "CROSS_DOOR", "DOOR_OPEN_LIMIT")
        s.report("door.state", **OPEN)
        crossing = s.begin("CROSS_DOOR")
        s.report(rail.BRIDGE_STATE, place="TRANSIT", stopped=False)
        s.report("zone.occupancy", spans_m=IN_DOOR)
        s.report("zone.occupancy", spans_m={**EXITED, "load": [1.0, 3.0]})
        self.completion_unproven(s, crossing)
        self.blocked(s, "CLOSE_DOOR", "DOOR_SWEEP_CLEAR", "DOOR_RESOURCE_AVAILABLE")
        s.tick(4, skip=("door.state",))
        revoked = s.status(crossing)
        self.assertEqual("REVOKED", revoked["permit_state"])
        self.assertIn("DOOR_STATE_AVAILABLE", revoked["blocking_reasons"])
        s.report("door.state", **OPEN)
        s.action_event(crossing, "physical_state", physical_state="STOPPED")
        s.report(rail.BRIDGE_STATE, place="WAREHOUSE", stopped=True)
        command = {"permit_id": crossing["permit_id"], "task_id": door.TASK, "permit_revision": revoked["permit_revision"]}
        s.exchange("POST", "/reconciliations", payload=command, expected_status=409)
        s.report("zone.occupancy", spans_m=EXITED)
        reconcile = s.exchange("POST", "/reconciliations", payload=command)
        self.assertTrue(reconcile["reservation_released"])
        self.assertIsNone(reconcile["receipt_id"])
        self.blocked(s, "BRIDGE_ALIGN_BAY", "PREDECESSOR_NOT_COMPLETE")
        self.blocked(s, "CLOSE_DOOR", "DOOR_CLEAR_FOR_5_SECONDS")
        s.close_door()
        self.assertIsNone(s.timeline()["door_owner"])
        self.assertNotIn("CROSS_DOOR", s.timeline()["verified_receipts"])

    def test_bay_inspection_waits_for_inhibition_and_fresh_tag_binding_then_exit(self):
        s = self.transferred_to_bay()
        s.report(rail.BRIDGE_STATE, movement_inhibited=False, clearance_m=2.9)
        self.blocked(s, "ENTER_BAY_INSPECTION", "BRIDGE_STOPPED_INHIBITED_AND_CLEAR_3M")
        s.report(rail.BRIDGE_STATE, movement_inhibited=True, clearance_m=3.0)
        s.report("zone.occupancy", spans_m={**EXITED, "tool": [1.0, 3.0]})
        self.blocked(s, "ENTER_BAY_INSPECTION", "FULLY_BEYOND_DOOR")
        s.report("zone.occupancy", spans_m=EXITED)
        s.perform("ENTER_BAY_INSPECTION", (rail.AREA_STATE, dict(bay_inspector_at="BAY")))
        self.blocked(s, "VERIFY_STEEL", "PREDECESSOR_NOT_COMPLETE", "TAG_BOUND_BEFORE_VERIFICATION")
        s.perform("BIND_STEEL_TAG", (rail.STEEL_RECORD, dict(tag_id=rail.TAG)))
        s.report(rail.STEEL_RECORD, record_id="pre-existing-record")
        self.blocked(s, "VERIFY_STEEL", "INSPECTION_RECORD_PENDING")
        s.report(rail.STEEL_RECORD, record_id="")
        s.perform("VERIFY_STEEL", (rail.STEEL_RECORD, dict(record_id="sim-steel-check-01", appearance_ok=True,
                                                          count=1, spec=rail.STEEL_SPEC, batch_id=rail.BATCH, bay_id=door.BAY)))
        self.blocked(s, "POST_WMS_INTAKE", "PREDECESSOR_NOT_COMPLETE", "BAY_INSPECTOR_OUTSIDE")
        s.exit_bay_inspection()
        s.post_warehouse_disposition()
        self.assertTrue(s.timeline()["available_for_picking"])

    def test_inspection_mismatch_requires_isolation_and_cannot_be_rewritten_as_pickable(self):
        s = self.transferred_to_bay()
        s.inspect_steel(wrong_count=True)
        s.exit_bay_inspection()
        s.report(rail.STEEL_RECORD, count=rail.BUNDLE_COUNT)
        self.blocked(s, "POST_WMS_INTAKE", "STEEL_VERIFICATION_PASSED")
        self.blocked(s, "QUARANTINE_STEEL", "QUARANTINE_PHYSICALLY_ISOLATED")
        s.post_warehouse_disposition(quarantine=True)
        s.report(rail.WMS_STATE, available_for_picking=True)
        self.assertFalse(s.timeline()["available_for_picking"])
        self.blocked(s, "ENTER_WAGON_INSPECTION", "LIFT_DISPOSITION_CONFIRMED")
        s.report(rail.WMS_STATE, available_for_picking=False)
        s.inspect_wagon()
        s.authorize_shunt()
        s.shunt()
        result = s.timeline()
        self.assertEqual("QUARANTINED", result["wms_posting"])
        self.assertFalse(result["available_for_picking"])
        self.assertTrue(result["task_exit_verified"])
        self.assertIn("QUARANTINE_STEEL", result["verified_receipts"])
        self.assertNotIn("POST_WMS_INTAKE", result["verified_receipts"])

    def test_shunt_requires_authority_crossing_personnel_and_two_source_exit(self):
        s = self.warehouse_posted()
        self.blocked(s, "SHUNT_TRAIN", "PREDECESSOR_NOT_COMPLETE", "SHUNT_AUTHORITY_AND_ROUTE_LOCKED")
        s.inspect_wagon()
        s.authorize_shunt()
        s.report(rail.AREA_STATE, wagon_inspector_at="WAGON", road_crossing_clear=False)
        s.report(rail.GANTRY_STATE, rail_fouled=True)
        self.blocked(s, "SHUNT_TRAIN", "RAIL_PERSONNEL_OUT", "SHUNT_PATH_AND_CROSSING_CLEAR", "GANTRY_OUT_OF_RAIL_ENVELOPE")
        s.report(rail.AREA_STATE, wagon_inspector_at="OUTSIDE", road_crossing_clear=True)
        s.report(rail.GANTRY_STATE, rail_fouled=False)
        shunt = s.begin("SHUNT_TRAIN")
        s.report(rail.RAIL_STATE, speed_kmh=3, braked=False)
        self.completion_unproven(s, shunt)
        s.report(rail.RAIL_STATE, in_segment=False, tail_outside=True)
        self.completion_unproven(s, shunt)
        self.assertFalse(s.timeline()["task_exit_verified"])
        s.report(rail.AREA_STATE, rail_segment_clear=True)
        s.finish(shunt)
        self.assertTrue(s.timeline()["task_exit_verified"])

    def test_failed_wagon_check_allows_personnel_exit_and_blocks_shunting(self):
        s = self.warehouse_posted()
        s.inspect_wagon(failed=True)
        self.assertIn("EXIT_WAGON_INSPECTION", s.timeline()["verified_receipts"])
        s.authorize_shunt()
        self.blocked(s, "SHUNT_TRAIN", "WAGON_INSPECTION_PASSED")
        self.assertFalse(s.timeline()["task_exit_verified"])


if __name__ == "__main__":
    unittest.main()
