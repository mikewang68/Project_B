#!/usr/bin/env bash
# =============================================================================
# bn2 Offline Build, Self-Test & OCI Export Script for scs-web (linux/amd64)
# Follows: B 项目开发标准流程.md (§2.1 - §2.3) & 服务器详细技术信息.md (§9.2)
# Run as regular bn2 user (NO sudo required).
# =============================================================================
set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

SOURCE_TAR=""
STORE_TAR=""
SOURCE_DIR=""
STORE_DIR=""
PREBUILT_DIST_TAR=""
BASE_IMAGE=""
RUNTIME_LAYER=""
RUNTIME_LAYER_SHA256=""
GIT_COMMIT="unknown"
HARBOR_REPO="harbor.bpoc.internal/bpoc/scs-web"
WORK_ROOT="${PWD}/scs-web-build-$(date +%Y%m%d-%H%M%S)"
KEEP_CONTAINER=0
SKIP_TESTS=0

usage() {
  cat <<'EOF'
Usage: build-scs-web.sh [options]

Source options (choose ONE source mode):
  --source-tar <path>           Path to scs-web-source.tar.gz (requires --store-tar or --store-dir)
  --store-tar <path>            Path to scs-web-pnpm-store-linux-x64.tar.gz
  --source-dir <dir>            Unpacked SCS workspace dir (requires --store-dir or --store-tar)
  --store-dir <dir>             Unpacked pnpm v10 store directory
  --prebuilt-dist-tar <path>    Skip pnpm build and package a verified scs-web-dist.tar.gz directly

Image layer options (choose ONE):
  --runtime-layer <path>        Verified Nginx runtime layer tarball (WMS FROM scratch mode)
  --runtime-layer-sha256 <hex>  Expected SHA-256 of runtime layer (auto-checked if filename is 64-hex)
  --base-image <ref>            Local Podman Nginx base image (e.g. harbor.bpoc.internal/bpoc/scs-web@sha256:...)

Metadata / Output options:
  --git-commit <sha>            Full 40-char Git commit hash for traceability
  --harbor-repo <repo>          Target Harbor repo (default: harbor.bpoc.internal/bpoc/scs-web)
  --work-dir <dir>              Isolated build output directory (default: ./scs-web-build-<timestamp>)
  --skip-tests                  Skip `pnpm test` during offline compile (typecheck & build still run)
  -h, --help                    Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --source-tar) SOURCE_TAR="$2"; shift 2 ;;
    --store-tar) STORE_TAR="$2"; shift 2 ;;
    --source-dir) SOURCE_DIR="$2"; shift 2 ;;
    --store-dir) STORE_DIR="$2"; shift 2 ;;
    --prebuilt-dist-tar) PREBUILT_DIST_TAR="$2"; shift 2 ;;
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
[[ -z "$BASE_IMAGE" && -z "$RUNTIME_LAYER" ]] && die "Must specify either --runtime-layer <tarball> or --base-image <local-image>"

for bin in podman python3 sha256sum curl; do
  command -v "$bin" >/dev/null 2>&1 || die "Required command not found: $bin"
done

mkdir -p "$WORK_ROOT"/{src,store,context,out,logs}
WORK_ROOT="$(cd "$WORK_ROOT" && pwd)"
LOG_FILE="${WORK_ROOT}/logs/build-scs-web.log"
exec > >(tee -a "$LOG_FILE") 2>&1

