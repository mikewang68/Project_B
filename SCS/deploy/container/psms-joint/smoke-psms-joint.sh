#!/usr/bin/env bash
# =============================================================================
# Pre-Window Self-Check & Operator JWT Helper for SCS <-> PSMS Joint Testing
# - Never prints secrets, tokens, or passwords to stdout/stderr.
# - Strict TLS verification (--cacert <pem>, never curl -k).
# - Verifies: env hygiene, /health/live, /health/ready (0 RocketMQ),
#   S1 inbound 403 negative auth, S1 inbound 200 positive auth,
#   SCS operator HS256 JWT auth (/site-mappings, /revocations/outbox, /active-orders),
#   and optional live PSMS HTTPS read probe (--check-psms-live).
# =============================================================================
set -Eeuo pipefail

ENV_FILE=""
SCS_URL=""
CA_CERT=""
CHECK_PSMS_LIVE=0
ALLOW_LOCAL_SELFTEST=0
MINT_JWT_ONLY=0
JWT_TTL_SECONDS=900
JWT_SUB="scs-joint-operator"

usage() {
  cat <<'EOF'
Usage: smoke-psms-joint.sh --env-file <path> --scs-url <url> [options]

Options:
  --env-file <path>          Path to populated psms-joint.env (chmod 600)
  --scs-url <url>            SCS base URL (e.g. https://scs-joint.bpoc.internal)
  --ca-cert <pem>            Internal CA PEM for strict TLS verification (never uses curl -k)
  --check-psms-live          Also verify outbound HTTPS GET to $PSMS_PROCESS_BASE_URL/api/v1/process/active-orders
  --allow-local-selftest     Allow http://127.0.0.1 URLs ONLY for local loopback dry-run validation
  --mint-operator-jwt        Mint a short-lived HS256 operator JWT (for revoke/outbox calls) and exit
  --jwt-ttl <seconds>        TTL for minted operator JWT (default: 900, max: 3600)
  --jwt-sub <name>           Subject claim for operator JWT (default: scs-joint-operator)
  -h, --help                 Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --env-file) ENV_FILE="$2"; shift 2 ;;
    --scs-url) SCS_URL="$2"; shift 2 ;;
    --ca-cert) CA_CERT="$2"; shift 2 ;;
    --check-psms-live) CHECK_PSMS_LIVE=1; shift ;;
    --allow-local-selftest) ALLOW_LOCAL_SELFTEST=1; shift ;;
    --mint-operator-jwt) MINT_JWT_ONLY=1; shift ;;
    --jwt-ttl) JWT_TTL_SECONDS="$2"; shift 2 ;;
    --jwt-sub) JWT_SUB="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: Unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

die() { echo "FAIL: $*" >&2; exit 1; }

[[ -n "$ENV_FILE" && -f "$ENV_FILE" ]] || die "Missing --env-file: $ENV_FILE"

PYTHON_BIN=""
for cand in python3 python; do
  if command -v "$cand" >/dev/null 2>&1 && "$cand" -c 'import sys' >/dev/null 2>&1; then
    PYTHON_BIN="$cand"
    break
  fi
done
[[ -n "$PYTHON_BIN" ]] || die "Working python3/python interpreter is required"

# Safely load env file without echoing values
set -a
# shellcheck disable=SC1090
source "$ENV_FILE"
set +a

