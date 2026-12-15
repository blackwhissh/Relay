#!/usr/bin/env bash
set -euo pipefail
# A dedicated bridge makes these rules specific to job containers.
docker network inspect relay-jobs >/dev/null 2>&1 || docker network create --subnet 172.30.0.0/24 relay-jobs
iptables -N RELAY-JOBS 2>/dev/null || true
iptables -F RELAY-JOBS
iptables -A RELAY-JOBS -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
for cidr in 127.0.0.0/8 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16 169.254.0.0/16; do
  iptables -A RELAY-JOBS -d "$cidr" -j REJECT
done
iptables -A RELAY-JOBS -j RETURN
iptables -C DOCKER-USER -s 172.30.0.0/24 -j RELAY-JOBS 2>/dev/null || iptables -I DOCKER-USER 1 -s 172.30.0.0/24 -j RELAY-JOBS
# Traffic to the host itself follows INPUT, not DOCKER-USER.
iptables -C INPUT -s 172.30.0.0/24 -j REJECT 2>/dev/null || iptables -I INPUT 1 -s 172.30.0.0/24 -j REJECT
