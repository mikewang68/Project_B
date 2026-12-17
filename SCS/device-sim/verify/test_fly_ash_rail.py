"""B-series acceptance and negative evidence cases through the safety dispatcher."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import fly_ash_rail_scene as sc
from door_interlock.door_interlock_sim import ZONE_EXIT_M
from door_interlock.fly_ash_rail_demo import FlyAshRailScenario


class FlyAshRailTest(unittest.TestCase):
    def blocked(self, scenario, action, *reasons):
        decision = scenario.apply(action)
        self.assertIn(decision["decision"], {"HOLD", "UNKNOWN"}, decision)
        self.assertIsNone(decision["permit_id"])
        self.assertTrue(set(reasons) <= set(decision["blocking_reasons"]), decision)
        return decision

    def incomplete(self, scenario, permit, reason="PHYSICAL_COMPLETION_UNPROVEN"):
        result = scenario.action_event(permit, "step_completed")
        self.assertIsNone(result["receipt_id"])
        self.assertEqual(reason, result["reason_code"])

    def prepared(self):
        s = FlyAshRailScenario()
        s.unload_box()
        s.prepare_room()
        return s

    def feeding(self):
        s = self.prepared()
        s.start_extraction()
        s.prepare_path()
        s.tip()
        return s

    def emptied(self):
        s = self.feeding()
        s.vibrate()
        s.flow_for(60)
        s.verify_empty()
        return s

    def test_normal_and_switch_account_for_all_material_and_close_the_rail_section(self):
        for switch, count, amount in [(False, 50, {sc.A: 12_000, sc.B: 0}), (True, 61, {sc.A: 4200, sc.B: 7800})]:
            with self.subTest(switch=switch):
                result = FlyAshRailScenario().run(switch=switch)
                self.assertEqual(2 if switch else 1, result["task_revision"])
                self.assertEqual([gate for gate in sc.GATE_ACTIONS if switch or gate != "B-10"], list(result["verified_gate_receipts"]))
                self.assertEqual(count, len(result["verified_actions"]))
                self.assertEqual(amount, result["received_kg"])
                self.assertTrue(result["train_exit_verified"])
                self.assertEqual("WAGON", result["box_place"])
                self.assertFalse(result["feed_authorized"])
                self.assertEqual({}, result["resource_owners"])
                self.assertFalse(result["door_zone_occupied"])
                self.assertGreaterEqual(result["tipping_ms"], 60_000)
                if switch:
                    by_gate = result["verified_gate_receipts"]
                    self.assertNotEqual(by_gate["B-08"], by_gate["B-10"])
                    revision = next(e for e in result["events"] if e["event"] == "SILO_TARGET_REVISED")
                    self.assertEqual(2, revision["task_revision"])
                    self.assertTrue(any(a["receipt_id"] == revision["drain_receipt_id"] and a["task_revision"] == 1
                                        for a in result["verified_actions"]))

    def test_lock_and_stationary_protected_train_are_bound_to_box_and_capacity(self):
        s = FlyAshRailScenario()
        s.report(sc.CARGO, box_id="wrong-box")
        s.report(sc.STOCK, current_kg=2_540_000)
        s.report(sc.SILO_A, level_pct=84.8)
        self.blocked(s, "LOCK_SILO", "BOUND_BOX_AND_REMAINING_WEIGHT", "WMS_SCOPE_AND_PROJECTED_CAPACITY",
                     "MEASURED_LEVEL_WITH_IN_FLIGHT_AND_EXPECTED")
        s.report(sc.CARGO, box_id=sc.BOX)
        s.report(sc.STOCK, current_kg=2_400_000)
        s.report(sc.SILO_A, level_pct=80)
        s.lock_silo()
        s.tick(9)
        self.blocked(s, "RAIL_READY", "TRAIN_STOPPED_10S")
        s.report(sc.RAIL, speed_kmh=0.1)
        s.report(sc.RAIL, speed_kmh=0)
        s.tick()
        self.blocked(s, "RAIL_READY", "TRAIN_STOPPED_10S")
        s.tick(9)
        s.perform("RAIL_READY", (sc.RAIL, {}))

    def test_partial_spreader_lock_and_short_preload_cannot_raise(self):
        s = FlyAshRailScenario()
        s.lock_silo()
        s.tick(10)
        s.perform("RAIL_READY", (sc.RAIL, {}))
        grip = s.begin("UNLOAD_GRIP")
        s.report(sc.TOOL, box_id=sc.BOX, released=False, locks=[True, True, True, False])
        self.incomplete(s, grip)
        s.report(sc.TOOL, locks=[True] * 4)
        s.finish(grip)
        preload = s.begin("UNLOAD_PRELOAD")
        s.report(sc.CRANE, preload=True, load_kg=sc.BOX_TARE_KG + sc.PAYLOAD_KG)
        s.tick(2)
        self.incomplete(s, preload)
        s.tick()
        s.finish(preload)

    def test_box_tail_at_door_boundary_and_missing_alignment_block_progress(self):
        s = FlyAshRailScenario()
        s.unload_box()
        opened = s.begin("OPEN_IN")
        self.incomplete(s, opened)
        self.blocked(s, "MOVE_IN", "DOOR_OPEN_LIMIT", "PREDECESSOR_NOT_COMPLETE")
        from door_interlock.contract_scenario import OPEN
        s.report(sc.DOOR, **OPEN)
        s.finish(opened)
        move = s.enter_sweep("MOVE_IN")
        s.report(sc.ZONE, spans_m={**sc.ROOM_SIDE, "container": [ZONE_EXIT_M, 6.0]})
        s.report(sc.TIP, place="ROOM", stopped=True, aligned=False)
        self.incomplete(s, move)
        self.blocked(s, "CLOSE_IN", "DOOR_SWEEP_CLEAR", "DOOR_RESOURCE_AVAILABLE")
        s.report(sc.ZONE, spans_m=sc.ROOM_SIDE)
        self.incomplete(s, move)
        s.report(sc.TIP, aligned=True)
        s.finish(move)
        s.tick(4)
        self.blocked(s, "CLOSE_IN", "DOOR_CLEAR_FOR_5_SECONDS")
        s.tick()
        s.operate_door("CLOSE_IN")

    def test_loss_of_door_feedback_keeps_sweep_reserved_until_observed_safe_return(self):
        s = FlyAshRailScenario()
        s.unload_box()
        s.operate_door("OPEN_IN")
        move = s.enter_sweep("MOVE_IN")
        s.tick(4, skip=(sc.DOOR,))
        revoked = s.status(move)
        self.assertEqual("REVOKED", revoked["permit_state"])
        self.assertEqual(move["permit_id"], s.timeline()["door_owner"])
        s.action_event(move, "physical_state", physical_state="STOPPED")
        body = dict(task_id=sc.TASK, permit_id=move["permit_id"], permit_revision=revoked["permit_revision"])
        s.exchange("POST", "/reconciliations", payload=body, expected_status=409)
        s.report(sc.TIP, place="RECEIVING", stopped=True, aligned=True)
        s.report(sc.ZONE, spans_m=sc.RECEIVING_SIDE)
        result = s.exchange("POST", "/reconciliations", payload=body)
        self.assertTrue(result["reservation_released"])
        self.assertIsNone(result["receipt_id"])
        self.assertIsNone(s.timeline()["door_owner"])

    def test_extraction_needs_all_locks_effective_ground_and_three_seconds_of_measurement(self):
        s = self.prepared()
        s.report(sc.TIP, lock_points={**s.frames[sc.TIP]["lock_points"], "rear_left": False})
        s.report(sc.GROUND, tested=False)
        self.blocked(s, "START_DUST", "ALL_LOCK_POINTS_AND_OUTLET_READY", "EFFECTIVE_GROUND")
        s.report(sc.TIP, lock_points=dict.fromkeys(sc.LOCK_POINTS, True))
        s.report(sc.GROUND, tested=True)
        extraction = s.begin("START_DUST")
        s.report(sc.DUST, running=True)
        self.incomplete(s, extraction)
        s.report(sc.DUST, airflow_m3_s=6)
        s.tick(2)
        self.incomplete(s, extraction)
        s.tick()
        s.finish(extraction)

    def test_old_route_receipt_and_actual_hopper_state_cannot_substitute_for_fresh_readiness(self):
        s = self.prepared()
        s.start_extraction()
        self.blocked(s, "START_ELEVATOR", "ACTUAL_DISTRIBUTOR_AT_TARGET", "SLIDE_RUNNING_WITH_AIR", "PREDECESSOR_NOT_COMPLETE")
        s.prepare_path()
        s.report(sc.PATH, selected_silo=sc.B, hopper_ready=False)
        self.blocked(s, "TIP_FEED", "ACTUAL_DISTRIBUTOR_AT_TARGET", "HOPPER_READY")
        s.report(sc.PATH, selected_silo=sc.A, hopper_ready=True)
        s.report(sc.SILO_A, level_pct=95)
        self.blocked(s, "TIP_FEED", "SILO_LEVEL_AND_PRESSURE", "NO_PENDING_SILO_SWITCH")

    def test_live_extraction_loss_revokes_active_work_and_waits_for_physical_stop(self):
        s = self.feeding()
        vibration = s.begin("START_VIBRATION")
        s.report(sc.DUST, fault=True)
        state = s.status(vibration)
        self.assertEqual("REVOKED", state["permit_state"])
        self.assertIn("EXTRACTION_EFFECTIVE", state["blocking_reasons"])
        self.assertFalse(s.timeline()["feed_authorized"])
        self.assertTrue(s.frames[sc.TIP]["feed_enabled"])
        self.assertEqual(vibration["permit_id"], s.timeline()["resource_owners"]["TIPPER_AND_PATH"])
        s.stop_feed("CONFIRM_TRIP_STOP")
        self.assertFalse(s.frames[sc.TIP]["feed_enabled"])
        self.blocked(s, "VERIFY_EMPTY", "FEED_AUTHORIZATION_LIVE", "EXTRACTION_EFFECTIVE")

    def test_stale_flow_and_blockage_are_not_empty_container_proof(self):
        for cause, reason in (("stale", "VALID_BOUND_FLOW"), ("blocked", "NO_PATH_BLOCKAGE"), ("low", "LOW_FLOW_WITH_MATERIAL_REMAINING")):
            with self.subTest(cause=cause):
                s = self.feeding()
                s.vibrate()
                s.flow_for(2)
                if cause == "stale":
                    s.tick(3, skip=(sc.FLOW,))
                elif cause == "blocked":
                    s.report(sc.PATH, blocked=True)
                else:
                    s.report(sc.FLOW, kg_s=0)
                    s.tick(5)
                self.assertIn(reason, s.timeline()["interlock_reasons"])
                self.blocked(s, "VERIFY_EMPTY", "FEED_AUTHORIZATION_LIVE", "CUMULATIVE_TIPPING_60S")

    def test_switch_rejects_live_or_retained_material_and_invalidates_old_revision_dependencies(self):
        s = self.feeding()
        s.vibrate()
        s.flow_for(20)
        s.report(sc.CARGO, remaining_kg=7800)
        s.report(sc.PATH, retained_kg=200)
        token = s.request_body("START_DUST")
        s.raise_level()
        self.assertFalse(s.timeline()["feed_authorized"])
        s.stop_feed("STOP_FOR_SWITCH")
        old_path = s.begin_drain("DRAIN_OLD_PATH")
        s.report(sc.FLOW, kg_s=0)
        s.tick(5)
        self.incomplete(s, old_path)
        s.clear_path()
        s.tick(4)
        self.incomplete(s, old_path)
        s.tick()
        s.finish(old_path)
        body = dict(task_revision=1, new_silo_id=sc.B, drain_receipt_id=s.receipts["DRAIN_OLD_PATH"])
        s.report(sc.SILO_B, level_pct=85)
        s.exchange("POST", f"/tasks/{sc.TASK}/silo-switch", payload=body, expected_status=409)
        s.report(sc.SILO_B, level_pct=62)
        s.report(sc.FLOW, kg_s=1)
        s.exchange("POST", f"/tasks/{sc.TASK}/silo-switch", payload=body, expected_status=409)
        s.report(sc.FLOW, kg_s=0)
        s.tick(5)
        s.revise_silo()
        stale = s.exchange("POST", "/permit-requests", payload=token, expected_status=409)
        self.assertEqual("TASK_SCOPE_MISMATCH", stale["reason_code"])
        decision = s.apply("START_DUST", [s.receipts["BOND_GROUND"]])
        self.assertIn("PREDECESSOR_NOT_COMPLETE", decision["blocking_reasons"])
        self.blocked(s, "RESUME_FEED", "PREDECESSOR_NOT_COMPLETE", "ACTUAL_DISTRIBUTOR_AT_TARGET")

    def test_shutdown_requires_thirty_seconds_of_zero_flow_and_balanced_silo_receipt(self):
        s = self.emptied()
        s.stop_feed("STOP_FEED")
        drain = s.begin_drain("DRAIN_PATH")
        s.clear_path()
        s.tick(29)
        self.incomplete(s, drain)
        s.report(sc.SILO_A, task_received_kg=11_000)
        s.tick()
        self.incomplete(s, drain)
        self.blocked(s, "UPRIGHT", "PREDECESSOR_NOT_COMPLETE")
        s.report(sc.SILO_A, task_received_kg=12_000)
        s.finish(drain)

    def test_cleaning_isolation_tool_count_and_person_exit_precede_handover(self):
        s = self.emptied()
        s.return_tipper()
        self.blocked(s, "ENTER_CLEAN", "ISOLATED_WITH_ZERO_ENERGY", "PREDECESSOR_NOT_COMPLETE")
        s.perform("ISOLATE", (sc.TIP, dict(energy_isolated=True, zero_energy=True, movement_inhibited=True)))
        s.perform("ENTER_CLEAN", (sc.PEOPLE, dict(cleaner_at="INSIDE")))
        clean = s.begin("CLEAN_BOX")
        s.report(sc.LOG, clean_record="clean", cleaned=True, tools_out=2, tools_back=1)
        self.incomplete(s, clean)
        s.report(sc.LOG, tools_back=2)
        s.finish(clean)
        self.blocked(s, "VERIFY_HANDOVER", "PERSONNEL_OUTSIDE", "PREDECESSOR_NOT_COMPLETE")
        self.assertTrue(s.frames[sc.TIP]["energy_isolated"])

    def test_failed_handover_stays_isolated_until_rework_and_new_inspection(self):
        s = self.emptied()
        s.return_tipper()
        s.perform("ISOLATE", (sc.TIP, dict(energy_isolated=True, zero_energy=True, movement_inhibited=True)))
        s.perform("ENTER_CLEAN", (sc.PEOPLE, dict(cleaner_at="INSIDE")))
        s.perform("CLEAN_BOX", (sc.LOG, dict(clean_record="clean-1", cleaned=True, tools_out=2, tools_back=2)))
        s.perform("EXIT_CLEAN", (sc.PEOPLE, dict(cleaner_at="OUTSIDE")), (sc.LOG, {}))
        s.perform("VERIFY_HANDOVER", (sc.LOG, dict(handover_record="check-1", handover_ok=False, residue_clear=False, spillage_clear=True)))
        s.report(sc.LOG, handover_ok=True, residue_clear=True)
        self.blocked(s, "CLOSE_HATCH", "HANDOVER_ACCEPTED", "PREDECESSOR_NOT_COMPLETE")
        self.assertTrue(s.frames[sc.TIP]["energy_isolated"])
        s.perform("ENTER_REWORK", (sc.PEOPLE, dict(cleaner_at="INSIDE")))
        s.perform("CLEAN_REWORK", (sc.LOG, dict(clean_record="clean-2")))
        s.perform("EXIT_REWORK", (sc.PEOPLE, dict(cleaner_at="OUTSIDE")), (sc.LOG, {}))
        recheck = s.begin("REVERIFY_HANDOVER")
        s.report(sc.LOG, handover_record="check-1")
        self.incomplete(s, recheck)
        s.report(sc.LOG, handover_record="check-2")
        s.finish(recheck)
        s.perform("CLOSE_HATCH", (sc.TIP, dict(hatch_closed=True, box_door_closed=True, outlet_closed=True)))
        self.assertTrue(s.frames[sc.TIP]["energy_isolated"])

    def test_wagon_return_clearance_and_independent_track_proof_precede_exit(self):
        s = self.emptied()
        s.return_tipper()
        s.clean_and_handover()
        s.lift_box("RETURN")
        s.inspect_wagon()
        s.report(sc.TRACK, crossing_clear=False)
        s.report(sc.RAIL, shunt_authority=True)
        self.blocked(s, "SHUNT_TRAIN", "ROUTE_CROSSING_AND_SWEEP_CLEAR")
        s.report(sc.TRACK, crossing_clear=True)
        shunt = s.start_shunting()
        s.report(sc.RAIL, speed_kmh=0, braked=True)
        s.report(sc.TRACK, tail_out=True, occupied=True)
        self.incomplete(s, shunt)
        s.report(sc.TRACK, occupied=False)
        s.finish(shunt)
        self.assertTrue(s.timeline()["train_exit_verified"])


if __name__ == "__main__":
    unittest.main()