mint_operator_jwt() {
  "$PYTHON_BIN" - "$JWT_SUB" "$JWT_TTL_SECONDS" <<'PYEOF'
import base64, hashlib, hmac, json, os, sys, time

sub = sys.argv[1]
ttl = max(60, min(int(sys.argv[2]), 3600))
secret = os.environ.get("APP_SECURITY_JWT_SECRET", "").strip()
issuer = os.environ.get("APP_SECURITY_JWT_ISSUER", "").strip()
if len(secret.encode("utf-8")) < 32:
    print("ERROR: APP_SECURITY_JWT_SECRET must be >= 32 bytes for HS256", file=sys.stderr)
    sys.exit(1)
if not issuer:
    print("ERROR: APP_SECURITY_JWT_ISSUER must be non-empty", file=sys.stderr)
    sys.exit(1)

def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")

now = int(time.time())
header = {"alg": "HS256", "typ": "JWT"}
payload = {
    "sub": sub,
    "iss": issuer,
    "aud": "scs",
    "iat": now,
    "nbf": now - 5,
    "exp": now + ttl,
    "roles": ["ROLE_SAFETY_OPERATOR"],
    "permissions": [
        "safety:home:map:view",
        "safety:module:alert:view",
        "safety:module:ops:view",
        "safety:module:ops:execute",
    ],
}
h_b64 = b64url(json.dumps(header, separators=(",", ":")).encode("utf-8"))
p_b64 = b64url(json.dumps(payload, separators=(",", ":")).encode("utf-8"))
signing_input = f"{h_b64}.{p_b64}".encode("ascii")
sig = hmac.new(secret.encode("utf-8"), signing_input, hashlib.sha256).digest()
print(f"{h_b64}.{p_b64}.{b64url(sig)}")
PYEOF
}

if [[ "$MINT_JWT_ONLY" -eq 1 ]]; then
  mint_operator_jwt
  exit 0
fi

[[ -n "$SCS_URL" ]] || die "Missing --scs-url"
command -v curl >/dev/null 2>&1 || die "curl is required"

SCS_URL="${SCS_URL%/}"

# -----------------------------------------------------------------------------
# 1. Static environment hygiene & contract checks (zero secrets printed)
# -----------------------------------------------------------------------------
echo "== [1/6] Checking env hygiene & contract boundaries"
"$PYTHON_BIN" - "$SCS_URL" "$ALLOW_LOCAL_SELFTEST" <<'PYEOF'
import os, sys
from urllib.parse import urlparse

scs_url = sys.argv[1]
allow_local = sys.argv[2] == "1"

required = [
    "APP_PSMS_INTEGRATION_ENABLED",
    "PSMS_PROJECT_ID",
    "PSMS_REGION_ID",
    "PSMS_SITE_ID",
    "PSMS_PROCESS_BASE_URL",
    "GY_SCS_READ_TOKEN",
    "PSMS_REVOCATION_CALLBACK_URL",
    "PSMS_REVOCATION_CALLBACK_TOKEN",
    "SCS_PSMS_INBOUND_SERVICE_TOKEN",
    "APP_SECURITY_API_KEY",
    "APP_SECURITY_JWT_SECRET",
    "APP_SECURITY_JWT_ISSUER",
]
for key in required:
    val = os.environ.get(key, "").strip()
    assert val, f"Missing required env var: {key}"
    assert "__REPLACE_ME" not in val and "__PSMS_" not in val and "__SCS_" not in val, \
        f"Unreplaced placeholder in env var: {key}"

assert os.environ.get("APP_PSMS_INTEGRATION_ENABLED", "").lower() == "true", \
    "APP_PSMS_INTEGRATION_ENABLED must be true"
assert len(os.environ["APP_SECURITY_JWT_SECRET"].encode("utf-8")) >= 32, \
    "APP_SECURITY_JWT_SECRET must be >= 32 bytes"
assert not os.environ.get("APP_SECURITY_BEARER_TOKEN", "").strip(), \
    "Deprecated APP_SECURITY_BEARER_TOKEN must remain empty"

def check_origin(label, url):
    u = urlparse(url)
    assert u.scheme in ("https", "http"), f"{label} invalid scheme"
    assert u.hostname, f"{label} missing hostname"
    if not allow_local:
        assert u.scheme == "https", f"{label} MUST use https:// in isolated cross-host joint test"
        assert u.hostname not in ("127.0.0.1", "localhost", "::1"), \
            f"{label} MUST NOT use loopback address in cross-host joint test"
    return (u.scheme, u.hostname, u.port)

