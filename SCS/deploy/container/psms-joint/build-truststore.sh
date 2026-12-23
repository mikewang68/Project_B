#!/usr/bin/env bash
# =============================================================================
# Build read-only JVM PKCS12 TrustStore containing system cacerts + BPOC CA PEM.
# Never disables TLS verification; validates SHA-256 fingerprint before import.
# Works on Linux (bn2/bn4/bn5/bn6) and Windows Git Bash with JDK 17+ keytool.
# =============================================================================
set -Eeuo pipefail

CA_PEM=""
EXPECTED_SHA256=""
USE_BPOC_DEFAULT_FP=0
OUT_FILE="./bpoc-truststore.p12"
ALIAS="bpoc-dev-ca"
STORE_PASS="${TRUSTSTORE_PASSWORD:-changeit}"
BASE_CACERTS=""

# Fingerprint published in BPOC-README.md (verify independently before trusting)
BPOC_DEV_CA_SHA256="596f42a15a712c318e8288a1c22a3504435ba8a84c9e154246562b7c1fff0544"

usage() {
  cat <<'EOF'
Usage: build-truststore.sh --ca-pem <path> [options]

Required:
  --ca-pem <path>                 Path to internal CA root certificate (PEM)

Fingerprint check (choose ONE; refusing blind trust):
  --expected-sha256 <64-hex>      Expected certificate DER SHA-256 (colons/spaces/case ignored)
  --bpoc-dev-ca                   Verify against BPOC Development CA fingerprint from BPOC-README.md

Optional:
  --out <path>                    Output PKCS12 truststore path (default: ./bpoc-truststore.p12)
  --alias <name>                  TrustStore alias (default: bpoc-dev-ca)
  --storepass <pass>              TrustStore password (or env TRUSTSTORE_PASSWORD; default: changeit)
  --base-cacerts <path>           JDK cacerts file to clone (auto-detected from JAVA_HOME/java)
  -h, --help                      Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --ca-pem) CA_PEM="$2"; shift 2 ;;
    --expected-sha256) EXPECTED_SHA256="$2"; shift 2 ;;
    --bpoc-dev-ca) USE_BPOC_DEFAULT_FP=1; shift ;;
    --out) OUT_FILE="$2"; shift 2 ;;
    --alias) ALIAS="$2"; shift 2 ;;
    --storepass) STORE_PASS="$2"; shift 2 ;;
    --base-cacerts) BASE_CACERTS="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: Unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

die() { echo "ERROR: $*" >&2; exit 1; }

[[ -n "$CA_PEM" && -f "$CA_PEM" ]] || die "CA PEM file not found: $CA_PEM"
if [[ "$USE_BPOC_DEFAULT_FP" -eq 1 && -z "$EXPECTED_SHA256" ]]; then
  EXPECTED_SHA256="$BPOC_DEV_CA_SHA256"
fi
[[ -n "$EXPECTED_SHA256" ]] || die "Must provide --expected-sha256 <64-hex> or --bpoc-dev-ca (refusing blind CA import)"

KEYTOOL_BIN=""
if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/keytool" ]]; then
  KEYTOOL_BIN="${JAVA_HOME}/bin/keytool"
