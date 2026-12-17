"""Shared resource identifiers for the four offline process scenes."""
from . import door_interlock_sim as door
from . import fly_ash_rail_scene as ash_rail
from . import fly_ash_road_scene as ash_road
from . import steel_rail_sim as steel_rail
from . import steel_road_scene as steel_road

CROSSING = "shared-crossing"
GANTRY_ENVELOPE = "shared-rail-gantry-envelope"
BULK_HEADER = "shared-bulk-header"
TIPPER_AREA = "bulk-rail-tipper-area"
STEEL_ZONE = frozenset({door.BAY, door.DOOR, door.CRANE, door.TRANSFER})
ROAD_COMMON = frozenset({steel_road.ENTRY_GATE, steel_road.EXIT_GATE, "TARE_SCALE", "GROSS_SCALE",
                         "entry-to-tare", "tare-to-wait", "loading-to-gross", "gross-to-exit", "gatehouse-exit"})
DRY_DRAIN = {"DRAIN_OLD_PATH", "DRAIN_PATH"}
ASH_RAIL_STOP = ash_rail.STOP_ACTIONS
SAFE_STOP_ACTIONS = {"B": ASH_RAIL_STOP, "C": ash_road.STOP_ACTIONS}

# Physical domains and feedback required before re-enabling a tripped supply.
SUPPLIES = {
    "steel_power": frozenset({door.CRANE, door.DOOR, steel_rail.GANTRY}),
    "bulk_power": frozenset({ash_rail.TIPPER, ash_road.SPOUT_ID, ash_road.FEEDER}),
    "bulk_air": frozenset({ash_rail.TIPPER, ash_road.VALVE}),
    "traffic_power": frozenset({steel_road.ENTRY_GATE, steel_road.EXIT_GATE}),
}
VISITS = {
    "inventory": (STEEL_ZONE, "sim-site-inventory"),
    "inspection": (STEEL_ZONE, "sim-site-inspector"),
    "maintenance": (frozenset({TIPPER_AREA, GANTRY_ENVELOPE, BULK_HEADER}), "sim-site-maintainer"),
    "mobile": (frozenset({CROSSING}), "sim-mobile-crane-operator"),
}
OBSERVERS = {"utilities": "sim-site-power", "recovery": "sim-site-protection", "quarantine": "sim-site-wms",
             "inventory": "sim-site-sensor", "inspection": "sim-site-sensor", "maintenance": "sim-site-sensor", "mobile": "sim-site-sensor"}


def material_resources(silo, separate_paths):
    resources = {silo}
    if not separate_paths or silo == ash_rail.A:
        resources.add(BULK_HEADER)
    else:
        resources.add(f"rail-path-{silo}")
    return resources


def road_resources(action, scene):
    resources = set()
    if action in scene.ROADS:
        leg = scene.ROADS[action]
        resources.update({leg.resource, leg.origin, leg.target, leg.gate} & ROAD_COMMON)
        if leg.crossing:
            resources.add(CROSSING)
    if action in steel_road.GATE_ACTIONS:
        resources.add(steel_road.GATE_ACTIONS[action][0])
    if action in {"WEIGH_TARE", "WEIGH_GROSS"}:
        resources.add("TARE_SCALE" if action == "WEIGH_TARE" else "GROSS_SCALE")
    return resources


def resource_requirements(chain, action, silo, separate_paths):
    shared, supply = set(), set()
    if chain == "G":
        if action in steel_rail.GANTRY_ACTIONS or action == "CONFIRM_RAIL_READY":
            shared.update({GANTRY_ENVELOPE, door.TRANSFER})
            supply.add("steel_power")
        if action in steel_rail.BRIDGE_ACTIONS | steel_rail.BAY_VISIT | steel_rail.POSTINGS.keys() | {"LOCK_INTAKE", "OPEN_DOOR", "CLOSE_DOOR"}:
            shared.update(STEEL_ZONE)
            if action not in steel_rail.BAY_VISIT | steel_rail.POSTINGS.keys() | {"LOCK_INTAKE"}:
                supply.add("steel_power")
    if chain == "T":
        shared.update(road_resources(action, steel_road))
        if action in {"LOCK_OUTBOUND", "SET_LOADING_PROTECTION", "OPEN_DOOR", "CLOSE_DOOR", "USE_STEEL_LANE", "ENTER_LOADING_BAY",
                      "SECURE_LOADING_TRUCK", "BIND_PICK", "RESET_LOADING"} | steel_road.TIE_ACTIONS | steel_road.LIFT_ACTIONS.keys():
            shared.update(STEEL_ZONE)
            if action in steel_road.LIFT_ACTIONS or action in {"OPEN_DOOR", "CLOSE_DOOR", "USE_STEEL_LANE", "ENTER_LOADING_BAY"}:
                supply.add("steel_power")
    if chain in {"T", "C"} and action in steel_road.GATE_ACTIONS.keys() | {"ENTER_TARE", "EXIT_SITE"}:
        supply.add("traffic_power")
    if chain == "B":
        if action.startswith(("UNLOAD_", "RETURN_")) or action == "RAIL_READY":
            shared.add(GANTRY_ENVELOPE)
        if action not in {"RAIL_READY", "ENTER_WAGON_CHECK", "CHECK_WAGON", "EXIT_WAGON_CHECK", "SHUNT_TRAIN"}:
            shared.add(TIPPER_AREA)
        if action in ash_rail.ROUTE_ACTIONS:
            shared.update(material_resources(silo, separate_paths))
        if action in ash_rail.ROUTE_ACTIONS - {"LOCK_SILO"}:
            supply.update({"bulk_power", "bulk_air"})
        if action.startswith(("UNLOAD_", "RETURN_")) or action in ash_rail.DOOR_OPERATIONS:
            supply.add("bulk_power")
    if chain == "C":
        shared.update(road_resources(action, ash_road))
        if action == "LOCK_LOADING" or ash_road.ACTIONS[action].step_id in {"C-05", "C-06", "C-07", "C-08", "C-09", "C-10", "C-11"}:
            shared.update(material_resources(ash_rail.A, separate_paths))
            supply.update({"bulk_power", "bulk_air"})
    if action == "SHUNT_TRAIN":
        shared.add(CROSSING)
    return shared, supply