check_origin("SCS_URL", scs_url)
p_origin = check_origin("PSMS_PROCESS_BASE_URL", os.environ["PSMS_PROCESS_BASE_URL"])
c_origin = check_origin("PSMS_REVOCATION_CALLBACK_URL", os.environ["PSMS_REVOCATION_CALLBACK_URL"])
assert p_origin == c_origin, "PSMS_REVOCATION_CALLBACK_URL must share the same origin as PSMS_PROCESS_BASE_URL"
assert os.environ["PSMS_REVOCATION_CALLBACK_URL"].rstrip("/").endswith("/api/integrations/scs/permit-revocations"), \
    "PSMS_REVOCATION_CALLBACK_URL must end with /api/integrations/scs/permit-revocations"

if os.environ.get("APP_SECURITY_ENABLED", "true").lower() == "true":
    assert os.environ.get("APP_SECURITY_BROWSER_SSO_ONLY", "true").lower() == "false", \
        "Set APP_SECURITY_BROWSER_SSO_ONLY=false while IAM SSO is offline so operator JWT can access revoke/outbox"

print(f"   [OK] Scope={os.environ['PSMS_PROJECT_ID']}/{os.environ['PSMS_REGION_ID']}/{os.environ['PSMS_SITE_ID']}, same-origin PSMS URLs verified, all secrets non-placeholder")
PYEOF

CURL_OPTS=(--silent --show-error --max-time 8 --noproxy '*')
if [[ -n "$CA_CERT" ]]; then
  [[ -f "$CA_CERT" ]] || die "CA cert file not found: $CA_CERT"
  CURL_OPTS+=(--cacert "$CA_CERT")
  # Windows Schannel curl requires --ssl-no-revoke for offline internal dev CAs without CRL/OCSP
  if curl --version 2>/dev/null | grep -qi 'schannel'; then
    CURL_OPTS+=(--ssl-no-revoke)
  fi
fi

# -----------------------------------------------------------------------------
# 2. /health/live & /health/ready (zero RocketMQ verification)
# -----------------------------------------------------------------------------
echo "== [2/6] Checking SCS health endpoints & zero RocketMQ"
LIVE_BODY="$(curl "${CURL_OPTS[@]}" --fail "${SCS_URL}/health/live")"
READY_BODY="$(curl "${CURL_OPTS[@]}" "${SCS_URL}/health/ready")"
"$PYTHON_BIN" - "$LIVE_BODY" "$READY_BODY" <<'PYEOF'
import json, sys
live = json.loads(sys.argv[1])
ready = json.loads(sys.argv[2])
assert live.get("status") == "UP", f"Unexpected /health/live: {live}"
comps = ready.get("components") or {}
assert comps.get("application") == "UP", f"Unexpected /health/ready: {ready}"
assert "rocketmq" not in comps, f"RocketMQ leaked in /health/ready: {ready}"
print(f"   [OK] /health/live=UP, /health/ready components={list(comps.keys())} (rocketmq absent)")
PYEOF

# -----------------------------------------------------------------------------
# 3. Negative auth gate: S1 inbound without token & with invalid token -> 403
# -----------------------------------------------------------------------------
echo "== [3/6] Checking S1 inbound negative auth gate (expect HTTP 403)"
EMPTY_CODE="$(curl "${CURL_OPTS[@]}" -o /dev/null -w '%{http_code}' -X POST \
  -H 'Content-Type: application/json' -d '{}' "${SCS_URL}/api/v1/psms/zone-signals")"
[[ "$EMPTY_CODE" == "403" ]] || die "Unauthenticated POST /zone-signals expected 403, got HTTP $EMPTY_CODE"

BAD_CODE="$(curl "${CURL_OPTS[@]}" -o /dev/null -w '%{http_code}' -X POST \
  -H 'Content-Type: application/json' -H 'Authorization: Bearer invalid-probe-token-0000' \
  -d '{}' "${SCS_URL}/api/v1/psms/zone-signals")"
