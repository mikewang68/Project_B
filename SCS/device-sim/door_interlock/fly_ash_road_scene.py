"""Synthetic tanker, silo and route configuration for C-01 through C-13."""
from dataclasses import dataclass

from . import door_interlock_sim as door
from . import steel_road_scene as road
from .fly_ash_rail_scene import A as SILO

TASK = "sim-road-ash-01"
PROCESS_VERSION = "fly-ash-road-outbound-v1"
TRUCK, ORDER, BATCH = "sim-ash-tanker", "sim-ash-dispatch", "sim-ash-stock"
BAY, SPOUT_ID, VALVE, FEEDER, METER = "ASH_LOADING_BAY", "sim-ash-spout", "sim-ash-bottom-valve", "sim-ash-feeder", "sim-ash-load-meter"
DRIVER, GUIDE, WORKER = "sim-tanker-driver", "sim-tanker-guide", "sim-tanker-operator"
GROUND_TOOL, SEAL_ID, BOOKING = "sim-ground-clamp", "sim-ash-seal", "sim-ash-loading-lock"
BULK, CREW = "sim-bulk", "sim-tanker-crew"
LENGTH_M, GROSS_LIMIT_KG, TANK_LIMIT_KG = 11, 30_000, 18_000
TARGET_KG, FLOW_BOUND_KG_S, STOP_LAG_S = 12_000, 600, 2
TARE_KG, TARE_TICKET_ID = 12_500, "sim-ash-tare-001"
TRUCK_STATE, TRAFFIC, SCALE = "vehicle.position", "traffic.state", "scale.ticket"
ENTRY, EXIT = "dispatch.passage.entry", "dispatch.passage.exit"
STOCK, SILO_STATE, PATH = "wms.bulk_inventory", "silo.measurement", "bulk.path_state"
PEOPLE, AREA, SPOUT, DISCHARGE, GROUND, DUST, WEIGHT, LOG = (
    "person.position", "work_area.protection", "loader.spout_state", "loader.discharge_state", "ground.state",
    "dust.state", "loader.weight", "ops.checklist",
)
ENTRY_GATE, EXIT_GATE = road.ENTRY_GATE, road.EXIT_GATE
GATES = road.GATE_ACTIONS
GATE_SPANS = road.GATE_SPANS
NODES = {name: road.NODES[name] for name in ("ENTRY_QUEUE", "TARE_SCALE", "WAIT", "GROSS_SCALE", "EXIT_QUEUE", "OUTSIDE")}
NODES.update({"ASH_LANE": (117, 140), BAY: (163, 189)})


@dataclass(frozen=True)
class AshLeg(road.RoadLeg):
    @property
    def span(self):
        return NODES[self.origin][1], NODES[self.target][0]


ROADS = {name: road.ROADS[name] for name in ("ENTER_TARE", "MOVE_TO_WAIT", "MOVE_TO_EXIT_QUEUE", "EXIT_SITE")}
ROADS.update({"USE_ASH_LANE": AshLeg("ash-truck-lane", "WAIT", "ASH_LANE", crossing=True),
              "ENTER_LOADING_BAY": AshLeg("ash-bay-approach", "ASH_LANE", BAY),
              "MOVE_TO_GROSS": AshLeg("loading-to-gross", BAY, "GROSS_SCALE", crossing=True)})
SIGNALS = {
    TRUCK_STATE: (road.ROAD_CONTROL, TRUCK, 2000), TRAFFIC: (door.AREA_SENSOR, "sim-gatehouse-roads", 2000),
    SCALE: (road.WEIGHBRIDGE, "sim-gatehouse-scales", 3000), ENTRY: (road.ROAD_CONTROL, TRUCK, 3000), EXIT: (road.ROAD_CONTROL, TRUCK, 3000),
    ENTRY_GATE: (door.FACILITY, ENTRY_GATE, 3000), EXIT_GATE: (door.FACILITY, EXIT_GATE, 3000),
    STOCK: (road.WMS, BATCH, 5000), SILO_STATE: (BULK, SILO, 5000), PATH: (BULK, SILO, 3000),
    PEOPLE: (door.AREA_SENSOR, BAY, 2000), AREA: (door.AREA_SENSOR, BAY, 2000), SPOUT: (BULK, SPOUT_ID, 3000),
    DISCHARGE: (BULK, FEEDER, 2000), GROUND: (BULK, GROUND_TOOL, 3000), DUST: (BULK, BAY, 3000),
    WEIGHT: ("sim-loader-meter", METER, 1000), LOG: (CREW, TRUCK, 5000),
}


def truck_pose(node):
    rear = NODES[node][0] + 2
    return dict(rear_m=rear, front_m=rear + LENGTH_M, speed_kmh=0.0, braked=True)


