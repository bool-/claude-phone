# Silent test turn: types a request into Claude Phone (debug build) with no mic and no sound,
# waits for the card to finish, then prints that session from the conversation log.
#   .\tools\ask.ps1 "what's the weather tomorrow"
#   .\tools\ask.ps1 "play Dreams on Spotify" -WaitSec 25
# Careful: the request runs for real. Never ask it to text or call anyone.
param(
    [Parameter(Mandatory = $true, Position = 0)][string]$Text,
    [int]$WaitSec = 20
)

$ErrorActionPreference = 'Stop'
# Never interrupt the owner: bail out while they're using Claude Phone.
. (Join-Path $PSScriptRoot 'idle-check.ps1')
$pkg = 'lol.fucking.phone'
# The shell-only entry (an alias of TakeoverActivity): typed requests are ignored on the public one.
$card = "$pkg/.ui.TakeoverActivityFromShell"

# am start's --es takes one argument; quote it for the device shell.
$quoted = "'" + ($Text -replace "'", "'\''") + "'"
adb shell "am start -n $card --es text $quoted" | Out-Null

# Wait until the card is gone (one typed turn, then it closes).
$deadline = (Get-Date).AddSeconds($WaitSec)
Start-Sleep -Milliseconds 1500
while ((Get-Date) -lt $deadline) {
    $top = adb shell "dumpsys activity activities | grep -m1 topResumedActivity" 2>$null
    if ($top -notmatch 'TakeoverActivity') { break }
    Start-Sleep -Milliseconds 500
}

& (Join-Path $PSScriptRoot 'pull-convlog.ps1') -Days 1 | Out-Null
$log = Get-ChildItem (Join-Path $PSScriptRoot '..\logs\convlog\*.jsonl') | Sort-Object Name | Select-Object -Last 1
python -c @"
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1], encoding='utf-8') if l.strip()]
starts = [i for i, r in enumerate(rows) if r['event'] == 'session_start']
for r in rows[starts[-1] if starts else 0:]:
    e = r['event']
    if e in ('heard', 'turn_start', 'first_speech', 'tool_spoke'):
        print(f"{r['t_ms']:>6} ms  {e:13} {r.get('text') or r.get('user') or ''}")
    elif e == 'model_round':
        calls = ', '.join(c['name'] + json.dumps(c.get('input'), ensure_ascii=False) for c in r.get('tool_calls', []))
        print(f"{r['t_ms']:>6} ms  {e:13} {r['model']} {r['ms']}ms {r['stop']}  {r.get('text','')!r} {calls}")
    elif e == 'tool_result':
        print(f"{r['t_ms']:>6} ms  {e:13} {r['name']} {r['ms']}ms {'ERROR ' if r.get('is_error') else ''}{r.get('text','')[:300]!r}")
    elif e in ('turn_failed', 'session_error', 'speculation_used', 'escalated', 'session_end'):
        print(f"{r['t_ms']:>6} ms  {e:13} {json.dumps({k: v for k, v in r.items() if k not in ('ts','session','t_ms','event')}, ensure_ascii=False)}")
"@ $log.FullName