[[ "$BAD_CODE" == "403" ]] || die "Invalid-token POST /zone-signals expected 403, got HTTP $BAD_CODE"
echo "   [OK] Missing/invalid S1 token rejected with HTTP 403"

# -----------------------------------------------------------------------------
# 4. Positive auth gate + scope isolation: S1 inbound with SCS_PSMS_INBOUND_SERVICE_TOKEN
# -----------------------------------------------------------------------------
echo "== [4/6] Checking S1 inbound positive auth & scope isolation"
SCOPE_QS="projectId=${PSMS_PROJECT_ID}&regionId=${PSMS_REGION_ID}&siteId=${PSMS_SITE_ID}"
PROBE_TMP="$(mktemp)"
INSP_TMP="$(mktemp)"
trap 'rm -f "$PROBE_TMP" "$INSP_TMP"' EXIT

# 4a. Valid S1 token + valid scope -> lookup unknown permit must pass auth/scope and return 404 NOT_FOUND
PROBE_CODE="$(curl "${CURL_OPTS[@]}" -o "$PROBE_TMP" -w '%{http_code}' \
  -H "Authorization: Bearer ${SCS_PSMS_INBOUND_SERVICE_TOKEN}" \
  "${SCS_URL}/api/v1/psms/permits/SMOKE-PROBE-NONE?${SCOPE_QS}")"
[[ "$PROBE_CODE" == "404" ]] || die "S1 GET /permits/SMOKE-PROBE-NONE expected 404 NOT_FOUND, got HTTP $PROBE_CODE"
"$PYTHON_BIN" - "$PROBE_TMP" <<'PYEOF'
import json, sys
body = json.load(open(sys.argv[1], encoding="utf-8"))
assert body.get("code") == "NOT_FOUND", f"Unexpected 404 body: {body}"
print("   [OK] S1 inbound service token & valid site scope accepted (HTTP 404 NOT_FOUND on probe permit)")
PYEOF

# 4b. Valid S1 token + mismatched siteId -> must reject with HTTP 403
BAD_SCOPE_QS="projectId=${PSMS_PROJECT_ID}&regionId=${PSMS_REGION_ID}&siteId=INVALID-SITE-PROBE"
BAD_SCOPE_CODE="$(curl "${CURL_OPTS[@]}" -o /dev/null -w '%{http_code}' \
  -H "Authorization: Bearer ${SCS_PSMS_INBOUND_SERVICE_TOKEN}" \
  "${SCS_URL}/api/v1/psms/permits/SMOKE-PROBE-NONE?${BAD_SCOPE_QS}")"
[[ "$BAD_SCOPE_CODE" == "403" ]] || die "Mismatched siteId expected 403, got HTTP $BAD_SCOPE_CODE"
echo "   [OK] Cross-site scope mismatch rejected with HTTP 403"

# 4c. DB-backed GET /inspections (required whenever database=UP or outside local no-DB selftest)
DB_STATE="$("$PYTHON_BIN" -c 'import json,sys; print((json.loads(sys.argv[1]).get("components") or {}).get("database",""))' "$READY_BODY")"
if [[ "$DB_STATE" == "UP" || "$ALLOW_LOCAL_SELFTEST" -eq 0 ]]; then
  INSP_CODE="$(curl "${CURL_OPTS[@]}" -o "$INSP_TMP" -w '%{http_code}' \
    -H "Authorization: Bearer ${SCS_PSMS_INBOUND_SERVICE_TOKEN}" \
    "${SCS_URL}/api/v1/psms/inspections?${SCOPE_QS}")"
  [[ "$INSP_CODE" == "200" ]] || die "S1 GET /inspections expected 200, got HTTP $INSP_CODE"
  "$PYTHON_BIN" - "$INSP_TMP" <<'PYEOF'
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
assert isinstance(data, list), f"Expected JSON array from /inspections, got {type(data)}"
print(f"   [OK] S1 DB-backed GET /inspections: HTTP 200 ({len(data)} records)")
PYEOF
else
  echo "   [SKIP] S1 DB-backed GET /inspections skipped in local no-DB selftest (database=${DB_STATE})"