TEST_CONTAINER=""
cleanup() {
  if [[ -n "$TEST_CONTAINER" && "$KEEP_CONTAINER" -eq 0 ]]; then
    podman rm -f "$TEST_CONTAINER" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

BUILD_DATE="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
echo "== [scs-web] Workdir: $WORK_ROOT"
echo "== [scs-web] User: $(id -un), Podman: $(podman --version)"
podman info --format 'rootless={{.Host.Security.Rootless}} graphRoot={{.Store.GraphRoot}}' || true

# -----------------------------------------------------------------------------
# Step 1: Prepare frontend/dist (offline compile or verified prebuilt archive)
# -----------------------------------------------------------------------------
DIST_SOURCE=""
if [[ -n "$PREBUILT_DIST_TAR" ]]; then
  [[ -f "$PREBUILT_DIST_TAR" ]] || die "Prebuilt dist archive not found: $PREBUILT_DIST_TAR"
  echo "== [1/5] Extracting prebuilt dist archive: $PREBUILT_DIST_TAR"
  mkdir -p "${WORK_ROOT}/prebuilt-dist"
  extract_tar "$PREBUILT_DIST_TAR" "${WORK_ROOT}/prebuilt-dist"
  DIST_SOURCE="${WORK_ROOT}/prebuilt-dist"
else
  for bin in node pnpm; do
    command -v "$bin" >/dev/null 2>&1 || die "Required build tool not found: $bin"
  done
  echo "== [1/5] Node $(node --version), pnpm $(pnpm --version)"

  if [[ -n "$SOURCE_TAR" ]]; then
    [[ -f "$SOURCE_TAR" ]] || die "Source archive not found: $SOURCE_TAR"
    extract_tar "$SOURCE_TAR" "${WORK_ROOT}/src"
    if [[ -f "${WORK_ROOT}/src/SCS/package.json" ]]; then
      SOURCE_DIR="${WORK_ROOT}/src/SCS"
    elif [[ -f "${WORK_ROOT}/src/package.json" ]]; then
      SOURCE_DIR="${WORK_ROOT}/src"
    else
      die "Cannot locate SCS/package.json inside $SOURCE_TAR"
    fi
  fi
  [[ -n "$SOURCE_DIR" && -f "${SOURCE_DIR}/package.json" ]] || die "Provide --source-tar or valid --source-dir"

  if [[ -n "$STORE_TAR" ]]; then
    [[ -f "$STORE_TAR" ]] || die "pnpm store archive not found: $STORE_TAR"
    extract_tar "$STORE_TAR" "${WORK_ROOT}/store"
    # pnpm 10 appends /v10 automatically to --store-dir; point to the parent containing v10/
    if [[ -d "${WORK_ROOT}/store/v10" ]]; then
      STORE_DIR="${WORK_ROOT}/store"
    elif [[ -d "${WORK_ROOT}/store/store/v10" ]]; then
      STORE_DIR="${WORK_ROOT}/store/store"
    else
      STORE_DIR="${WORK_ROOT}/store"
    fi
  fi
  # Normalize if caller passed .../v10 directly via --store-dir
  if [[ -n "$STORE_DIR" && "$(basename "$STORE_DIR")" == "v10" && -d "${STORE_DIR}/files" ]]; then
    STORE_DIR="$(dirname "$STORE_DIR")"
  fi
  [[ -n "$STORE_DIR" && -d "$STORE_DIR" ]] || die "Provide --store-tar or valid --store-dir"

  # Bundles packed on Windows NTFS lose Unix +x bits on pnpm v10 *-exec store entries; restore before linking
  if [[ -d "${STORE_DIR}/v10/files" && -w "${STORE_DIR}/v10/files" ]]; then
    find "${STORE_DIR}/v10/files" -type f -name '*-exec' -exec chmod 0755 {} +
  fi

  echo "== [1/5] Running offline pnpm install + verify + build"
  pushd "$SOURCE_DIR" >/dev/null
  # Prevent pnpm 10.34.10 on bn2 from trying to fetch packageManager=pnpm@10.34.5 over the network
  export CI=true
  pnpm --config.manage-package-manager-versions=false \
    install --offline --frozen-lockfile --ignore-scripts --store-dir "$STORE_DIR"
  pnpm --config.manage-package-manager-versions=false --filter b-project-safety-gate-web typecheck
  if [[ "$SKIP_TESTS" -eq 0 ]]; then
    pnpm --config.manage-package-manager-versions=false --filter b-project-safety-gate-web test
  fi
  pnpm --config.manage-package-manager-versions=false --filter b-project-safety-gate-web build
  popd >/dev/null
  DIST_SOURCE="${SOURCE_DIR}/frontend/dist"
fi

[[ -f "${DIST_SOURCE}/index.html" ]] || die "Build output missing index.html in $DIST_SOURCE"

# -----------------------------------------------------------------------------
# Step 2: Stage container build context (strip *.map, prepare runtime layer)
# -----------------------------------------------------------------------------
echo "== [2/5] Staging build context (stripping *.map files)"
CONTEXT="${WORK_ROOT}/context"
rm -rf "$CONTEXT"
mkdir -p "${CONTEXT}/dist"
cp -a "${DIST_SOURCE}/." "${CONTEXT}/dist/"
find "${CONTEXT}/dist" -type f -name '*.map' -delete

MAP_COUNT="$(find "${CONTEXT}/dist" -type f -name '*.map' | wc -l | tr -d ' ')"
[[ "$MAP_COUNT" == "0" ]] || die "Source map files still present in dist: $MAP_COUNT"
DIST_FILE_COUNT="$(find "${CONTEXT}/dist" -type f | wc -l | tr -d ' ')"
echo "   Staged dist files: $DIST_FILE_COUNT (source maps: 0)"

cp "${SCRIPT_DIR}/nginx.conf" "${CONTEXT}/nginx.conf"
cp "${SCRIPT_DIR}/site.conf" "${CONTEXT}/site.conf"
cp "${SCRIPT_DIR}/.dockerignore" "${CONTEXT}/.dockerignore"
chmod -R a+rX "${CONTEXT}/dist"
chmod 0644 "${CONTEXT}/nginx.conf" "${CONTEXT}/site.conf"

CONTAINERFILE=""
BUILD_ARGS=(
  --build-arg "GIT_COMMIT=${GIT_COMMIT}"
  --build-arg "BUILD_DATE=${BUILD_DATE}"
)

if [[ -n "$RUNTIME_LAYER" ]]; then
  [[ -f "$RUNTIME_LAYER" ]] || die "Runtime layer file not found: $RUNTIME_LAYER"
  ACTUAL_LAYER_SHA="$(sha256sum "$RUNTIME_LAYER" | awk '{print $1}')"
  LAYER_BASENAME="$(basename "$RUNTIME_LAYER")"
  if [[ -z "$RUNTIME_LAYER_SHA256" && "$LAYER_BASENAME" =~ ^[0-9a-f]{64}$ ]]; then
    RUNTIME_LAYER_SHA256="$LAYER_BASENAME"
  fi
  if [[ -n "$RUNTIME_LAYER_SHA256" && "$ACTUAL_LAYER_SHA" != "$RUNTIME_LAYER_SHA256" ]]; then
    die "Runtime layer SHA-256 mismatch: expected=$RUNTIME_LAYER_SHA256 actual=$ACTUAL_LAYER_SHA"
  fi
  echo "   Verified runtime layer SHA-256: $ACTUAL_LAYER_SHA"

  mkdir -p "${CONTEXT}/rootfs"
  extract_tar "$RUNTIME_LAYER" "${CONTEXT}/rootfs"
  # Remove any pre-existing app static assets and site.conf from borrowed runtime layer
  rm -rf "${CONTEXT}/rootfs/usr/share/nginx/html" \
         "${CONTEXT}/rootfs/var/www" \
         "${CONTEXT}/rootfs/www" \
         "${CONTEXT}/rootfs/srv" \
         "${CONTEXT}/rootfs/etc/nginx/site.conf" \
         "${CONTEXT}/rootfs/etc/nginx/conf.d"
  mkdir -p "${CONTEXT}/rootfs/etc/nginx/conf.d" \
           "${CONTEXT}/rootfs/srv/scs-web" \
           "${CONTEXT}/rootfs/tmp"
  chmod 0755 "${CONTEXT}/rootfs/etc/nginx" "${CONTEXT}/rootfs/etc/nginx/conf.d" "${CONTEXT}/rootfs/srv" "${CONTEXT}/rootfs/srv/scs-web"
  chmod 1777 "${CONTEXT}/rootfs/tmp"

  NGINX_BIN=""
  for candidate in usr/sbin/nginx usr/bin/nginx sbin/nginx bin/nginx; do
    if [[ -x "${CONTEXT}/rootfs/${candidate}" ]]; then
      NGINX_BIN="/${candidate}"
      break
    fi
  done
  [[ -n "$NGINX_BIN" ]] || die "Nginx binary not found in extracted runtime layer"
  [[ -f "${CONTEXT}/rootfs/etc/nginx/mime.types" ]] || die "/etc/nginx/mime.types missing in runtime layer"
  echo "   Detected Nginx binary in runtime layer: $NGINX_BIN"

  cp "${SCRIPT_DIR}/Containerfile.scratch" "${CONTEXT}/Containerfile"
  sed -i "s|ENTRYPOINT \[\"/usr/sbin/nginx\"|ENTRYPOINT [\"${NGINX_BIN}\"|" "${CONTEXT}/Containerfile"
  CONTAINERFILE="${CONTEXT}/Containerfile"
  BUILD_ARGS+=(--build-arg "RUNTIME_LAYER_SHA256=${ACTUAL_LAYER_SHA}")
else
  # Verify local base image exists (strictly no network pull)
  podman image exists "$BASE_IMAGE" || die "Local base image not found in Podman store (--pull=never): $BASE_IMAGE"
  cp "${SCRIPT_DIR}/Containerfile" "${CONTEXT}/Containerfile"
  CONTAINERFILE="${CONTEXT}/Containerfile"
  BUILD_ARGS+=(--build-arg "BASE_IMAGE=${BASE_IMAGE}")
fi

# -----------------------------------------------------------------------------
# Step 3: Offline Podman build (linux/amd64, --network=none, --pull=never)
# -----------------------------------------------------------------------------
SHORT_SHA="${GIT_COMMIT:0:12}"
IMAGE="localhost/scs-web:build-${SHORT_SHA}-$(date +%H%M%S)"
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
# Step 4: Loopback container self-test (127.0.0.1 only, read-only rootfs + /tmp)
# -----------------------------------------------------------------------------
FREE_PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')"
TEST_CONTAINER="scs-web-selftest-$$"
echo "== [4/5] Starting loopback self-test container on 127.0.0.1:${FREE_PORT} -> 8080"
podman run -d --name "$TEST_CONTAINER" \
  --user 65534:65534 \
  --read-only \
  --tmpfs /tmp:rw,noexec,nosuid,size=16m \
  -p "127.0.0.1:${FREE_PORT}:8080" \
  "$IMAGE" >/dev/null

ready=0
for _ in $(seq 1 20); do
  if curl -fsS --max-time 2 "http://127.0.0.1:${FREE_PORT}/health/frontend" >/dev/null 2>&1; then
    ready=1
    break
  fi
  sleep 0.5
done
if [[ "$ready" -ne 1 ]]; then
  podman logs "$TEST_CONTAINER" >&2 || true
  die "scs-web self-test container failed to answer /health/frontend"
fi

HEALTH_BODY="$(curl -fsS "http://127.0.0.1:${FREE_PORT}/health/frontend")"
echo "   GET /health/frontend -> $HEALTH_BODY"
[[ "$HEALTH_BODY" == *'"status":"UP"'* ]] || die "Unexpected /health/frontend body: $HEALTH_BODY"

INDEX_HTML="$(curl -fsS "http://127.0.0.1:${FREE_PORT}/")"
[[ "$INDEX_HTML" == *'<div id="app">'* ]] || die "Root page missing <div id=\"app\">"
echo "   GET / -> HTTP 200 (index.html verified)"

for route in /overview /alarms /operations/interlocks; do
  code="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:${FREE_PORT}${route}")"
  [[ "$code" == "200" ]] || die "SPA route ${route} returned HTTP ${code}"
  echo "   GET ${route} -> HTTP 200 (SPA fallback verified)"
