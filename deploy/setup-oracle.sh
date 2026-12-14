#!/usr/bin/env bash
set -euo pipefail

# Bootstrap Relay on Linux (Oracle or GCP). Run as a sudoer, not root.
# Installs Temurin JRE 21 + Caddy from release tarballs (avoids heavy package managers).

if [[ "$(id -u)" -eq 0 ]]; then
  echo "Run as a normal sudo user, not root."
  exit 1
fi

APP_USER=$(whoami)
sudo mkdir -p /opt/relay/data /opt/relay/deploy /opt/jdk
sudo chown -R "$APP_USER:$APP_USER" /opt/relay /opt/jdk

arch=$(uname -m)
case "$arch" in
  x86_64) jdk_arch=x64; caddy_arch=amd64 ;;
  aarch64|arm64) jdk_arch=aarch64; caddy_arch=arm64 ;;
  *) echo "Unsupported arch: $arch"; exit 1 ;;
esac

JAVA_BIN=/opt/jdk/bin/java
if [[ ! -x "$JAVA_BIN" ]] || ! "$JAVA_BIN" -version 2>&1 | grep -q 'version "21'; then
  echo "Installing Temurin JRE 21 tarball..."
  tmp=$(mktemp -d)
  url="https://api.adoptium.net/v3/binary/latest/21/ga/linux/${jdk_arch}/jre/hotspot/normal/eclipse?project=jdk"
  curl -fsSL "$url" -o "$tmp/jre.tgz"
  tar -xzf "$tmp/jre.tgz" -C "$tmp"
  dir=$(find "$tmp" -maxdepth 1 -type d -name 'jdk-21*' | head -1)
  sudo rm -rf /opt/jdk/*
  sudo cp -a "$dir"/. /opt/jdk/
  sudo chown -R "$APP_USER:$APP_USER" /opt/jdk
  rm -rf "$tmp"
  "$JAVA_BIN" -version
fi

if [[ ! -x /usr/bin/caddy ]]; then
  echo "Installing Caddy binary..."
  tmp=$(mktemp -d)
  curl -fsSL "https://github.com/caddyserver/caddy/releases/download/v2.9.1/caddy_2.9.1_linux_${caddy_arch}.tar.gz" -o "$tmp/caddy.tgz"
  tar -xzf "$tmp/caddy.tgz" -C "$tmp"
  sudo install -m 755 "$tmp/caddy" /usr/bin/caddy
  rm -rf "$tmp"
fi

if ! getent passwd caddy >/dev/null; then
  sudo useradd --system --home /var/lib/caddy --shell /usr/sbin/nologin caddy || true
fi
sudo mkdir -p /etc/caddy /var/lib/caddy /var/log/caddy
sudo chown -R caddy:caddy /var/lib/caddy /var/log/caddy

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
if [[ -f "$SCRIPT_DIR/relay.service" ]]; then
  sed -e "s/^User=.*/User=${APP_USER}/" -e "s/^Group=.*/Group=${APP_USER}/" \
    "$SCRIPT_DIR/relay.service" | sudo tee /etc/systemd/system/relay.service >/dev/null
fi
if [[ ! -f /etc/systemd/system/caddy.service ]]; then
  sudo tee /etc/systemd/system/caddy.service >/dev/null <<'UNIT'
[Unit]
Description=Caddy
After=network.target network-online.target
Requires=network-online.target

[Service]
Type=notify
User=caddy
Group=caddy
ExecStart=/usr/bin/caddy run --environ --config /etc/caddy/Caddyfile
ExecReload=/usr/bin/caddy reload --config /etc/caddy/Caddyfile --force
TimeoutStopSec=5s
LimitNOFILE=1048576
LimitNPROC=512
PrivateTmp=true
ProtectSystem=full
AmbientCapabilities=CAP_NET_BIND_SERVICE

[Install]
WantedBy=multi-user.target
UNIT
fi

if [[ -f "$SCRIPT_DIR/Caddyfile.snippet" ]]; then
  if [[ -f /etc/caddy/Caddyfile ]] && grep -q 'relay.karte.ge' /etc/caddy/Caddyfile; then
    :
  elif [[ -f /etc/caddy/Caddyfile ]]; then
    echo "" | sudo tee -a /etc/caddy/Caddyfile >/dev/null
    sudo tee -a /etc/caddy/Caddyfile <"$SCRIPT_DIR/Caddyfile.snippet" >/dev/null
  else
    sudo cp "$SCRIPT_DIR/Caddyfile.snippet" /etc/caddy/Caddyfile
  fi
fi

if command -v firewall-cmd >/dev/null 2>&1 && sudo firewall-cmd --state >/dev/null 2>&1; then
  sudo firewall-cmd --permanent --add-service=http || true
  sudo firewall-cmd --permanent --add-service=https || true
  sudo firewall-cmd --reload || true
fi

sudo systemctl daemon-reload
sudo systemctl enable caddy.service
sudo systemctl restart caddy.service || sudo systemctl start caddy.service
sudo systemctl enable relay.service

echo
echo "Setup complete."
echo "Java: $JAVA_BIN"
echo "Service user: $APP_USER"
echo "1. Ensure /opt/relay/relay.jar exists."
echo "2. Set passphrase (interactive --reset-password, or RELAY_BOOTSTRAP_PASSWORD in /opt/relay/relay.env)."
echo "3. sudo systemctl start relay.service"
echo "4. DNS A relay.karte.ge -> this VM IP; allow TCP 80/443."
