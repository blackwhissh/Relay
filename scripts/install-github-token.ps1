param([string]$SshHost = 'relay-gcp')

$ErrorActionPreference = 'Stop'
if ($SshHost -notmatch '^[A-Za-z0-9][A-Za-z0-9.-]*$') {
    throw 'Invalid SSH host.'
}

$secureToken = Read-Host 'Paste the new GitHub token (input is hidden)' -AsSecureString
$bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureToken)
$plainToken = $null
try {
    $plainToken = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    if ($plainToken -notmatch '^github_pat_[A-Za-z0-9_]+$') {
        throw 'Expected a fine-grained GitHub token. Nothing was sent.'
    }

    $remote = 'umask 077; IFS= read -r relay_token; case "$relay_token" in github_pat_*) ;; *) exit 2;; esac; file=/opt/relay/relay.env; tmp=$(mktemp /opt/relay/relay.env.XXXXXX) || exit 1; if test -f "$file"; then sed "/^RELAY_GITHUB_TOKEN=/d" "$file" > "$tmp" || exit 1; fi; printf "RELAY_GITHUB_TOKEN=%s\n" "$relay_token" >> "$tmp" || exit 1; chmod 600 "$tmp" && mv "$tmp" "$file" && unset relay_token && sudo -n systemctl restart relay && printf "Token installed; Relay restarted.\n"'
    $start = [Diagnostics.ProcessStartInfo]::new()
    $start.FileName = 'ssh.exe'
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardInput = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    foreach ($arg in @('-T', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=10', $SshHost, $remote)) {
        [void]$start.ArgumentList.Add($arg)
    }
    $process = [Diagnostics.Process]::Start($start)
    try {
        $process.StandardInput.WriteLine($plainToken)
        $process.StandardInput.Close()
        if (-not $process.WaitForExit(30000)) {
            $process.Kill()
            throw 'SSH timed out. Check the server before retrying.'
        }
        $output = $process.StandardOutput.ReadToEnd().Trim()
        if ($process.ExitCode -ne 0) {
            throw ('Installation failed. SSH exit code: ' + $process.ExitCode)
        }
        Write-Output $output
    } finally {
        $process.Dispose()
    }
} finally {
    if ($null -ne $plainToken) { $plainToken = $null }
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    $secureToken.Dispose()
}
