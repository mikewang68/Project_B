"""Station arbitration acceptance tests using the four production-shaped simulation paths."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from threading import Barrier
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import door_interlock_sim as door
from door_interlock import fly_ash_rail_scene as bs
from door_interlock import fly_ash_road_scene as cs
from door_interlock import steel_rail_sim as gs
from door_interlock import steel_road_scene as ts
from door_interlock import shared_site_scene as sc
from door_interlock.shared_site_demo import SharedSiteScenario
from door_interlock.steel_road_demo import truck_position


class SharedSiteTest(unittest.TestCase):
    def test_four_chains_finish_with_all_shared_gates_and_no_outstanding_claims(self):
        result = SharedSiteScenario().run()
        station = result["station"]
        self.assertEqual([f"W-{n:02}" for n in range(1, 9)], list(station["verified_shared_gates"]))
        self.assertEqual([], station["claims"])
        self.assertEqual({}, station["tripped_utilities"])
        chains = result["processes"]
        receipts = []
        for chain, count in {"G": 29, "T": 40, "B": 61, "C": 32}.items():
            completed = [entry for entry in chains[chain]["events"] if entry["event"] == "COMPLETED"]
            self.assertEqual(count, len(completed))
            self.assertTrue(any(entry["action"] in {"SHUNT_TRAIN", "EXIT_SITE"} for entry in completed))
            receipts.extend(entry["receipt_id"] for entry in completed)
        self.assertEqual(len(receipts), len(set(receipts)))
        self.assertTrue(any(e["event"] == "SILO_SWITCH_HELD" for e in station["events"]))
        self.assertTrue(any(e["event"] == "STATION_ASSESSMENT" and e["decision"] == "HOLD" for e in station["events"]))

    def test_concurrent_requests_issue_exactly_one_entry_barrier_permit(self):
        s = SharedSiteScenario()
        match = Barrier(2)

        def apply(driver):
            match.wait(timeout=5)
            return driver.apply("OPEN_ENTRY_GATE")

        with ThreadPoolExecutor(2) as pool:
            results = list(pool.map(apply, (s.t, s.c)))
        passed, held = sorted(results, key=lambda result: result["permit_id"] is None)
        self.assertEqual("PASS", passed["decision"])
        self.assertEqual("HOLD", held["decision"])
        condition = next(c for c in held["conditions"] if c["condition_key"] == "STATION_SHARED_RESOURCE_AVAILABLE")
        self.assertEqual(passed["permit_id"], condition["conflicting_claims"][0]["evidence"])

    def test_shared_aperture_uses_actual_facility_feedback_at_online_start(self):
        s = SharedSiteScenario()
        s.t.operate_barrier("OPEN_ENTRY_GATE")
        grant = s.t.apply("ENTER_TARE")
        s.c.report(cs.ENTRY_GATE, held_open=False)
        self.assertEqual("REVOKED", s.t.status(grant)["permit_state"])
        self.assertIn("STATION_SHARED_ACTUATOR_OPEN", s.t.status(grant)["blocking_reasons"])

    def test_acknowledged_motion_and_dropout_do_not_clear_crossing_or_create_receipt(self):
        s = SharedSiteScenario()
        t, c = s.t, s.c
        t.operate_barrier("OPEN_ENTRY_GATE")
        motion = t.move_into_leg("ENTER_TARE")
        s.muted["T"].add(ts.TRUCK_STATE)
        c.tick(3)
        self.assertEqual("REVOKED", t.status(motion)["permit_state"])
        proof = s.blocked(c, "ENTER_TARE")
        self.assertEqual({"observed", "unreconciled"}, {claim["kind"] for claim in proof["conflicting_claims"]})
        t.action_event(motion, "physical_state", physical_state="STOPPED")
        body = dict(task_id=ts.TASK, permit_id=motion["permit_id"], permit_revision=t.status(motion)["permit_revision"])
        t.exchange("POST", "/reconciliations", payload=body, expected_status=409)
        boundary = ts.ROADS["ENTER_TARE"].span[1]
        t.report(ts.TRUCK_STATE, rear_m=boundary, front_m=boundary + ts.TRUCK_LENGTH_M, speed_kmh=0, braked=True)
        s.blocked(c, "ENTER_TARE")
        t.exchange("POST", "/reconciliations", payload=body, expected_status=409)
        t.report(ts.TRUCK_STATE, **truck_position("ENTRY_QUEUE"))
        clearance = t.exchange("POST", "/reconciliations", payload=body)
        self.assertIsNone(clearance["receipt_id"])
        self.assertFalse(s.site.conflicts("C", {sc.CROSSING, ts.ENTRY_GATE, "TARE_SCALE"}))

    def test_scale_claim_is_still_physical_after_weigh_ticket(self):
        s = SharedSiteScenario()
        t = s.t
        t.operate_barrier("OPEN_ENTRY_GATE")
        t.drive("ENTER_TARE")
        t.operate_barrier("CLOSE_ENTRY_GATE")
        t.tick(5)
        t.perform("WEIGH_TARE", (ts.SCALE, dict(kind="TARE", ticket_id="tare-t", stable=True, kg=10_000)))
        match = s.blocked(s.c, "ENTER_TARE")
        self.assertTrue(any(claim["kind"] == "observed" and "TARE_SCALE" in claim["resources"] for claim in match["conflicting_claims"]))
        t.drive("MOVE_TO_WAIT")
        self.assertFalse(s.site.conflicts("C", {"TARE_SCALE"}))

    def test_mobile_crane_must_have_all_parts_out_and_stale_feedback_blocks_crossing(self):
        s = SharedSiteScenario()
        s.t.operate_barrier("OPEN_ENTRY_GATE")
        token = s.begin_visit("mobile", clear=True, tail_out=True, parked=True)
        s.clear_visit("mobile", token, expected_status=409, clear=True, tail_out=False, parked=True)
        s.blocked(s.t, "ENTER_TARE", "MOBILE_CRANE_CROSSING_CLEAR")
        s.clear_visit("mobile", token, clear=True, tail_out=True, parked=True)
        s.muted["site"].add("mobile")
        s.t.tick(4)
        s.blocked(s.t, "ENTER_TARE", "MOBILE_CRANE_CROSSING_CLEAR")
        s.report("mobile")
        self.assertEqual("PASS", s.t.apply("ENTER_TARE")["decision"])

    def test_unpermitted_area_entry_revokes_warehouse_reservation(self):
        s = SharedSiteScenario()
        entry = s.g.apply("LOCK_INTAKE")
        resources, person = sc.VISITS["inspection"]
        s.report("inspection", person_id=person, resources=sorted(resources), outside=False)
        self.assertEqual("REVOKED", s.g.status(entry)["permit_state"])
        s.blocked(s.g, "LOCK_INTAKE")
        s.report("inspection", outside=True, all_out=True, protective_restored=True)
        self.assertEqual("PASS", s.g.apply("LOCK_INTAKE")["decision"])

    def test_inventory_exception_requires_two_distinct_reviewers_and_actual_exit(self):
        s = SharedSiteScenario()
        inventory = s.begin_visit("inventory", batch_id=ts.BATCH)
        self.assertEqual("VISIT_EXIT_AND_RESTORATION_UNPROVEN", s.clear_visit(
            "inventory", inventory, expected_status=409, all_out=False)["reason_code"])
        self.assertEqual("TWO_PERSON_RFID_FALLBACK_REQUIRED", s.clear_visit(
            "inventory", inventory, expected_status=409, physical_verified=True, rfid_status="READ_FAILED",
            photo_ref="p", verifier_id="sim-inventory-verifier", safety_reviewer_id="sim-inventory-verifier")["reason_code"])
        s.clear_visit("inventory", inventory, physical_verified=True, rfid_status="READ_FAILED", photo_ref="p",
                      verifier_id="sim-inventory-verifier", safety_reviewer_id="sim-inventory-reviewer")
        self.assertIn(ts.BATCH, s.site.inventory_confirmation)
        self.assertNotIn(gs.BATCH, s.site.inventory_confirmation)

    def test_identity_conflict_holds_bay_until_bound_physical_and_business_review(self):
        s = SharedSiteScenario()
        inventory = s.begin_visit("inventory", batch_id=ts.BATCH)
        s.clear_visit("inventory", inventory, physical_verified=True, rfid_status="CONFLICT")
        s.blocked(s.t, "LOCK_OUTBOUND", "STATION_INVENTORY_VERIFIED")
        proof = s.site.holds[("quarantine", ts.BATCH)].evidence
        s.report("quarantine", hold_evidence=proof, batch_id=gs.BATCH, physical_verified=True, area_clear=True, wms_agrees=True,
                 pickable=True, review_ref="sim-verification")
        s.exchange("POST", "/quarantine/review", expected_status=409)
        s.report("quarantine", batch_id=ts.BATCH)
        s.exchange("POST", "/quarantine/review")
        self.assertIn("W-03", s.site.gates)
        self.assertFalse(s.site.conflicts("T", {door.BAY}))

    def test_bulk_source_remains_claimed_until_residual_proof_even_after_supply_loss(self):
        s = SharedSiteScenario()
        b = s.b
        b.unload_box()
        b.prepare_room()
        b.start_extraction()
        b.prepare_path()
        b.tip()
        vibration = b.begin("START_VIBRATION")
        s.report("utilities", bulk_air=False)
        self.assertFalse(b.timeline()["feed_authorized"])
        self.assertEqual("REVOKED", b.status(vibration)["permit_state"])
        self.assertTrue(b.frames[bs.TIP]["feed_enabled"])
        b.stop_feed("CONFIRM_TRIP_STOP")
        self.assertFalse(b.frames[bs.TIP]["feed_enabled"])
        s.report("utilities", bulk_air=True)
        s.blocked(s.c, "LOCK_LOADING", "RECOVERY_BULK_AIR_CONFIRMED")
        s.recover_supply("bulk_air")
        s.blocked(s.c, "LOCK_LOADING")

    def test_late_observed_material_conflicts_even_after_nominal_drain(self):
        s = SharedSiteScenario()
        b, c = s.b, s.c
        b.unload_box()
        c.enter_and_weigh_tare()
        s.drain_before_switch()
        s.prepare_tanker_feed()
        b.report(bs.PATH, retained_kg=1)
        self.assertFalse(c.timeline()["fill_authorized"])
        self.assertTrue(c.timeline()["physical_feeding"])
        check = s.blocked(c, "START_FEED")
        self.assertTrue(any(claim["kind"] == "observed-material" and claim["owner"] == "B" for claim in check["conflicting_claims"]))

    def test_other_silo_can_feed_concurrently_when_material_paths_are_disjoint(self):
        s = SharedSiteScenario(separate_paths=True)
        b, c = s.b, s.c
        b.unload_box()
        c.enter_and_weigh_tare()
        b.prepare_room()
        b.start_extraction()
        b.prepare_path()
        b.tip()
        b.vibrate()
        b.flow_for(20)
        b.raise_level()
        b.stop_feed("STOP_FOR_SWITCH")
        drain = b.begin_drain("DRAIN_OLD_PATH")
        b.clear_path()
        b.tick(5)
        b.finish(drain)
        c.lock_source()
        s.prepare_tanker_feed()
        b.revise_silo()
        b.report(bs.STOCK, revision=2, silo_id=bs.B, path_id=f"path-{bs.B}", lock_id="", current_kg=1_860_000,
                 expected_kg=b.frames[bs.CARGO]["remaining_kg"])
        b.lock_silo()
        b.perform("RECHECK_SETUP", (bs.CARGO, {}), (bs.TIP, {}), (bs.GROUND, {}))
        b.start_extraction()
        b.prepare_path()
        b.tip()
        self.assertTrue(b.timeline()["feed_authorized"])
        self.assertTrue(c.timeline()["fill_authorized"])
        self.assertFalse(s.site.conflicts("B", {bs.B, f"rail-path-{bs.B}"}))


if __name__ == "__main__":
    unittest.main()
