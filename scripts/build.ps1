param(
    [string]$Task = "assembleDebug",
    [switch]$Install
)

$ErrorActionPreference = "Stop"

$toolchain = "D:\AndroidToolchain"
$env:JAVA_HOME = "$toolchain\jdk-17"
$env:ANDROID_HOME = "$toolchain\sdk"
$env:ANDROID_SDK_ROOT = "$toolchain\sdk"
$env:GRADLE_USER_HOME = "$toolchain\gradle-home"
$env:PATH = "$env:JAVA_HOME\bin;$toolchain\gradle-8.9\bin;$env:ANDROID_HOME\platform-tools;$env:ANDROID_HOME\cmdline-tools\latest\bin;$env:PATH"

$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
try {
    & gradle $Task
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle build failed with exit code $LASTEXITCODE"
    }

    $apk = Join-Path $projectRoot "app\build\outputs\apk\debug\app-debug.apk"
    if (Test-Path $apk) {
        Write-Host "`nAPK ready: $apk" -ForegroundColor Green
    }

    if ($Install) {
        if (-not (Test-Path $apk)) {
            throw "Debug APK not found at $apk"
        }
        $adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
        if (-not (Test-Path $adb)) {
            $adb = (Get-Command adb -ErrorAction Stop).Source
        }
        Write-Host "Installing APK via $adb ..." -ForegroundColor Cyan
        & $adb install -r $apk
        if ($LASTEXITCODE -ne 0) {
            throw "adb install failed with exit code $LASTEXITCODE"
        }
    }
} finally {
    Pop-Location
}
