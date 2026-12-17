"""One powder-ash container and two receiving silos in an offline scene."""
from . import door_interlock_sim as door
from .contract_scenario import CLOSED

TASK = "sim-rail-ash-01"
PROCESS_VERSION = "fly-ash-rail-intake-v1"
TRAIN, WAGON, BOX, BATCH = "sim-ash-train", "sim-ash-wagon", "sim-ash-box", "sim-ash-batch"
GANTRY, SPREADER, TIPPER = "sim-ash-gantry", "sim-ash-spreader", "sim-ash-tipper"
ROOM_DOOR, DOOR_ZONE = "sim-ash-room-door", "sim-ash-door-sweep"
A, B = "sim-ash-silo-a", "sim-ash-silo-b"
CLEANER, INSPECTOR = "sim-cleaner", "sim-rail-inspector"
CAPACITY_KG = 3_000_000
PAYLOAD_KG = 12_000
BOX_TARE_KG = 2_500
EXPECTED_FLOW_KG_S = 250
LOCK_POINTS = ("front_left", "front_right", "rear_left", "rear_right")

WMS, RAIL_CTRL, BULK, GANTRY_CTRL, CREW = "sim-wms", "sim-rail", "sim-bulk", "sim-gantry", "sim-crew"
RAIL, TRACK, CRANE, TOOL, CARGO = "rail.operating_state", "rail.occupancy", "crane.state", "tool.state", "cargo.observation"
TIP, GROUND, DUST, PATH, FLOW = "tipper.state", "ground.state", "dust.state", "bulk.path_state", "bulk.flow"
STOCK, SILO_A, SILO_B = "wms.bulk_inventory", "silo.measurement.a", "silo.measurement.b"
AREA, PEOPLE, HEALTH, LOG = "work_area.protection", "person.position", "health.restriction", "ops.checklist"
DOOR, ZONE = "door.state", "zone.occupancy"
MEASUREMENTS = {A: SILO_A, B: SILO_B}
DOOR_PARTS = ("tipper", "container", "attachments")
RECEIVING_SIDE = {part: [-8.0, -2.0] for part in DOOR_PARTS}
INSIDE_SWEEP = {part: [-3.0, 3.0] for part in DOOR_PARTS}
ROOM_SIDE = {part: [2.0, 8.0] for part in DOOR_PARTS}

SIGNALS = {
    RAIL: (RAIL_CTRL, TRAIN, 3000), TRACK: (door.AREA_SENSOR, "sim-ash-track", 2000),
    CRANE: (GANTRY_CTRL, GANTRY, 3000), TOOL: (GANTRY_CTRL, SPREADER, 3000),
    CARGO: (door.AREA_SENSOR, BOX, 2000), TIP: (BULK, TIPPER, 3000),
    GROUND: (BULK, TIPPER, 3000), DUST: (BULK, "sim-ash-extractor", 3000),
    PATH: (BULK, "sim-ash-path", 3000), FLOW: (BULK, "sim-ash-flowmeter", 2000),
    STOCK: (WMS, BATCH, 5000), SILO_A: (BULK, A, 5000), SILO_B: (BULK, B, 5000),
    AREA: (door.AREA_SENSOR, "sim-ash-yard", 2000), PEOPLE: (door.AREA_SENSOR, "sim-ash-personnel", 2000),
    HEALTH: ("sim-health", "sim-ash-assets", 5000), LOG: (CREW, BOX, 5000),
    DOOR: (door.FACILITY, ROOM_DOOR, 3000), ZONE: (door.AREA_SENSOR, DOOR_ZONE, 2000),
}