def initial_frames():
    closed = dict(open_limit=False, closed_limit=True, moving=False, held_open=False, protection_ok=True, under_bar_clear=True)
    return {
        TRUCK_STATE: dict(truck_id=TRUCK, order=ORDER, model="TANKER", roadworthy=True, driver_at_controls=True,
                          gross_limit_kg=GROSS_LIMIT_KG, empty_verified=True, **truck_pose("ENTRY_QUEUE")),
        TRAFFIC: dict(crossing_clear=True, roads_clear={leg.resource: True for leg in ROADS.values()},
                      nodes_clear=dict.fromkeys(NODES, True)),
        SCALE: dict(scale_id=road.TARE_SCALE_ID, truck_id=TRUCK, kind="", ticket_id="", calibrated=True,
                    stable=False, single_vehicle=True, kg=0.0, capacity_kg=road.SCALE_LIMIT_KG),
        ENTRY: dict(record_id="", truck_id=TRUCK, order=ORDER, gate_id=ENTRY_GATE, task_id=TASK, revision=1),
        EXIT: dict(record_id="", truck_id=TRUCK, order=ORDER, gate_id=EXIT_GATE, task_id=TASK, revision=1, seal_id=""),
        ENTRY_GATE: dict(closed), EXIT_GATE: dict(closed),
        STOCK: dict(truck_id=TRUCK, order=ORDER, batch_id=BATCH, silo_id=SILO, bay_id=BAY, revision=1,
                    material="FLY_ASH", lock_id="", available_kg=200_000.0, planned_kg=TARGET_KG),
        SILO_STATE: dict(silo_id=SILO, material="FLY_ASH", available=True, pressure_kpa=0.0, withdrawable_kg=200_000.0),
        PATH: dict(silo_id=SILO, shared_silo_clear=True, shared_path_clear=True, health_ok=True, maintenance=False),
        PEOPLE: dict(driver_id=DRIVER, guide_id=GUIDE, worker_id=WORKER, driver_authorized=True, worker_authorized=True,
                     ppe=True, monitored=True, fall_protection=True, driver_at="CAB", guide_at="SAFE", worker_at="OUTSIDE", others_clear=True),
        AREA: dict(bay_id=BAY, fenced=True, warning=True, route_clear=True, pinch_clear=True, road_people_clear=True),
        SPOUT: dict(spout_id=SPOUT_ID, bay_id=BAY, vehicle_id=TRUCK, upper_limit=True, lower_limit=False, moving=False,
                    sealed=False, aligned=True, alignment_error_m=0.03, drip_detected=False, detached=True,
                    anti_pinch_ok=True, movement_inhibited=True),
        DISCHARGE: dict(silo_id=SILO, valve_id=VALVE, feeder_id=FEEDER, open_limit=False, closed_limit=True,
                        feeder_running=False, feeder_stopped=True, feeding=False, blocked=False, leak_detected=False, flow_kg_s=0.0),
        GROUND: dict(vehicle_id=TRUCK, clamp_id=GROUND_TOOL, connected=False, tested=False, detached=True, resistance_ohm=0.0),
        DUST: dict(bay_id=BAY, running=False, fault=False, maintenance=False, effective_measurement_valid=True, pressure_diff_pa=0.0),
        WEIGHT: dict(vehicle_id=TRUCK, bay_id=BAY, scale_id=METER, tare_ticket_id="", tare_reference_kg=0.0, live_gross_kg=0.0,
                     live_net_kg=0.0, flow_kg_s=0.0, capacity_kg=road.SCALE_LIMIT_KG, meter_valid=False, zero_valid=False, stable=False),
        LOG: dict(truck_id=TRUCK, order=ORDER, worker_id=WORKER, record_id="", seal_id="", seal_intact=False, lid_closed=False,
                  tools_out=0, tools_back=0),
    }


ACTIONS = {}


def action(name, step, executor, *predecessors):
    ACTIONS[name] = road.action(step, name, executor, *predecessors)


