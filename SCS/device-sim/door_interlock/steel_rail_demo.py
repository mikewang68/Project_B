"""Drive the steel railway scene through the same API used by the regression tests."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import door_interlock_sim as door
from door_interlock import steel_rail_sim as rail

from door_interlock.contract_scenario import (
    APPROACH, CLOSED, EXITED, FAR_FROM_DOOR, IN_DOOR, OPEN, ContractScenario, idle_hoist,
)


def initial_frames():
    return {
        rail.WMS_STATE: dict(train_id=rail.TRAIN, wagon_id=rail.WAGON, batch_id=rail.BATCH, material_id=door.LOAD,
                             bay_id=door.BAY, plan_version=rail.PLAN_VERSION, expected_kg=rail.EXPECTED_KG,
                             free_kg=8_000, bearing_limit_kg=6_000, bay_available=True, inventory_clear=True,
                             maintenance_clear=True, booking_id="", posting="PENDING", posting_id="", inspection_id="",
                             available_for_picking=False),
        rail.RAIL_STATE: dict(wagon_id=rail.WAGON, segment_id=rail.RAIL_SEGMENT, in_segment=True, tail_outside=False,
                              speed_kmh=0, braked=True, aligned=True, protected=True, authority_id="", route_id="",
                              route_locked=False, shunt_coupled=False),
        rail.GANTRY_STATE: idle_hoist(rail.GANTRY_TOOL, "WAGON"),
        rail.BRIDGE_STATE: {**idle_hoist(door.TOOL, "TRANSFER"), "load_ok": False, "raised": False},
        "door.state": {**CLOSED, "available": True, "anti_pinch": True, "power_ok": True},
        "zone.occupancy": dict(other_targets_clear=True, target_bay_available=True, spans_m=FAR_FROM_DOOR),
        rail.AREA_STATE: dict(rail_others_clear=True, gantry_route_clear=True, transfer_support_ready=True,
                              transfer_others_clear=True, bridge_route_clear=True, bay_others_clear=True, bay_isolated=False,
                              rail_segment_clear=False, road_crossing_clear=True, shunt_route_clear=True,
                              bay_inspector_at="OUTSIDE", wagon_inspector_at="OUTSIDE"),
        rail.HEALTH_STATE: dict(gantry_unrestricted=True, bridge_unrestricted=True),
        rail.CREW_STATE: dict(gantry_operator=rail.GANTRY_OPERATOR, bridge_operator=rail.BRIDGE_OPERATOR,
                              signaler=rail.SIGNALER, bay_inspector=rail.BAY_INSPECTOR, wagon_inspector=rail.WAGON_INSPECTOR,
                              gantry_authorized=True, gantry_safe_station=True, bridge_authorized=True,
                              bridge_safe_station=True, bay_authorized=True, wagon_authorized=True, monitor_ready=True, ppe_ok=True),
        rail.CARGO_STATE: dict(batch_id=rail.BATCH, place="WAGON", stable=True, supported=True),
        rail.STEEL_RECORD: dict(person_id=rail.BAY_INSPECTOR, tag_id="", record_id="", appearance_ok=False,
                                count=0, spec="", batch_id="", bay_id=""),
        rail.WAGON_RECORD: dict(person_id=rail.WAGON_INSPECTOR, wagon_id=rail.WAGON, record_id="",
                                floor_clear=False, gear_clear=False, wagon_fit=False),
    }


class SteelRailScenario(ContractScenario):
    def __init__(self, *, simulation=None):
        super().__init__(simulation or rail.SteelRailSimulation(), initial_frames(), rail.action_scope, "rail")

    def dependencies(self, action):
        if action == "ENTER_WAGON_INSPECTION" and "QUARANTINE_STEEL" in self.receipts:
            return ("QUARANTINE_STEEL",)
        return super().dependencies(action)

    def lock_intake(self):
        self.perform("LOCK_INTAKE", (rail.WMS_STATE, dict(booking_id=rail.BOOKING)))

    def prepare_gantry(self):
        self.lock_intake()
        self.tick(10)
        self.perform("CONFIRM_RAIL_READY", (rail.RAIL_STATE, {}))

    def lift_gantry(self):
        self.perform("GANTRY_GRIP", (rail.GANTRY_STATE, dict(grip_locked=True, grip_released=False)))
        preload = self.begin("GANTRY_PRELOAD")
        self.report(rail.GANTRY_STATE, preload_engaged=True, load_kg=rail.EXPECTED_KG)
        self.tick(3)
        self.finish(preload)
        self.perform("GANTRY_RAISE", (rail.GANTRY_STATE, dict(preload_engaged=False, height_m=2.2)),
                     (rail.CARGO_STATE, dict(place="GANTRY", supported=False, stable=False)))

    def land_on_transfer(self):
        self.perform("GANTRY_TRAVEL", (rail.GANTRY_STATE, dict(place="TRANSIT", stopped=False)),
                     (rail.GANTRY_STATE, dict(place="TRANSFER", stopped=True)))
        self.perform("GANTRY_LOWER", (rail.CARGO_STATE, dict(place="TRANSFER", supported=True, stable=True)),
                     (rail.GANTRY_STATE, dict(height_m=0, load_kg=0)))
        self.perform("GANTRY_RELEASE", (rail.GANTRY_STATE, dict(grip_locked=False, grip_released=True)))

    def handoff(self):
        retreat = self.begin("GANTRY_RETREAT")
        self.report(rail.GANTRY_STATE, place="PARK", clearance_m=2.1, movement_inhibited=True)
        self.report(rail.CARGO_STATE)
        self.tick(5)
        self.finish(retreat)

    def prepare_bridge_and_open_door(self):
        self.perform("PICK_UP", (rail.BRIDGE_STATE, dict(grip_locked=True, grip_released=False,
                                                        load_ok=True, load_kg=rail.EXPECTED_KG)))
        preload = self.begin("BRIDGE_PRELOAD")
        self.report(rail.BRIDGE_STATE, preload_engaged=True)
        self.tick(3)
        self.finish(preload)
        self.perform("RAISE", (rail.BRIDGE_STATE, dict(preload_engaged=False, raised=True, height_m=1.2)),
                     (rail.CARGO_STATE, dict(place="BRIDGE", supported=False, stable=False)))
        self.perform("BRIDGE_APPROACH", (rail.BRIDGE_STATE, dict(place="APPROACH")),
                     ("zone.occupancy", dict(spans_m=APPROACH)))
        self.perform("OPEN_DOOR", ("door.state", dict(closed_limit=False, moving=True)), ("door.state", OPEN))

    def cross_door(self):
        self.perform("CROSS_DOOR", (rail.BRIDGE_STATE, dict(place="TRANSIT", stopped=False)),
                     ("zone.occupancy", dict(spans_m=IN_DOOR)),
                     ("zone.occupancy", dict(spans_m=EXITED)),
                     (rail.BRIDGE_STATE, dict(place="WAREHOUSE", stopped=True)))

    def land_in_bay(self):
        self.perform("BRIDGE_ALIGN_BAY", (rail.BRIDGE_STATE, dict(place="BAY")))
        self.perform("BRIDGE_LOWER", (rail.CARGO_STATE, dict(place="BAY", supported=True, stable=True)),
                     (rail.BRIDGE_STATE, dict(raised=False, height_m=0, load_ok=False, load_kg=0)))
        self.perform("BRIDGE_RELEASE", (rail.BRIDGE_STATE, dict(grip_locked=False, grip_released=True)))
        self.perform("BRIDGE_RETREAT", (rail.BRIDGE_STATE, dict(place="PARK", clearance_m=3.1, movement_inhibited=True)))

    def close_door(self):
        self.tick(5)
        self.perform("CLOSE_DOOR", ("door.state", dict(open_limit=False, moving=True, held_open=False)), ("door.state", CLOSED))

    def inspect_steel(self, *, wrong_count=False):
        self.perform("ENTER_BAY_INSPECTION", (rail.AREA_STATE, dict(bay_inspector_at="BAY")))
        self.perform("BIND_STEEL_TAG", (rail.STEEL_RECORD, dict(tag_id=rail.TAG)))
        self.perform("VERIFY_STEEL", (rail.STEEL_RECORD, dict(record_id="sim-steel-check-01", appearance_ok=True,
                                                            count=0 if wrong_count else rail.BUNDLE_COUNT,
                                                            spec=rail.STEEL_SPEC, batch_id=rail.BATCH, bay_id=door.BAY)))

    def exit_bay_inspection(self):
        self.perform("EXIT_BAY_INSPECTION", (rail.AREA_STATE, dict(bay_inspector_at="OUTSIDE")))

    def post_warehouse_disposition(self, *, quarantine=False):
        if quarantine:
            self.report(rail.AREA_STATE, bay_isolated=True)
        action = "QUARANTINE_STEEL" if quarantine else "POST_WMS_INTAKE"
        self.perform(action, (rail.WMS_STATE, dict(posting=rail.POSTINGS[action], posting_id="sim-wms-result-01",
                                                   inspection_id="sim-steel-check-01", available_for_picking=not quarantine)))

    def inspect_wagon(self, *, failed=False):
        self.perform("ENTER_WAGON_INSPECTION", (rail.AREA_STATE, dict(wagon_inspector_at="WAGON")))
        self.perform("CHECK_WAGON", (rail.WAGON_RECORD, dict(record_id="sim-wagon-check-01", floor_clear=not failed,
                                                            gear_clear=True, wagon_fit=True)))
        self.perform("EXIT_WAGON_INSPECTION", (rail.AREA_STATE, dict(wagon_inspector_at="OUTSIDE")))

    def authorize_shunt(self):
        self.report(rail.RAIL_STATE, protected=False, authority_id=rail.AUTHORITY, route_id=rail.SHUNT_ROUTE,
                    route_locked=True, shunt_coupled=True)

    def shunt(self):
        self.perform("SHUNT_TRAIN", (rail.RAIL_STATE, dict(speed_kmh=3, braked=False)),
                     (rail.RAIL_STATE, dict(in_segment=False, tail_outside=True)),
                     (rail.AREA_STATE, dict(rail_segment_clear=True)))

    def run(self, *, quarantine=False):
        self.prepare_gantry()
        self.lift_gantry()
        self.land_on_transfer()
        self.handoff()
        self.prepare_bridge_and_open_door()
        self.cross_door()
        self.land_in_bay()
        self.close_door()
        self.inspect_steel(wrong_count=quarantine)
        self.exit_bay_inspection()
        if quarantine:
            intake = self.apply("POST_WMS_INTAKE")
            if intake["permit_id"] is not None or "STEEL_VERIFICATION_PASSED" not in intake["blocking_reasons"]:
                raise AssertionError(f"Unexpected intake decision for a quantity mismatch: {intake}")
        self.post_warehouse_disposition(quarantine=quarantine)
        self.inspect_wagon()
        self.authorize_shunt()
        self.shunt()
        return {"scenario": "quarantine" if quarantine else "normal", **self.timeline()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=("normal", "quarantine"), default="normal")
    parser.add_argument("--trace", type=Path, help="Write the full simulated task timeline as JSON")
    options = parser.parse_args()
    timeline = SteelRailScenario().run(quarantine=options.scenario == "quarantine")
    if options.trace:
        options.trace.write_text(json.dumps(timeline, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    summary = {key: timeline[key] for key in ("scenario", "verified_gate_receipts", "wms_posting",
                                               "available_for_picking", "task_exit_verified")}
    print(json.dumps({**summary, "verified_actions": len(timeline["verified_receipts"])}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
