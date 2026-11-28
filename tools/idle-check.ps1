# Refuses to go on while the owner is using Claude Phone: their card is on screen, or they started a
# session in the last 90 seconds. Only the owner's sessions count ("Hey Google" = HOTWORD, the side key
# = SIDE_KEY); typed test sessions from ask.ps1/shot.ps1 start as MANUAL and never block the next test.
# Dot-source it at the top of any script that installs, launches or taps.
#   . (Join-Path $PSScriptRoot 'idle-check.ps1')
param([int]$QuietSec = 90)

$starts = adb shell "run-as lol.fucking.phone sh -c 'cat files/convlog/*.jsonl 2>/dev/null | grep session_start | tail -40'" 2>$null
$owner = @($starts | Where-Object { $_ -match '"entry":"(HOTWORD|SIDE_KEY)"' }) | Select-Object -Last 1
$latest = @($starts) | Select-Object -Last 1

$focus = adb shell "dumpsys window | grep -m1 mCurrentFocus" 2>$null
if ($focus -match 'TakeoverActivity' -and $latest -notmatch '"entry":"MANUAL"') {
    throw "Claude Phone's card is on screen right now; not touching the phone."
}
if ($owner -match '"ts":"([^"]+)"') {
    $age = ((Get-Date) - [DateTimeOffset]::Parse($Matches[1]).LocalDateTime).TotalSeconds
    if ($age -lt $QuietSec) {
        throw ("Claude Phone was used {0:N0} s ago; wait for {1} s of quiet before touching the phone." -f $age, $QuietSec)
    }
}
