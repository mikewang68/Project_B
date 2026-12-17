"""Fixed outbound scene based on the CAD road topology, with synthetic dimensions."""
from dataclasses import dataclass

from . import door_interlock_sim as door

TASK = "sim-road-steel-01"
PROCESS_VERSION = "steel-road-outbound-v1"
TRUCK = "sim-steel-truck-01"
ORDER = "sim-steel-dispatch-01"
BATCH = "sim-road-steel-batch-01"
SPEC = "HRB400E-25"
BOOKING = "sim-road-booking-01"
SEAL_ID = "sim-road-seal-01"
GROSS_LIMIT_KG = 18_000
BED_LIMIT_KG = 9_000
SCALE_LIMIT_KG = 30_000
TRUCK_LENGTH_M = 8
TOOLS_ISSUED = 2
BUNDLE_KG = 2_000
LOAD_TOLERANCE_KG = 100
EMPTY_LOAD_KG = 20
TARE_SCALE_ID = "sim-gatehouse-scale-01"
GROSS_SCALE_ID = "sim-gatehouse-scale-02"
ROAD_CONTROL = "sim-road-control"
WEIGHBRIDGE = "sim-weighbridge"
WMS = "sim-wms"
CREW = "sim-crew-supervisor"
INSPECTION = "sim-loading-inspection"
DRIVER = "sim-truck-driver-01"
OPERATOR = "sim-bridge-operator-01"
SIGNALER = "sim-signaler-01"
TIE_WORKER = "sim-tie-worker-01"

TRUCK_STATE = "truck.position"
TRAFFIC = "road.occupancy"
SCALE = "scale.measurement"
STOCK = "wms.outbound"
PEOPLE = "crew.loading"
LOADING = "loading.area"
CRANE = "crane.state"
TIE = "tie.record"
SEAL = "dispatch.seal"
EXIT_LOG = "gatehouse.exit"
ENTRY_GATE = "gatehouse.entry-barrier"
EXIT_GATE = "gatehouse.exit-barrier"
DOOR_STATE = "door.state"
DOOR_AREA = "zone.occupancy"

SIGNALS = {
    **door.SIGNALS,
    TRUCK_STATE: (ROAD_CONTROL, TRUCK, 2_000), TRAFFIC: (door.AREA_SENSOR, "sim-gatehouse-roads", 2_000),
    SCALE: (WEIGHBRIDGE, "sim-gatehouse-scales", 3_000), STOCK: (WMS, ORDER, 3_000),
    PEOPLE: (CREW, ORDER, 3_000), LOADING: (door.AREA_SENSOR, "sim-steel-loading-01", 2_000),
    TIE: (INSPECTION, ORDER, 3_000), SEAL: (INSPECTION, ORDER, 3_000), EXIT_LOG: (ROAD_CONTROL, TRUCK, 3_000),
    ENTRY_GATE: (door.FACILITY, ENTRY_GATE, 3_000), EXIT_GATE: (door.FACILITY, EXIT_GATE, 3_000),
}

# Longitudinal stationing along the simulated itinerary, including both scales.
# These intervals establish tail exit in the model. The CAD provides the topology.
NODES = {
    "ENTRY_QUEUE": (-18, -2), "TARE_SCALE": (22, 41), "WAIT": (72, 90),
    "STEEL_LANE": (122, 140), "LOADING_BAY": (169, 187), "GROSS_SCALE": (228, 249),
    "EXIT_QUEUE": (282, 302), "OUTSIDE": (341, 380),
}
GATE_SPANS = {ENTRY_GATE: (3, 6), EXIT_GATE: (313, 316)}


@dataclass(frozen=True)
class RoadLeg:
    resource: str
    origin: str
    target: str
    gate: str | None = None
    crossing: bool = False

    @property
    def span(self):
        return NODES[self.origin][1], NODES[self.target][0]


