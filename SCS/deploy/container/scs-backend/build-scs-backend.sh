#!/usr/bin/env bash
# =============================================================================
# bn2 Offline Build, Zero-RocketMQ Audit, Self-Test & OCI Export Script
# for scs backend (safety-gate-service, linux/amd64, port 18082)
# Follows: B 项目开发标准流程.md (§2, §4.2) & 服务器详细技术信息.md (§7, §9)
# Run as regular bn2 user (NO sudo required).
# =============================================================================
set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

SOURCE_TAR=""
M2_TAR=""
SOURCE_DIR=""
M2_DIR=""
PREBUILT_JAR=""
JAR_SHA256_EXPECTED=""
BASE_IMAGE=""
RUNTIME_LAYER=""
RUNTIME_LAYER_SHA256=""
GIT_COMMIT="unknown"
HARBOR_REPO="harbor.bpoc.internal/bpoc/scs-api"
WORK_ROOT="${PWD}/scs-backend-build-$(date +%Y%m%d-%H%M%S)"
SKIP_TESTS=0

usage() {
  cat <<'EOF'
Usage: build-scs-backend.sh [options]

Artifact options (choose ONE mode):
  --source-tar <path>           Path to scs-backend-source.tar.gz (contains IAM/context-client + SCS/backend)
  --m2-tar <path>               Path to scs-backend-m2-repo.tar.gz (isolated offline Maven repository)
  --source-dir <dir>            Unpacked repo dir containing IAM/context-client and SCS/backend
  --m2-dir <dir>                Unpacked offline Maven repository dir
  --prebuilt-jar <path>         Package an already-built safety-gate-service.jar (still runs Zero-RocketMQ audit)
  --jar-sha256 <hex>            Expected SHA-256 of --prebuilt-jar

Image layer options (choose ONE):
  --base-image <ref>            Local Podman Java 17 JRE/JDK base image (--pull=never)
  --runtime-layer <path>        Verified Java 17 JRE rootfs layer tarball (FROM scratch mode)
  --runtime-layer-sha256 <hex>  Expected SHA-256 of runtime layer (auto-checked if filename is 64-hex)

Metadata / Output options:
  --git-commit <sha>            Full 40-char Git commit hash for traceability
  --harbor-repo <repo>          Target Harbor repo (default: harbor.bpoc.internal/bpoc/scs-api)
  --work-dir <dir>              Isolated build output directory (default: ./scs-backend-build-<timestamp>)
  --skip-tests                  Pass -DskipTests during offline Maven package (dependency:tree + JAR audit still run)
  -h, --help                    Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --source-tar) SOURCE_TAR="$2"; shift 2 ;;
    --m2-tar) M2_TAR="$2"; shift 2 ;;
    --source-dir) SOURCE_DIR="$2"; shift 2 ;;
    --m2-dir) M2_DIR="$2"; shift 2 ;;
    --prebuilt-jar) PREBUILT_JAR="$2"; shift 2 ;;
    --jar-sha256) JAR_SHA256_EXPECTED="$2"; shift 2 ;;
    --base-image) BASE_IMAGE="$2"; shift 2 ;;
    --runtime-layer) RUNTIME_LAYER="$2"; shift 2 ;;
    --runtime-layer-sha256) RUNTIME_LAYER_SHA256="$2"; shift 2 ;;
    --git-commit) GIT_COMMIT="$2"; shift 2 ;;
    --harbor-repo) HARBOR_REPO="$2"; shift 2 ;;
    --work-dir) WORK_ROOT="$2"; shift 2 ;;
    --skip-tests) SKIP_TESTS=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: Unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

die() { echo "ERROR: $*" >&2; exit 1; }

extract_tar() {
  local archive="$1"
  local dest="$2"
  mkdir -p "$dest"
  if command -v tar >/dev/null 2>&1; then
    tar -xf "$archive" -C "$dest"
  else
    python3 - "$archive" "$dest" <<'PYTAR'
import os, sys, tarfile
archive, dest = sys.argv[1], sys.argv[2]
dest_abs = os.path.abspath(dest)
with tarfile.open(archive, "r:*") as tf:
    for member in tf.getmembers():
        target = os.path.abspath(os.path.join(dest_abs, member.name))
        if target != dest_abs and not target.startswith(dest_abs + os.sep):
            raise RuntimeError(f"Unsafe tar entry path: {member.name}")
    tf.extractall(dest_abs)
PYTAR
  fi
}

