"""Run the four linked processes and validate shared station interlocks."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import sys

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import door_interlock_sim as door
from door_interlock import fly_ash_rail_scene as bs
from door_interlock import fly_ash_road_scene as cs
from door_interlock import steel_rail_sim as gs
from door_interlock import steel_road_scene as ts
from door_interlock import shared_site_scene as sc
from door_interlock.fly_ash_rail_demo import FlyAshRailScenario
from door_interlock.fly_ash_road_demo import FlyAshRoadScenario
from door_interlock.steel_rail_demo import SteelRailScenario
from door_interlock.steel_road_demo import SteelRoadScenario, truck_position
from door_interlock.shared_site_sim import SAFETY, SITE_API, SharedSite


class SharedSiteScenario:
    def __init__(self, *, separate_paths=False, site=None):
        self.site = site if site is not None else SharedSite(separate_paths=separate_paths)
        self.seq = defaultdict(int)
        self.site_frames = {"utilities": dict.fromkeys(sc.SUPPLIES, True), "mobile": dict(clear=True, tail_out=True, parked=True)}
        self.muted = defaultdict(set)
        for key in self.site_frames:
            self.report(key)
        self.drivers = {chain: cls(simulation=self.site.engines[chain]) for chain, cls in (
            ("G", SteelRailScenario), ("T", SteelRoadScenario), ("B", FlyAshRailScenario), ("C", FlyAshRoadScenario))}
        self.g, self.t, self.b, self.c = (self.drivers[k] for k in "GTBC")
        self.g.frames["door.state"] = self.t.frames["door.state"]
        for gate in ts.GATE_SPANS:
            self.c.frames[gate] = self.t.frames[gate]
        self.site.clock_observer = self.sample

    def exchange(self, method, endpoint, payload=None, source=SAFETY, expected_status=200):
        status, result = self.site.request(method, SITE_API + endpoint, source, payload)
        if status != expected_status:
            raise AssertionError(f"{method} {endpoint}: {status} {result}, expected {expected_status}")
        return result

    def report(self, key, **fields):
        frame = self.site_frames.setdefault(key, {})
        frame.update(fields)
        self.seq[key] += 1
        return self.exchange("PUT", f"/observations/{key}", dict(seq=self.seq[key], ts_event=door.timestamp(self.site.now_ms),
                             cached=False, quality_code="GOOD", simulated=True, value=frame), source=sc.OBSERVERS[key])

    def sample(self, origin):
        for key in ("utilities", "mobile"):
            if key not in self.muted["site"]:
                self.report(key)
        for chain, scenario in self.drivers.items():
            if chain != origin:
                scenario.heartbeat(skip=self.muted[chain])

    def blocked(self, driver, action, reason="STATION_SHARED_RESOURCE_AVAILABLE"):
        result = driver.apply(action)
        if result["permit_id"] or reason not in result["blocking_reasons"]:
            raise AssertionError(f"{driver.event_prefix} {action}: {result}")
        return next(check for check in result["conditions"] if check["condition_key"] == reason)

    def begin_visit(self, kind, **fields):
        resources, person = sc.VISITS[kind]
        values = dict(person_id=person, resources=sorted(resources), authorized=True, ppe=True, monitored=True,
                      outside=True, equipment_stopped=True, anti_restart=True, all_out=False, entered_observed=False,
                      protective_restored=False, record_id="")
        values.update(fields)
        self.report(kind, **values)
        result = self.exchange("POST", f"/visits/{kind}/enter")
        self.report(kind, visit_id=result["visit_id"], outside=False, entered_observed=True,
                    **(dict(clear=False, tail_out=False, parked=False) if kind == "mobile" else {}))
        return result["visit_id"]

    def clear_visit(self, kind, token, *, expected_status=200, **fields):
        values = dict(visit_id=token, outside=True, all_out=True, protective_restored=True, equipment_stopped=True,
                      record_id=f"sim-{kind}-checked")
        values.update(fields)
        self.report(kind, **values)
        return self.exchange("POST", f"/visits/{kind}/release", dict(visit_id=token), expected_status=expected_status)

    def recover_supply(self, supply, *, protected=True, expected_status=200):
        self.report("recovery", supply=supply, trip_ref=self.site.tripped[supply],
                    devices={device: dict(protected=protected, safe_actual_mode=True) for device in sc.SUPPLIES[supply]})
        return self.exchange("POST", "/recoveries", {"supply": supply}, expected_status=expected_status)

    def verify_staffing(self):
        inventory = self.begin_visit("inventory", batch_id=ts.BATCH)
        self.blocked(self.g, "LOCK_INTAKE")
        self.blocked(self.t, "BIND_PICK")
        self.clear_visit("inventory", inventory, expected_status=409, physical_verified=True, rfid_status="READ_FAILED")
        self.clear_visit("inventory", inventory, physical_verified=True, rfid_status="READ_FAILED", photo_ref="sim-photo-01",
                         verifier_id="sim-inventory-verifier", safety_reviewer_id="sim-inventory-reviewer")
        inspection = self.begin_visit("inspection")
        self.blocked(self.t, "CLOSE_DOOR")
        self.clear_visit("inspection", inspection, expected_status=409, protective_restored=False)
        self.clear_visit("inspection", inspection)
        maintenance = self.begin_visit("maintenance", isolated=True, zero_energy=True, isolation_id="sim-bulk-loto")
        self.blocked(self.b, "LOCK_SILO")
        self.clear_visit("maintenance", maintenance, expected_status=409, tools_out=2, tools_back=1, isolation_reconciled=True, safe_mode=True)
        self.clear_visit("maintenance", maintenance, tools_out=2, tools_back=2, isolation_reconciled=True, safe_mode=True)

    def enter_road_vehicles(self):
        t, c = self.t, self.c
        opened = t.begin("OPEN_ENTRY_GATE")
        self.blocked(c, "OPEN_ENTRY_GATE")
        open_feedback = dict(open_limit=True, closed_limit=False, moving=False, held_open=True)
        t.report(ts.ENTRY_GATE, **open_feedback)
        t.finish(opened)
        crossing = t.move_into_leg("ENTER_TARE")
        c.report(cs.ENTRY_GATE, **open_feedback)
        self.blocked(c, "ENTER_TARE")
        t.report(ts.TRUCK_STATE, **truck_position("TARE_SCALE"))
        t.finish(crossing)
        t.operate_barrier("CLOSE_ENTRY_GATE")
        t.tick(5)
        t.perform("WEIGH_TARE", (ts.SCALE, dict(kind="TARE", ticket_id="sim-steel-tare-001", stable=True, kg=10_000)))
        c.operate_barrier("OPEN_ENTRY_GATE")
        self.blocked(c, "ENTER_TARE")
        t.drive("MOVE_TO_WAIT")
        c.drive("ENTER_TARE")
        c.operate_barrier("CLOSE_ENTRY_GATE")
        c.tick(5)
        c.perform("WEIGH_TARE", (cs.SCALE, dict(kind="TARE", ticket_id=cs.TARE_TICKET_ID, kg=cs.TARE_KG, stable=True)))
        c.drive("MOVE_TO_WAIT")

    def prepare_steel_and_bulk_rail(self):
        g, b = self.g, self.b
        g.prepare_gantry()
        issued = g.apply("GANTRY_GRIP")
        self.report("utilities", steel_power=False)
        if g.status(issued)["permit_state"] != "REVOKED":
            raise AssertionError("The shared steel supply outage did not revoke its permit")
        b.lock_silo()
        b.perform("RAIL_READY", (bs.RAIL, {}))
        self.blocked(self.c, "LOCK_LOADING")
        self.report("utilities", steel_power=True)
        self.blocked(g, "GANTRY_GRIP", "RECOVERY_STEEL_POWER_CONFIRMED")
        self.recover_supply("steel_power", protected=False, expected_status=409)
        self.recover_supply("steel_power")
        g.lift_gantry()
        self.blocked(b, "UNLOAD_GRIP")
        g.land_on_transfer()
        g.handoff()
        self.blocked(self.t, "LOCK_OUTBOUND")
        b.lift_box("UNLOAD")
        b.report(bs.AREA, receiving_clear=False)
        b.perform("SECURE_TRAVEL", (bs.TIP, dict(transport_fixed=True)))
        g.prepare_bridge_and_open_door()
        cross = g.begin("CROSS_DOOR")
        g.report(gs.BRIDGE_STATE, place="TRANSIT", stopped=False)
        g.report("zone.occupancy", spans_m={key: [-0.5, 0.5] for key in door.COMPONENTS})
        self.blocked(self.t, "CLOSE_DOOR")
        g.report("zone.occupancy", spans_m={key: [1.1, 4.0] for key in door.COMPONENTS})
        g.report(gs.BRIDGE_STATE, place="WAREHOUSE", stopped=True)
        g.finish(cross)
        g.land_in_bay()
        g.close_door()
        g.inspect_steel(wrong_count=True)
        g.exit_bay_inspection()
        g.post_warehouse_disposition(quarantine=True)
        self.blocked(self.t, "LOCK_OUTBOUND")
        g.inspect_wagon()
        g.authorize_shunt()

    def drain_before_switch(self):
        b, c = self.b, self.c
        b.prepare_room()
        b.start_extraction()
        b.prepare_path()
        b.tip()
        b.vibrate()
        b.flow_for(20)
        b.report(bs.CARGO, remaining_kg=b.frames[bs.CARGO]["remaining_kg"] - 200)
        b.report(bs.PATH, retained_kg=200)
        b.raise_level()
        b.stop_feed("STOP_FOR_SWITCH")
        draining = b.begin_drain("DRAIN_OLD_PATH")
        self.blocked(c, "LOCK_LOADING")
        b.clear_path()
        b.tick(4)
        self.blocked(c, "LOCK_LOADING")
        b.tick()
        b.finish(draining)
        c.lock_source()
        b.exchange("POST", f"/tasks/{bs.TASK}/silo-switch", payload=dict(task_revision=1, new_silo_id=bs.B,
                   drain_receipt_id=b.receipts["DRAIN_OLD_PATH"]), expected_status=409)

    def release_rail_crossing(self):
        c, g = self.c, self.g
        mobile = self.begin_visit("mobile", clear=True, tail_out=True, parked=True)
        self.blocked(g, "SHUNT_TRAIN")
        self.blocked(c, "USE_ASH_LANE")
        self.clear_visit("mobile", mobile, clear=True, tail_out=True, parked=True)
        crossing = c.move_into_leg("USE_ASH_LANE")
        self.blocked(g, "SHUNT_TRAIN")
        c.report(cs.TRUCK_STATE, **cs.truck_pose("ASH_LANE"))
        c.finish(crossing)
        shunt = g.begin("SHUNT_TRAIN")
        g.report(gs.RAIL_STATE, speed_kmh=3, braked=False)
        for updates in (None, dict(in_segment=False, tail_outside=True)):
            if updates:
                g.report(gs.RAIL_STATE, **updates)
            condition = self.blocked(self.t, "USE_STEEL_LANE")
            if not any(claim["owner"] == "G" and sc.CROSSING in claim["resources"] for claim in condition["conflicting_claims"]):
                raise AssertionError("Road request did not see the live shunting reservation")
        g.report(gs.AREA_STATE, rail_segment_clear=True)
        g.finish(shunt)
        claim = self.site.holds[("quarantine", gs.BATCH)]
        self.report("quarantine", hold_evidence=claim.evidence, batch_id=gs.BATCH, physical_verified=True,
                    area_clear=True, wms_agrees=False, pickable=True, review_ref="sim-rechecked-steel")
        self.exchange("POST", "/quarantine/review", expected_status=409)
        self.report("quarantine", wms_agrees=True)
        self.exchange("POST", "/quarantine/review")

    def prepare_tanker_feed(self):
        c = self.c
        if "USE_ASH_LANE" not in c.receipts:
            c.drive("USE_ASH_LANE")
        c.drive("ENTER_LOADING_BAY")
        c.report(cs.TRUCK_STATE, driver_at_controls=False)
        c.report(cs.PEOPLE, driver_at="SAFE")
        c.tick(5)
        c.perform("SECURE_TRUCK", (cs.TRUCK_STATE, {}), (cs.SPOUT, {}), (cs.PEOPLE, {}))
        c.earth_truck()
        c.start_extraction()
        c.position_spout()
        c.verify_meter()
        c.open_valve()
        c.start_feeder()

    def finish_tanker(self):
        self.prepare_tanker_feed()
        c = self.c
        c.fill_to_cutoff()
        c.stop_loading(residual=True)
        c.raise_spout()
        c.verify_drip_free()
        c.seal_and_disconnect()
        gross = c.start_reweigh()
        c.report(cs.SCALE, kind="GROSS", ticket_id="sim-tanker-gross-site", kg=cs.TARE_KG + cs.TARGET_KG, stable=True)
        c.finish(gross)
        c.drive("MOVE_TO_EXIT_QUEUE")
        c.operate_barrier("OPEN_EXIT_GATE")
        c.drive("EXIT_SITE")
        c.operate_barrier("CLOSE_EXIT_GATE")

    def finish_ash_rail(self):
        b = self.b
        b.revise_silo()
        b.report(bs.STOCK, revision=2, silo_id=bs.B, path_id=f"path-{bs.B}", lock_id="", current_kg=1_860_000,
                 expected_kg=b.frames[bs.CARGO]["remaining_kg"])
        b.lock_silo()
        b.perform("RECHECK_SETUP", (bs.CARGO, {}), (bs.TIP, {}), (bs.GROUND, {}))
        b.start_extraction()
        b.prepare_path()
        b.tip()
        b.vibrate()
        b.flow_for(40)
        b.verify_empty()
        b.return_tipper()
        b.clean_and_handover()
        b.lift_box("RETURN")
        b.inspect_wagon()
        b.exit_rail()

    def run(self):
        self.verify_staffing()
        self.enter_road_vehicles()
        self.prepare_steel_and_bulk_rail()
        self.drain_before_switch()
        self.release_rail_crossing()
        self.finish_tanker()
        self.finish_ash_rail()
        self.t.prepare_loading()
        self.t.load_steel()
        self.t.tie_and_release_work()
        self.t.seal_and_drive_to_scale()
        self.t.weigh_gross()
        self.t.exit_site()
        return {"station": self.exchange("GET", "/timeline"), "processes": {key: driver.timeline() for key, driver in self.drivers.items()}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--trace", type=Path, help="Export shared and process evidence")
    args = parser.parse_args()
    result = SharedSiteScenario().run()
    if args.trace:
        args.trace.write_text(json.dumps(result, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    print(json.dumps({"shared_gates": list(result["station"]["verified_shared_gates"]),
                      "remaining_claims": result["station"]["claims"],
                      "actions": {key: sum(item["event"] == "COMPLETED" for item in run["events"])
                                  for key, run in result["processes"].items()}}, indent=2))


if __name__ == "__main__":
    main()