ROADS = {
    "ENTER_TARE": RoadLeg("entry-to-tare", "ENTRY_QUEUE", "TARE_SCALE", ENTRY_GATE, True),
    "MOVE_TO_WAIT": RoadLeg("tare-to-wait", "TARE_SCALE", "WAIT"),
    "USE_STEEL_LANE": RoadLeg("steel-truck-lane", "WAIT", "STEEL_LANE", crossing=True),
    "ENTER_LOADING_BAY": RoadLeg("steel-bay-approach", "STEEL_LANE", "LOADING_BAY"),
    "MOVE_TO_GROSS": RoadLeg("loading-to-gross", "LOADING_BAY", "GROSS_SCALE", crossing=True),
    "MOVE_TO_EXIT_QUEUE": RoadLeg("gross-to-exit", "GROSS_SCALE", "EXIT_QUEUE", crossing=True),
    "EXIT_SITE": RoadLeg("gatehouse-exit", "EXIT_QUEUE", "OUTSIDE", EXIT_GATE, True),
}
GATE_ACTIONS = {
    "OPEN_ENTRY_GATE": (ENTRY_GATE, True), "CLOSE_ENTRY_GATE": (ENTRY_GATE, False),
    "OPEN_EXIT_GATE": (EXIT_GATE, True), "CLOSE_EXIT_GATE": (EXIT_GATE, False),
}
ROAD_RESOURCES = tuple(leg.resource for leg in ROADS.values())


@dataclass(frozen=True)
class Lift:
    number: int
    cargo: str
    tag: str
    slot: str

    @property
    def signal(self):
        return f"cargo.road-{self.number}"

    def action(self, key):
        return f"{key}_LIFT_{self.number}"


LIFTS = (Lift(1, "sim-road-bundle-01", "sim-road-rfid-01", "BED_FRONT"),
         Lift(2, "sim-road-bundle-02", "sim-road-rfid-02", "BED_REAR"))
LIFT_PHASES = ("GRIP", "PRELOAD", "RAISE", "CROSS", "LOWER", "RELEASE", "RETREAT", "RETURN")
LIFT_ACTIONS = {lift.action(phase): (lift, phase) for lift in LIFTS for phase in LIFT_PHASES}
SIGNALS.update({lift.signal: (door.AREA_SENSOR, lift.cargo, 2_000) for lift in LIFTS})


def action(step, name, executor, *predecessors):
    return door.Action(step, f"{step}-{name.lower().replace('_', '-')}", executor, predecessors)


ACTIONS = {
    "OPEN_ENTRY_GATE": action("T-01", "OPEN_ENTRY_GATE", door.FACILITY),
    "ENTER_TARE": action("T-01", "ENTER_TARE", ROAD_CONTROL, "OPEN_ENTRY_GATE"),
    "CLOSE_ENTRY_GATE": action("T-01", "CLOSE_ENTRY_GATE", door.FACILITY, "ENTER_TARE"),
    "WEIGH_TARE": action("T-01", "WEIGH_TARE", WEIGHBRIDGE, "ENTER_TARE"),
    "MOVE_TO_WAIT": action("T-01", "MOVE_TO_WAIT", ROAD_CONTROL, "WEIGH_TARE", "CLOSE_ENTRY_GATE"),
    "LOCK_OUTBOUND": action("T-02", "LOCK_OUTBOUND", WMS, "MOVE_TO_WAIT"),
    "SET_LOADING_PROTECTION": action("T-03", "SET_LOADING_PROTECTION", door.FACILITY, "LOCK_OUTBOUND"),
    "OPEN_DOOR": action("T-03", "OPEN_DOOR", door.FACILITY, "SET_LOADING_PROTECTION"),
    "USE_STEEL_LANE": action("T-04", "USE_STEEL_LANE", ROAD_CONTROL, "OPEN_DOOR"),
    "ENTER_LOADING_BAY": action("T-04", "ENTER_LOADING_BAY", ROAD_CONTROL, "USE_STEEL_LANE"),
    "SECURE_LOADING_TRUCK": action("T-04", "SECURE_LOADING_TRUCK", ROAD_CONTROL, "ENTER_LOADING_BAY"),
    "BIND_PICK": action("T-05", "BIND_PICK", WMS, "SECURE_LOADING_TRUCK"),
}
previous = "BIND_PICK"
for lift in LIFTS:
    for phase in LIFT_PHASES:
        name = lift.action(phase)
        ACTIONS[name] = action("T-06", name, door.CRANE_CONTROL, previous)
        previous = name
