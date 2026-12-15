#!/usr/bin/env bash
set -euo pipefail
# Materialize the trusted image once. Job services use this read-only filesystem
# so Codex (and Cursor Agent) can create an unprivileged user namespace on the Debian kernel.
image=relay-cloud:0.1
digest=$(docker image inspect --format '{{.Id}}' "$image")
base=/var/lib/relay-agent
root="$base/${digest#sha256:}"
install -d -m 755 "$base"
if [[ ! -d "$root" ]]; then
  tmp=$(mktemp -d "$base/image.XXXXXXXX")
  id=$(docker create "$image")
  trap 'docker rm "$id" >/dev/null' EXIT
  docker export "$id" | tar -xf - -C "$tmp"
  mkdir -p "$tmp/job" "$tmp/auth"
  printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > "$tmp/etc/resolv.conf"
  chmod 755 "$tmp"
  mv -T "$tmp" "$root"
fi
ln -sfn "$root" "$base/current"
if ! docker container inspect relay-job-net >/dev/null 2>&1; then
  docker create --name relay-job-net --network relay-jobs --restart unless-stopped \
    --read-only --cap-drop ALL --security-opt no-new-privileges --pids-limit 8 \
    --user 65534:65534 --entrypoint sleep "$image" infinity >/dev/null
fi
docker start relay-job-net >/dev/null
