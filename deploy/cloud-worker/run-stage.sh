#!/usr/bin/env bash
set -euo pipefail
run=${1:?}
stage=${2:?}
[[ "$run" =~ ^cloud-[a-f0-9]{16}$ ]]
case "$stage" in
  implement) output=implementation.txt; access=write ;;
  review) output=review.json; access=read ;;
  probe) access=write ;;
  *) exit 2 ;;
esac
job="/opt/relay-cloud/runs/$run/job"
ns=$(docker inspect --format '{{.NetworkSettings.SandboxKey}}' relay-job-net)
[[ "$ns" =~ ^/var/run/docker/netns/[a-f0-9]+$ ]]
opts=()
auth=/opt/relay-cloud/auth
if [[ "$stage" == review ]]; then
  opts+=(-p "BindReadOnlyPaths=$job/code:/job/code")
fi
cli=(/usr/local/bin/codex --no-daemon -a never -c 'default_permissions="job"'
  -c 'permissions.job.network={enabled=true,allow_local_binding=true,allow_upstream_proxy=false,domains={"localhost"="allow","127.0.0.1"="allow"}}'
  -c "permissions.job.filesystem={\":root\"=\"read\", \"/job/code\"=\"$access\", \"/job/code/.git\"=\"read\", \"/tmp\"=\"write\", \"/auth/auth.json\"=\"deny\"}")
if [[ "$stage" == probe ]]; then
  # The release probe uses a disposable marker instead of the server login.
  auth="$job/../probe-auth"
  [[ -f "$auth/auth.json" ]]
  opts+=(-p BindReadOnlyPaths=/opt/relay-cloud/check-runtime.py:/probe.py)
  cli=(/bin/sh -ec 'python3 /probe.py; exec "$@"' sh "${cli[@]}" sandbox /bin/sh -ec
    'test ! -s /auth/auth.json; test ! -w .git/config; touch /tmp/probe; mvn -o -q verify')
else
  cli+=(exec --json --ephemeral --ignore-user-config --ignore-rules --output-last-message "/job/$output")
  if [[ "$stage" == review ]]; then cli+=(--output-schema /job/schema.json); fi
  cli+=(-)
fi
exec sudo -n systemd-run --quiet --collect --wait --pipe --unit="relay-$run-$stage" \
  -p User="$(id -u)" -p Group="$(id -g)" -p RootDirectory=/var/lib/relay-agent/current \
  -p WorkingDirectory=/job/code -p "NetworkNamespacePath=$ns" -p PrivatePIDs=yes \
  -p MountAPIVFS=yes -p PrivateDevices=yes -p ProtectSystem=strict -p NoNewPrivileges=yes \
  -p CapabilityBoundingSet= -p RestrictSUIDSGID=yes -p ProtectKernelTunables=yes \
  -p ProtectControlGroups=yes -p ProtectKernelModules=yes -p ProtectClock=yes \
  -p "BindPaths=$job:/job $auth:/auth" \
  -p "BindReadOnlyPaths=/opt/relay-cloud/m2:/maven-cache $job/code/.git:/job/code/.git" "${opts[@]}" \
  -p 'TemporaryFileSystem=/tmp:rw,exec,nosuid,nodev,size=256m,mode=1777' \
  -p MemoryMax=1G -p MemorySwapMax=0 -p CPUQuota=150% -p TasksMax=256 -p RuntimeMaxSec=1800 \
  -E HOME=/tmp/relay-home -E CODEX_HOME=/auth -E JAVA_HOME=/opt/java/openjdk \
  -E PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/bin:/opt/java/openjdk/bin:/usr/share/maven/bin \
  -E 'JAVA_TOOL_OPTIONS=-Xmx256m -Duser.home=/tmp/relay-home -Dmaven.repo.local=/tmp/relay-m2' \
  /bin/sh -ec 'mkdir -p "$HOME"; cp -R /maven-cache /tmp/relay-m2; exec "$@"' sh "${cli[@]}"
