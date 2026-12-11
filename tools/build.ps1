# tools/build.ps1 - QaQaka Build and Deploy Engine
[CmdletBinding()]
param(
    [switch]$Install,
    [switch]$Online
)

$ErrorActionPreference = "Stop"
$ProjectDir = (Resolve-Path "$PSScriptRoot\..").Path
$GradleUserHome = Join-Path $ProjectDir ".gradle_home"
$ApkPath = Join-Path $ProjectDir "app\build\outputs\apk\debug\nanaka.apk"
$AndroidSdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "C:\Android\Sdk" }
$AdbExe = Join-Path $AndroidSdk "platform-tools\adb.exe"

Write-Host "========================================" -ForegroundColor Cyan
Write-Host "  QaQaka Build & Packaging Engine" -ForegroundColor Cyan
Write-Host "========================================" -ForegroundColor Cyan

# 1. Locate Gradle Bat
$GradleBat = $null
$DistsDir = "$env:USERPROFILE\.gradle\wrapper\dists"
if (Test-Path $DistsDir) {
    $Candidates = Get-ChildItem -Path $DistsDir -Recurse -Filter "gradle.bat" -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName
    if ($Candidates) {
        if ($Candidates -is [array]) {
            $GradleBat = $Candidates[0]
        } else {
            $GradleBat = $Candidates
        }
    }
}

if (-not $GradleBat -or -not (Test-Path $GradleBat)) {
    $LocalWrapper = Join-Path $ProjectDir "gradlew.bat"
    if (Test-Path $LocalWrapper) {
        $GradleBat = $LocalWrapper
    }
}

if (-not $GradleBat -or -not (Test-Path $GradleBat)) {
    Write-Error "Could not locate gradle.bat, please verify your Gradle installation!"
    exit 1
}

Write-Host "Using Gradle engine: $GradleBat" -ForegroundColor Gray

# 2. Run AssembleDebug without daemon
$GradleArgs = @("assembleDebug", "--no-daemon", "--gradle-user-home", $GradleUserHome)
if (-not $Online) {
    $GradleArgs += "--offline"
}

Write-Host "[1/2] Compiling debug variant (nanaka.apk)..." -ForegroundColor Yellow
$Process = Start-Process -FilePath $GradleBat -ArgumentList $GradleArgs -WorkingDirectory $ProjectDir -NoNewWindow -Wait -PassThru

if ($Process.ExitCode -ne 0) {
    Write-Error "Gradle assemble failed with exit code $($Process.ExitCode)"
    exit $Process.ExitCode
}

if (-not (Test-Path $ApkPath)) {
    $DefaultApk = Join-Path $ProjectDir "app\build\outputs\apk\debug\app-debug.apk"
    if (Test-Path $DefaultApk) {
        Copy-Item -Path $DefaultApk -Destination $ApkPath -Force
    }
}

if (Test-Path $ApkPath) {
    $ApkItem = Get-Item $ApkPath
    $SizeMb = [math]::Round($ApkItem.Length / 1MB, 2)
    Write-Host ""
    Write-Host "[SUCCESS] Artifact ready: $($ApkItem.FullName) ($SizeMb MB)" -ForegroundColor Green
} else {
    Write-Error "Expected artifact not found at: $ApkPath"
    exit 1
}

# 3. Handle -Install
if ($Install) {
    Write-Host ""
    Write-Host "[2/2] Checking online ADB devices..." -ForegroundColor Yellow
    if (-not (Test-Path $AdbExe)) {
        Write-Warning "adb.exe not found at $AdbExe, skipping install."
        exit 0
    }

    $DevicesOutput = & $AdbExe devices
    $ConnectedDevices = @($DevicesOutput | Select-String -Pattern "`tdevice$")
    if ($ConnectedDevices.Count -eq 0) {
        Write-Warning "[SAFETY NOTICE] No online ADB device found. Exited cleanly to prevent hang."
        Write-Host "Run '.\tools\build.ps1 -Install' again after connecting device." -ForegroundColor Cyan
        exit 0
    }

    Write-Host "Connected devices found ($($ConnectedDevices.Count)). Installing $ApkPath ..." -ForegroundColor Green
    & $AdbExe install -r $ApkPath
    if ($LASTEXITCODE -ne 0) {
        Write-Error "ADB install failed with exit code $LASTEXITCODE"
        exit $LASTEXITCODE
    }

    Write-Host "Restarting MobileQQ (com.tencent.mobileqq)..." -ForegroundColor Yellow
    & $AdbExe shell "am force-stop com.tencent.mobileqq"
    & $AdbExe shell monkey -p com.tencent.mobileqq -c android.intent.category.LAUNCHER 1
    Write-Host "[SUCCESS] Deployed and restarted successfully!" -ForegroundColor Green
}
