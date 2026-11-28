# Pulls the phone's conversation log and writes the debugging report (logs/convlog/report.md).
#   .\tools\convlog.ps1            # all days
#   .\tools\convlog.ps1 -Days 1    # today only
param([int]$Days = 0)

$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'pull-convlog.ps1') -Days $Days | Out-Null
python (Join-Path $PSScriptRoot 'analyze_convlog.py') --days $Days
