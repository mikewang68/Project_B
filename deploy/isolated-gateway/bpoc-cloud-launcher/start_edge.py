import os, json, http.server
from cross_domain_sso import EdgeBridge

class InternalEdgeBridge(EdgeBridge):
    def __init__(self, *a, **kw):
        kw["allow_http"] = True
        super().__init__(*a, **kw)

with open(os.environ["SSO_EDGE_CONFIG"], encoding="utf-8") as f:
    cfg = json.load(f)

bridge = InternalEdgeBridge(
    cfg["audience"], cfg["origin"], cfg["centralOrigin"],
    cfg["credential"], cfg["exchangeUrl"],
    central_exchange_url=cfg.get("centralExchangeUrl"),
    success_codes=tuple(cfg.get("successCodes", [0])),
)

class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass
    def do_GET(self):
        if not bridge.dispatch(self):
            self.send_response(404)
            self.end_headers()

if __name__ == "__main__":
    http.server.ThreadingHTTPServer(("0.0.0.0", int(cfg["port"])), Handler).serve_forever()
