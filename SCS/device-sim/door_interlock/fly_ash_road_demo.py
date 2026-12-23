"""Run tanker shipment or hold it for a live weighing outage or reweigh discrepancy."""
import argparse
import json
from pathlib import Path
import sys

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import fly_ash_road_scene as sc
from door_interlock import steel_road_scene as road
from door_interlock.contract_scenario import ContractScenario
from door_interlock.fly_ash_road_sim import FlyAshRoadSimulation


class FlyAshRoadScenario(ContractScenario):
    def __init__(self, *, simulation=None):
        super().__init__(simulation or FlyAshRoadSimulation(), sc.initial_frames(), sc.action_scope, "tanker")

    def dependencies(self, action):
        return self.simulation.dependencies(action)

    def operate_barrier(self, action):
        signal, opening = sc.GATES[action]
        self.perform(action, (signal, dict(open_limit=False, closed_limit=False, moving=True, held_open=False)),
                     (signal, dict(open_limit=opening, closed_limit=not opening, moving=False, held_open=opening)))

    def move_into_leg(self, action):
        permit = self.begin(action)
        leg = sc.ROADS[action]
        marker = sc.GATE_SPANS[leg.gate][0] if leg.gate else sum(leg.span) / 2
        self.report(sc.TRUCK_STATE, rear_m=marker - 5, front_m=marker + 6, speed_kmh=8, braked=False)
        return permit

    def drive(self, action):
        permit = self.move_into_leg(action)
        self.report(sc.TRUCK_STATE, **sc.truck_pose(sc.ROADS[action].target))
        if action == "ENTER_TARE":
            self.report(sc.ENTRY, record_id="sim-ash-entry-001")
        if action == "EXIT_SITE":
            self.report(sc.EXIT, record_id="sim-ash-exit-001", seal_id=sc.SEAL_ID)
        self.finish(permit)

    def enter_and_weigh_tare(self):
        self.operate_barrier("OPEN_ENTRY_GATE")
        self.drive("ENTER_TARE")
        self.operate_barrier("CLOSE_ENTRY_GATE")
        self.tick(5)
        self.perform("WEIGH_TARE", (sc.SCALE, dict(kind="TARE", ticket_id=sc.TARE_TICKET_ID, kg=sc.TARE_KG, stable=True)))
        self.drive("MOVE_TO_WAIT")

    def lock_source(self):
        self.perform("LOCK_LOADING", (sc.STOCK, dict(lock_id=sc.BOOKING)))

    def position_truck(self):
        self.drive("USE_ASH_LANE")
        self.drive("ENTER_LOADING_BAY")
        self.report(sc.TRUCK_STATE, driver_at_controls=False)
        self.report(sc.PEOPLE, driver_at="SAFE")
        self.tick(5)
        self.perform("SECURE_TRUCK", (sc.TRUCK_STATE, {}), (sc.SPOUT, {}), (sc.PEOPLE, {}))

    def earth_truck(self):
        self.perform("ENTER_GROUND", (sc.PEOPLE, dict(worker_at="GROUND_POINT")))
        self.perform("CONNECT_GROUND", (sc.GROUND, dict(connected=True, detached=False, tested=True, resistance_ohm=1.2)))
        self.perform("EXIT_GROUND", (sc.PEOPLE, dict(worker_at="OUTSIDE")))

    def start_extraction(self):
        permit = self.begin("START_DUST")
        self.report(sc.DUST, running=True, pressure_diff_pa=850)
        self.tick(3)
        self.finish(permit)

    def position_spout(self):
        self.perform("LOWER_SPOUT", (sc.SPOUT, dict(upper_limit=False, moving=True, movement_inhibited=False)),
                     (sc.SPOUT, dict(lower_limit=True, moving=False, sealed=True, detached=False)))

    def calibrate_meter(self):
        self.report(sc.WEIGHT, tare_ticket_id=sc.TARE_TICKET_ID, tare_reference_kg=sc.TARE_KG, live_gross_kg=sc.TARE_KG,
                    meter_valid=True, zero_valid=True, stable=True)

    def verify_meter(self):
        self.calibrate_meter()
        permit = self.begin("VERIFY_METER")
        self.tick(5)
        self.finish(permit)

    def open_valve(self):
        self.perform("OPEN_VALVE", (sc.DISCHARGE, dict(closed_limit=False)), (sc.DISCHARGE, dict(open_limit=True)))

    def start_feeder(self):
        self.perform("START_FEED", (sc.DISCHARGE, dict(feeder_running=True, feeder_stopped=False, feeding=True, flow_kg_s=sc.FLOW_BOUND_KG_S)),
                     (sc.WEIGHT, dict(flow_kg_s=sc.FLOW_BOUND_KG_S, stable=False)))

    def prepare_meter_check(self):
        self.enter_and_weigh_tare()
        self.lock_source()
        self.position_truck()
        self.earth_truck()
        self.start_extraction()
        self.position_spout()

    def loading_ready(self):
        self.prepare_meter_check()
        self.verify_meter()
        self.open_valve()
        self.start_feeder()

    def flow(self, rate, milliseconds=200):
        self.simulation.advance(milliseconds)
        net = round(self.frames[sc.WEIGHT]["live_net_kg"] + rate * milliseconds / 1000, 3)
        self.report(sc.DISCHARGE, flow_kg_s=rate)
        self.report(sc.WEIGHT, live_net_kg=net, live_gross_kg=sc.TARE_KG + net, flow_kg_s=rate)
        self.heartbeat(skip=(sc.DISCHARGE, sc.WEIGHT))

    def fill_to_cutoff(self):
        for _ in range(150):
            rate = 580 if self.simulation.reduction_due else sc.FLOW_BOUND_KG_S
            self.flow(rate)
            if self.simulation.stop_reasons:
                if self.simulation.stop_reasons != ["PREDICTED_CUTOFF_REACHED"]:
                    raise AssertionError(self.simulation.stop_reasons)
                return
        raise AssertionError("Simulated loading failed to reach the predictive cutoff")

    def stop_loading(self, *, residual=False):
        self.perform("CONFIRM_FEED_STOP", (sc.DISCHARGE, dict(feeding=False)))
        if residual:
            # Transport lag leaves material downstream of the feed cutoff.
            for rate in (580, 580, 580, 580, 580, 580, 580, 570, 550, 540):
                self.flow(rate)
        self.perform("CONFIRM_VALVE_CLOSED", (sc.DISCHARGE, dict(open_limit=False, closed_limit=True)))
        self.perform("CONFIRM_FEEDER_STOPPED", (sc.DISCHARGE, dict(feeder_running=False, feeder_stopped=True, flow_kg_s=0)))
        if residual:
            self.report(sc.WEIGHT, flow_kg_s=0, stable=True)

    def raise_spout(self):
        self.perform("RAISE_SPOUT", (sc.SPOUT, dict(lower_limit=False, moving=True, sealed=False, detached=True)),
                     (sc.SPOUT, dict(upper_limit=True, moving=False, movement_inhibited=True)))

    def verify_drip_free(self):
        self.report(sc.DUST, running=False, pressure_diff_pa=0)
        self.report(sc.SPOUT, drip_detected=False)
        permit = self.begin("VERIFY_NO_DRIP")
        self.tick(10)
        self.finish(permit)

    def seal_and_disconnect(self):
        self.perform("ENTER_SEAL", (sc.PEOPLE, dict(worker_at="TANK_TOP")))
        self.perform("SEAL_LID", (sc.LOG, dict(record_id="sim-ash-lid-001", seal_id=sc.SEAL_ID, seal_intact=True, lid_closed=True, tools_out=2)))
        self.perform("DISCONNECT_GROUND", (sc.GROUND, dict(connected=False, detached=True, tested=False)))
        self.perform("EXIT_SEAL", (sc.PEOPLE, dict(worker_at="OUTSIDE")), (sc.LOG, dict(tools_back=2)))

    def start_reweigh(self):
        self.report(sc.PEOPLE, driver_at="CAB")
        self.report(sc.TRUCK_STATE, driver_at_controls=True, empty_verified=False)
        self.drive("MOVE_TO_GROSS")
        self.report(sc.SCALE, scale_id=road.GROSS_SCALE_ID, kind="", ticket_id="", stable=False)
        self.tick(5)
        return self.begin("WEIGH_GROSS")

    def run(self, scenario="normal"):
        self.loading_ready()
        if scenario == "weight_loss":
            for _ in range(5):
                self.flow(sc.FLOW_BOUND_KG_S)
            self.simulation.advance(1001)
            self.heartbeat(skip=(sc.WEIGHT,))
            self.stop_loading()
        else:
            self.fill_to_cutoff()
            self.stop_loading(residual=True)
            self.raise_spout()
            self.verify_drip_free()
            self.seal_and_disconnect()
            gross = self.start_reweigh()
            measured_kg = sc.TARE_KG + sc.TARGET_KG + (300 if scenario == "reweigh_mismatch" else 0)
            self.report(sc.SCALE, kind="GROSS", ticket_id="sim-ash-gross-001", kg=measured_kg, stable=True)
            if scenario == "reweigh_mismatch":
                if self.action_event(gross, "step_completed")["receipt_id"] or self.apply("MOVE_TO_EXIT_QUEUE")["permit_id"]:
                    raise AssertionError("Mismatched reweigh received a departure permit")
            else:
                self.finish(gross)
                self.drive("MOVE_TO_EXIT_QUEUE")
                self.operate_barrier("OPEN_EXIT_GATE")
                self.drive("EXIT_SITE")
                self.operate_barrier("CLOSE_EXIT_GATE")
        return {"scenario": scenario, **self.timeline()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=("normal", "weight_loss", "reweigh_mismatch"), default="normal")
    parser.add_argument("--trace", type=Path, help="Write full simulated safety evidence to JSON")
    args = parser.parse_args()
    result = FlyAshRoadScenario().run(args.scenario)
    if args.trace:
        args.trace.write_text(json.dumps(result, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    keys = ("scenario", "verified_gate_receipts", "loading_net_kg", "work_position_locked", "truck_footprint", "stop_reasons", "site_exit_verified")
    print(json.dumps({**{key: result[key] for key in keys}, "action_receipts": len(result["verified_actions"])}, indent=2))


if __name__ == "__main__":
    main()