action("OPEN_ENTRY_GATE", "C-01", door.FACILITY)
action("ENTER_TARE", "C-01", road.ROAD_CONTROL, "OPEN_ENTRY_GATE")
action("CLOSE_ENTRY_GATE", "C-01", door.FACILITY, "ENTER_TARE")
action("WEIGH_TARE", "C-01", road.WEIGHBRIDGE, "ENTER_TARE")
action("MOVE_TO_WAIT", "C-01", road.ROAD_CONTROL, "WEIGH_TARE", "CLOSE_ENTRY_GATE")
action("LOCK_LOADING", "C-02", road.WMS, "MOVE_TO_WAIT")
action("USE_ASH_LANE", "C-03", road.ROAD_CONTROL, "LOCK_LOADING")
action("ENTER_LOADING_BAY", "C-03", road.ROAD_CONTROL, "USE_ASH_LANE")
action("SECURE_TRUCK", "C-03", road.ROAD_CONTROL, "ENTER_LOADING_BAY")
action("ENTER_GROUND", "C-04", CREW, "SECURE_TRUCK")
action("CONNECT_GROUND", "C-04", CREW, "ENTER_GROUND")
action("EXIT_GROUND", "C-04", CREW, "CONNECT_GROUND")
action("START_DUST", "C-05", BULK, "EXIT_GROUND")
action("LOWER_SPOUT", "C-06", BULK, "START_DUST")
action("VERIFY_METER", "C-07", BULK, "LOWER_SPOUT")
action("OPEN_VALVE", "C-08", BULK, "VERIFY_METER")
action("START_FEED", "C-09", BULK, "OPEN_VALVE")
action("CONFIRM_FEED_STOP", "C-10", BULK, "START_FEED")
action("CONFIRM_VALVE_CLOSED", "C-10", BULK, "CONFIRM_FEED_STOP")
action("CONFIRM_FEEDER_STOPPED", "C-10", BULK, "CONFIRM_VALVE_CLOSED")
action("RAISE_SPOUT", "C-11", BULK, "CONFIRM_FEEDER_STOPPED")
action("VERIFY_NO_DRIP", "C-11", BULK, "RAISE_SPOUT")
action("ENTER_SEAL", "C-12", CREW, "VERIFY_NO_DRIP")
action("SEAL_LID", "C-12", CREW, "ENTER_SEAL")
action("DISCONNECT_GROUND", "C-12", CREW, "SEAL_LID")
action("EXIT_SEAL", "C-12", CREW, "DISCONNECT_GROUND")
action("MOVE_TO_GROSS", "C-13", road.ROAD_CONTROL, "EXIT_SEAL")
action("WEIGH_GROSS", "C-13", road.WEIGHBRIDGE, "MOVE_TO_GROSS")
action("MOVE_TO_EXIT_QUEUE", "C-13", road.ROAD_CONTROL, "WEIGH_GROSS")
action("OPEN_EXIT_GATE", "C-13", door.FACILITY, "MOVE_TO_EXIT_QUEUE")
action("EXIT_SITE", "C-13", road.ROAD_CONTROL, "OPEN_EXIT_GATE", "WEIGH_GROSS")
action("CLOSE_EXIT_GATE", "C-13", door.FACILITY, "EXIT_SITE")

GATE_RECEIPTS = dict(zip((f"C-{n:02}" for n in range(1, 14)), (
    "MOVE_TO_WAIT", "LOCK_LOADING", "SECURE_TRUCK", "EXIT_GROUND", "START_DUST", "LOWER_SPOUT", "VERIFY_METER", "OPEN_VALVE",
    "START_FEED", "CONFIRM_FEEDER_STOPPED", "VERIFY_NO_DRIP", "EXIT_SEAL", "EXIT_SITE",
)))
STOP_ACTIONS = {"CONFIRM_FEED_STOP", "CONFIRM_VALVE_CLOSED", "CONFIRM_FEEDER_STOPPED"}


def action_scope(name):
    owner = ACTIONS[name].executor
    devices = {BULK: [SPOUT_ID, VALVE, FEEDER, METER], CREW: [SPOUT_ID, GROUND_TOOL], road.WMS: [SILO]}
    source = target = BAY
    routes, roles = [SILO, BAY], []
    if name in ROADS or name in GATES:
        leg = ROADS[name] if name in ROADS else ROADS["ENTER_TARE" if GATES[name][0] == ENTRY_GATE else "EXIT_SITE"]
        source, target = leg.origin, leg.target
        routes = [leg.resource] + ([leg.gate] if leg.gate else [])
        if name in ROADS:
            roles = [(DRIVER, "TANKER_DRIVER")]
        else:
            devices[owner] = [leg.gate]
    if name in {"WEIGH_TARE", "WEIGH_GROSS"}:
        source = target = "TARE_SCALE" if name == "WEIGH_TARE" else "GROSS_SCALE"
        devices[owner] = [road.TARE_SCALE_ID if name == "WEIGH_TARE" else road.GROSS_SCALE_ID]
        routes = [source]
    if owner == CREW:
        roles = [(WORKER, "LOADING_OPERATOR")]
    return dict(device_ids=devices.get(owner, []), tool_ids=[GROUND_TOOL] if "GROUND" in name else [],
                source_zone_id=source, target_zone_id=target, route_or_door_ids=routes, vehicle_or_material_ids=[TRUCK, ORDER, BATCH],
                personnel_and_roles=[dict(person_id=person, role=role) for person, role in roles])