fi

# -----------------------------------------------------------------------------
# 5. Positive auth gate: SCS operator HS256 JWT on operator endpoints
# -----------------------------------------------------------------------------
echo "== [5/6] Checking SCS operator HS256 JWT gate (/site-mappings, /revocations/outbox, /active-orders)"
OP_JWT="$(mint_operator_jwt)"
MAPPINGS_BODY="$(curl "${CURL_OPTS[@]}" --fail \
  -H "Authorization: Bearer ${OP_JWT}" \
  "${SCS_URL}/api/v1/psms/site-mappings")"
OUTBOX_BODY="$(curl "${CURL_OPTS[@]}" --fail \
  -H "Authorization: Bearer ${OP_JWT}" \
  "${SCS_URL}/api/v1/psms/revocations/outbox")"
BOARD_BODY="$(curl "${CURL_OPTS[@]}" --fail \
  -H "Authorization: Bearer ${OP_JWT}" \
  "${SCS_URL}/api/v1/psms/active-orders?refresh=false")"

"$PYTHON_BIN" - "$MAPPINGS_BODY" "$OUTBOX_BODY" "$BOARD_BODY" <<'PYEOF'
import json, sys
mappings = json.loads(sys.argv[1])
outbox = json.loads(sys.argv[2])
board = json.loads(sys.argv[3])
assert isinstance(mappings, list) and any(
    m.get("psmsAreaAlias") == "A1" or m.get("canonicalAreaCode") == "AREA-RAIL-STEEL" for m in mappings
), f"site-mappings missing A1/AREA-RAIL-STEEL: {mappings[:2]}"
assert isinstance(outbox, list), "revocations/outbox must return JSON array"
assert isinstance(board, dict) and "connectionStatus" in board, "active-orders snapshot invalid"
print(f"   [OK] Operator JWT accepted: siteMappings={len(mappings)}, outboxEntries={len(outbox)}, boardStatus={board['connectionStatus']}")
PYEOF

# -----------------------------------------------------------------------------
# 6. Optional live outbound check against PSMS HTTPS read endpoint
# -----------------------------------------------------------------------------
if [[ "$CHECK_PSMS_LIVE" -eq 1 ]]; then
  echo "== [6/6] Checking live outbound HTTPS to PSMS active-orders (strict TLS)"
  PSMS_READ_URL="${PSMS_PROCESS_BASE_URL%/}/api/v1/process/active-orders"
  PSMS_BODY="$(curl "${CURL_OPTS[@]}" --fail \
    -H "Authorization: Bearer ${GY_SCS_READ_TOKEN}" \
    -H "Accept: application/json" \
    "$PSMS_READ_URL")"
  "$PYTHON_BIN" - "$PSMS_BODY" <<'PYEOF'
import json, sys
root = json.loads(sys.argv[1])
assert isinstance(root, dict) and isinstance(root.get("data"), list), "PSMS active-orders missing data array"
print(f"   [OK] Direct PSMS HTTPS read verified: revision={root.get('revision')}, activeOrders={len(root['data'])}")
PYEOF

  REFRESH_BODY="$(curl "${CURL_OPTS[@]}" --fail \
    -H "Authorization: Bearer ${OP_JWT}" \
    "${SCS_URL}/api/v1/psms/active-orders?refresh=true")"
  "$PYTHON_BIN" - "$REFRESH_BODY" <<'PYEOF'
import json, sys
board = json.loads(sys.argv[1])
assert board.get("connectionStatus") == "CONNECTED", f"SCS->PSMS live refresh not CONNECTED: {board}"
print(f"   [OK] SCS -> PSMS live JVM TLS refresh PASSED: connectionStatus=CONNECTED, revision={board.get('revision')}")
PYEOF
else
  echo "== [6/6] Outbound live PSMS check skipped (pass --check-psms-live once PSMS HTTPS is up)"
fi

echo "== PASS: All SCS <-> PSMS isolated joint-test preflight checks succeeded."
