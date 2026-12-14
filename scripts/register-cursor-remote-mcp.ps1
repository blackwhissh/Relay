param(
  [Parameter(Mandatory = $true)][string]$McpPath,
  [Parameter(Mandatory = $true)][string]$SshHost,
  [switch]$Replace
)

$ErrorActionPreference = "Stop"

$cfg = [ordered]@{ mcpServers = [ordered]@{} }
if (Test-Path $McpPath) {
  $raw = Get-Content -LiteralPath $McpPath -Raw
  if ($raw.Trim()) {
    $parsed = $raw | ConvertFrom-Json
    $servers = [ordered]@{}
    if ($parsed.mcpServers) {
      foreach ($prop in $parsed.mcpServers.PSObject.Properties) {
        $servers[$prop.Name] = $prop.Value
      }
    }
    $cfg.mcpServers = $servers
  }
}

if ($cfg.mcpServers.Contains("relay") -and -not $Replace) {
  Write-Host "A relay server already exists in Cursor MCP. Run ConnectRemote.cmd --replace to switch to the Oracle bridge."
  exit 0
}

$cfg.mcpServers["relay"] = [ordered]@{
  command = "ssh"
  args = @(
    "-T",
    $SshHost,
    "RELAY_DATA=/opt/relay/data /opt/jdk/bin/java -jar /opt/relay/relay.jar bridge"
  )
}

$dir = Split-Path -Parent $McpPath
if (-not (Test-Path $dir)) {
  New-Item -ItemType Directory -Force -Path $dir | Out-Null
}

$json = ($cfg | ConvertTo-Json -Depth 8) + "`n"
$utf8 = New-Object System.Text.UTF8Encoding $false
[System.IO.File]::WriteAllText($McpPath, $json, $utf8)
Write-Host "Registered Cursor MCP relay -> ssh $SshHost bridge ($McpPath)"
