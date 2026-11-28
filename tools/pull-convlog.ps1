# Pulls Claude Phone's private conversation log (files/convlog/*.jsonl) from the phone over adb into
# logs/convlog/ (git-ignored). Works only on the debug build (run-as). Re-running refreshes every day's file.
#   .\tools\pull-convlog.ps1            # all days
#   .\tools\pull-convlog.ps1 -Days 2    # today and yesterday
param([int]$Days = 0)

$ErrorActionPreference = 'Stop'
$out = Join-Path $PSScriptRoot '..\logs\convlog'
New-Item -ItemType Directory -Force $out | Out-Null

$files = adb shell run-as lol.fucking.phone ls files/convlog 2>$null | Where-Object { $_ -match '^\d{4}-\d{2}-\d{2}\.jsonl$' } | Sort-Object
if ($Days -gt 0) { $files = $files | Select-Object -Last $Days }
foreach ($f in $files) {
    $dest = Join-Path $out $f
    # exec-out keeps bytes intact (no CRLF translation).
    cmd /c "adb exec-out run-as lol.fucking.phone cat files/convlog/$f > `"$dest`""
    $n = (Get-Content $dest | Measure-Object -Line).Lines
    "{0}  {1} events" -f $f, $n
}
if (-not $files) { "No conversation log on the phone yet." }
