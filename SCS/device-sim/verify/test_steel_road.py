"""T-series physical evidence and interlock regression tests."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import steel_road_scene as sc
from door_interlock.contract_scenario import EXITED, IN_DOOR
from door_interlock.steel_road_demo import OPEN_BARRIER, TARE_KG, SteelRoadScenario, truck_position


class SteelRoadTest(unittest.TestCase):
    def held(self, scenario, action, *reasons):
        decision = scenario.apply(action)
        self.assertEqual("HOLD", decision["decision"], decision)
        self.assertIsNone(decision["permit_id"])
        for reason in reasons:
            self.assertIn(reason, decision["blocking_reasons"])

    def unproved(self, scenario, permit):
        result = scenario.action_event(permit, "step_completed")
        self.assertIsNone(result["receipt_id"])
        self.assertEqual("PHYSICAL_COMPLETION_UNPROVEN", result["reason_code"])

    def waiting(self):
        s = SteelRoadScenario()
        s.enter_and_wait()
        return s

    def ready_to_load(self):
        s = self.waiting()
        s.prepare_loading()
        return s

    def loaded(self):
        s = self.ready_to_load()
        s.load_steel()
        return s

    def finished_loading(self):
        s = self.loaded()
        s.tie_and_release_work()
        return s

    def at_gross_scale(self):
        s = self.finished_loading()
        s.seal_and_drive_to_scale()
        return s

    def test_normal_chain_measures_two_lifts_and_releases_all_site_resources(self):
        run = SteelRoadScenario().run()
        self.assertEqual(list(sc.GATES), list(run["verified_gate_receipts"]))
        self.assertEqual(40, len(run["verified_actions"]))
        self.assertEqual({lift.cargo: sc.BUNDLE_KG for lift in sc.LIFTS}, run["loaded_cargo_kg"])
        self.assertEqual(TARE_KG, run["tare_ticket"]["kg"])
        self.assertEqual(14_000, run["gross_ticket"]["kg"])
        self.assertEqual(sc.TARE_SCALE_ID, run["tare_ticket"]["scale_id"])
        self.assertEqual(sc.GROSS_SCALE_ID, run["gross_ticket"]["scale_id"])
        self.assertTrue(run["site_exit_verified"])
        self.assertEqual([], run["truck_footprint"])
        self.assertEqual({}, run["resource_owners"])
        self.assertIsNone(run["door_owner"])
        self.assertTrue(run["loading_work_released"])

    def test_entry_uses_real_barrier_opening_and_holds_road_until_tail_passes(self):
        s = SteelRoadScenario()
        gate = s.begin("OPEN_ENTRY_GATE")
        self.unproved(s, gate)
        self.held(s, "ENTER_TARE", "BARRIER_OPEN_HELD_AND_PROTECTED", "PREDECESSOR_NOT_COMPLETE")
        s.report(sc.ENTRY_GATE, **OPEN_BARRIER)
        s.finish(gate)
        leg = sc.ROADS["ENTER_TARE"]
        enter = s.move_into_leg("ENTER_TARE")
        self.held(s, "CLOSE_ENTRY_GATE", "TRUCK_CLEAR_OF_BARRIER", "RESOURCE_AVAILABLE")
        s.report(sc.TRUCK_STATE, rear_m=leg.span[1], front_m=leg.span[1] + sc.TRUCK_LENGTH_M, speed_kmh=0, braked=True)
        self.unproved(s, enter)
        self.assertIn(leg.resource, s.timeline()["truck_footprint"])
        s.report(sc.TRUCK_STATE, **truck_position("TARE_SCALE"))
        s.finish(enter)
        self.assertNotIn(leg.resource, s.timeline()["truck_footprint"])
        s.operate_barrier("CLOSE_ENTRY_GATE")

    def test_truck_dropout_keeps_barrier_and_road_reserved_until_safe_reconciliation(self):
        s = SteelRoadScenario()
        s.operate_barrier("OPEN_ENTRY_GATE")
        enter = s.move_into_leg("ENTER_TARE")
        s.tick(3, skip=(sc.TRUCK_STATE,))
        revoked = s.status(enter)
        self.assertEqual("REVOKED", revoked["permit_state"])
        state = s.timeline()
        self.assertFalse(state["truck_footprint_known"])
        self.assertIn(sc.ENTRY_GATE, state["truck_footprint"])
        self.assertEqual(enter["permit_id"], state["resource_owners"][sc.ENTRY_GATE])
        s.action_event(enter, "physical_state", physical_state="STOPPED")
        body = {"permit_id": enter["permit_id"], "permit_revision": revoked["permit_revision"], "task_id": sc.TASK}
        s.exchange("POST", "/reconciliations", payload=body, expected_status=409)
        s.report(sc.TRUCK_STATE, **truck_position("ENTRY_QUEUE"))
        result = s.exchange("POST", "/reconciliations", payload=body)
        self.assertTrue(result["reservation_released"])
        self.assertIsNone(result["receipt_id"])
        s.drive("ENTER_TARE")

    def test_tare_requires_matching_single_empty_truck_and_five_seconds_standstill(self):
        s = SteelRoadScenario()
        s.operate_barrier("OPEN_ENTRY_GATE")
        s.drive("ENTER_TARE")
        s.tick(4)
        self.held(s, "WEIGH_TARE", "TRUCK_PARKED_5_SECONDS")
        s.tick()
        s.report(sc.SCALE, truck_id="another-truck", single_vehicle=False)
        s.report(sc.LOADING, empty_bed=False)
        self.held(s, "WEIGH_TARE", "SCALE_READY_FOR_BOUND_TRUCK", "EMPTY_BED_CONFIRMED")
        s.report(sc.SCALE, truck_id=sc.TRUCK, single_vehicle=True)
        s.report(sc.LOADING, empty_bed=True)
        tare = s.begin("WEIGH_TARE")
        s.report(sc.SCALE, kind="TARE", ticket_id="sim-tare-001", stable=False, kg=TARE_KG)
        self.unproved(s, tare)
        s.report(sc.SCALE, stable=True)
        s.finish(tare)

    def test_inventory_lock_blocks_wrong_batch_and_occupied_loading_slot(self):
        s = self.waiting()
        s.report(sc.STOCK, batch="another-batch", inventory_clear=False)
        s.report(sc.TRAFFIC, nodes_clear={**s.frames[sc.TRAFFIC]["nodes_clear"], "LOADING_BAY": False})
        self.held(s, "LOCK_OUTBOUND", "WMS_BATCH_AND_BAY_AVAILABLE", "LOADING_SLOT_AVAILABLE")
        s.report(sc.STOCK, batch=sc.BATCH, inventory_clear=True)
        body = s.request_body("LOCK_OUTBOUND")
        body["vehicle_or_material_ids"][0] = "another-truck"
        result = s.exchange("POST", "/permit-requests", payload=body, expected_status=409)
        self.assertEqual("ROAD_ACTION_SCOPE_MISMATCH", result["reason_code"])

    def test_truck_lane_needs_actual_door_position_warning_and_crossing_clearance(self):
        s = self.waiting()
        s.perform("LOCK_OUTBOUND", (sc.STOCK, dict(booking_id=sc.BOOKING)))
        protect = s.begin("SET_LOADING_PROTECTION")
        s.report(sc.LOADING, fenced=True, warning_ok=False)
        self.unproved(s, protect)
        s.report(sc.LOADING, warning_ok=True)
        s.finish(protect)
        opened = s.begin("OPEN_DOOR")
        self.unproved(s, opened)
        s.report(sc.DOOR_STATE, open_limit=True, closed_limit=False, held_open=True, opening_width_m=4, opening_height_m=4.5)
        self.unproved(s, opened)
        s.report(sc.DOOR_STATE, opening_width_m=5)
        s.finish(opened)
        s.report(sc.DOOR_STATE, held_open=False)
        s.report(sc.LOADING, warning_ok=False)
        s.report(sc.TRAFFIC, crossing_clear=False)
        self.held(s, "USE_STEEL_LANE", "WAREHOUSE_DOOR_OPEN_HELD", "FENCE_AND_WARNING_ACTIVE", "SHARED_CROSSING_CLEAR")

    def test_load_preparation_blocks_driver_alignment_and_wrong_tag(self):
        s = self.ready_to_load()
        lift = sc.LIFTS[0]
        s.report(sc.TRUCK_STATE, alignment_m=0.21, driver_at_controls=True)
        s.report(sc.LOADING, cab_clear=False)
        self.held(s, lift.action("GRIP"), "TRUCK_STILL_BRAKED_AND_ALIGNED", "CAB_AND_BED_PERSONNEL_CLEAR")
        s.report(sc.TRUCK_STATE, alignment_m=0.2, driver_at_controls=False)
        s.report(sc.LOADING, cab_clear=True)
        s.report(lift.signal, tag="unknown-physical-rfid")
        self.held(s, lift.action("GRIP"), "CARGO_IDENTITY_MATCH")

    def test_bridge_crossing_is_revoked_if_truck_creeps_with_load_suspended(self):
        s = self.ready_to_load()
        lift = sc.LIFTS[0]
        s.lift_and_preload(lift)
        crossing = s.begin(lift.action("CROSS"))
        s.report(sc.DOOR_AREA, spans_m=IN_DOOR)
        s.report(sc.TRUCK_STATE, speed_kmh=0.2, braked=False)
        revoked = s.status(crossing)
        self.assertEqual("REVOKED", revoked["permit_state"])
        self.assertIn("TRUCK_STILL_BRAKED_AND_ALIGNED", revoked["blocking_reasons"])
        self.assertEqual(crossing["permit_id"], s.timeline()["door_owner"])
        self.held(s, "CLOSE_DOOR", "DOOR_SWEEP_CLEAR", "DOOR_RESOURCE_AVAILABLE")
        self.held(s, lift.action("LOWER"), "PREDECESSOR_NOT_COMPLETE")

    def test_non_landed_load_cannot_release_and_one_lift_cannot_unlock_tying(self):
        s = self.ready_to_load()
        lift = sc.LIFTS[0]
        s.lift_and_preload(lift)
        s.cross_loaded(lift)
        self.held(s, lift.action("RELEASE"), "PREDECESSOR_NOT_COMPLETE", "CARGO_ON_ASSIGNED_TRUCK_SUPPORT")
        s.place_load_and_return(lift)
        self.held(s, "ENTER_TIE", "PREDECESSOR_NOT_COMPLETE", "LIFT_SETTLED_IN_ASSIGNED_BED_SLOT", "STOPPED_AND_CLEAR_3M")
        self.assertEqual({lift.cargo: sc.BUNDLE_KG}, s.timeline()["loaded_cargo_kg"])

    def test_tie_tool_count_and_physical_exit_precede_loading_release(self):
        s = self.loaded()
        s.perform("ENTER_TIE", (sc.LOADING, dict(worker_at="BED")))
        tie = s.begin("CHECK_AND_TIE")
        s.report(sc.TIE, record_id="sim-tie-001", spec=sc.SPEC, secured=True, placement_ok=True,
                 count=2, tools_out=sc.TOOLS_ISSUED, tools_back=1)
        self.unproved(s, tie)
        s.report(sc.TIE, tools_back=sc.TOOLS_ISSUED)
        s.finish(tie)
        self.held(s, "RESET_LOADING", "LOADING_PERSONNEL_OUT", "PREDECESSOR_NOT_COMPLETE")
        s.perform("EXIT_TIE", (sc.LOADING, dict(worker_at="OUTSIDE")))
        s.perform("RESET_LOADING", (sc.LOADING, dict(work_released=True, fenced=False, warning_ok=False)), (sc.CRANE, dict(inhibited=False)))
        state = s.timeline()
        self.assertTrue(state["loading_work_released"])
        self.assertIn("LOADING_BAY", state["truck_footprint"])

    def test_seal_mismatch_blocks_departing_for_gross_scale(self):
        s = self.finished_loading()
        seal = s.begin("VERIFY_SEAL")
        s.report(sc.SEAL, record_id="wrong-seal", seal_id="unknown-seal", intact=True)
        self.unproved(s, seal)
        self.held(s, "MOVE_TO_GROSS", "SEAL_TRUCK_AND_ORDER_MATCH", "PREDECESSOR_NOT_COMPLETE")

    def test_overweight_truck_has_no_verified_gross_ticket_and_stays_on_scale(self):
        run = SteelRoadScenario().run(overweight=True)
        self.assertIsNone(run["gross_ticket"])
        self.assertFalse(run["site_exit_verified"])
        self.assertEqual(["GROSS_SCALE"], run["truck_footprint"])
        self.assertNotIn("T-09", run["verified_gate_receipts"])
        results = [e for e in run["events"] if e["event"] == "WEIGHING_HELD"]
        self.assertEqual(1, len(results))
        self.assertIn("GROSS_OR_SCALE_LIMIT_EXCEEDED", results[0]["reasons"])

    def test_final_exit_requires_both_clear_tail_and_bound_gatehouse_record(self):
        s = self.at_gross_scale()
        s.weigh_gross()
        s.drive("MOVE_TO_EXIT_QUEUE")
        s.operate_barrier("OPEN_EXIT_GATE")
        leaving = s.move_into_leg("EXIT_SITE")
        boundary = sc.ROADS["EXIT_SITE"].span[1]
        s.report(sc.TRUCK_STATE, rear_m=boundary, front_m=boundary + sc.TRUCK_LENGTH_M, braked=True, speed_kmh=0)
        s.report(sc.EXIT_LOG, record_id="sim-site-exit-001", seal_id=sc.SEAL_ID, site_exit_confirmed=True)
        self.unproved(s, leaving)
        s.report(sc.TRUCK_STATE, **truck_position("OUTSIDE"))
        s.report(sc.EXIT_LOG, seal_id="seal-for-another-truck")
        self.unproved(s, leaving)
        self.held(s, "CLOSE_EXIT_GATE", "PREDECESSOR_NOT_COMPLETE", "RESOURCE_AVAILABLE")
        s.report(sc.EXIT_LOG, seal_id=sc.SEAL_ID)
        s.finish(leaving)
        s.operate_barrier("CLOSE_EXIT_GATE")
        self.assertTrue(s.timeline()["site_exit_verified"])


if __name__ == "__main__":
    unittest.main()
