$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA "Android\Sdk")) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
$ndkRoot = if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) { $env:ANDROID_NDK_HOME } else { (Get-ChildItem (Join-Path $sdk "ndk") -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName }
if (-not $ndkRoot) { throw "Android NDK not found. Set ANDROID_NDK_HOME or install NDK via Android SDK." }
$ndkBin = Join-Path $ndkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin"
$ndkArm32 = Join-Path $ndkBin "armv7a-linux-androideabi30-clang.cmd"
$ndkStrip = Join-Path $ndkBin "llvm-strip.exe"
$outDir = Join-Path $dir "build"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

Write-Host "[1/3] Compiling stinger_audio_avsync.so (ARMv7a 32-bit vendor audio HAL proxy)..."
$soOut = Join-Path $outDir "stinger_audio_avsync.so"
& $ndkArm32 -O2 -Wall -Wextra -Werror -shared -fPIC `
    "-Wl,-soname,stinger_audio_avsync.so" `
    -o $soOut `
    (Join-Path $dir "stinger_audio_avsync.c") `
    -llog -ldl
if ($LASTEXITCODE -ne 0) { throw "NDK compile failed" }

if (Test-Path $ndkStrip) {
    & $ndkStrip --strip-unneeded $soOut
}
Get-Item $soOut | Select-Object Name, Length

Write-Host "[2/3] Compiling host unit tests..."
$testExe = Join-Path $outDir "test_avsync_math.exe"
gcc -O2 -Wall -Wextra -Werror -o $testExe (Join-Path $dir "test_avsync_math.c")
if ($LASTEXITCODE -ne 0) { throw "Host test compile failed" }

Write-Host "[3/3] Running host unit tests..."
& $testExe
if ($LASTEXITCODE -ne 0) { throw "Unit tests failed" }
Write-Host "BUILD & UNIT TESTS PASSED!"
