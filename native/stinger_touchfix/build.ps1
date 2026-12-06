param(
    [string]$CaptureLogPath = ""
)
$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA "Android\Sdk")) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
$ndkRoot = if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) { $env:ANDROID_NDK_HOME } else { (Get-ChildItem (Join-Path $sdk "ndk") -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName }
if (-not $ndkRoot) { throw "Android NDK not found. Set ANDROID_NDK_HOME or install NDK via Android SDK." }
$ndkBin = Join-Path $ndkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin"
$ndkClang = Join-Path $ndkBin "aarch64-linux-android30-clang.cmd"
$ndkStrip = Join-Path $ndkBin "llvm-strip.exe"
$outDir = Join-Path $dir "build"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

# 1. Build Android AArch64 PIE binary (Android 15 arm64-v8a)
Write-Host "[1/3] Compiling stinger_touchfix for Android AArch64..."
& $ndkClang -O2 -Wall -Wextra -Werror -fPIE -pie `
    -o (Join-Path $outDir "stinger_touchfix") `
    (Join-Path $dir "stinger_touchfix.c") `
    -llog
if ($LASTEXITCODE -ne 0) { throw "NDK compile failed" }

# Strip symbols for tiny footprint
if (Test-Path $ndkStrip) {
    & $ndkStrip (Join-Path $outDir "stinger_touchfix")
}
Get-Item (Join-Path $outDir "stinger_touchfix") | Select-Object Name, Length

# 2. Export real touch capture to CSV if provided
$csv = Join-Path $outDir "touch_capture.csv"
if ($CaptureLogPath -and (Test-Path $CaptureLogPath)) {
    python -c "
import re
from datetime import datetime
raw = open(r'$CaptureLogPath', 'rb').read()
text = raw.decode('utf-16') if raw[:2] in (b'\xff\xfe', b'\xfe\xff') else raw.decode('utf-8', errors='replace')
pat = re.compile(r'^(\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d)\s+\d+\s+\d+\s+D sd_touch: multi touch:x:(-?\d+) y:(-?\d+) down:(-?\d+)')
with open(r'$csv', 'w') as out:
    t0 = None
    for l in text.splitlines():
        m = pat.match(l)
        if m:
            ms = int(round(datetime.strptime('2026-' + m.group(1), '%Y-%m-%d %H:%M:%S.%f').timestamp() * 1000))
            if t0 is None: t0 = ms
            out.write(f'{ms - t0},{m.group(2)},{m.group(3)},{m.group(4)}\n')
"
}

# 3. Compile & run host unit tests against synthetic cases + all 996 real Kia events
Write-Host "[2/3] Compiling host unit tests..."
$testExe = Join-Path $outDir "test_touch_filter.exe"
gcc -O2 -Wall -Wextra -Werror -o $testExe (Join-Path $dir "test_touch_filter.c")
if ($LASTEXITCODE -ne 0) { throw "Host test compile failed" }

Write-Host "[3/3] Running unit tests..."
if (Test-Path $csv) {
    & $testExe $csv
} else {
    & $testExe
}
if ($LASTEXITCODE -ne 0) { throw "Unit tests failed" }
Write-Host "ALL BUILDS & TESTS PASSED!"