done

ASSET_PATH="$(python3 -c 'import re,sys; m=re.search(r"(/assets/[^\"'\''<>]+\.(?:js|css))", sys.stdin.read()); print(m.group(1) if m else "")' <<< "$INDEX_HTML")"
[[ -n "$ASSET_PATH" ]] || die "Could not find hashed /assets/* reference in index.html"
ASSET_CODE="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:${FREE_PORT}${ASSET_PATH}")"
[[ "$ASSET_CODE" == "200" ]] || die "Static asset ${ASSET_PATH} returned HTTP ${ASSET_CODE}"
echo "   GET ${ASSET_PATH} -> HTTP 200"

MAP_CODE="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:${FREE_PORT}${ASSET_PATH}.map")"
[[ "$MAP_CODE" == "404" ]] || die "Source map path ${ASSET_PATH}.map expected 404, got ${MAP_CODE}"
echo "   GET ${ASSET_PATH}.map -> HTTP 404 (source maps blocked)"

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

python3 - "$OCI_DIR" "$RECEIPT_FILE" "$IMAGE" "$HARBOR_REPO" "$GIT_COMMIT" "$BUILD_DATE" "$DIST_FILE_COUNT" "$ASSET_PATH" <<'PYEOF'
import hashlib, json, os, sys

oci_dir, receipt_path, image, harbor_repo, git_commit, build_date, dist_count, sample_asset = sys.argv[1:]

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
manifest_desc = manifests[0]
manifest_digest = manifest_desc["digest"]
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
    "service": "scs-web",
    "platform": "linux/amd64",
    "gitCommit": git_commit,
    "module": "SCS/frontend",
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
    "verification": {
        "distFileCount": int(dist_count),
        "sourceMapCount": 0,
        "selfTestPassed": True,
        "checkedRoutes": ["/", "/overview", "/alarms", "/operations/interlocks", "/health/frontend"],
        "checkedAsset": sample_asset,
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

echo "== [scs-web] SUCCESS: OCI image and receipt.json ready under ${WORK_ROOT}/out"