[[ -n "$BASE_IMAGE" && -n "$RUNTIME_LAYER" ]] && die "Specify only ONE of --base-image or --runtime-layer"
[[ -z "$BASE_IMAGE" && -z "$RUNTIME_LAYER" ]] && die "Must specify either --base-image <local-java17-image> or --runtime-layer <tarball>"

for bin in podman python3 sha256sum curl; do
  command -v "$bin" >/dev/null 2>&1 || die "Required command not found: $bin"
done

mkdir -p "$WORK_ROOT"/{src,m2,context,out,logs}
WORK_ROOT="$(cd "$WORK_ROOT" && pwd)"
LOG_FILE="${WORK_ROOT}/logs/build-scs-backend.log"
exec > >(tee -a "$LOG_FILE") 2>&1

TEST_CONTAINER=""
cleanup() {
  if [[ -n "$TEST_CONTAINER" ]]; then
    podman rm -f "$TEST_CONTAINER" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

BUILD_DATE="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
echo "== [scs-backend] Workdir: $WORK_ROOT"
echo "== [scs-backend] User: $(id -un), Podman: $(podman --version)"
podman info --format 'rootless={{.Host.Security.Rootless}} graphRoot={{.Store.GraphRoot}}' || true

# -----------------------------------------------------------------------------
# Step 1: Produce or verify safety-gate-service.jar
# -----------------------------------------------------------------------------
TARGET_JAR=""
DEP_TREE_VERIFIED=false

if [[ -n "$PREBUILT_JAR" ]]; then
  [[ -f "$PREBUILT_JAR" ]] || die "Prebuilt JAR not found: $PREBUILT_JAR"
  TARGET_JAR="$PREBUILT_JAR"
  ACTUAL_JAR_SHA="$(sha256sum "$TARGET_JAR" | awk '{print $1}')"
  if [[ -n "$JAR_SHA256_EXPECTED" && "$ACTUAL_JAR_SHA" != "$JAR_SHA256_EXPECTED" ]]; then
    die "JAR SHA-256 mismatch: expected=$JAR_SHA256_EXPECTED actual=$ACTUAL_JAR_SHA"
  fi
  echo "== [1/5] Using prebuilt JAR: $TARGET_JAR (sha256=$ACTUAL_JAR_SHA)"
else
  for bin in java mvn; do
    command -v "$bin" >/dev/null 2>&1 || die "Source build requires $bin (or pass --prebuilt-jar if bn2 lacks Maven/JDK)"
  done
  java -version 2>&1 | head -n 1
  mvn -version | head -n 1

  if [[ -n "$SOURCE_TAR" ]]; then
    [[ -f "$SOURCE_TAR" ]] || die "Source archive not found: $SOURCE_TAR"
    extract_tar "$SOURCE_TAR" "${WORK_ROOT}/src"
    SOURCE_DIR="${WORK_ROOT}/src"
  fi
  [[ -n "$SOURCE_DIR" && -f "${SOURCE_DIR}/SCS/backend/pom.xml" ]] || die "Missing SCS/backend/pom.xml under source dir"
  [[ -f "${SOURCE_DIR}/IAM/context-client/pom.xml" ]] || die "Missing IAM/context-client/pom.xml under source dir"

  if [[ -n "$M2_TAR" ]]; then
    [[ -f "$M2_TAR" ]] || die "Maven offline repo archive not found: $M2_TAR"
    extract_tar "$M2_TAR" "${WORK_ROOT}/m2"
    if [[ -d "${WORK_ROOT}/m2/repository" ]]; then
      M2_DIR="${WORK_ROOT}/m2/repository"
    else
      M2_DIR="${WORK_ROOT}/m2"
    fi
  fi
  [[ -n "$M2_DIR" && -d "$M2_DIR" ]] || die "Provide --m2-tar or valid --m2-dir for offline Maven build"

  # Hard gate: offline m2 repo must not contain RocketMQ artifacts
  if find "$M2_DIR" -iname '*rocketmq*' | grep -q .; then
    die "RocketMQ artifacts found inside offline Maven repo $M2_DIR"
  fi

  echo "== [1/5] Offline Maven install of IAM/context-client + SCS/backend package"
  mvn -B -o -Dmaven.repo.local="$M2_DIR" \
    -f "${SOURCE_DIR}/IAM/context-client/pom.xml" \
    clean install -DskipTests

  DEP_TREE_OUT="${WORK_ROOT}/logs/dependency-tree.txt"
  mvn -B -o -Dmaven.repo.local="$M2_DIR" \
    -f "${SOURCE_DIR}/SCS/backend/pom.xml" \
    dependency:tree > "$DEP_TREE_OUT"
  if grep -qi 'rocketmq' "$DEP_TREE_OUT"; then
    grep -i 'rocketmq' "$DEP_TREE_OUT" >&2
    die "RocketMQ detected in Maven dependency:tree!"
  fi
  DEP_TREE_VERIFIED=true
  echo "   dependency:tree RocketMQ hits: 0"

  MVN_EXTRA=()
  if [[ "$SKIP_TESTS" -eq 1 ]]; then
    MVN_EXTRA+=(-DskipTests)
  fi
  mvn -B -o -Dmaven.repo.local="$M2_DIR" \
    -f "${SOURCE_DIR}/SCS/backend/pom.xml" \
    clean package "${MVN_EXTRA[@]}"

  TARGET_JAR="${SOURCE_DIR}/SCS/backend/target/safety-gate-service.jar"
  [[ -f "$TARGET_JAR" ]] || die "Expected JAR not produced at $TARGET_JAR"
fi

# -----------------------------------------------------------------------------
# Step 2: Mandatory Zero-RocketMQ JAR audit & build context staging
# -----------------------------------------------------------------------------
JAR_SHA256="$(sha256sum "$TARGET_JAR" | awk '{print $1}')"
echo "== [2/5] Auditing JAR for zero RocketMQ residue (sha256=$JAR_SHA256)"
python3 - "$TARGET_JAR" <<'PYEOF'
import sys, zipfile

jar_path = sys.argv[1]
with zipfile.ZipFile(jar_path, "r") as zf:
    names = zf.namelist()
    has_boot = any(n.startswith("BOOT-INF/classes/") for n in names)
    assert has_boot, f"Not an executable Spring Boot JAR: {jar_path}"
    hits = [n for n in names if "rocketmq" in n.lower()]
    if hits:
        print("FAIL: RocketMQ residue inside JAR:", file=sys.stderr)
        for h in hits[:30]:
            print("  -", h, file=sys.stderr)
        sys.exit(1)
    lib_jars = [n for n in names if n.startswith("BOOT-INF/lib/") and n.endswith(".jar")]
    print(f"   JAR audit PASS: BOOT-INF/lib={len(lib_jars)} jars, RocketMQ entries=0")
PYEOF

CONTEXT="${WORK_ROOT}/context"
rm -rf "$CONTEXT"
mkdir -p "$CONTEXT"
cp "$TARGET_JAR" "${CONTEXT}/safety-gate-service.jar"
chmod 0444 "${CONTEXT}/safety-gate-service.jar"
cp "${SCRIPT_DIR}/.dockerignore" "${CONTEXT}/.dockerignore"

CONTAINERFILE=""
BUILD_ARGS=(
  --build-arg "GIT_COMMIT=${GIT_COMMIT}"
  --build-arg "BUILD_DATE=${BUILD_DATE}"
  --build-arg "JAR_SHA256=${JAR_SHA256}"
)

if [[ -n "$RUNTIME_LAYER" ]]; then
  [[ -f "$RUNTIME_LAYER" ]] || die "Runtime layer tarball not found: $RUNTIME_LAYER"
  ACTUAL_LAYER_SHA="$(sha256sum "$RUNTIME_LAYER" | awk '{print $1}')"
  LAYER_BASENAME="$(basename "$RUNTIME_LAYER")"
  if [[ -z "$RUNTIME_LAYER_SHA256" && "$LAYER_BASENAME" =~ ^[0-9a-f]{64}$ ]]; then
    RUNTIME_LAYER_SHA256="$LAYER_BASENAME"
  fi
  if [[ -n "$RUNTIME_LAYER_SHA256" && "$ACTUAL_LAYER_SHA" != "$RUNTIME_LAYER_SHA256" ]]; then
    die "Runtime layer SHA-256 mismatch: expected=$RUNTIME_LAYER_SHA256 actual=$ACTUAL_LAYER_SHA"
  fi

  mkdir -p "${CONTEXT}/rootfs"
  extract_tar "$RUNTIME_LAYER" "${CONTEXT}/rootfs"
  mkdir -p "${CONTEXT}/rootfs/tmp" "${CONTEXT}/rootfs/app"
  chmod 0755 "${CONTEXT}/rootfs/app"
  chmod 1777 "${CONTEXT}/rootfs/tmp"

  JAVA_BIN=""
  for candidate in opt/java17/bin/java opt/java/openjdk/bin/java usr/lib/jvm/java-17/bin/java usr/bin/java; do
    if [[ -x "${CONTEXT}/rootfs/${candidate}" ]]; then
      JAVA_BIN="/${candidate}"
      break
    fi
  done
  [[ -n "$JAVA_BIN" ]] || die "Java binary not found in extracted runtime layer"
  echo "   Detected Java binary in runtime layer: $JAVA_BIN"

  cp "${SCRIPT_DIR}/Containerfile.scratch" "${CONTEXT}/Containerfile"
  sed -i "s|ENTRYPOINT \[\"/usr/bin/java\"|ENTRYPOINT [\"${JAVA_BIN}\"|" "${CONTEXT}/Containerfile"
  CONTAINERFILE="${CONTEXT}/Containerfile"
  BUILD_ARGS+=(--build-arg "RUNTIME_LAYER_SHA256=${ACTUAL_LAYER_SHA}")
else
  podman image exists "$BASE_IMAGE" || die "Local Java 17 base image not found in Podman store (--pull=never): $BASE_IMAGE"
  cp "${SCRIPT_DIR}/Containerfile" "${CONTEXT}/Containerfile"
  CONTAINERFILE="${CONTEXT}/Containerfile"
  BUILD_ARGS+=(--build-arg "BASE_IMAGE=${BASE_IMAGE}")
fi

# -----------------------------------------------------------------------------
# Step 3: Offline Podman build (linux/amd64, --network=none, --pull=never)
# -----------------------------------------------------------------------------
SHORT_SHA="${GIT_COMMIT:0:12}"
IMAGE="localhost/scs-api:build-${SHORT_SHA}-$(date +%H%M%S)"
echo "== [3/5] Building image offline: $IMAGE"
podman build \
  --network=none \
  --pull=never \
  --platform=linux/amd64 \
  "${BUILD_ARGS[@]}" \
  -f "$CONTAINERFILE" \
  -t "$IMAGE" \
  "$CONTEXT"

# -----------------------------------------------------------------------------
# Step 4: Isolated loopback self-test on bn2 (no external DB/Redis touched)
# -----------------------------------------------------------------------------
FREE_PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')"
TEST_CONTAINER="scs-backend-selftest-$$"
echo "== [4/5] Starting loopback self-test container on 127.0.0.1:${FREE_PORT} -> 18082"
podman run -d --name "$TEST_CONTAINER" \
  --user 65532:65532 \
  --read-only \
  --tmpfs /tmp:rw,noexec,nosuid,size=64m \
  -p "127.0.0.1:${FREE_PORT}:18082" \
  -e SPRING_PROFILES_ACTIVE=dev \
  -e SERVER_PORT=18082 \
  -e APP_SECURITY_ENABLED=false \
  -e APP_DEMO_SEED_ENABLED=true \
  -e APP_DEMO_SIMULATOR_ENABLED=false \
  -e OPENGAUSS_HOST=127.0.0.1 \
  -e OPENGAUSS_PORT=1 \
  -e KVROCKS_HOST=127.0.0.1 \
  -e KVROCKS_PORT=1 \
  -e OPENGEMINI_ENABLED=false \
  "$IMAGE" >/dev/null

live_ok=0
for _ in $(seq 1 45); do
  if curl -fsS --max-time 2 "http://127.0.0.1:${FREE_PORT}/health/live" >/dev/null 2>&1; then
    live_ok=1
    break
  fi
  sleep 1
done
if [[ "$live_ok" -ne 1 ]]; then
  podman logs "$TEST_CONTAINER" >&2 || true
  die "scs-backend self-test container failed to answer /health/live within 45s"
fi

LIVE_JSON="$(curl -fsS "http://127.0.0.1:${FREE_PORT}/health/live")"
READY_JSON="$(curl -s "http://127.0.0.1:${FREE_PORT}/health/ready")"
DICT_JSON="$(curl -fsS "http://127.0.0.1:${FREE_PORT}/api/v1/meta/dictionaries?keys=areas")"
OPS_JSON="$(curl -fsS "http://127.0.0.1:${FREE_PORT}/api/v1/ops/overview")"

python3 - "$LIVE_JSON" "$READY_JSON" "$DICT_JSON" "$OPS_JSON" <<'PYEOF'
import json, sys

live = json.loads(sys.argv[1])
ready = json.loads(sys.argv[2])
dicts = json.loads(sys.argv[3])
ops = json.loads(sys.argv[4])

assert live.get("status") == "UP", f"Unexpected /health/live: {live}"
comps = ready.get("components") or {}
assert comps.get("application") == "UP", f"Unexpected readiness application: {ready}"
assert "rocketmq" not in comps, f"RocketMQ component must be absent from /health/ready: {ready}"
assert len(dicts.get("areas") or []) == 12, f"Unexpected areas count: {dicts}"
ops_comps = ops.get("components") or []
assert len(ops_comps) == 5, f"Expected 5 ops components, got {len(ops_comps)}: {ops_comps}"
assert not any(c.get("key") == "MQ" or "rocket" in str(c).lower() for c in ops_comps), \
    f"RocketMQ component leaked in /api/v1/ops/overview: {ops_comps}"

print("   Self-test PASS: /health/live=UP, /health/ready rocketmq=ABSENT, /meta/dictionaries=12 areas, /ops/overview=5 components")
PYEOF

podman rm -f "$TEST_CONTAINER" >/dev/null
TEST_CONTAINER=""

# -----------------------------------------------------------------------------
# Step 5: Export OCI directory, verify every blob digest, write receipt.json
# -----------------------------------------------------------------------------
OCI_DIR="${WORK_ROOT}/out/oci"
RECEIPT_FILE="${WORK_ROOT}/out/receipt.json"
echo "== [5/5] Exporting OCI archive to $OCI_DIR"
rm -rf "$OCI_DIR"
podman save --format oci-dir -o "$OCI_DIR" "$IMAGE"

python3 - "$OCI_DIR" "$RECEIPT_FILE" "$IMAGE" "$HARBOR_REPO" "$GIT_COMMIT" "$BUILD_DATE" "$JAR_SHA256" "$DEP_TREE_VERIFIED" <<'PYEOF'
import hashlib, json, os, sys

oci_dir, receipt_path, image, harbor_repo, git_commit, build_date, jar_sha256, dep_tree_verified = sys.argv[1:]

def verify_blob(digest):
    algo, hexval = digest.split(":", 1)
    assert algo == "sha256", f"Unsupported digest algo: {algo}"
    blob_path = os.path.join(oci_dir, "blobs", "sha256", hexval)
    assert os.path.isfile(blob_path), f"Missing blob: {blob_path}"
    h = hashlib.sha256()
    size = 0
    with open(blob_path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
            size += len(chunk)
    actual = h.hexdigest()
    assert actual == hexval, f"Blob digest mismatch for {digest}: actual={actual}"
    return blob_path, size

with open(os.path.join(oci_dir, "index.json"), "r", encoding="utf-8") as f:
    index = json.load(f)

manifests = index.get("manifests") or []
assert len(manifests) == 1, f"Expected 1 manifest in index.json, found {len(manifests)}"
manifest_digest = manifests[0]["digest"]
manifest_path, manifest_size = verify_blob(manifest_digest)

with open(manifest_path, "r", encoding="utf-8") as f:
    manifest = json.load(f)

config_digest = manifest["config"]["digest"]
_, config_size = verify_blob(config_digest)

layers = []
for layer in manifest.get("layers", []):
    ld = layer["digest"]
    _, lsize = verify_blob(ld)
    layers.append({
        "mediaType": layer.get("mediaType"),
        "digest": ld,
        "size": lsize,
    })

manifest_hex = manifest_digest.split(":", 1)[1]
release_tag = f"release-{manifest_hex[:16]}"

receipt = {
    "service": "scs-api",
    "platform": "linux/amd64",
    "gitCommit": git_commit,
    "module": "SCS/backend",
    "buildDate": build_date,
    "localImage": image,
    "harborRepository": harbor_repo,
    "releaseTag": release_tag,
    "deployImageRef": f"{harbor_repo}@{manifest_digest}",
    "manifestDigest": manifest_digest,
    "manifestSize": manifest_size,
    "configDigest": config_digest,
    "configSize": config_size,
    "layers": layers,
    "artifacts": {
        "jarName": "safety-gate-service.jar",
        "jarSha256": jar_sha256,
    },
    "verification": {
        "zeroRocketmqJarAuditPassed": True,
        "dependencyTreeVerified": dep_tree_verified == "true",
        "selfTestPassed": True,
        "checkedEndpoints": ["/health/live", "/health/ready", "/api/v1/meta/dictionaries?keys=areas", "/api/v1/ops/overview"],
        "allOciBlobsDigestVerified": True,
    },
}

with open(receipt_path, "w", encoding="utf-8") as f:
    json.dump(receipt, f, indent=2, ensure_ascii=False)
    f.write("\n")

print(f"   Manifest Digest : {manifest_digest}")
print(f"   Release Tag     : {release_tag}")
print(f"   Deploy Ref      : {harbor_repo}@{manifest_digest}")
print(f"   Receipt Written : {receipt_path}")
PYEOF

echo "== [scs-backend] SUCCESS: OCI image and receipt.json ready under ${WORK_ROOT}/out"
