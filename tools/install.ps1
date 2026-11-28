# Installs the debug build, but only while the owner isn't using Claude Phone (a reinstall kills a
# running request). Build first with gradlew assembleDebug.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'idle-check.ps1')
adb install -r (Join-Path $PSScriptRoot '..\app\build\outputs\apk\debug\app-debug.apk')
