"""Run the steel truck shipment or demonstrate an overweight truck held at the scale."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import door_interlock_sim as door
from door_interlock import steel_road_scene as sc
from door_interlock.contract_scenario import APPROACH, CLOSED, EXITED, IN_DOOR, OPEN, ContractScenario
from door_interlock.steel_road_sim import SteelRoadSimulation

TARE_KG = 10_000
CLOSED_BARRIER = dict(open_limit=False, closed_limit=True, moving=False, held_open=False)
OPEN_BARRIER = dict(open_limit=True, closed_limit=False, moving=False, held_open=True)


def truck_position(node):
    rear = sc.NODES[node][0] + 2
    return dict(rear_m=rear, front_m=rear + sc.TRUCK_LENGTH_M, speed_kmh=0, braked=True)


def initial_frames():
    cargo = [lift.cargo for lift in sc.LIFTS]
    return {
        sc.TRUCK_STATE: dict(truck_id=sc.TRUCK, order=sc.ORDER, model="FLATBED", roadworthy=True, driver_at_controls=True, alignment_m=0.0,
                             **truck_position("ENTRY_QUEUE")),
        sc.TRAFFIC: dict(crossing_clear=True, roads_clear=dict.fromkeys(sc.ROAD_RESOURCES, True), nodes_clear=dict.fromkeys(sc.NODES, True)),
        sc.SCALE: dict(scale_id=sc.TARE_SCALE_ID, truck_id=sc.TRUCK, kind="", ticket_id="", calibrated=True,
                       stable=False, single_vehicle=True, kg=0, capacity_kg=sc.SCALE_LIMIT_KG),
        sc.STOCK: dict(order=sc.ORDER, batch=sc.BATCH, spec=sc.SPEC, bay=door.BAY, revision=1, booking_id="",
                       pickable=True, inventory_clear=True, maintenance_clear=True, stack_clear=True, cargo=cargo, picked=[]),
        sc.PEOPLE: dict(driver=sc.DRIVER, operator=sc.OPERATOR, signaler=sc.SIGNALER, worker=sc.TIE_WORKER,
                        driver_authorized=True, operator_ready=True, signaler_ready=True, worker_authorized=True, ppe=True, monitor=True),
        sc.LOADING: dict(worker_at="OUTSIDE", fenced=False, warning_ok=False, bay_clear=True, hoist_route_clear=True,
                          truck_at_shelter=False, companion_at_shelter=False, cab_clear=False, bed_clear=True, empty_bed=True, work_released=False),
        sc.CRANE: dict(tool_id=door.TOOL, place="BAY", cargo_id="", ready=True, stopped=True, grip_locked=False,
                        load_ok=False, raised=False, protection_ok=True, healthy=True, load_valid=True, released=True,
                        preload_allowed=True, preload_engaged=False, inhibited=False, load_kg=0, limit_kg=5_000, height_m=0, clearance_m=3.1),
        sc.DOOR_STATE: {**CLOSED, "available": True, "anti_pinch": True, "power_ok": True},
        sc.DOOR_AREA: dict(other_targets_clear=True, target_bay_available=True, spans_m=APPROACH),
        sc.TIE: dict(record_id="", person=sc.TIE_WORKER, spec="", secured=False, placement_ok=False, count=0, tools_out=0, tools_back=0),
        sc.SEAL: dict(record_id="", seal_id="", truck_id=sc.TRUCK, order=sc.ORDER, intact=False),
        sc.EXIT_LOG: dict(record_id="", truck_id=sc.TRUCK, order=sc.ORDER, seal_id="", site_exit_confirmed=False),
        sc.ENTRY_GATE: {**CLOSED_BARRIER, "under_bar_clear": True, "protection_ok": True},
        sc.EXIT_GATE: {**CLOSED_BARRIER, "under_bar_clear": True, "protection_ok": True},
        **{lift.signal: dict(batch=sc.BATCH, spec=sc.SPEC, tag=lift.tag, place="BAY", slot=door.BAY,
                             supported=True, stable=True) for lift in sc.LIFTS},
    }


class SteelRoadScenario(ContractScenario):
    def __init__(self, *, simulation=None):
        super().__init__(simulation or SteelRoadSimulation(), initial_frames(), sc.action_scope, "road")

    def operate_barrier(self, action):
        signal, opening = sc.GATE_ACTIONS[action]
        target = OPEN_BARRIER if opening else CLOSED_BARRIER
        self.perform(action, (signal, dict(open_limit=False, closed_limit=False, moving=True, held_open=False)), (signal, target))

    def move_into_leg(self, action):
        permit = self.begin(action)
        leg = sc.ROADS[action]
        middle = sc.GATE_SPANS[leg.gate][0] if leg.gate else leg.span[0] + 2
        self.report(sc.TRUCK_STATE, rear_m=middle - 4, front_m=middle + 4, speed_kmh=8, braked=False)
        return permit

    def drive(self, action):
        permit = self.move_into_leg(action)
        self.report(sc.TRUCK_STATE, **truck_position(sc.ROADS[action].target))
        return self.finish(permit)

    def enter_and_wait(self):
        self.operate_barrier("OPEN_ENTRY_GATE")
        self.drive("ENTER_TARE")
        self.operate_barrier("CLOSE_ENTRY_GATE")
        self.tick(5)
        self.perform("WEIGH_TARE", (sc.SCALE, dict(kind="TARE", ticket_id="sim-tare-001", stable=True, kg=TARE_KG)))
        self.drive("MOVE_TO_WAIT")

    def prepare_loading(self):
        self.perform("LOCK_OUTBOUND", (sc.STOCK, dict(booking_id=sc.BOOKING)))
        self.perform("SET_LOADING_PROTECTION", (sc.LOADING, dict(fenced=True, warning_ok=True)))
        self.perform("OPEN_DOOR", (sc.DOOR_STATE, dict(closed_limit=False, moving=True)), (sc.DOOR_STATE, OPEN))
        self.drive("USE_STEEL_LANE")
        self.drive("ENTER_LOADING_BAY")
        self.report(sc.TRUCK_STATE, driver_at_controls=False)
        self.report(sc.LOADING, truck_at_shelter=True, companion_at_shelter=True, cab_clear=True)
        secure = self.begin("SECURE_LOADING_TRUCK")
        self.tick(5)
        self.finish(secure)
        self.perform("BIND_PICK", (sc.STOCK, dict(picked=[lift.cargo for lift in sc.LIFTS])))

    def lift_and_preload(self, lift):
        self.perform(lift.action("GRIP"), (sc.CRANE, dict(cargo_id=lift.cargo, grip_locked=True, released=False)))
        preload = self.begin(lift.action("PRELOAD"))
        self.report(sc.CRANE, preload_engaged=True, load_kg=sc.BUNDLE_KG, load_ok=True)
        self.tick(3)
        self.finish(preload)
        self.perform(lift.action("RAISE"), (sc.CRANE, dict(preload_engaged=False, raised=True, height_m=1.2)),
                     (lift.signal, dict(place="AIR", slot="HOIST", supported=False, stable=False)),
                     (sc.DOOR_AREA, dict(spans_m=APPROACH)))

    def cross_loaded(self, lift):
        self.perform(lift.action("CROSS"), (sc.CRANE, dict(place="TRANSIT", stopped=False)),
                     (sc.DOOR_AREA, dict(spans_m=IN_DOOR)), (sc.DOOR_AREA, dict(spans_m=EXITED)),
                     (sc.CRANE, dict(place="TRUCK", stopped=True)))

    def place_load_and_return(self, lift):
        self.perform(lift.action("LOWER"), (lift.signal, dict(place="TRUCK", slot=lift.slot, supported=True, stable=True)),
                     (sc.CRANE, dict(raised=False, height_m=0, load_ok=False, load_kg=0)))
        self.report(sc.LOADING, empty_bed=False)
        self.perform(lift.action("RELEASE"), (sc.CRANE, dict(grip_locked=False, released=True)))
        self.perform(lift.action("RETREAT"), (sc.CRANE, dict(place="PARK_OUT", clearance_m=3.1)))
        self.perform(lift.action("RETURN"), (sc.CRANE, dict(place="TRANSIT", stopped=False)),
                     (sc.DOOR_AREA, dict(spans_m={**IN_DOOR, "load": EXITED["load"]})),
                     (sc.DOOR_AREA, dict(spans_m={**APPROACH, "load": EXITED["load"]})),
                     (sc.CRANE, dict(place="BAY", stopped=True, cargo_id="", inhibited=lift == sc.LIFTS[-1])))

    def load_steel(self):
        for lift in sc.LIFTS:
            self.lift_and_preload(lift)
            self.cross_loaded(lift)
            self.place_load_and_return(lift)
        self.tick(5)
        self.perform("CLOSE_DOOR", (sc.DOOR_STATE, dict(open_limit=False, moving=True, held_open=False)), (sc.DOOR_STATE, CLOSED))

    def tie_and_release_work(self):
        self.perform("ENTER_TIE", (sc.LOADING, dict(worker_at="BED")))
        self.perform("CHECK_AND_TIE", (sc.TIE, dict(record_id="sim-tie-001", spec=sc.SPEC, secured=True,
                                                   placement_ok=True, count=len(sc.LIFTS), tools_out=sc.TOOLS_ISSUED, tools_back=sc.TOOLS_ISSUED)))
        self.perform("EXIT_TIE", (sc.LOADING, dict(worker_at="OUTSIDE")))
        self.perform("RESET_LOADING", (sc.LOADING, dict(work_released=True, fenced=False, warning_ok=False)),
                     (sc.CRANE, dict(inhibited=False)))

    def seal_and_drive_to_scale(self):
        self.perform("VERIFY_SEAL", (sc.SEAL, dict(record_id="sim-seal-check-001", seal_id=sc.SEAL_ID, intact=True)))
        self.report(sc.LOADING, truck_at_shelter=False, cab_clear=False)
        self.report(sc.TRUCK_STATE, driver_at_controls=True)
        self.drive("MOVE_TO_GROSS")
        self.report(sc.SCALE, scale_id=sc.GROSS_SCALE_ID, kind="", ticket_id="", stable=False, kg=0)
        self.tick(5)

    def weigh_gross(self, *, overweight=False):
        weigh = self.begin("WEIGH_GROSS")
        kg = sc.GROSS_LIMIT_KG + 500 if overweight else TARE_KG + sc.BUNDLE_KG * len(sc.LIFTS)
        self.report(sc.SCALE, kind="GROSS", ticket_id="sim-gross-001", stable=True, kg=kg)
        if overweight:
            result = self.action_event(weigh, "step_completed")
            departure = self.apply("MOVE_TO_EXIT_QUEUE")
            if result["receipt_id"] or departure["permit_id"] or "GROSS_TICKET_VERIFIED" not in departure["blocking_reasons"]:
                raise AssertionError("Overweight truck received a gross ticket or departure permit")
        else:
            self.finish(weigh)

    def exit_site(self):
        self.drive("MOVE_TO_EXIT_QUEUE")
        self.operate_barrier("OPEN_EXIT_GATE")
        permit = self.move_into_leg("EXIT_SITE")
        self.report(sc.TRUCK_STATE, **truck_position("OUTSIDE"))
        self.report(sc.EXIT_LOG, record_id="sim-site-exit-001", seal_id=sc.SEAL_ID, site_exit_confirmed=True)
        self.finish(permit)
        self.operate_barrier("CLOSE_EXIT_GATE")

    def run(self, *, overweight=False):
        self.enter_and_wait()
        self.prepare_loading()
        self.load_steel()
        self.tie_and_release_work()
        self.seal_and_drive_to_scale()
        self.weigh_gross(overweight=overweight)
        if not overweight:
            self.exit_site()
        return {"scenario": "overweight" if overweight else "normal", **self.timeline()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=("normal", "overweight"), default="normal")
    parser.add_argument("--trace", type=Path, help="Write the full task timeline to JSON")
    args = parser.parse_args()
    result = SteelRoadScenario().run(overweight=args.scenario == "overweight")
    if args.trace:
        args.trace.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    keys = ("scenario", "verified_gate_receipts", "loaded_cargo_kg", "truck_footprint", "site_exit_verified")
    print(json.dumps({**{key: result[key] for key in keys}, "action_receipts": len(result["verified_actions"])}, indent=2))


if __name__ == "__main__":
    main()
