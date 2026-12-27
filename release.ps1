# Publish the version in app/build.gradle.kts as a GitHub release, where Obtainium finds it.
#   1. Raise versionCode and versionName, commit and push.
#   2. .\release.ps1 -Notes "What is new"
#   .\release.ps1 -Check           build and check everything, but publish nothing
# Needs the GitHub command line tool (gh auth login) and the release key in ~/.android.
param([string]$Notes, [switch]$Check)
$ErrorActionPreference = 'Stop'
$env:JAVA_HOME = "$env:LOCALAPPDATA\Android\jdk-21"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$tools = "$env:ANDROID_HOME\build-tools\37.0.0"
$repo = 'MLJay1/zack-pdf'
# Obtainium only updates an app if the key stays the same, so never publish with another one.
$key = '45981e5aee30dcf43f31244007fabbb75b7aa90f624d6c71e3d328b527d1c615'
$gh = Get-Command gh -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
if (-not $gh) { $gh = "$env:LOCALAPPDATA\Programs\gh\bin\gh.exe" }
Set-Location $PSScriptRoot

if (-not $Check) {
    if (-not $Notes) { throw 'Say what is new: .\release.ps1 -Notes "..."' }
    if (git status --porcelain) { throw 'There are uncommitted changes.' }
    git fetch -q origin
    if ((git rev-parse HEAD) -ne (git rev-parse origin/main)) { throw 'This is not the version on GitHub. Push (or pull) main first.' }
}

& .\gradlew.bat -q :app:testDebugUnitTest :app:assembleRelease
if ($LASTEXITCODE) { throw 'Tests or build failed.' }
$apk = "$PSScriptRoot\app\build\outputs\apk\release\app-release.apk"

$certs = & "$env:JAVA_HOME\bin\java.exe" -jar "$tools\lib\apksigner.jar" verify --print-certs $apk
if ($LASTEXITCODE -or -not ("$certs" -match $key)) { throw 'The app is not signed with the release key.' }

$info = "$(& "$tools\aapt2.exe" dump badging $apk)"
$version = [regex]::Match($info, "versionName='([^']+)'").Groups[1].Value
$code = [int][regex]::Match($info, "versionCode='(\d+)'").Groups[1].Value

# Android refuses an update whose versionCode is not higher than the last one.
$last = git ls-remote --tags --refs origin | ForEach-Object { ($_ -split 'refs/tags/')[1] } |
    Where-Object { $_ -match '^\d+(\.\d+)*$' } | Sort-Object { [version]$(if ($_ -match '\.') { $_ } else { "$_.0" }) } | Select-Object -Last 1
if ($last) {
    git fetch -q origin tag $last
    $lastCode = [int][regex]::Match("$(git show "${last}:app/build.gradle.kts")", 'versionCode = (\d+)').Groups[1].Value
    if ($code -le $lastCode) { throw "Raise versionCode and versionName: $last already has versionCode $lastCode." }
}

$file = "$PSScriptRoot\app\build\outputs\zack-pdf-$version.apk"
Copy-Item $apk $file -Force
Write-Host "Zack PDF $version ($code) is ready: $file"
if ($Check) { exit }

# The tag is exactly the versionName, so Obtainium can compare it with the installed app.
$text = "$PSScriptRoot\app\build\outputs\release-notes.md"
[IO.File]::WriteAllText($text, $Notes)
& $gh release create $version $file --repo $repo --target (git rev-parse HEAD) --title "Zack PDF $version" --notes-file $text
exit $LASTEXITCODE
