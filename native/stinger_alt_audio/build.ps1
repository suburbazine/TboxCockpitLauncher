$ErrorActionPreference = "Stop"

$dir = Split-Path -Parent $MyInvocation.MyCommand.Path

$sdk = @(
    $env:ANDROID_HOME,
    $env:ANDROID_SDK_ROOT,
    (Join-Path $env:LOCALAPPDATA "Android\Sdk")
) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
if (-not $sdk) { throw "Android SDK not found. Set ANDROID_HOME." }

$ndkRoot = if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) {
    $env:ANDROID_NDK_HOME
} else {
    (Get-ChildItem (Join-Path $sdk "ndk") -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName
}
if (-not $ndkRoot) { throw "Android NDK not found under $sdk\ndk or ANDROID_NDK_HOME." }
$ndkBin = Join-Path $ndkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin"
$ndkArm32 = Join-Path $ndkBin "armv7a-linux-androideabi30-clang.cmd"
$ndkStrip = Join-Path $ndkBin "llvm-strip.exe"
$ndkReadelf = Join-Path $ndkBin "llvm-readelf.exe"

$jbrBin = @(
    $(if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin" }),
    "C:\Program Files\Android\Android Studio\jbr\bin"
) | Where-Object { $_ -and (Test-Path (Join-Path $_ "javac.exe")) } | Select-Object -First 1
if (-not $jbrBin) {
    $jc = Get-Command javac.exe -ErrorAction SilentlyContinue
    if ($jc) { $jbrBin = Split-Path -Parent $jc.Source }
}
if (-not $jbrBin) { throw "JDK not found. Set JAVA_HOME or add javac to PATH." }
$javac = Join-Path $jbrBin "javac.exe"
$java = Join-Path $jbrBin "java.exe"

$androidJar = Join-Path $sdk "platforms\android-35\android.jar"
$btDir = Get-ChildItem (Join-Path $sdk "build-tools") -Directory | Sort-Object { [version]($_.Name -replace '[^0-9.]', '') } -Descending | Select-Object -First 1
$d8Jar = Join-Path $btDir.FullName "lib\d8.jar"

$outDir = Join-Path $dir "build"
$classesDir = Join-Path $outDir "classes"
$stageDir = Join-Path $outDir "stage"
New-Item -ItemType Directory -Force -Path $outDir, $classesDir, $stageDir | Out-Null

Write-Host "[1/5] Cross-compiling libstinger_alt_audio.so (ARMv7a 32-bit LD_PRELOAD shim for sdCarplaySvc)..."
$soOut = Join-Path $outDir "libstinger_alt_audio.so"
& $ndkArm32 -O2 -Wall -Wextra -Werror -shared -fPIC `
    "-Wl,-soname,libstinger_alt_audio.so" `
    -o $soOut `
    (Join-Path $dir "stinger_alt_audio.c") `
    -llog -ldl
if ($LASTEXITCODE -ne 0) { throw "libstinger_alt_audio.so compile failed" }
if (Test-Path $ndkStrip) { & $ndkStrip --strip-unneeded $soOut }

Write-Host "[2/6] Cross-compiling stinger_r_submix_tap.so (ARMv7a 32-bit zero-AudioRecord r_submix HAL tap)..."
$tapOut = Join-Path $outDir "stinger_r_submix_tap.so"
& $ndkArm32 -O2 -Wall -Wextra -Werror -shared -fPIC `
    "-Wl,-soname,audio.r_submix.default.so" `
    -o $tapOut `
    (Join-Path $dir "stinger_r_submix_tap.c") `
    -llog -lm
if ($LASTEXITCODE -ne 0) { throw "stinger_r_submix_tap.so compile failed" }
if (Test-Path $ndkStrip) { & $ndkStrip --strip-unneeded $tapOut }

Write-Host "[3/6] Cross-compiling alt_audio_selftest (ARMv7a 32-bit PIE smoke-test tool)..."
$selfOut = Join-Path $outDir "alt_audio_selftest"
& $ndkArm32 -O2 -Wall -Wextra -Werror -fPIE -pie `
    -o $selfOut `
    (Join-Path $dir "alt_audio_selftest.c") `
    -lm
if ($LASTEXITCODE -ne 0) { throw "alt_audio_selftest compile failed" }
if (Test-Path $ndkStrip) { & $ndkStrip --strip-unneeded $selfOut }

Write-Host "[3/5] Compiling & running host C unit tests (test_alt_audio_fsm.exe)..."
$testExe = Join-Path $outDir "test_alt_audio_fsm.exe"
gcc -O2 -Wall -Wextra -Werror -o $testExe (Join-Path $dir "test_alt_audio_fsm.c")
if ($LASTEXITCODE -ne 0) { throw "Host unit test compile failed" }
& $testExe
if ($LASTEXITCODE -ne 0) { throw "Host unit tests failed" }

Write-Host "[4/5] Compiling NavAudioBridgeMain.java -> stinger_nav_capture.dex (Android 15 AudioPolicy daemon)..."
Get-ChildItem $classesDir -Recurse -File -ErrorAction SilentlyContinue | Remove-Item -Force
& $javac -source 11 -target 11 -classpath $androidJar -d $classesDir (Join-Path $dir "NavAudioBridgeMain.java")
if ($LASTEXITCODE -ne 0) { throw "javac compile failed" }

$dexTmpDir = Join-Path $outDir "dex_tmp"
New-Item -ItemType Directory -Force -Path $dexTmpDir | Out-Null
Get-ChildItem $dexTmpDir -File -ErrorAction SilentlyContinue | Remove-Item -Force
$classFiles = @(Get-ChildItem $classesDir -Recurse -Filter "*.class" | Select-Object -ExpandProperty FullName)
& $java -Xmx512m -cp $d8Jar com.android.tools.r8.D8 --min-api 30 --lib $androidJar --output $dexTmpDir @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 dex packaging failed" }
$dexOut = Join-Path $outDir "stinger_nav_capture.dex"
Copy-Item -Force (Join-Path $dexTmpDir "classes.dex") $dexOut

Write-Host "[4b/5] Compiling & running host Java unit tests (TestVoiceGuardState)..."
$testClassesDir = Join-Path $outDir "test_classes"
New-Item -ItemType Directory -Force -Path $testClassesDir | Out-Null
Get-ChildItem $testClassesDir -Recurse -File -ErrorAction SilentlyContinue | Remove-Item -Force
& $javac -source 11 -target 11 -classpath "$classesDir;$androidJar" -d $testClassesDir (Join-Path $dir "TestVoiceGuardState.java")
if ($LASTEXITCODE -ne 0) { throw "TestVoiceGuardState compile failed" }
& $java -cp "$testClassesDir;$classesDir" com.xtremission.stinger.navaudio.TestVoiceGuardState
if ($LASTEXITCODE -ne 0) { throw "TestVoiceGuardState failed" }

Write-Host "[5/5] Staging pure-LF shell/init scripts & verifying ELF headers..."
foreach ($name in @("sd-reverse-wrapper.sh", "stinger_alt_audio_bind.sh", "stinger_alt_audio.rc", "r_submix_audio_policy_configuration.xml")) {
    $src = Join-Path $dir $name
    $dst = Join-Path $stageDir $name
    $raw = [System.IO.File]::ReadAllText($src) -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($dst, $raw, [System.Text.UTF8Encoding]::new($false))
}

foreach ($bin in @($soOut, $tapOut, $selfOut)) {
    $hdr = & $ndkReadelf -h $bin | Select-String "Class:|Machine:|Type:"
    Write-Host ("  ELF " + (Split-Path -Leaf $bin) + ": " + (($hdr | ForEach-Object { $_.Line.Trim() }) -join " | "))
}

Get-Item $soOut, $tapOut, $selfOut, $dexOut | Select-Object Name, Length | Format-Table -AutoSize
Write-Host "ALL STINGER ALT_AUDIO ARTIFACTS BUILT & UNIT TESTS PASSED!"
