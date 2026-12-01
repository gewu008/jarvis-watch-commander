$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
$WatchDir = Join-Path $RootDir "watch-app"
$ReleaseDir = Join-Path $RootDir "releases"
$GradleBin = Join-Path $env:LOCALAPPDATA "Android\gradle-8.11.1\bin\gradle.bat"
$JavaHome = Join-Path $env:LOCALAPPDATA "Android\jdk-17"
$AndroidSdk = Join-Path $env:LOCALAPPDATA "Android\Sdk"
$Aapt2 = Join-Path $AndroidSdk "build-tools\35.0.0\aapt2.exe"

if (-not (Test-Path $GradleBin)) { throw "Gradle not found at $GradleBin" }
if (-not (Test-Path $JavaHome)) { throw "JDK 17 not found at $JavaHome" }

$env:JAVA_HOME = $JavaHome
$env:ANDROID_HOME = $AndroidSdk
$env:ANDROID_SDK_ROOT = $AndroidSdk
$env:PATH = "$JavaHome\bin;$env:PATH"

$rawDir = Join-Path $WatchDir "app\src\main\res\raw"
$chimeCount = (Get-ChildItem $rawDir -Filter "chime_*.mp3" -ErrorAction SilentlyContinue | Measure-Object).Count
if ($chimeCount -lt 24) {
    throw "Expected 24 offline hourly chimes in $rawDir, found $chimeCount. Run scripts/prepare_offline_chimes.py first."
}

$signingDir = Join-Path $WatchDir "signing"
$keystorePath = Join-Path $signingDir "selfuse.jks"
$propsPath = Join-Path $signingDir "keystore.properties"
New-Item -ItemType Directory -Force -Path $signingDir | Out-Null

if (-not (Test-Path $keystorePath)) {
    $keytool = Join-Path $JavaHome "bin\keytool.exe"
    $pass = -join ((48..57 + 65..90 + 97..122) | Get-Random -Count 18 | ForEach-Object { [char]$_ })
    & $keytool -genkeypair -v -keystore $keystorePath -storepass $pass -alias selfuse -keypass $pass -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=JarvisWatch, O=SelfUse, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
    @"
storeFile=signing/selfuse.jks
storePassword=$pass
keyAlias=selfuse
keyPassword=$pass
"@ | Set-Content -Path $propsPath -Encoding UTF8
}

Push-Location $WatchDir
try {
    & $GradleBin assembleRelease --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Gradle assembleRelease failed with code $LASTEXITCODE" }
} finally {
    Pop-Location
}

$builtApk = Join-Path $WatchDir "app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $builtApk)) { throw "Missing release APK at $builtApk" }

New-Item -ItemType Directory -Force -Path $ReleaseDir | Out-Null
$outApk = Join-Path $ReleaseDir "JarvisWatch-selfuse.apk"
Copy-Item $builtApk $outApk -Force

$sizeMb = [math]::Round((Get-Item $outApk).Length / 1MB, 2)
Write-Output "Built & copied Watch APK: $outApk ($sizeMb MB)"
if (Test-Path $Aapt2) {
    & $Aapt2 dump badging $outApk | Select-String "package:|application-label:|launchable-activity:|uses-feature:"
}
