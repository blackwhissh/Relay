#!/usr/bin/env bash
set -euo pipefail
# Run after copying this folder to /opt/relay-cloud and relay.jar alongside it.
cd /opt/relay-cloud
test -f relay.jar
test -f /opt/relay/relay.env
command -v docker >/dev/null
command -v git >/dev/null
mkdir -p auth runs image m2
chmod 700 /opt/relay-cloud auth runs
cp Dockerfile image/Dockerfile
docker build -t relay-cloud:0.1 image
sudo install -m 644 relay-cloud-network.service relay-cloud-worker.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now relay-cloud-network.service
sudo bash prepare-runtime.sh
# Projects retain Local execution until explicitly switched in project settings.
sudo systemctl enable --now relay-cloud-worker.service