def frames():
    return {
        RAIL: dict(train_id=TRAIN, wagon_id=WAGON, speed_kmh=0.0, braked=True, protected=True, shunt_authority=False),
        TRACK: dict(train_id=TRAIN, occupied=True, tail_out=False, route_clear=True, crossing_clear=True, encroachment_clear=True),
        CRANE: dict(ready=True, stopped=True, protection=True, place="WAGON", load_kg=0.0, limit_kg=32_000.0,
                    height_m=0.0, clearance_m=0.0, preload=False),
        TOOL: dict(tool_id=SPREADER, compatible=True, box_id="", locks=[False] * 4, released=True),
        CARGO: dict(box_id=BOX, batch_id=BATCH, wagon_id=WAGON, place="WAGON", supported=True, stable=True, remaining_kg=PAYLOAD_KG),
        TIP: dict(tipper_id=TIPPER, place="RECEIVING", stopped=True, aligned=True, support=True, ready=True, protection=True,
                  transport_fixed=False, spill_sealed=True, angle_deg=0.0, phase="UPRIGHT", lock_points=dict.fromkeys(LOCK_POINTS, False),
                  outlet_ready=False, hatch_closed=True, box_door_closed=True, outlet_closed=True, vibrating=False,
                  feed_enabled=False, energy_isolated=False, zero_energy=False, movement_inhibited=False),
        GROUND: dict(connected=False, tested=False, resistance_ohm=0.0),
        DUST: dict(running=False, fault=False, airflow_m3_s=0.0, differential_kpa=0.0),
        PATH: dict(selected_silo="", distributor_stationary=True, distributor_confirmed=False, slide_running=False,
                   air_kpa=0.0, elevator_running=False, hopper_ready=False, blocked=False, retained_kg=0.0),
        FLOW: dict(silo_id="", kg_s=0.0, meter_ok=True),
        STOCK: dict(revision=1, train_id=TRAIN, wagon_id=WAGON, box_id=BOX, batch_id=BATCH, material="FLY_ASH", silo_id=A,
                    path_id=f"path-{A}", lock_id="", current_kg=2_400_000.0, in_flight_kg=0.0, expected_kg=PAYLOAD_KG,
                    switch_requested=False),
        SILO_A: dict(silo_id=A, level_pct=80.0, pressure_kpa=0.0, available=True, task_received_kg=0.0),
        SILO_B: dict(silo_id=B, level_pct=62.0, pressure_kpa=0.0, available=True, task_received_kg=0.0),
        AREA: dict(rail_clear=True, lift_route_clear=True, receiving_clear=True, travel_clear=True, room_clear=True,
                   rotation_clear=True, fenced=True, ventilation_ok=True, dust_safe=True),
        PEOPLE: dict(cleaner_id=CLEANER, inspector_id=INSPECTOR, cleaner_at="OUTSIDE", inspector_at="OUTSIDE",
                     others_clear=True, operator_authorized=True, cleaner_authorized=True, inspector_authorized=True, ppe=True, monitor=True),
        HEALTH: dict(gantry_clear=True, tipper_clear=True, path_a_clear=True, path_b_clear=True),
        LOG: dict(box_id=BOX, wagon_id=WAGON, empty_record="", empty_confirmed=False, clean_record="", cleaned=False,
                  tools_out=0, tools_back=0, handover_record="", handover_ok=False, residue_clear=False,
                  spillage_clear=False, wagon_record="", wagon_checked=False, returned_box_id=""),
        DOOR: {**CLOSED, "available": True, "anti_pinch": True, "power_ok": True},
        ZONE: dict(other_targets_clear=True, target_bay_available=True, spans_m=RECEIVING_SIDE),
    }


# A switch repeats B-01 and B-06～B-09 under a new task revision.
ACTIONS = {}


def action(name, gate, owner, *predecessors):
    ACTIONS[name] = door.Action(gate, f"{gate}-{name.lower().replace('_', '-')}", owner, predecessors)


def lifts(prefix, gate, predecessor):
    for movement in ("GRIP", "PRELOAD", "RAISE", "TRAVEL", "LAND", "RELEASE", "RETREAT"):
        name = f"{prefix}_{movement}"
        action(name, gate, GANTRY_CTRL, predecessor)
        predecessor = name


