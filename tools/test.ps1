# tools/test.ps1 - QaQaka Offline Unit Test Runner
[CmdletBinding()]
param()

$ErrorActionPreference = "Stop"
$ProjectDir = (Resolve-Path "$PSScriptRoot\..").Path
$BuildDir = Join-Path $ProjectDir "build"
$TestClassesDir = Join-Path $BuildDir "test-classes"
$AndroidSdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "C:\Android\Sdk" }
$AndroidJar = Join-Path $AndroidSdk "platforms\android-34\android.jar"

Write-Host "========================================" -ForegroundColor Cyan
Write-Host "  QaQaka Offline Unit Test Engine" -ForegroundColor Cyan
Write-Host "========================================" -ForegroundColor Cyan

if (-not (Test-Path $AndroidJar)) {
    Write-Error "Android SDK Jar not found at: $AndroidJar"
    exit 1
}

if (-not (Test-Path $TestClassesDir)) {
    New-Item -ItemType Directory -Path $TestClassesDir -Force | Out-Null
}

# 1. 动态探测 Xposed API 与已编译依赖
$ExtraJars = @()
$XposedCandidates = Get-ChildItem -Path (Join-Path $ProjectDir ".gradle_home") -Recurse -Filter "*api-82*.jar" -ErrorAction SilentlyContinue
if ($XposedCandidates) {
    if ($XposedCandidates -is [array]) {
        $ExtraJars += $XposedCandidates[0].FullName
    } else {
        $ExtraJars += $XposedCandidates.FullName
    }
}

$RJar = Join-Path $ProjectDir "app\build\intermediates\compile_and_runtime_not_namespaced_r_class_jar\debug\processDebugResources\R.jar"
if (Test-Path $RJar) {
    $ExtraJars += $RJar
}

$ClassesDir = Join-Path $ProjectDir "app\build\intermediates\javac\debug\compileDebugJavaWithJavac\classes"
if (Test-Path $ClassesDir) {
    $ExtraJars += $ClassesDir
}

$ClasspathParts = @($TestClassesDir, $AndroidJar) + $ExtraJars
$Classpath = $ClasspathParts -join ";"

# 2. 收集脱机单测源文件
$Sources = @()
$Sources += Get-ChildItem -Path (Join-Path $ProjectDir "app\src\main\java\com\emoji\reactor\model\*.java") | ForEach-Object { $_.FullName }
$Sources += Get-ChildItem -Path (Join-Path $ProjectDir "app\src\main\java\com\emoji\reactor\util\*.java") | ForEach-Object { $_.FullName }
$Sources += (Join-Path $ProjectDir "app\src\main\java\com\emoji\reactor\engine\ReactionDeduplicator.java")
$Sources += (Join-Path $ProjectDir "app\src\main\java\com\emoji\reactor\feature\impl\OnlineDocRepairFeature.java")
$Sources += Get-ChildItem -Path (Join-Path $ProjectDir "app\src\test\java\android\content\pm\*.java") -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }
$Sources += Get-ChildItem -Path (Join-Path $ProjectDir "app\src\test\java\com\emoji\reactor\*.java") | ForEach-Object { $_.FullName }
$Sources += Get-ChildItem -Path (Join-Path $ProjectDir "app\src\test\java\com\emoji\reactor\feature\impl\*.java") -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }

Write-Host "[1/2] Compiling test Java source files ($($Sources.Count) files)..." -ForegroundColor Yellow
$JavacArgs = @("-encoding", "UTF-8", "-cp", $Classpath, "-d", $TestClassesDir) + $Sources

& javac @JavacArgs
if ($LASTEXITCODE -ne 0) {
    Write-Error "Javac compilation failed with exit code $LASTEXITCODE"
    exit $LASTEXITCODE
}

Write-Host "[2/2] Running Unit Test suites..." -ForegroundColor Yellow

# Suite 1: ReactionEngineTest (包含综合契约与全套测试)
Write-Host ">>> Running com.emoji.reactor.ReactionEngineTest ..." -ForegroundColor Gray
& java "-Dfile.encoding=UTF-8" -ea -cp $Classpath com.emoji.reactor.ReactionEngineTest
if ($LASTEXITCODE -ne 0) {
    Write-Error "ReactionEngineTest suite assertion failed with exit code $LASTEXITCODE"
    exit $LASTEXITCODE
}

# Suite 2: OnlineDocRepairFeatureTest
Write-Host ">>> Running com.emoji.reactor.feature.impl.OnlineDocRepairFeatureTest ..." -ForegroundColor Gray
& java "-Dfile.encoding=UTF-8" -ea -cp $Classpath com.emoji.reactor.feature.impl.OnlineDocRepairFeatureTest
if ($LASTEXITCODE -ne 0) {
    Write-Error "OnlineDocRepairFeatureTest suite assertion failed with exit code $LASTEXITCODE"
    exit $LASTEXITCODE
}

# Suite 3: AntiRecallFeatureTest
Write-Host ">>> Running com.emoji.reactor.feature.impl.AntiRecallFeatureTest ..." -ForegroundColor Gray
& java "-Dfile.encoding=UTF-8" -ea -cp $Classpath com.emoji.reactor.feature.impl.AntiRecallFeatureTest
if ($LASTEXITCODE -ne 0) {
    Write-Error "AntiRecallFeatureTest suite assertion failed with exit code $LASTEXITCODE"
    exit $LASTEXITCODE
}

Write-Host ""
Write-Host "[SUCCESS] All offline unit tests passed (100% verified)!" -ForegroundColor Green
