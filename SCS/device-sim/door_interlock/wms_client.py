"""Read-only warehouse observations for the SCS loopback scenarios."""

from http.client import HTTPException
import json
import math
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from uuid import uuid4

from . import fly_ash_rail_scene as bulk_in
from . import fly_ash_road_scene as bulk_out
from . import steel_rail_sim as steel
from .door_interlock_sim import source_time_ms

SITE = "SITE-ZSB-01"
PROJECT = "PROJECT_B"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class WmsClient:
    def __init__(self, origin, service_token):
        url = urlsplit(origin)
        if (url.scheme != "http" or url.hostname != "127.0.0.1" or not url.port
                or url.path not in ("", "/") or url.query or url.fragment or url.username is not None):
            raise ValueError("The simulated WMS must listen on a loopback port")
        self.origin = f"http://127.0.0.1:{url.port}"
        self.token = service_token
        self.http = build_opener(ProxyHandler({}), NoRedirect())
        self.stock_versions = {}
        self.isolated_versions = {}

    def _read(self, path, scope):
        query = {"project_id": PROJECT, "site_id": SITE, **scope}
        request = Request(self.origin + path + "?" + urlencode(query), headers={
            "Authorization": f"Bearer {self.token}", "X-Trace-Id": str(uuid4()), "Accept": "application/json",
        })
        try:
            with self.http.open(request, timeout=2) as response:
                payload = response.read(64 * 1024 + 1)
            if len(payload) > 64 * 1024:
                return None
            body = json.loads(payload)
        except (OSError, HTTPException, ValueError):
            return None
        return body if isinstance(body, dict) and all(body.get(field) == value for field, value in query.items()) else None

    def steel_location(self, scenario, *, span_code, location_code, task_id):
        scope = dict(span_code=span_code, location_code=location_code, task_id=task_id, direction="INBOUND")
        body = self._read("/api/v1/wms/steel-location-status", scope)
        signal = steel.WMS_STATE
        now = scenario.simulation.now_ms
        if not fresh(body, now, 3_000):
            return scenario.external_observation(signal, {}, "UNCERTAIN")
        revision = body.get("stock_revision")
        remaining = quantity(body, "remaining_bearing_kg")
        flags = [body.get(field) for field in ("inventory_in_progress", "isolation_active", "stock_frozen")]
        if (type(revision) is not int or revision < 1 or remaining is None or any(type(flag) is not bool for flag in flags)
                or body.get("batch_id") != scenario.frames[signal]["batch_id"] or "lock" not in body):
            return scenario.external_observation(signal, {}, "UNCERTAIN")
        lock = body["lock"]
        booking = ""
        if lock is not None:
            if (not isinstance(lock, dict) or lock.get("direction") != scope["direction"] or lock.get("status") != "LOCKED"
                    or not isinstance(lock.get("lock_id"), str) or not lock["lock_id"] or type(lock.get("lock_revision")) is not int
                    or lock["lock_revision"] < 1 or (instant_ms(lock.get("valid_until")) or 0) <= now):
                return scenario.external_observation(signal, {}, "UNCERTAIN")
            booking = lock["lock_id"]
        key = (span_code, location_code)
        if revision < self.stock_versions.get(key, 0):
            return scenario.external_observation(signal, {}, "UNCERTAIN")
        self.stock_versions[key] = revision
        isolation = any(flags)
        if isolation:
            self.isolated_versions[span_code] = max(revision, self.isolated_versions.get(span_code, 0))
        elif span_code in self.isolated_versions:
            area = scenario.simulation._fresh(steel.AREA_STATE)
            cleared = area and area.value["bay_others_clear"] and area.value["bay_inspector_at"] == "OUTSIDE"
            isolation = revision <= self.isolated_versions[span_code] or not cleared
            if not isolation:
                del self.isolated_versions[span_code]
        return scenario.external_observation(signal, {
            "free_kg": remaining, "inventory_clear": not isolation, "booking_id": booking,
        }, "GOOD", body["ts_event"])

    def inbound_silo(self, scenario, *, silo_id, task_id):
        body = self._read("/api/v1/wms/silo-metering", dict(silo_id=silo_id, task_id=task_id, direction="INBOUND"))
        active_silo = scenario.frames[bulk_in.STOCK]["silo_id"]
        level_signal = bulk_in.SILO_A if active_silo == bulk_in.A else bulk_in.SILO_B
        now = scenario.simulation.now_ms
        if fresh(body, now, 5_000):
            mass = quantity(body, "book_inventory_kg")
            expected = quantity(body, "incoming_expected_kg")
            capacity = quantity(body, "available_capacity_kg")
            level = quantity(body, "level_pct")
            enabled = body.get("silo_enabled")
            discharging = body.get("bottom_discharge_state")
            feeding = body.get("top_feed_state")
            if (None not in (mass, expected, capacity, level) and 0 < expected and level <= 100 and type(enabled) is bool
                    and discharging in ("IDLE", "ACTIVE") and feeding in ("IDLE", "ACTIVE")):
                scenario.external_observation(bulk_in.STOCK, {"current_kg": mass, "expected_kg": expected}, "GOOD", body["ts_event"])
                return scenario.external_observation(level_signal, {
                    "level_pct": level, "available": enabled and discharging == "IDLE" and capacity >= expected,
                }, "GOOD", body["ts_event"])
        scenario.external_observation(bulk_in.STOCK, {}, "UNCERTAIN")
        return scenario.external_observation(level_signal, {}, "UNCERTAIN")

    def loading_meter(self, scenario, *, silo_id, task_id, vehicle_id, vehicle_trip_id):
        body = self._read("/api/v1/wms/silo-metering", dict(silo_id=silo_id, task_id=task_id, direction="OUTBOUND",
                          vehicle_id=vehicle_id, vehicle_trip_id=vehicle_trip_id))
        point = bulk_out.WEIGHT
        if not fresh(body, scenario.simulation.now_ms, 1_000):
            return scenario.external_observation(point, {}, "UNCERTAIN")
        loaded = quantity(body, "loaded_qty_kg")
        tare = quantity(body, "tare_weight_kg")
        ticket = body.get("tare_ticket_id")
        local = scenario.frames[point]
        if loaded is None or tare is None or not isinstance(ticket, str) or not ticket:
            return scenario.external_observation(point, {}, "UNCERTAIN")
        feed = body.get("top_feed_state")
        if feed not in ("IDLE", "ACTIVE"):
            return scenario.external_observation(point, {}, "UNCERTAIN")
        meter_valid = (local["meter_valid"] and feed == "IDLE" and tare == local["tare_reference_kg"]
                       and loaded == local["live_net_kg"])
        return scenario.external_observation(point, {"meter_valid": meter_valid, "tare_ticket_id": ticket}, "GOOD", body["ts_event"])


def instant_ms(value):
    if not isinstance(value, str) or not value.endswith(("Z", "+00:00")):
        return None
    try:
        return source_time_ms(value)
    except ValueError:
        return None


def fresh(body, now, max_age_ms):
    if body is None or body.get("quality_code") != "GOOD":
        return False
    sampled = instant_ms(body.get("ts_event"))
    return sampled is not None and 0 <= sampled <= now and now - sampled <= max_age_ms


def quantity(body, key):
    value = body.get(key)
    return value if type(value) in (int, float) and math.isfinite(value) and value >= 0 else None
