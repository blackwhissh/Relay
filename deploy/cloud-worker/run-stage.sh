#!/usr/bin/env bash
set -euo pipefail
run=${1:?}
stage=${2:?}
agent=${3:-Codex}
[[ "$run" =~ ^cloud-[a-f0-9]{16}$ ]]
case "$agent" in
  Codex|Cursor) ;;
  *) exit 2 ;;
esac
case "$stage" in
  implement) output=implementation.txt; access=write ;;
  review) output=review.json; access=read ;;
  probe) access=write; agent=Codex ;;
  *) exit 2 ;;
esac
job="/opt/relay-cloud/runs/$run/job"
ns=$(docker inspect --format '{{.NetworkSettings.SandboxKey}}' relay-job-net)
[[ "$ns" =~ ^/var/run/docker/netns/[a-f0-9]+$ ]]
opts=()
auth=/opt/relay-cloud/auth
binds=("$job:/job")
env_opts=(-E HOME=/tmp/relay-home -E JAVA_HOME=/opt/java/openjdk
  -E PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/bin:/opt/java/openjdk/bin:/usr/share/maven/bin
  -E 'JAVA_TOOL_OPTIONS=-Xmx256m -Duser.home=/tmp/relay-home -Dmaven.repo.local=/tmp/relay-m2')
cleanup() {
  rm -f "$job/../cursor.env" "$job/../codex.env"
}
trap cleanup EXIT
if [[ "$stage" == review ]]; then
  opts+=(-p "BindReadOnlyPaths=$job/code:/job/code")
fi
model=""
if [[ -f "$job/../model.txt" ]]; then
  model=$(tr -d '\r\n' < "$job/../model.txt")
elif [[ "$agent" == Cursor && -n "${CURSOR_AGENT_MODEL:-}" ]]; then
  model="$CURSOR_AGENT_MODEL"
fi
if [[ "$agent" == Cursor ]]; then
  # Prefer API keys from the supervisor environment so Codex auth.json is never mounted.
  # sudo clears the environment, so write a run-local EnvironmentFile for systemd-run.
  # Fallback: login file only under auth/cursor (XDG_CONFIG_HOME=/auth → /auth/cursor/auth.json).
  if [[ -n "${CURSOR_API_KEY:-}" || -n "${GROK_BUILD_API_KEY:-}" ]]; then
    cursor_env="$job/../cursor.env"
    umask 077
    : > "$cursor_env"
    [[ -n "${CURSOR_API_KEY:-}" ]] && printf 'CURSOR_API_KEY=%s\n' "$CURSOR_API_KEY" >> "$cursor_env"
    [[ -n "${GROK_BUILD_API_KEY:-}" ]] && printf 'GROK_BUILD_API_KEY=%s\n' "$GROK_BUILD_API_KEY" >> "$cursor_env"
    chmod 600 "$cursor_env"
    opts+=(-p "EnvironmentFile=$cursor_env")
  elif [[ -f "$auth/cursor/auth.json" ]]; then
    binds+=("$auth/cursor:/auth/cursor")
    env_opts+=(-E XDG_CONFIG_HOME=/auth)
  else
    echo "Cursor cloud credentials missing (CURSOR_API_KEY or auth/cursor/auth.json)." >&2
    exit 1
  fi
  if [[ "$stage" == review ]]; then
    cli=(/usr/local/bin/agent -p --mode ask --trust --workspace /job/code --output-format stream-json)
  else
    cli=(/usr/local/bin/agent -p --force --trust --workspace /job/code --output-format stream-json)
  fi
  if [[ -n "$model" ]]; then
    cli+=(--model "$model")
  fi

