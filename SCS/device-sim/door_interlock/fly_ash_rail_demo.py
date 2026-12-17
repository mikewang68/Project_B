"""Run normal or high-level switch fly-ash rail unloading and export evidence."""
import argparse
import json
from pathlib import Path
import sys

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import fly_ash_rail_scene as sc
from door_interlock.contract_scenario import CLOSED, OPEN, ContractScenario
from door_interlock.fly_ash_rail_sim import FlyAshRailSimulation


class FlyAshRailScenario(ContractScenario):
    def __init__(self, *, simulation=None):
        sim = simulation or FlyAshRailSimulation()
        super().__init__(sim, sc.frames(), lambda action: sc.action_scope(action, sim.silo), "ash")

    def dependencies(self, action):
        return self.simulation.dependencies(action)

    def lock_silo(self):
        self.perform("LOCK_SILO", (sc.STOCK, dict(lock_id=f"sim-silo-lock-r{self.simulation.task_revision}")))

    def lift_box(self, prefix):
        receiving = prefix == "UNLOAD"
        target_crane = "RECEIVING" if receiving else "WAGON"
        target_cargo = "TIPPER" if receiving else "WAGON"
        if not receiving:
            self.perform("RETURN_APPROACH", (sc.CRANE, dict(place="RECEIVING", stopped=True, clearance_m=0)), (sc.CARGO, {}))
        self.perform(f"{prefix}_GRIP", (sc.TOOL, dict(box_id=sc.BOX, locks=[True] * 4, released=False)))
        preload = self.begin(f"{prefix}_PRELOAD")
        self.report(sc.CRANE, preload=True, load_kg=sc.BOX_TARE_KG + self.frames[sc.CARGO]["remaining_kg"])
        self.tick(3)
        self.finish(preload)
        self.perform(f"{prefix}_RAISE", (sc.CRANE, dict(preload=False, height_m=1.2)),
                     (sc.CARGO, dict(place="AIR", supported=False, stable=False)))
        self.perform(f"{prefix}_TRAVEL", (sc.CRANE, dict(place="TRANSIT", stopped=False)),
                     (sc.CRANE, dict(place=target_crane, stopped=True)))
        self.perform(f"{prefix}_LAND", (sc.CARGO, dict(place=target_cargo, supported=True, stable=True)),
                     (sc.CRANE, dict(height_m=0, load_kg=0)))
        self.perform(f"{prefix}_RELEASE", (sc.TOOL, dict(locks=[False] * 4, released=True)))
        park = self.begin(f"{prefix}_RETREAT")
        self.report(sc.CRANE, place="PARK", clearance_m=3.1)
        self.tick(5)
        self.finish(park)

    def unload_box(self):
        self.lock_silo()
        self.tick(10)
        self.perform("RAIL_READY", (sc.RAIL, {}))
        self.lift_box("UNLOAD")
        self.report(sc.AREA, receiving_clear=False)
        self.perform("SECURE_TRAVEL", (sc.TIP, dict(transport_fixed=True)))

    def operate_door(self, action):
        target = OPEN if action.startswith("OPEN_") else CLOSED
        self.perform(action, (sc.DOOR, dict(open_limit=False, closed_limit=False, moving=True, held_open=False)), (sc.DOOR, target))

    def enter_sweep(self, action):
        permit = self.begin(action)
        self.report(sc.TIP, place="TRANSIT", stopped=False, aligned=False)
        self.report(sc.ZONE, spans_m=sc.INSIDE_SWEEP)
        return permit

    def move_tipper(self, action):
        permit = self.enter_sweep(action)
        inbound = action == "MOVE_IN"
        self.report(sc.ZONE, spans_m=sc.ROOM_SIDE if inbound else sc.RECEIVING_SIDE)
        self.report(sc.TIP, place="ROOM" if inbound else "RECEIVING", stopped=True, aligned=True)
        self.finish(permit)

    def prepare_room(self):
        self.operate_door("OPEN_IN")
        self.move_tipper("MOVE_IN")
        self.report(sc.AREA, receiving_clear=True)
        self.tick(5)
        self.operate_door("CLOSE_IN")
        self.perform("LOCK_BOX", (sc.TIP, dict(lock_points=dict.fromkeys(sc.LOCK_POINTS, True), outlet_ready=True)))
        self.perform("BOND_GROUND", (sc.GROUND, dict(connected=True, tested=True, resistance_ohm=1.2)))

    def start_extraction(self):
        permit = self.begin("START_DUST")
        self.report(sc.DUST, running=True, airflow_m3_s=6.1, differential_kpa=0.8)
        self.tick(3)
        self.finish(permit)

    def prepare_path(self):
        silo = self.simulation.silo
        self.perform("SET_DISTRIBUTOR", (sc.PATH, dict(distributor_confirmed=False, distributor_stationary=False)),
                     (sc.PATH, dict(selected_silo=silo, distributor_stationary=True, distributor_confirmed=True)),
                     (sc.FLOW, dict(silo_id=silo, kg_s=0)))
        self.perform("START_SLIDE", (sc.PATH, dict(slide_running=True, air_kpa=32)))
        self.perform("START_ELEVATOR", (sc.PATH, dict(elevator_running=True)))
        self.perform("READY_HOPPER", (sc.PATH, dict(hopper_ready=True)))

    def tip(self):
        action = "TIP_FEED" if self.simulation.task_revision == 1 else "RESUME_FEED"
        self.perform(action, (sc.TIP, dict(phase="TIPPING", stopped=False, angle_deg=15)),
                     (sc.TIP, dict(phase="DISCHARGING", angle_deg=55, feed_enabled=True,
                                   hatch_closed=False, box_door_closed=False, outlet_closed=False)))

    def vibrate(self):
        self.perform("START_VIBRATION", (sc.TIP, dict(vibrating=True)))

    def flow_for(self, seconds, kg_s=200):
        silo_signal = sc.MEASUREMENTS[self.simulation.silo]
        for _ in range(seconds):
            box = self.frames[sc.CARGO]
            received = self.frames[silo_signal]["task_received_kg"]
            kg = min(kg_s, box["remaining_kg"])
            self.report(sc.FLOW, kg_s=kg)
            self.report(sc.CARGO, remaining_kg=box["remaining_kg"] - kg)
            self.report(silo_signal, task_received_kg=received + kg)
            self.tick()

    def stop_feed(self, action):
        self.perform(action, (sc.TIP, dict(stopped=True, feed_enabled=False, vibrating=False, phase="DRAINING")))

    def begin_drain(self, action):
        permit = self.begin(action)
        self.report(sc.PATH, hopper_ready=False)
        return permit

    def clear_path(self):
        signal = sc.MEASUREMENTS[self.simulation.silo]
        received = self.frames[signal]["task_received_kg"] + self.frames[sc.PATH]["retained_kg"]
        self.report(signal, task_received_kg=received)
        self.report(sc.PATH, retained_kg=0, elevator_running=False, slide_running=False, air_kpa=0)
        self.report(sc.FLOW, kg_s=0)

    def raise_level(self):
        self.report(sc.SILO_A, level_pct=90.2)

    def revise_silo(self):
        body = dict(task_revision=1, new_silo_id=sc.B, drain_receipt_id=self.receipts["DRAIN_OLD_PATH"])
        return self.exchange("POST", f"/tasks/{sc.TASK}/silo-switch", payload=body)

    def switch_silo(self):
        self.raise_level()
        self.stop_feed("STOP_FOR_SWITCH")
        drain = self.begin_drain("DRAIN_OLD_PATH")
        self.clear_path()
        self.tick(5)
        self.finish(drain)
        self.revise_silo()
        self.report(sc.STOCK, revision=2, silo_id=sc.B, path_id=f"path-{sc.B}", lock_id="", current_kg=1_860_000,
                    expected_kg=self.frames[sc.CARGO]["remaining_kg"])
        self.lock_silo()
        self.perform("RECHECK_SETUP", (sc.CARGO, {}), (sc.TIP, {}), (sc.GROUND, {}))
        self.start_extraction()
        self.prepare_path()
        self.tip()
        self.vibrate()

    def verify_empty(self):
        self.report(sc.FLOW, kg_s=0)
        self.tick(5)
        self.perform("VERIFY_EMPTY", (sc.LOG, dict(empty_record="sim-empty-001", empty_confirmed=True)), (sc.CARGO, {}))

    def return_tipper(self):
        self.stop_feed("STOP_FEED")
        drain = self.begin_drain("DRAIN_PATH")
        self.clear_path()
        self.tick(30)
        self.finish(drain)
        self.perform("UPRIGHT", (sc.TIP, dict(phase="UPRIGHT", angle_deg=0, spill_sealed=True, outlet_ready=False)))
        self.perform("UNLOCK_BOX", (sc.TIP, dict(lock_points=dict.fromkeys(sc.LOCK_POINTS, False))))
        self.perform("REMOVE_GROUND", (sc.GROUND, dict(connected=False, tested=False)))
        self.operate_door("OPEN_OUT")
        self.move_tipper("MOVE_OUT")
        self.tick(5)
        self.operate_door("CLOSE_OUT")
        self.report(sc.DUST, running=False, airflow_m3_s=0, differential_kpa=0)

    def clean_and_handover(self):
        self.perform("ISOLATE", (sc.TIP, dict(energy_isolated=True, zero_energy=True, movement_inhibited=True)))
        self.perform("ENTER_CLEAN", (sc.PEOPLE, dict(cleaner_at="INSIDE")))
        self.perform("CLEAN_BOX", (sc.LOG, dict(clean_record="sim-clean-001", cleaned=True, tools_out=2, tools_back=2)))
        self.perform("EXIT_CLEAN", (sc.PEOPLE, dict(cleaner_at="OUTSIDE")), (sc.LOG, {}))
        self.perform("VERIFY_HANDOVER", (sc.LOG, dict(handover_record="sim-box-check-001", handover_ok=True,
                                                       residue_clear=True, spillage_clear=True)))
        self.perform("CLOSE_HATCH", (sc.TIP, dict(hatch_closed=True, box_door_closed=True, outlet_closed=True)))
        self.perform("RELEASE_TO_CRANE", (sc.TIP, dict(transport_fixed=False, energy_isolated=False, zero_energy=False)))

    def inspect_wagon(self):
        self.perform("ENTER_WAGON_CHECK", (sc.PEOPLE, dict(inspector_at="WAGON")))
        self.perform("CHECK_WAGON", (sc.LOG, dict(wagon_record="sim-wagon-check-001", wagon_checked=True, returned_box_id=sc.BOX)))
        self.perform("EXIT_WAGON_CHECK", (sc.PEOPLE, dict(inspector_at="OUTSIDE")))

    def start_shunting(self):
        self.report(sc.RAIL, shunt_authority=True)
        permit = self.begin("SHUNT_TRAIN")
        self.report(sc.RAIL, speed_kmh=4, braked=False, protected=False)
        return permit

    def exit_rail(self):
        permit = self.start_shunting()
        self.report(sc.TRACK, occupied=False, tail_out=True)
        self.report(sc.RAIL, speed_kmh=0, braked=True)
        self.finish(permit)

    def run(self, *, switch=False):
        self.unload_box()
        self.prepare_room()
        self.start_extraction()
        self.prepare_path()
        self.tip()
        self.vibrate()
        if switch:
            self.flow_for(20)
            self.report(sc.CARGO, remaining_kg=self.frames[sc.CARGO]["remaining_kg"] - 200)
            self.report(sc.PATH, retained_kg=200)
            self.switch_silo()
            self.flow_for(40)
        else:
            self.flow_for(60)
        self.verify_empty()
        self.return_tipper()
        self.clean_and_handover()
        self.lift_box("RETURN")
        self.inspect_wagon()
        self.exit_rail()
        return {"scenario": "switch" if switch else "normal", **self.timeline()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=("normal", "switch"), default="normal")
    parser.add_argument("--trace", type=Path, help="Write full task evidence to JSON")
    args = parser.parse_args()
    run = FlyAshRailScenario().run(switch=args.scenario == "switch")
    if args.trace:
        args.trace.write_text(json.dumps(run, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    keys = ("scenario", "task_revision", "verified_gate_receipts", "received_kg", "train_exit_verified")
    print(json.dumps({**{key: run[key] for key in keys}, "action_receipts": len(run["verified_actions"])}, indent=2))


if __name__ == "__main__":
    main()
