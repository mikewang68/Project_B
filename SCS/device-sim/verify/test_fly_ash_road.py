"""C-series acceptance and failed-evidence cases through the offline dispatcher."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import fly_ash_road_scene as sc
from door_interlock.fly_ash_road_demo import FlyAshRoadScenario


class FlyAshRoadTest(unittest.TestCase):
    def blocked(self, s, action, *reasons):
        result = s.apply(action)
        self.assertIsNone(result["permit_id"], result)
        self.assertTrue(set(reasons) <= set(result["blocking_reasons"]), result)

    def incomplete(self, s, permit):
        result = s.action_event(permit, "step_completed")
        self.assertIsNone(result["receipt_id"])
        self.assertEqual("PHYSICAL_COMPLETION_UNPROVEN", result["reason_code"])

    def docked(self):
        s = FlyAshRoadScenario()
        s.enter_and_weigh_tare()
        s.lock_source()
        s.position_truck()
        return s

    def connected_spout(self):
        s = self.docked()
        s.earth_truck()
        s.start_extraction()
        s.position_spout()
        return s

    def feeding(self):
        s = FlyAshRoadScenario()
        s.loading_ready()
        return s

    def stopped(self):
        s = self.feeding()
        s.fill_to_cutoff()
        s.stop_loading(residual=True)
        return s

    def test_normal_chain_and_predictive_cutoff_use_distinct_physical_feedback(self):
        result = FlyAshRoadScenario().run()
        self.assertEqual(list(sc.GATE_RECEIPTS), list(result["verified_gate_receipts"]))
        self.assertEqual(32, len(result["verified_actions"]))
        self.assertTrue(result["site_exit_verified"])
        self.assertEqual(sc.TARE_KG, result["tare_ticket"]["kg"])
        self.assertEqual(12_040, result["loading_net_kg"])
        self.assertFalse(result["work_position_locked"])
        self.assertEqual([], result["truck_footprint"])
        self.assertEqual({}, result["resource_owners"])
        reduced = next(e for e in result["events"] if e["event"] == "REDUCE_FEED_DUE")
        self.assertLessEqual(reduced["seconds_to_target"], 3)
        cutoff = next(e for e in result["events"] if e["event"] == "FEED_AUTHORIZATION_WITHDRAWN")
        self.assertFalse(cutoff["fault"])
        self.assertEqual("average_10s", cutoff["prediction"]["flow_source"])
        self.assertLess(cutoff["prediction"]["net_kg"], sc.TARGET_KG)
        self.assertEqual(["CONFIRM_FEED_STOP", "CONFIRM_VALVE_CLOSED", "CONFIRM_FEEDER_STOPPED"],
                         [e["action"] for e in result["events"] if e["event"] == "PHYSICAL_STOP_EVIDENCE"])

    def test_entry_requires_physical_tail_and_bound_gatehouse_record(self):
        s = FlyAshRoadScenario()
        s.operate_barrier("OPEN_ENTRY_GATE")
        entering = s.move_into_leg("ENTER_TARE")
        boundary = sc.ROADS["ENTER_TARE"].span[1]
        s.report(sc.TRUCK_STATE, rear_m=boundary, front_m=boundary + sc.LENGTH_M, speed_kmh=0, braked=True)
        s.report(sc.ENTRY, record_id="entry-tanker")
        self.incomplete(s, entering)
        self.assertIn(sc.ROADS["ENTER_TARE"].resource, s.timeline()["truck_footprint"])
        s.report(sc.TRUCK_STATE, **sc.truck_pose("TARE_SCALE"))
        s.report(sc.ENTRY, order="another-order")
        self.incomplete(s, entering)
        s.report(sc.ENTRY, order=sc.ORDER)
        s.finish(entering)

    def test_tare_rejects_unsafe_plan_and_nonempty_tanker(self):
        s = FlyAshRoadScenario()
        s.operate_barrier("OPEN_ENTRY_GATE")
        s.drive("ENTER_TARE")
        s.report(sc.TRUCK_STATE, empty_verified=False)
        s.tick(5)
        self.blocked(s, "WEIGH_TARE", "TANKER_CONFIRMED_EMPTY")
        s.report(sc.TRUCK_STATE, empty_verified=True, gross_limit_kg=24_000)
        permit = s.begin("WEIGH_TARE")
        s.report(sc.SCALE, kind="TARE", ticket_id=sc.TARE_TICKET_ID, kg=sc.TARE_KG, stable=True)
        self.incomplete(s, permit)
        self.assertIsNone(s.timeline()["tare_ticket"])
        self.assertIn("PLANNED_NET_EXCEEDS_SAFE_CAPACITY", [e for e in s.timeline()["events"] if e["event"] == "WEIGHING_HELD"][-1]["reasons"])

    def test_shared_silo_crossing_and_loading_slot_are_required(self):
        s = FlyAshRoadScenario()
        s.enter_and_weigh_tare()
        s.report(sc.PATH, shared_silo_clear=False)
        s.report(sc.SILO_STATE, withdrawable_kg=100)
        self.blocked(s, "LOCK_LOADING", "SHARED_SILO_AND_ROUTE_AVAILABLE", "WHOLE_TANKER_LOAD_AVAILABLE_AND_IN_LIMIT")
        s.report(sc.PATH, shared_silo_clear=True)
        s.report(sc.SILO_STATE, withdrawable_kg=200_000)
        s.lock_source()
        s.report(sc.TRAFFIC, crossing_clear=False)
        self.blocked(s, "USE_ASH_LANE", "SHARED_CROSSING_CLEAR")
        s.report(sc.TRAFFIC, crossing_clear=True)
        s.drive("USE_ASH_LANE")
        s.report(sc.TRAFFIC, nodes_clear={**s.frames[sc.TRAFFIC]["nodes_clear"], sc.BAY: False})
        self.blocked(s, "ENTER_LOADING_BAY", "ROAD_AND_TARGET_CLEAR")

    def test_grounding_needs_inhibited_equipment_and_person_exit(self):
        s = self.docked()
        s.report(sc.SPOUT, movement_inhibited=False)
        self.blocked(s, "ENTER_GROUND", "SPOUT_INHIBITED_AND_DISCONNECTED")
        s.report(sc.SPOUT, movement_inhibited=True)
        s.perform("ENTER_GROUND", (sc.PEOPLE, dict(worker_at="GROUND_POINT")))
        connect = s.begin("CONNECT_GROUND")
        s.report(sc.GROUND, connected=True, detached=False, tested=False, resistance_ohm=1.2)
        self.incomplete(s, connect)
        s.report(sc.GROUND, tested=True)
        s.finish(connect)
        self.blocked(s, "START_DUST", "LOADING_PERSONNEL_CLEAR", "PREDECESSOR_NOT_COMPLETE")

    def test_extraction_and_spout_have_independent_instrument_and_alignment_proof(self):
        s = self.docked()
        s.earth_truck()
        dust = s.begin("START_DUST")
        s.report(sc.DUST, running=True, pressure_diff_pa=850)
        s.tick(2)
        self.incomplete(s, dust)
        s.tick()
        s.finish(dust)
        s.report(sc.SPOUT, alignment_error_m=0.11)
        self.blocked(s, "LOWER_SPOUT", "TANK_OPENING_ALIGNED")
        s.report(sc.SPOUT, alignment_error_m=0.10)
        lower = s.begin("LOWER_SPOUT")
        s.report(sc.SPOUT, upper_limit=False, lower_limit=True, detached=False, sealed=False)
        self.incomplete(s, lower)
        s.report(sc.SPOUT, sealed=True)
        s.finish(lower)

    def test_late_extraction_feedback_times_out_and_loss_between_actions_is_logged(self):
        s = self.docked()
        s.earth_truck()
        dust = s.begin("START_DUST")
        s.tick(11)
        self.assertIn("EXTRACTION_FEEDBACK_TIMEOUT", s.status(dust)["blocking_reasons"])
        self.assertEqual(1, sum(e["event"] == "PHYSICAL_FEEDBACK_DELAYED" for e in s.timeline()["events"]))

        s = self.docked()
        s.earth_truck()
        s.start_extraction()
        s.report(sc.DUST, running=False)
        self.blocked(s, "LOWER_SPOUT", "EXTRACTION_EFFECTIVE")
        lost = [e for e in s.timeline()["events"] if e["event"] == "LOADING_PREPARATION_CONDITIONS_LOST"]
        self.assertEqual(["EXTRACTION_EFFECTIVE"], lost[-1]["reasons"])

    def test_partial_valve_motion_can_be_safely_stopped_and_reconciled_without_success(self):
        s = self.connected_spout()
        s.verify_meter()
        valve = s.begin("OPEN_VALVE")
        s.report(sc.DISCHARGE, closed_limit=False)
        s.report(sc.GROUND, tested=False)
        revoked = s.status(valve)
        self.assertEqual("REVOKED", revoked["permit_state"])
        s.action_event(valve, "physical_state", physical_state="STOPPED")
        s.tick(3)
        body = dict(task_id=sc.TASK, permit_id=valve["permit_id"], permit_revision=revoked["permit_revision"])
        s.exchange("POST", "/reconciliations", payload=body, expected_status=409)
        s.stop_loading()
        result = s.exchange("POST", "/reconciliations", payload=body)
        self.assertTrue(result["reservation_released"])
        self.assertIsNone(result["receipt_id"])
        self.assertNotIn("C-08", s.timeline()["verified_gate_receipts"])
        self.assertTrue(s.timeline()["work_position_locked"])

    def test_meter_checks_tare_identity_and_resets_after_sample_gap(self):
        s = self.connected_spout()
        s.calibrate_meter()
        s.report(sc.WEIGHT, tare_ticket_id="different-ticket")
        self.blocked(s, "VERIFY_METER", "LIVE_WEIGHT_AND_TARE_VALID")
        s.report(sc.WEIGHT, tare_ticket_id=sc.TARE_TICKET_ID)
        meter = s.begin("VERIFY_METER")
        s.tick(4)
        self.incomplete(s, meter)
        # A bad sample is accepted as unknown and breaks an active measurement permit.
        bad = s.ingest(s.event(sc.WEIGHT, quality_code="BAD"))
        self.assertFalse(bad["usable"])
        self.assertEqual("REVOKED", s.status(meter)["permit_state"])
        s.report(sc.WEIGHT)
        self.blocked(s, "OPEN_VALVE", "VALID_METER_5S", "PREDECESSOR_NOT_COMPLETE")

    def test_feeder_cannot_start_on_command_ack_or_unproved_valve_position(self):
        s = self.connected_spout()
        s.verify_meter()
        valve = s.begin("OPEN_VALVE")
        s.report(sc.DISCHARGE, closed_limit=False)
        self.incomplete(s, valve)
        self.blocked(s, "START_FEED", "BOUND_VALVE_OPEN", "PREDECESSOR_NOT_COMPLETE")
        s.report(sc.DISCHARGE, open_limit=True)
        s.finish(valve)
        s.report(sc.DISCHARGE, open_limit=False)
        self.blocked(s, "START_FEED", "BOUND_VALVE_OPEN", "NO_STOP_DISPOSITION")

    def test_loss_of_live_weight_is_detected_after_one_second_and_keeps_work_claim(self):
        s = self.feeding()
        s.simulation.advance(1000)
        self.assertTrue(s.timeline()["fill_authorized"])
        s.simulation.advance(1)
        state = s.timeline()
        self.assertFalse(state["fill_authorized"])
        self.assertTrue(state["physical_feeding"])
        self.assertTrue(state["work_position_locked"])
        self.assertIn("LIVE_WEIGHT_STALE_OVER_1S", state["stop_reasons"])
        s.heartbeat(skip=(sc.WEIGHT,))
        s.stop_loading()
        self.blocked(s, "RAISE_SPOUT", "RECONCILED_WEIGHT_WITHOUT_FLOW")
        self.assertIn(sc.BAY, s.timeline()["truck_footprint"])

    def test_critical_conditions_and_live_gross_limit_withdraw_loading(self):
        faults = [(sc.GROUND, dict(tested=False), "GROUND_EFFECTIVE"),
                  (sc.DUST, dict(pressure_diff_pa=0), "EXTRACTION_EFFECTIVE"),
                  (sc.TRUCK_STATE, dict(speed_kmh=0.2, braked=False), "TANKER_STILL_AT_SAVED_DOCK"),
                  (sc.PEOPLE, dict(worker_at="GROUND_POINT"), "LOADING_PERSONNEL_CLEAR"),
                  (sc.DISCHARGE, dict(blocked=True), "DISCHARGE_CLEAR_OF_BLOCKAGE_AND_LEAK"),
                  (sc.TRUCK_STATE, dict(gross_limit_kg=sc.TARE_KG), "GROSS_LIMIT_REACHED"),
                  (sc.WEIGHT, dict(live_net_kg=sc.TARGET_KG, live_gross_kg=sc.TARE_KG + sc.TARGET_KG), "TARGET_NET_REACHED")]
        for signal, update, reason in faults:
            with self.subTest(reason=reason):
                s = self.feeding()
                s.report(signal, **update)
                self.assertIn(reason, s.timeline()["stop_reasons"])
                self.assertTrue(s.timeline()["work_position_locked"])
                self.assertFalse(s.timeline()["fill_authorized"])

    def test_stop_reports_are_separate_and_spout_waits_for_zero_flow(self):
        s = self.feeding()
        s.fill_to_cutoff()
        self.blocked(s, "RAISE_SPOUT", "DISCHARGE_STOPPED_WITH_VALVE_CLOSED", "PREDECESSOR_NOT_COMPLETE")
        s.perform("CONFIRM_FEED_STOP", (sc.DISCHARGE, dict(feeding=False)))
        close = s.begin("CONFIRM_VALVE_CLOSED")
        s.report(sc.DISCHARGE, open_limit=False, closed_limit=False)
        self.incomplete(s, close)
        s.report(sc.DISCHARGE, closed_limit=True)
        s.finish(close)
        feeder = s.begin("CONFIRM_FEEDER_STOPPED")
        s.report(sc.DISCHARGE, feeder_running=False, feeder_stopped=True, flow_kg_s=5)
        self.incomplete(s, feeder)
        s.report(sc.DISCHARGE, flow_kg_s=0)
        s.finish(feeder)
        self.blocked(s, "RAISE_SPOUT", "RECONCILED_WEIGHT_WITHOUT_FLOW")

    def test_drip_resets_window_and_people_tools_and_clamp_block_departure(self):
        s = self.stopped()
        s.raise_spout()
        s.report(sc.DUST, running=False)
        s.report(sc.SPOUT)
        dry = s.begin("VERIFY_NO_DRIP")
        s.tick(9)
        self.incomplete(s, dry)
        s.report(sc.SPOUT, drip_detected=True)
        s.report(sc.SPOUT, drip_detected=False)
        s.tick(9)
        self.incomplete(s, dry)
        s.tick()
        s.finish(dry)
        s.perform("ENTER_SEAL", (sc.PEOPLE, dict(worker_at="TANK_TOP")))
        s.perform("SEAL_LID", (sc.LOG, dict(record_id="lid-check", seal_id=sc.SEAL_ID, seal_intact=True, lid_closed=True, tools_out=2)))
        self.blocked(s, "MOVE_TO_GROSS", "GROUND_CLAMP_PHYSICALLY_DETACHED", "AUTHORIZED_DRIVER_AND_CLEAR_LANE", "PREDECESSOR_NOT_COMPLETE")
        s.perform("DISCONNECT_GROUND", (sc.GROUND, dict(connected=False, detached=True)))
        leave = s.begin("EXIT_SEAL")
        s.report(sc.PEOPLE, worker_at="OUTSIDE")
        s.report(sc.LOG, tools_back=1)
        self.incomplete(s, leave)
        s.report(sc.LOG, tools_back=2)
        s.finish(leave)

    def test_bad_reweigh_cannot_issue_departure_or_release_scale_footprint(self):
        result = FlyAshRoadScenario().run("reweigh_mismatch")
        self.assertFalse(result["site_exit_verified"])
        self.assertIsNone(result["gross_ticket"])
        self.assertEqual(["GROSS_SCALE"], result["truck_footprint"])
        self.assertNotIn("C-13", result["verified_gate_receipts"])
        self.assertIn("GROSS_NET_OUTSIDE_PLAN_TOLERANCE", [e for e in result["events"] if e["event"] == "WEIGHING_HELD"][-1]["reasons"])

    def test_exit_requires_tail_clearance_and_same_seal_in_the_passage_record(self):
        s = self.stopped()
        s.raise_spout()
        s.verify_drip_free()
        s.seal_and_disconnect()
        gross = s.start_reweigh()
        s.report(sc.SCALE, kind="GROSS", ticket_id="gross-1", kg=sc.TARE_KG + sc.TARGET_KG, stable=True)
        s.finish(gross)
        s.drive("MOVE_TO_EXIT_QUEUE")
        s.operate_barrier("OPEN_EXIT_GATE")
        exiting = s.move_into_leg("EXIT_SITE")
        boundary = sc.ROADS["EXIT_SITE"].span[1]
        s.report(sc.TRUCK_STATE, rear_m=boundary, front_m=boundary + sc.LENGTH_M, speed_kmh=0, braked=True)
        s.report(sc.EXIT, record_id="exit", seal_id=sc.SEAL_ID)
        self.incomplete(s, exiting)
        s.report(sc.TRUCK_STATE, **sc.truck_pose("OUTSIDE"))
        s.report(sc.EXIT, seal_id="wrong-seal")
        self.incomplete(s, exiting)
        s.report(sc.EXIT, seal_id=sc.SEAL_ID)
        s.finish(exiting)
        self.assertTrue(s.timeline()["site_exit_verified"])


if __name__ == "__main__":
    unittest.main()