elif [[ "$stage" != probe ]]; then
  if [[ -n "${CODEX_API_KEY:-}" ]]; then
    # API-key path: run-local env file, never mount Codex or Cursor login files.
    codex_env="$job/../codex.env"
    umask 077
    printf 'CODEX_API_KEY=%s\n' "$CODEX_API_KEY" > "$codex_env"
    chmod 600 "$codex_env"
    opts+=(-p "EnvironmentFile=$codex_env")
    env_opts+=(-E CODEX_HOME=/tmp/relay-home)
  else
    # Device-auth fallback mounts only Codex auth.json, not Cursor's auth/cursor directory.
    binds+=("$auth/auth.json:/auth/auth.json")
    env_opts+=(-E CODEX_HOME=/auth)
  fi
  cli=(/usr/local/bin/codex --no-daemon -a never -c 'default_permissions="job"'
    -c 'permissions.job.network={enabled=true,allow_local_binding=true,allow_upstream_proxy=false,domains={"localhost"="allow","127.0.0.1"="allow"}}'
    -c "permissions.job.filesystem={\":root\"=\"read\", \"/job/code\"=\"$access\", \"/job/code/.git\"=\"read\", \"/tmp\"=\"write\", \"/auth/auth.json\"=\"deny\"}")
  if [[ -n "$model" ]]; then
    cli+=(--model "$model")
  fi
fi
if [[ "$stage" == probe ]]; then
  # The release probe uses a disposable marker instead of the server login.
  auth="$job/../probe-auth"
  [[ -f "$auth/auth.json" ]]
  binds=("$job:/job" "$auth:/auth")
  opts+=(-p BindReadOnlyPaths=/opt/relay-cloud/check-runtime.py:/probe.py)
  cli=(/bin/sh -ec 'python3 /probe.py; exec "$@"' sh /usr/local/bin/codex --no-daemon -a never -c 'default_permissions="job"'
    -c 'permissions.job.network={enabled=true,allow_local_binding=true,allow_upstream_proxy=false,domains={"localhost"="allow","127.0.0.1"="allow"}}'
    -c "permissions.job.filesystem={\":root\"=\"read\", \"/job/code\"=\"write\", \"/job/code/.git\"=\"read\", \"/tmp\"=\"write\", \"/auth/auth.json\"=\"deny\"}"
    sandbox /bin/sh -ec
    'test ! -s /auth/auth.json; test ! -w .git/config; touch /tmp/probe; mvn -o -q verify')
elif [[ "$agent" == Codex ]]; then
  cli+=(exec --json --ephemeral --ignore-user-config --ignore-rules --output-last-message "/job/$output")
  if [[ "$stage" == review ]]; then cli+=(--output-schema /job/schema.json); fi
  cli+=(-)
fi
# Cursor print mode reads the prompt from stdin (no trailing "-").
bind_args=(-p "BindPaths=${binds[*]}")
exec sudo -n systemd-run --quiet --collect --wait --pipe --unit="relay-$run-$stage" \
  -p User="$(id -u)" -p Group="$(id -g)" -p RootDirectory=/var/lib/relay-agent/current \
  -p WorkingDirectory=/job/code -p "NetworkNamespacePath=$ns" -p PrivatePIDs=yes \
  -p MountAPIVFS=yes -p PrivateDevices=yes -p ProtectSystem=strict -p NoNewPrivileges=yes \
  -p CapabilityBoundingSet= -p RestrictSUIDSGID=yes -p ProtectKernelTunables=yes \
  -p ProtectControlGroups=yes -p ProtectKernelModules=yes -p ProtectClock=yes \
  "${bind_args[@]}" \
  -p "BindReadOnlyPaths=/opt/relay-cloud/m2:/maven-cache $job/code/.git:/job/code/.git" "${opts[@]}" \
  -p 'TemporaryFileSystem=/tmp:rw,exec,nosuid,nodev,size=256m,mode=1777' \
  -p MemoryMax=1G -p MemorySwapMax=0 -p CPUQuota=150% -p TasksMax=256 -p RuntimeMaxSec=1800 \
  "${env_opts[@]}" \
  /bin/sh -ec 'mkdir -p "$HOME"; cp -R /maven-cache /tmp/relay-m2; exec "$@"' sh "${cli[@]}"
