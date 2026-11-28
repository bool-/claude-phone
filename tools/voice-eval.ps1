# Runs the same requests on one or more main models and records each answer, typed and silent (ask.ps1).
#   .\tools\voice-eval.ps1                                   # built-in 24 requests on the current model
#   .\tools\voice-eval.ps1 -Models claude-haiku-5-5,claude-opus-5-5 -Name before
#   .\tools\voice-eval.ps1 -Requests logs\eval\replay.json -Name history   # owner's real requests (tools\eval.py replay-set)
# Writes logs\eval\run-<Name>-<model>.jsonl per model: timing, tools and results, searches, tokens, draft, what was said.
# Then: python tools\eval.py compare logs\eval\run-a-*.jsonl logs\eval\run-b-*.jsonl, and have Claude judge it blind.
#
# Safe: no taps; no calls or sends (drafts go to the owner's own number and expire); the timer is cancelled;
# the phone's main-model setting is put back as it was. Waits for the owner (idle-check.ps1) before each request.
param(
    [string[]]$Models = @(),
    [string]$Requests = "",
    [string]$Name = (Get-Date -Format "MMdd-HHmm"),
    # The owner's own number: texting drafts go there. Set CLAUDE_PHONE_SELF_NUMBER once.
    [string]$SelfNumber = $env:CLAUDE_PHONE_SELF_NUMBER
)
if (-not $SelfNumber) { throw "Set CLAUDE_PHONE_SELF_NUMBER (your own number) or pass -SelfNumber: texting drafts go there." }
$ErrorActionPreference = "Continue"
Set-Location (Join-Path $PSScriptRoot "..")
$outDir = "logs\eval"; New-Item -ItemType Directory -Force $outDir | Out-Null

$builtIn = @(
    @{ cat = "quick";     q = "What time is it?" },
    @{ cat = "quick";     q = "What's today's date?" },
    @{ cat = "math";      q = "What's an 18 percent tip on 64 dollars?" },
    @{ cat = "math";      q = "If I drive 240 miles at 65 miles an hour, how long will it take?" },
    @{ cat = "knowledge"; q = "How many tablespoons are in a cup?" },
    @{ cat = "knowledge"; q = "Why is the sky blue?" },
    @{ cat = "search";    q = "Who won the most recent Super Bowl?" },
    @{ cat = "followup";  q = "And who was the MVP?" },
    @{ cat = "search";    q = "Is Costco open right now?" },
    @{ cat = "search";    q = "What's the price of bitcoin right now?" },
    @{ cat = "search";    q = "Any news about SpaceX this week?" },
    @{ cat = "phone";     q = "What's the weather this weekend?" },
    @{ cat = "advice";    q = "Should I bring an umbrella tomorrow?" },
    @{ cat = "phone";     q = "What's on my calendar this week?" },
    @{ cat = "phone";     q = "Read my latest texts." },
    @{ cat = "phone";     q = "Did I miss any calls today?" },
    @{ cat = "action";    q = "Set a timer for 7 minutes." },
    @{ cat = "action";    q = "How much time is left on my timer?" },
    @{ cat = "action";    q = "Cancel my timer." },
    @{ cat = "texting";   q = "Text $SelfNumber tell him I'm running late and I'll grab food on the way" },
    @{ cat = "texting";   q = "Text $SelfNumber ask her if she still wants to do dinner friday lol" },
    @{ cat = "advice";    q = "I've got chicken, rice and broccoli. What can I make in twenty minutes?" },
    @{ cat = "chat";      q = "Tell me a joke." },
    @{ cat = "chat";      q = "Thanks, that's all." }
)
$list = if ($Requests) { Get-Content $Requests -Raw | ConvertFrom-Json | ForEach-Object { @{ cat = $_.cat; q = $_.q } } } else { $builtIn }

