param(
  [Parameter(Mandatory = $true)][string]$McpPath,
  [Parameter(Mandatory = $true)][string]$Java,
  [Parameter(Mandatory = $true)][string]$Root,
  [switch]$Replace
)

$ErrorActionPreference = "Stop"
$jar = Join-Path $Root "target\relay.jar"
if (-not (Test-Path $jar)) { throw "Missing $jar" }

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
  Write-Host "A relay server already exists in Cursor MCP. Run ConnectCursor.cmd --replace to switch to this Java build."
  exit 0
}

$cfg.mcpServers["relay"] = [ordered]@{
  command = $Java
  args = @(
    "-Drelay.root=$Root",
    "-jar",
    $jar,
    "bridge"
  )
}

$dir = Split-Path -Parent $McpPath
if (-not (Test-Path $dir)) {
  New-Item -ItemType Directory -Force -Path $dir | Out-Null
}

$json = ($cfg | ConvertTo-Json -Depth 8) + "`n"
$utf8 = New-Object System.Text.UTF8Encoding $false
[System.IO.File]::WriteAllText($McpPath, $json, $utf8)
Write-Host "Registered relay MCP in $McpPath"
