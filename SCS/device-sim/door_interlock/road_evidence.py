"""Physical road evidence shared by the two outbound scenes."""


def hits(value, span):
    low, high = span
    return value["rear_m"] <= high and value["front_m"] >= low


def pose(value):
    return value["rear_m"], value["front_m"]


def within(value, span):
    low, high = span
    return low <= value["rear_m"] < value["front_m"] <= high


def gate_open(value):
    return value["open_limit"] and value["held_open"] and not value["moving"] and value["protection_ok"]


def route_checks(leg, nodes, running, truck, traffic, check):
    check(truck, "DRIVER_AT_CONTROLS", lambda v: v["driver_at_controls"])
    check(traffic, "ROAD_AND_TARGET_CLEAR", lambda v: v["roads_clear"][leg.resource] and v["nodes_clear"][leg.target])
    if leg.crossing:
        check(traffic, "SHARED_CROSSING_CLEAR", lambda v: v["crossing_clear"])
    check(truck, "TRUCK_IN_ROUTE_ENVELOPE", lambda v: v["speed_kmh"] <= 15 and (
        nodes[leg.origin][0] <= v["rear_m"] and v["front_m"] <= nodes[leg.target][1] if running
        else within(v, nodes[leg.origin]) and v["braked"]
    ))
    if leg.gate:
        check(leg.gate, "BARRIER_OPEN_HELD_AND_PROTECTED", gate_open)


def barrier_checks(gate, opening, span, running, truck, check):
    check(gate, "BARRIER_SWEEP_CLEAR", lambda v: v["protection_ok"] and v["under_bar_clear"])
    check(truck, "TRUCK_CLEAR_OF_BARRIER", lambda v: not hits(v, span))
    if not running:
        check(gate, "BARRIER_START_POSITION", lambda v: not v["moving"] and (v["closed_limit"] if opening else gate_open(v)))


def update_footprint(sim, fact, nodes, gates, roads):
    spans = {**nodes, **gates, **{leg.resource: leg.span for leg in roads.values()}}
    occupied = {key for key, span in spans.items() if key != "OUTSIDE" and hits(fact.value, span)}
    if occupied != sim.truck_resources:
        sim._record("TRUCK_FOOTPRINT", evidence=fact.event_id, occupied=sorted(occupied),
                    cleared=sorted(sim.truck_resources - occupied))
        sim.truck_resources = occupied
    for permit in sim.permits.values():
        if permit.state == "IN_PROGRESS" and permit.action in roads and hits(fact.value, roads[permit.action].span):
            permit.entered_zone = True


def arrived(value, leg, nodes, entered):
    return (entered and value["rear_m"] > leg.span[1] and within(value, nodes[leg.target])
            and value["braked"] and value["speed_kmh"] <= 0.5)