elif [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/keytool.exe" ]]; then
  KEYTOOL_BIN="${JAVA_HOME}/bin/keytool.exe"
elif command -v keytool >/dev/null 2>&1; then
  KEYTOOL_BIN="$(command -v keytool)"
else
  die "keytool not found (install JDK 17+ or set JAVA_HOME)"
fi

if [[ -z "$BASE_CACERTS" ]]; then
  JDK_HOME="${JAVA_HOME:-}"
  if [[ -z "$JDK_HOME" ]]; then
    JDK_HOME="$(cd "$(dirname "$KEYTOOL_BIN")/.." && pwd)"
  fi
  for candidate in "${JDK_HOME}/lib/security/cacerts" "${JDK_HOME}/jre/lib/security/cacerts" "/etc/pki/java/cacerts" "/etc/ssl/certs/java/cacerts"; do
    if [[ -f "$candidate" ]]; then
      BASE_CACERTS="$candidate"
      break
    fi
  done
fi
[[ -n "$BASE_CACERTS" && -f "$BASE_CACERTS" ]] || die "Could not locate base JDK cacerts; pass --base-cacerts <path>"

# Normalize expected fingerprint (strip colons/spaces, lowercase)
NORM_EXPECTED="$(printf '%s' "$EXPECTED_SHA256" | tr -d ':[:space:]' | tr 'A-F' 'a-f')"
[[ "$NORM_EXPECTED" =~ ^[0-9a-f]{64}$ ]] || die "Invalid expected SHA-256 fingerprint format (need 64 hex chars)"

# Extract certificate SHA-256 fingerprint via keytool -printcert (deterministic English locale, no openssl required)
KEYTOOL_LOCALE=(-J-Duser.language=en -J-Duser.country=US)
CERT_INFO="$("$KEYTOOL_BIN" "${KEYTOOL_LOCALE[@]}" -printcert -file "$CA_PEM" 2>&1)" || die "Failed to parse certificate PEM via keytool: $CERT_INFO"
ACTUAL_FP="$(printf '%s\n' "$CERT_INFO" | awk '/SHA256:/ {print $2; exit}' | tr -d ':[:space:]' | tr 'A-F' 'a-f')"
[[ "$ACTUAL_FP" =~ ^[0-9a-f]{64}$ ]] || die "Unable to read SHA-256 fingerprint from keytool -printcert output"

if [[ "$ACTUAL_FP" != "$NORM_EXPECTED" ]]; then
  echo "ERROR: CA SHA-256 fingerprint mismatch!" >&2
  echo "  expected: $NORM_EXPECTED" >&2
  echo "  actual  : $ACTUAL_FP" >&2
  exit 1
fi
echo "[OK] CA certificate SHA-256 verified: ${ACTUAL_FP:0:16}...${ACTUAL_FP:48:16}"

OUT_DIR="$(dirname "$OUT_FILE")"
mkdir -p "$OUT_DIR"
TMP_OUT="${OUT_FILE}.tmp.$$"
rm -f "$TMP_OUT"
trap 'rm -f "$TMP_OUT"' EXIT

# Clone default JDK cacerts into PKCS12 so both public/default CAs and BPOC CA remain trusted
"$KEYTOOL_BIN" "${KEYTOOL_LOCALE[@]}" -importkeystore \
  -srckeystore "$BASE_CACERTS" \
  -srcstorepass changeit \
  -destkeystore "$TMP_OUT" \
  -deststoretype PKCS12 \
  -deststorepass "$STORE_PASS" \
  -noprompt >/dev/null 2>&1

# Delete existing alias if re-running against an already-patched cacerts
"$KEYTOOL_BIN" "${KEYTOOL_LOCALE[@]}" -delete -alias "$ALIAS" -keystore "$TMP_OUT" -storetype PKCS12 -storepass "$STORE_PASS" >/dev/null 2>&1 || true

"$KEYTOOL_BIN" "${KEYTOOL_LOCALE[@]}" -importcert \
  -alias "$ALIAS" \
  -file "$CA_PEM" \
  -keystore "$TMP_OUT" \
  -storetype PKCS12 \
  -storepass "$STORE_PASS" \
  -trustcacerts \
  -noprompt >/dev/null

# Verify imported entry exists and matches expected SHA-256
VERIFY_OUT="$("$KEYTOOL_BIN" "${KEYTOOL_LOCALE[@]}" -list -v -alias "$ALIAS" -keystore "$TMP_OUT" -storetype PKCS12 -storepass "$STORE_PASS" 2>&1)"
VERIFY_FP="$(printf '%s\n' "$VERIFY_OUT" | awk '/SHA256:/ {print $2; exit}' | tr -d ':[:space:]' | tr 'A-F' 'a-f')"
[[ "$VERIFY_FP" == "$NORM_EXPECTED" ]] || die "Post-import TrustStore verification failed!"

mv -f "$TMP_OUT" "$OUT_FILE"
chmod 0644 "$OUT_FILE" 2>/dev/null || true
trap - EXIT

ENTRY_COUNT="$("$KEYTOOL_BIN" "${KEYTOOL_LOCALE[@]}" -list -keystore "$OUT_FILE" -storetype PKCS12 -storepass "$STORE_PASS" 2>/dev/null | grep -c 'trustedCertEntry' || true)"
echo "[OK] TrustStore built: $OUT_FILE (format=PKCS12, alias=${ALIAS}, totalTrustedCerts=${ENTRY_COUNT})"
echo "[NEXT] Pass in JAVA_TOOL_OPTIONS (never print store password in logs):"
echo "       -Djavax.net.ssl.trustStore=/etc/scs-certs/$(basename "$OUT_FILE") -Djavax.net.ssl.trustStoreType=PKCS12 -Djavax.net.ssl.trustStorePassword=<SECRET>"
