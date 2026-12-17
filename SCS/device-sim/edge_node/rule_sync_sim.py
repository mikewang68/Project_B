#!/usr/bin/env python3
"""Apply versioned SCS rule configuration on four independent local nodes."""

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
from threading import Lock
import time
from urllib.parse import urlsplit


NODE_IDS = ("EDGE-01", "EDGE-02", "EDGE-03", "EDGE-04")
VERSION = re.compile(r"v([0-9]+)\.([0-9]+)")
RULE_ID = re.compile(r"[A-Za-z0-9_-]+")
MISSING = object()


def version_key(version):
    match = VERSION.fullmatch(version) if isinstance(version, str) else None
    return tuple(map(int, match.groups())) if match else None


class RuleSyncSimulator:
    def __init__(self, fault_version, reject_once, delay_receipt_once):
        self.fault_version = fault_version
        self.reject_once = reject_once
        self.delay_receipt_once = delay_receipt_once
        self.rules = {}
        self.injected_faults = set()
        self.lock = Lock()

    def read(self, node_id, rule_id):
        with self.lock:
            state = self.rules.get((node_id, rule_id))
            return {key: value for key, value in state.items() if key != "delivery"} if state else None

    def apply(self, delta):
        rule_id = delta["ruleId"]
        node_id = delta["nodeId"]
        target_version = delta["targetVersion"]
        target_key = version_key(target_version)
        if node_id not in NODE_IDS or not isinstance(rule_id, str) or not RULE_ID.fullmatch(rule_id) or not target_key:
            raise ValueError("Invalid node, rule or target version")

        key = (node_id, rule_id)
        attempt = (*key, target_version)
        with self.lock:
            current = self.rules.get(key)
            current_version = current["appliedVersion"] if current else None
            receipt = {"ruleId": rule_id, "nodeId": node_id, "targetVersion": target_version,
                       "appliedVersion": current_version, "outcome": "REJECTED"}
            if current and current_version == target_version:
                if delta == current["delivery"]:
                    return {**receipt, "outcome": "APPLIED", "replayed": True}, 0
                return {**receipt, "reason": "VERSION_CONTENT_CONFLICT"}, 0
            if current_version and target_key < version_key(current_version):
                return {**receipt, "reason": "STALE_TARGET_VERSION"}, 0
            base_version = delta.get("baseVersion")
            if base_version is not None and base_version != current_version:
                return {**receipt, "reason": "BASE_VERSION_MISMATCH"}, 0

            inject_fault = target_version == self.fault_version and attempt not in self.injected_faults
            if inject_fault and node_id == self.reject_once:
                self.injected_faults.add(attempt)
                return {**receipt, "reason": "SIMULATED_REJECTION"}, 0

            parameters = self.apply_parameters(delta, current["parameters"] if base_version else [])
            self.rules[key] = {"ruleId": rule_id, "nodeId": node_id, "appliedVersion": target_version,
                               "parameters": parameters, "areas": delta["areas"], "riskCode": delta["riskCode"],
                               "actions": delta["actions"], "delivery": delta,
                               "applications": (current["applications"] if current else 0) + 1}
            receipt.update(outcome="APPLIED", appliedVersion=target_version, replayed=False)
            if inject_fault and node_id == self.delay_receipt_once:
                self.injected_faults.add(attempt)
                return receipt, 1.5
            return receipt, 0

    @staticmethod
    def apply_parameters(delta, base):
        count = delta["parameterCount"]
        if type(count) is not int or not 0 <= count <= 4096:
            raise ValueError("Invalid parameter count")
        parameters = list(base[:count])
        parameters.extend([MISSING] * (count - len(parameters)))
        for change in delta["changes"]:
            index = change["index"]
            if type(index) is not int or not 0 <= index < count:
                raise ValueError("Parameter index outside target version")
            parameters[index] = change["param"]
        if MISSING in parameters:
            raise ValueError("Incomplete parameter configuration")
        return parameters


def make_handler(simulator):
    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(2)
            super().setup()

        def log_message(self, *_args):
            pass

        def do_GET(self):
            path = urlsplit(self.path).path
            if path == "/health":
                self.reply(200, {"simulated": True, "nodes": NODE_IDS})
                return
            match = re.fullmatch(r"/nodes/(EDGE-0[1-4])/rules/([A-Za-z0-9_-]+)", path)
            state = simulator.read(*match.groups()) if match else None
            if state is not None:
                self.reply(200, state)
            else:
                self.reply(404, {"error": "rule_not_found"})

        def do_POST(self):
            if self.path != "/rule-deltas":
                self.reply(404, {"error": "not_found"})
                return
            try:
                size = int(self.headers.get("Content-Length", "0"))
                if not 0 < size <= 256 * 1024:
                    raise ValueError("Invalid request length")
                delta = json.loads(self.rfile.read(size))
                receipt, delay = simulator.apply(delta)
            except (ValueError, KeyError, TypeError, TimeoutError):
                self.reply(400, {"error": "invalid_rule_delta"})
                return
            print(json.dumps({"delivery": delta, "receipt": receipt, "receiptDelayMs": int(delay * 1000)},
                             ensure_ascii=False), flush=True)
            if delay:
                time.sleep(delay)
            self.reply(200, receipt)

        def reply(self, status, body):
            payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
            try:
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            except (ConnectionError, TimeoutError):
                self.close_connection = True

    return Handler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=15111)
    parser.add_argument("--fault-version", default="v1.1")
    parser.add_argument("--reject-once", choices=NODE_IDS)
    parser.add_argument("--delay-receipt-once", choices=NODE_IDS)
    args = parser.parse_args()
    simulator = RuleSyncSimulator(args.fault_version, args.reject_once, args.delay_receipt_once)
    with ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(simulator)) as server:
        print(json.dumps({"listen": server.server_address, "simulated": True}), flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
