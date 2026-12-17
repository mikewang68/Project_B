"""Loopback WMS replies feed the existing SCS permit rules over the frozen GET paths."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sys
from threading import Thread
import unittest
from urllib.parse import parse_qs, urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from door_interlock import door_interlock_sim as door, steel_rail_sim as steel
from door_interlock import fly_ash_rail_scene as bulk_in, fly_ash_road_scene as bulk_out
from door_interlock.fly_ash_rail_demo import FlyAshRailScenario
from door_interlock.fly_ash_road_demo import FlyAshRoadScenario
from door_interlock.steel_rail_demo import SteelRailScenario
from door_interlock.wms_client import WmsClient


class WmsClientTest(unittest.TestCase):
    def setUp(self):
        self.payload = None
        self.requests = []
        app = self

        class Warehouse(BaseHTTPRequestHandler):
            def do_GET(self):
                url = urlsplit(self.path)
                params = {key: values[0] for key, values in parse_qs(url.query).items()}
                app.requests.append((url.path, params, self.headers.get("X-Trace-Id")))
                if self.headers.get("Authorization") != "Bearer wms-loopback-test":
                    self.send_error(401)
                    return
                if app.payload is None:
                    self.send_error(503)
                    return
                body = json.dumps({**params, **app.payload}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, _format, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Warehouse)
        self.thread = Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.close_server)
        self.client = WmsClient(f"http://127.0.0.1:{self.server.server_port}", "wms-loopback-test")

    def close_server(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def report(self, scenario, **values):
        self.payload = {"quality_code": "GOOD", "ts_event": door.timestamp(scenario.simulation.now_ms), **values}

    def test_steel_uses_read_only_lock_and_waits_for_both_isolation_release_conditions(self):
        s = SteelRailScenario()
        location = dict(span_code="SIM-SPAN-01", location_code="SIM-LOC-01-01", task_id="SIM-STEEL-IN-01")
        self.report(s, stock_revision=1, remaining_bearing_kg=8_000, batch_id=steel.BATCH, lock=None,
                    inventory_in_progress=True, isolation_active=True, stock_frozen=False)
        self.client.steel_location(s, **location)
        self.assertIn("BAY_AVAILABLE_WITHOUT_CONFLICT", s.apply("LOCK_INTAKE")["blocking_reasons"])

        self.payload.update(inventory_in_progress=False, isolation_active=False)
        self.client.steel_location(s, **location)
        self.assertEqual("HOLD", s.apply("LOCK_INTAKE")["decision"])
        s.report(steel.AREA_STATE, bay_inspector_at="BAY", bay_others_clear=False)
        self.payload["stock_revision"] = 2
        self.client.steel_location(s, **location)
        self.assertEqual("HOLD", s.apply("LOCK_INTAKE")["decision"])
        s.report(steel.AREA_STATE, bay_inspector_at="OUTSIDE", bay_others_clear=True)
        self.client.steel_location(s, **location)
        intake = s.begin("LOCK_INTAKE")
        self.payload.update(stock_revision=3, lock={"lock_id": steel.BOOKING, "direction": "INBOUND", "status": "LOCKED",
                                                  "lock_revision": 1, "valid_until": door.timestamp(s.simulation.now_ms + 30_000)})
        self.client.steel_location(s, **location)
        self.assertTrue(s.finish(intake))
        path, query, trace = self.requests[-1]
        self.assertEqual("/api/v1/wms/steel-location-status", path)
        self.assertEqual(location["location_code"], query["location_code"])
        self.assertTrue(trace)

    def test_rail_blocks_a_full_or_discharging_silo_then_accepts_measured_capacity(self):
        s = FlyAshRailScenario()
        query = dict(silo_id="SIM-SILO-01", task_id="SIM-ASH-IN-01")
        self.report(s, book_inventory_kg=2_400_000, incoming_expected_kg=bulk_in.PAYLOAD_KG,
                    available_capacity_kg=0, level_pct=99, silo_enabled=True, top_feed_state="IDLE", bottom_discharge_state="IDLE")
        self.client.inbound_silo(s, **query)
        self.assertEqual("HOLD", s.apply("LOCK_SILO")["decision"])
        self.payload.update(available_capacity_kg=600_000, level_pct=80, bottom_discharge_state="ACTIVE")
        self.client.inbound_silo(s, **query)
        self.assertEqual("HOLD", s.apply("LOCK_SILO")["decision"])
        self.payload["bottom_discharge_state"] = "IDLE"
        self.client.inbound_silo(s, **query)
        self.assertEqual("PASS", s.apply("LOCK_SILO")["decision"])

    def test_loading_checks_the_same_trip_ticket_and_fresh_weight(self):
        s = FlyAshRoadScenario()
        s.prepare_meter_check()
        s.calibrate_meter()
        query = dict(silo_id="SIM-SILO-01", task_id="SIM-ASH-OUT-01", vehicle_id=bulk_out.TRUCK, vehicle_trip_id="SIM-TRIP-01")
        self.report(s, loaded_qty_kg=0, tare_weight_kg=bulk_out.TARE_KG, tare_ticket_id="other-ticket", top_feed_state="IDLE")
        self.client.loading_meter(s, **query)
        self.assertIn("LIVE_WEIGHT_AND_TARE_VALID", s.apply("VERIFY_METER")["blocking_reasons"])

        self.payload.update(tare_ticket_id=bulk_out.TARE_TICKET_ID, vehicle_trip_id="other-trip")
        self.client.loading_meter(s, **query)
        self.assertEqual("UNKNOWN", s.apply("VERIFY_METER")["decision"])
        del self.payload["vehicle_trip_id"]
        self.client.loading_meter(s, **query)
        s.tick(2)
        self.client.loading_meter(s, **query)
        self.assertEqual("UNKNOWN", s.apply("VERIFY_METER")["decision"])
        self.payload = None
        self.client.loading_meter(s, **query)
        unavailable = s.apply("VERIFY_METER")
        self.assertEqual("UNKNOWN", unavailable["decision"])
        self.assertIsNone(unavailable["permit_id"])
        self.report(s, loaded_qty_kg=0, tare_weight_kg=bulk_out.TARE_KG, tare_ticket_id=bulk_out.TARE_TICKET_ID,
                    top_feed_state="IDLE")
        self.client.loading_meter(s, **query)
        metering = s.begin("VERIFY_METER")
        for _ in range(5):
            s.tick()
            self.payload["ts_event"] = door.timestamp(s.simulation.now_ms)
            self.client.loading_meter(s, **query)
        self.assertTrue(s.finish(metering))
        path, params, _ = self.requests[-1]
        self.assertEqual("/api/v1/wms/silo-metering", path)
        self.assertEqual("SIM-TRIP-01", params["vehicle_trip_id"])


if __name__ == "__main__":
    unittest.main()
