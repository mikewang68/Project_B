#!/usr/bin/env bash
# Offline bn2 build only. No SSH, registry write, cluster modification or live credentials.
set -euo pipefail
cd "$(dirname "$0")"
[[ "$(uname -sm)" = "Linux x86_64" && "$(id -u)" != 0 ]] || { echo 'Use a regular bn2 account.' >&2; exit 1; }
[[ "$#" = 0 || ( "$#" = 1 && "$1" = --compile-only ) ]] || exit 2
[[ "$(node -p 'process.versions.node.split(".")[0]')" = 24 && "$(pnpm --version)" = 10.34.10 ]]
for d in store PSMS/node_modules context oci receipt.json; do
  [[ ! -e "$d" ]] || { echo 'Use a fresh unpacked directory.' >&2; exit 1; }
done
sha256sum --quiet -c SHA256SUMS
root="$PWD"
tar -xzf pnpm-store.tgz --no-same-owner
# A store packed on Windows may have lost the POSIX executable bit.
find store/v10/files -type f -name '*-exec' -exec chmod 755 {} +
(
  cd PSMS
  pnpm install --offline --frozen-lockfile --ignore-scripts --store-dir "$root/store"
  app="$(node scripts/build-joint.mjs)"
  node --import tsx scripts/check-ehms.mjs "$app"
  node --import tsx scripts/check-wms-exchange.mjs --bundle "$app"
  node --import tsx scripts/check-scs.mjs "$app" --a1-only
  node --import tsx scripts/check-scs.mjs "$app"
  mkdir "$root/context"
  cp "$app/server.mjs" "$root/context/"
  cp -R "$app/web" "$root/context/"
)
chmod -R a+rX context
if grep -riq 'rocketmq' context; then echo 'Unexpected RocketMQ reference' >&2; exit 1; fi
(cd context && node --input-type=module < ../smoke.mjs)
if [[ "${1:-}" = --compile-only ]]; then echo 'Compile and replay only, no image.'; exit 0; fi
[[ "${NODE_BASE:-}" =~ ^[a-zA-Z0-9._:/-]+@sha256:[0-9a-f]{64}$ ]] || { echo 'Set approved local Node 24 image by digest.' >&2; exit 1; }
[[ "$(podman info --format '{{.Host.Security.Rootless}}')" = true ]]
podman image exists "$NODE_BASE"
image="localhost/psms-joint:$(sha256sum SHA256SUMS | cut -c1-16)"
podman build --network=none --pull=never --platform=linux/amd64 --build-arg "NODE_BASE=$NODE_BASE" -t "$image" -f Containerfile context
podman run --rm --network=none --read-only --tmpfs /tmp:rw,nosuid,nodev,size=64m --cap-drop ALL --entrypoint node -i "$image" --input-type=module < smoke.mjs
podman save --format oci-dir -o oci "$image"
node verify-oci.mjs oci "$image" "$NODE_BASE"
