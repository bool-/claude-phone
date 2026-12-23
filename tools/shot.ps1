# Typed silent test turn plus a screenshot of the card once it has answered.
#   .\tools\shot.ps1 "what's the weather" -Out weather.png
# Saves to logs/shots/<Out>. Waits for the turn to finish (first_speech/turn_done in the log), then
# for the card to settle. Never ask it to text or call anyone: requests run for real.
param(
    [Parameter(Mandatory = $true, Position = 0)][string]$Text,
    [Parameter(Mandatory = $true)][string]$Out,
    [int]$WaitSec = 20,
    [int]$SettleMs = 1500
)

$ErrorActionPreference = 'Stop'
# Never interrupt the owner: bail out while they're using Claude Phone.
. (Join-Path $PSScriptRoot 'idle-check.ps1')
$dir = Join-Path $PSScriptRoot '..\logs\shots'
New-Item -ItemType Directory -Force $dir | Out-Null
$quoted = "'" + ($Text -replace "'", "'\''") + "'"
$before = (adb shell "run-as lol.fucking.phone sh -c 'cat files/convlog/*.jsonl 2>/dev/null | grep -c turn_done'" 2>$null)
adb shell "am start -n lol.fucking.phone/.ui.TakeoverActivityFromShell --es text $quoted" | Out-Null
$deadline = (Get-Date).AddSeconds($WaitSec)
do {
    Start-Sleep -Milliseconds 400
    $now = (adb shell "run-as lol.fucking.phone sh -c 'cat files/convlog/*.jsonl 2>/dev/null | grep -c turn_done'" 2>$null)
} while ($now -eq $before -and (Get-Date) -lt $deadline)
Start-Sleep -Milliseconds $SettleMs
$path = Join-Path $dir $Out
cmd /c "adb exec-out screencap -p > `"$path`""
"saved $path"
