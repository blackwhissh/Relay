param(
  [string]$SshHost = "karte",
  [string]$LocalJar = ""
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
if (-not $LocalJar) { $LocalJar = Join-Path $root "target\relay.jar" }

Write-Host "Checking SSH $SshHost ..."
ssh -o ConnectTimeout=20 -o BatchMode=yes $SshHost "echo ok" | Out-Null
if ($LASTEXITCODE -ne 0) {
  throw "Cannot reach $SshHost. Start the Oracle VM and confirm ssh $SshHost works."
}

if (-not (Test-Path $LocalJar)) {
  Write-Host "Building jar..."
  Push-Location $root
  try { mvn -q -DskipTests package } finally { Pop-Location }
}

Write-Host "Uploading jar and deploy files..."
ssh $SshHost "sudo mkdir -p /opt/relay/deploy /opt/relay/data /opt/jdk && sudo chown -R opc:opc /opt/relay /opt/jdk"
# Prefer SFTP-style scp; fail fast if the link drops
scp -o ConnectTimeout=30 $LocalJar "${SshHost}:/opt/relay/relay.jar"
if ($LASTEXITCODE -ne 0) { throw "scp jar failed" }
scp -o ConnectTimeout=30 `
  (Join-Path $root "deploy\relay.service"),
  (Join-Path $root "deploy\Caddyfile.snippet"),
  (Join-Path $root "deploy\setup-oracle.sh") `
  "${SshHost}:/opt/relay/deploy/"
if ($LASTEXITCODE -ne 0) { throw "scp deploy files failed" }

Write-Host "Running setup-oracle.sh (Temurin tarball + Caddy binary, no dnf)..."
ssh -o ServerAliveInterval=15 -o ServerAliveCountMax=12 $SshHost "chmod +x /opt/relay/deploy/setup-oracle.sh && bash /opt/relay/deploy/setup-oracle.sh"
if ($LASTEXITCODE -ne 0) { throw "setup-oracle.sh failed" }

Write-Host ""
Write-Host "Next (interactive on the VM):"
Write-Host "  ssh -t $SshHost"
Write-Host "  sudo systemctl stop relay.service || true"
Write-Host "  cd /opt/relay && RELAY_HOST=relay.karte.ge RELAY_DATA=/opt/relay/data java -jar relay.jar server --reset-password"
Write-Host "  sudo systemctl start relay.service"
Write-Host "DNS: A record relay.karte.ge -> VM public IP; OCI allow 80/443."
