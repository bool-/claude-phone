# Re-pairs the Google Messages bridge on your server from a cURL in the clipboard.
#
# 1. Open a private (incognito) window and sign in at https://messages.google.com/web
# 2. DevTools (F12) > Network, filter "config", right-click the request to messages.google.com
#    > Copy > Copy as cURL (cmd or bash, either works)
# 3. Run:  .\tools\repair-bridge.ps1   and tap the emoji it prints in Google Messages on the phone
# 4. Close the private window WITHOUT signing out (signing out kills the bridge's session)
#
# The cookies go straight from the clipboard to the server over SSH and are never printed.
# The clipboard is cleared afterwards.
param(
    # user@host of the server running the bridge. Set BRIDGE_SSH once.
    [string]$Server = $env:BRIDGE_SSH,
    # Public address of the bridge, for the health check at the end. Set BRIDGE_PUBLIC_URL once;
    # without it the server checks its own local port.
    [string]$BridgeUrl = $env:BRIDGE_PUBLIC_URL
)
if (-not $Server) { throw "Set BRIDGE_SSH (user@host of the bridge server) or pass -Server." }
if (-not $BridgeUrl) { $BridgeUrl = "http://127.0.0.1:8088" }
$BridgeUrl = $BridgeUrl.TrimEnd("/")
$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$curl = Get-Clipboard -Raw
if (-not $curl -or $curl -notmatch "curl" -or $curl -notmatch "messages\.google\.com") {
    Write-Host "The clipboard doesn't hold a cURL for messages.google.com." -ForegroundColor Yellow
    Write-Host "In the private window: DevTools > Network > filter 'config' > right-click > Copy > Copy as cURL."
    exit 1
}
if ($curl -notmatch "OSID") {
    Write-Host "That cURL has no OSID cookie, so the session would die within minutes." -ForegroundColor Yellow
    Write-Host "Copy a request whose URL starts with https://messages.google.com/ (the one named config)."
    exit 1
}

Write-Host "Pairing... watch for the emoji, then tap it in Google Messages on the phone (3 minutes max)."
try {
    $curl | ssh -o ConnectTimeout=10 $Server "cd ~/bridge && docker compose run --rm -T bridge pair"
    $paired = $LASTEXITCODE -eq 0
} finally {
    # Don't leave Google cookies sitting in the clipboard.
    Set-Clipboard -Value " "
}
if (-not $paired) {
    Write-Host "Pairing failed; the old session is untouched. Read the message above." -ForegroundColor Red
    exit 1
}

Write-Host "Paired. Restarting the bridge..."
ssh -o ConnectTimeout=10 $Server "cd ~/bridge && docker compose restart bridge >/dev/null 2>&1; sleep 10; curl -s --max-time 10 $BridgeUrl/health"
Write-Host ""
Write-Host "Now close the private window WITHOUT signing out."