function WaitIdle { foreach ($i in 1..60) { try { . .\tools\idle-check.ps1; return } catch { Start-Sleep 10 } } }
function GetFastModel { $m = adb shell run-as lol.fucking.phone cat shared_prefs/prefs.xml | Select-String 'name="fast_model">([^<]*)<'; if ($m) { $m.Matches[0].Groups[1].Value } else { "" } }
function SetFastModel($m) {
    adb shell am force-stop lol.fucking.phone | Out-Null   # also clears the carried conversation
    $edit = "sed -i '/name=\""fast_model\""/d' shared_prefs/prefs.xml"
    if ($m) { $edit += " && sed -i 's#</map>#    <string name=\""fast_model\"">$m</string>\n</map>#' shared_prefs/prefs.xml" }
    adb shell "run-as lol.fucking.phone sh -c `"$edit`""
}
function Session($req) {
    .\tools\pull-convlog.ps1 -Days 1 | Out-Null
    $evs = Get-ChildItem logs\convlog\*.jsonl | Sort-Object Name | Select-Object -Last 2 | ForEach-Object { Get-Content $_ } |
        ForEach-Object { try { $_ | ConvertFrom-Json } catch { } }
    $heard = $evs | Where-Object { $_.event -eq 'heard' -and $_.text -eq $req } | Select-Object -Last 1
    if (-not $heard) { return $null }
    $evs | Where-Object { $_.session -eq $heard.session }
}
function Clip($s, $n) { if ($null -eq $s) { return $null }; $t = "$s"; if ($t.Length -gt $n) { $t.Substring(0, $n) + "…" } else { $t } }

$original = GetFastModel
if ($Models.Count -eq 0) { $Models = @($(if ($original) { $original } else { "" })) }
foreach ($model in $Models) {
    WaitIdle
    SetFastModel $model
    $label = if ($model) { $model } else { "default" }
    $out = Join-Path $outDir "run-$Name-$label.jsonl"
    if (Test-Path $out) { Remove-Item $out }
    foreach ($r in $list) {
        WaitIdle
        $wall = Get-Date
        .\tools\ask.ps1 $r.q | Out-Null
        Start-Sleep 2
        $s = Session $r.q
        if (-not $s) { [ordered]@{ model = $label; cat = $r.cat; request = $r.q; error = "no session" } | ConvertTo-Json -Compress | Add-Content $out; continue }
        $heardAt = ($s | Where-Object { $_.event -eq 'heard' } | Select-Object -First 1).t_ms
        $rounds = @($s | Where-Object { $_.event -eq 'model_round' })
        $usage = @($s | Where-Object { $_.event -eq 'usage' })
        [ordered]@{
            model        = $label
            cat          = $r.cat
            request      = $r.q
            asked_at     = $wall.ToString("ddd yyyy-MM-dd HH:mm")
            first_speech = (($s | Where-Object { $_.event -eq 'first_speech' } | Select-Object -First 1).t_ms) - $heardAt
            total        = (($s | Where-Object { $_.event -in @('turn_done', 'session_end') } | Select-Object -First 1).t_ms) - $heardAt
            models_used  = ($rounds | ForEach-Object { $_.model } | Select-Object -Unique) -join ","
            tool_calls   = @($rounds | ForEach-Object { $_.tool_calls } | Where-Object { $_ } | ForEach-Object { "$($_.name) $(Clip ($_.input | ConvertTo-Json -Compress) 120)" })
            tool_results = @($s | Where-Object { $_.event -eq 'tool_result' } | ForEach-Object { "$($_.name): $(Clip $_.text 400)" })
            web_searches = @($s | Where-Object { $_.event -eq 'server_tool' -and $_.name -eq 'web_search' }).Count
            draft        = ($s | Where-Object { $_.event -eq 'text_draft' } | Select-Object -Last 1).body
            said         = (($rounds | ForEach-Object { $_.text }) -join " ").Trim()
            tok_in       = ($usage | Measure-Object in -Sum).Sum
            tok_out      = ($usage | Measure-Object out -Sum).Sum
            cache_read   = ($usage | Measure-Object cache_read -Sum).Sum
            cache_write  = ($usage | Measure-Object cache_write -Sum).Sum
        } | ConvertTo-Json -Compress -Depth 4 | Add-Content $out
        "{0} | {1}" -f $label, $r.q
    }
    "wrote $out"
}
WaitIdle
.\tools\ask.ps1 "Cancel all my timers." | Out-Null
SetFastModel $original
"main model restored: $(if ($original) { $original } else { 'default' })"