action("LOCK_SILO", "B-01", WMS)
action("RAIL_READY", "B-02", RAIL_CTRL, "LOCK_SILO")
lifts("UNLOAD", "B-03", "RAIL_READY")
action("SECURE_TRAVEL", "B-04", BULK, "UNLOAD_RETREAT")
action("OPEN_IN", "B-04", door.FACILITY, "SECURE_TRAVEL")
action("MOVE_IN", "B-04", BULK, "OPEN_IN")
action("CLOSE_IN", "B-05", door.FACILITY, "MOVE_IN")
action("LOCK_BOX", "B-05", BULK, "CLOSE_IN")
action("BOND_GROUND", "B-05", BULK, "LOCK_BOX")
action("RECHECK_SETUP", "B-10", BULK, "LOCK_SILO")
action("START_DUST", "B-06", BULK, "BOND_GROUND")
action("SET_DISTRIBUTOR", "B-07", BULK, "START_DUST")
action("START_SLIDE", "B-07", BULK, "SET_DISTRIBUTOR")
action("START_ELEVATOR", "B-07", BULK, "START_SLIDE")
action("READY_HOPPER", "B-07", BULK, "START_ELEVATOR")
action("TIP_FEED", "B-08", BULK, "READY_HOPPER")
action("RESUME_FEED", "B-10", BULK, "READY_HOPPER")
action("START_VIBRATION", "B-09", BULK, "TIP_FEED")
action("VERIFY_EMPTY", "B-09", CREW, "START_VIBRATION")
action("STOP_FOR_SWITCH", "B-10", BULK, "TIP_FEED")
action("DRAIN_OLD_PATH", "B-10", BULK, "STOP_FOR_SWITCH")
action("STOP_FEED", "B-11", BULK, "VERIFY_EMPTY")
action("CONFIRM_TRIP_STOP", "B-08", BULK, "TIP_FEED")
action("DRAIN_PATH", "B-11", BULK, "STOP_FEED")
action("UPRIGHT", "B-11", BULK, "DRAIN_PATH")
action("UNLOCK_BOX", "B-11", BULK, "UPRIGHT")
action("REMOVE_GROUND", "B-11", BULK, "UNLOCK_BOX")
action("OPEN_OUT", "B-11", door.FACILITY, "REMOVE_GROUND")
action("MOVE_OUT", "B-11", BULK, "OPEN_OUT")
action("CLOSE_OUT", "B-11", door.FACILITY, "MOVE_OUT")
action("ISOLATE", "B-12", BULK, "CLOSE_OUT")
action("ENTER_CLEAN", "B-12", CREW, "ISOLATE")
action("CLEAN_BOX", "B-12", CREW, "ENTER_CLEAN")
action("EXIT_CLEAN", "B-12", CREW, "CLEAN_BOX")
action("VERIFY_HANDOVER", "B-13", CREW, "EXIT_CLEAN")
action("ENTER_REWORK", "B-13", CREW, "VERIFY_HANDOVER")
action("CLEAN_REWORK", "B-13", CREW, "ENTER_REWORK")
action("EXIT_REWORK", "B-13", CREW, "CLEAN_REWORK")
action("REVERIFY_HANDOVER", "B-13", CREW, "EXIT_REWORK")
action("CLOSE_HATCH", "B-13", BULK, "VERIFY_HANDOVER")
action("RELEASE_TO_CRANE", "B-14", BULK, "CLOSE_HATCH")
action("RETURN_APPROACH", "B-14", GANTRY_CTRL, "RELEASE_TO_CRANE")
lifts("RETURN", "B-14", "RETURN_APPROACH")
action("ENTER_WAGON_CHECK", "B-15", CREW, "RETURN_RETREAT")
action("CHECK_WAGON", "B-15", CREW, "ENTER_WAGON_CHECK")
action("EXIT_WAGON_CHECK", "B-15", CREW, "CHECK_WAGON")
action("SHUNT_TRAIN", "B-15", RAIL_CTRL, "EXIT_WAGON_CHECK")

ENTRY_CLEANING = {"ENTER_CLEAN", "ENTER_REWORK"}
CLEANING = {"CLEAN_BOX", "CLEAN_REWORK"}
EXIT_CLEANING = {"EXIT_CLEAN", "EXIT_REWORK"}
HANDOVER_CHECKS = {"VERIFY_HANDOVER", "REVERIFY_HANDOVER"}
DOOR_OPERATIONS = {"OPEN_IN": "OPEN_DOOR", "OPEN_OUT": "OPEN_DOOR", "CLOSE_IN": "CLOSE_DOOR", "CLOSE_OUT": "CLOSE_DOOR",
                   "MOVE_IN": "CROSS_DOOR", "MOVE_OUT": "CROSS_DOOR"}
FEED_STARTS = {"TIP_FEED", "RESUME_FEED"}
STOP_ACTIONS = {"STOP_FOR_SWITCH", "STOP_FEED", "CONFIRM_TRIP_STOP"}
ROUTE_ACTIONS = {"LOCK_SILO", "RECHECK_SETUP", "START_DUST", "SET_DISTRIBUTOR", "START_SLIDE", "START_ELEVATOR", "READY_HOPPER",
                 *FEED_STARTS, *STOP_ACTIONS, "START_VIBRATION", "VERIFY_EMPTY", "DRAIN_OLD_PATH", "DRAIN_PATH"}
GATE_ACTIONS = {"B-01": "LOCK_SILO", "B-02": "RAIL_READY", "B-03": "UNLOAD_RETREAT", "B-04": "MOVE_IN", "B-05": "BOND_GROUND",
                "B-06": "START_DUST", "B-07": "READY_HOPPER", "B-08": "TIP_FEED", "B-09": "VERIFY_EMPTY", "B-10": "RESUME_FEED",
                "B-11": "CLOSE_OUT", "B-12": "EXIT_CLEAN", "B-13": "CLOSE_HATCH", "B-14": "RETURN_RETREAT", "B-15": "SHUNT_TRAIN"}


def action_scope(name, silo=A):
    executor = ACTIONS[name].executor
    devices = {GANTRY_CTRL: GANTRY, BULK: TIPPER, door.FACILITY: ROOM_DOOR, RAIL_CTRL: TRAIN}
    scope = {"device_ids": [devices[executor]] if executor in devices else [],
             "tool_ids": [SPREADER] if executor == GANTRY_CTRL else [],
             "vehicle_or_material_ids": [TRAIN, WAGON, BOX, BATCH],
             "route_or_door_ids": [ROOM_DOOR] if name in DOOR_OPERATIONS else []}
    if name in ROUTE_ACTIONS:
        scope["route_or_door_ids"] = [f"path-{silo}", silo]
    return scope
