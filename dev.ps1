# Build the optimised app, install it over the old one and open it.
#   .\dev.ps1                      build + install + open on the phone
#   .\dev.ps1 -Pdf small.pdf       ...and open a file from test-pdfs
#   .\dev.ps1 -Pair 192.168.1.5:37123   pair the phone once (asks for the 6-digit code)
#   .\dev.ps1 -Emulator            use the emulator instead of the phone
param([string]$Pdf, [string]$Pair, [switch]$Emulator)
$ErrorActionPreference = 'Stop'
$env:JAVA_HOME = "$env:LOCALAPPDATA\Android\jdk-21"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"

if ($Pair) { & $adb pair $Pair; exit $LASTEXITCODE }

& "$PSScriptRoot\gradlew.bat" -p $PSScriptRoot -q :app:assembleRelease
if ($LASTEXITCODE) { exit $LASTEXITCODE }

# Only ever touch the Fairphone 4 or the emulator, never another Android device on the network.
$want = if ($Emulator) { '^emulator-\S+\s+device ' } else { '\sdevice .*model:(FP4|Fairphone_4)' }
$target = & $adb devices -l | Where-Object { $_ -match $want } | ForEach-Object { ($_ -split '\s+')[0] } | Select-Object -First 1
if (-not $target) {
    Write-Host 'Built, but no Fairphone 4 is connected. On the phone: turn Wireless debugging on (same Wi-Fi), or plug in USB.'
    exit 1
}
& $adb -s $target install -r "$PSScriptRoot\app\build\outputs\apk\release\app-release.apk"
if ($LASTEXITCODE) { exit $LASTEXITCODE }

# Compile now what Android would otherwise only compile in the background later.
& $adb -s $target shell cmd package compile -f -m speed-profile dev.pdfviewer

if ($Pdf) {
    # Opened through a content:// link, the same way Gmail or Files hands over a PDF.
    $path = "/sdcard/Download/pdf-speedtest/$Pdf"
    & $adb -s $target shell mkdir -p /sdcard/Download/pdf-speedtest
    & $adb -s $target push "$PSScriptRoot\test-pdfs\$Pdf" $path
    & $adb -s $target shell "content call --uri content://media --method scan_file --arg $path" | Out-Null
    $row = & $adb -s $target shell "content query --uri content://media/external/file --projection _id --where `\`"_data like '%/pdf-speedtest/$Pdf'`\`""
    $id = [regex]::Match("$row", '_id=(\d+)').Groups[1].Value
    if (-not $id) { Write-Host "Could not find $Pdf on the device."; exit 1 }
    & $adb -s $target shell am start -S --grant-read-uri-permission -n dev.pdfviewer/.MainActivity -a android.intent.action.VIEW -t application/pdf -d "content://media/external/file/$id"
} else {
    & $adb -s $target shell am start -S -n dev.pdfviewer/.MainActivity
}