ACTIONS.update({
    "CLOSE_DOOR": action("T-06", "CLOSE_DOOR", door.FACILITY, *(lift.action("RETURN") for lift in LIFTS)),
    "ENTER_TIE": action("T-07", "ENTER_TIE", INSPECTION, "CLOSE_DOOR", *(lift.action("RETREAT") for lift in LIFTS)),
    "CHECK_AND_TIE": action("T-07", "CHECK_AND_TIE", INSPECTION, "ENTER_TIE"),
    "EXIT_TIE": action("T-07", "EXIT_TIE", INSPECTION, "CHECK_AND_TIE"),
    "RESET_LOADING": action("T-08", "RESET_LOADING", door.FACILITY, "EXIT_TIE"),
    "VERIFY_SEAL": action("T-09", "VERIFY_SEAL", INSPECTION, "RESET_LOADING"),
    "MOVE_TO_GROSS": action("T-09", "MOVE_TO_GROSS", ROAD_CONTROL, "VERIFY_SEAL"),
    "WEIGH_GROSS": action("T-09", "WEIGH_GROSS", WEIGHBRIDGE, "MOVE_TO_GROSS"),
    "MOVE_TO_EXIT_QUEUE": action("T-10", "MOVE_TO_EXIT_QUEUE", ROAD_CONTROL, "WEIGH_GROSS"),
    "OPEN_EXIT_GATE": action("T-10", "OPEN_EXIT_GATE", door.FACILITY, "MOVE_TO_EXIT_QUEUE"),
    "EXIT_SITE": action("T-10", "EXIT_SITE", ROAD_CONTROL, "OPEN_EXIT_GATE", "WEIGH_GROSS"),
    "CLOSE_EXIT_GATE": action("T-10", "CLOSE_EXIT_GATE", door.FACILITY, "EXIT_SITE"),
})
GATES = {
    "T-01": "MOVE_TO_WAIT", "T-02": "LOCK_OUTBOUND", "T-03": "OPEN_DOOR", "T-04": "SECURE_LOADING_TRUCK",
    "T-05": "BIND_PICK", "T-06": "CLOSE_DOOR", "T-07": "EXIT_TIE", "T-08": "RESET_LOADING",
    "T-09": "WEIGH_GROSS", "T-10": "EXIT_SITE",
}
TIE_ACTIONS = {"ENTER_TIE", "CHECK_AND_TIE", "EXIT_TIE"}


def action_scope(name):
    source, target = door.BAY, "LOADING_BAY"
    devices, tools, routes, people = [], [], [], []
    cargo = [lift.cargo for lift in LIFTS]
    if name in ROADS:
        leg = ROADS[name]
        source, target = leg.origin, leg.target
        routes = [leg.resource] + ([leg.gate] if leg.gate else [])
        people = [(DRIVER, "TRUCK_DRIVER")]
    elif name in GATE_ACTIONS:
        signal, _ = GATE_ACTIONS[name]
        leg = ROADS["ENTER_TARE" if signal == ENTRY_GATE else "EXIT_SITE"]
        source, target = leg.origin, leg.target
        devices, routes = [signal], [leg.resource, signal]
    elif name in LIFT_ACTIONS:
        lift, phase = LIFT_ACTIONS[name]
        cargo = [lift.cargo]
        if phase == "RETURN":
            source, target = target, source
        devices, tools, routes = [door.CRANE], [door.TOOL], ["steel-outbound-hoist", door.DOOR]
        people = [(OPERATOR, "CRANE_OPERATOR"), (SIGNALER, "SIGNALER")]
    elif name in door.DOOR_ACTIONS:
        devices, routes = [door.DOOR], ["steel-outbound-hoist", door.DOOR]
    elif name in {"WEIGH_TARE", "WEIGH_GROSS"}:
        source = target = "TARE_SCALE" if name == "WEIGH_TARE" else "GROSS_SCALE"
        devices = [TARE_SCALE_ID if name == "WEIGH_TARE" else GROSS_SCALE_ID]
    elif name in TIE_ACTIONS:
        people = [(TIE_WORKER, "TIE_WORKER")]
    return {"source_zone_id": source, "target_zone_id": target, "route_or_door_ids": routes,
            "device_ids": devices, "tool_ids": tools, "vehicle_or_material_ids": [TRUCK, ORDER, BATCH, *cargo],
            "personnel_and_roles": [{"person_id": person, "role": role} for person, role in people]}
