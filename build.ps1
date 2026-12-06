param(
    [string]$AppName = "",
    [string]$BootMedia = "",
    [string]$AppIcon = "",
    [switch]$SkipLocalBootVideo,
    [string]$ApkName = "TboxCockpitLauncher.apk",
    [string]$Keystore = "",
    [string]$KeyAlias = "cockpitdebug",
    [string]$KeyPass = "android"
)

$ErrorActionPreference = "Stop"

$proj = Split-Path -Parent $MyInvocation.MyCommand.Path

# Auto-discover Android SDK
$sdk = @(
    $env:ANDROID_HOME,
    $env:ANDROID_SDK_ROOT,
    (Join-Path $env:LOCALAPPDATA "Android\Sdk")
) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
if (-not $sdk) { throw "Android SDK not found. Set ANDROID_HOME or install Android SDK in %LOCALAPPDATA%\Android\Sdk." }

# Auto-discover latest build-tools (>= 34)
$btDir = Get-ChildItem (Join-Path $sdk "build-tools") -Directory |
    Sort-Object { [version]($_.Name -replace '[^0-9.]', '') } -Descending |
    Select-Object -First 1
if (-not $btDir) { throw "No Android build-tools found under $sdk\build-tools" }
$bt = $btDir.FullName

# Auto-discover Android platform jar (prefer android-35, fallback to highest >= 34)
$jar = Join-Path $sdk "platforms\android-35\android.jar"
if (-not (Test-Path $jar)) {
    $plat = Get-ChildItem (Join-Path $sdk "platforms") -Directory |
        Where-Object { $_.Name -match '^android-(\d+)$' -and [int]$Matches[1] -ge 34 } |
        Sort-Object { [int]($_.Name -replace '^android-', '') } -Descending |
        Select-Object -First 1
    if (-not $plat) { throw "Android platform API 34+ not found under $sdk\platforms" }
    $jar = Join-Path $plat.FullName "android.jar"
}

# Auto-discover JDK 17+
$jdkHome = $null
$jdkCandidates = @($env:JAVA_HOME)
if ($env:USERPROFILE) {
    $jdkCandidates += @(
        (Join-Path $env:USERPROFILE "dev\jdk-17"),
        (Join-Path $env:USERPROFILE "dev\jdk-21")
    )
}
$jdkCandidates += @(
    "C:\Program Files\Android\Android Studio\jbr",
    "C:\Program Files\Eclipse Adoptium\jdk-17*",
    "C:\Program Files\Java\jdk-17*"
)
foreach ($cand in $jdkCandidates) {
    if (-not $cand) { continue }
    $resolved = Get-Item $cand -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($resolved -and (Test-Path (Join-Path $resolved.FullName "bin\javac.exe"))) {
        $jdkHome = $resolved.FullName
        break
    }
}
if (-not $jdkHome) {
    $javacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
    if ($javacCmd) {
        $jdkHome = Split-Path -Parent (Split-Path -Parent $javacCmd.Source)
    }
}
if (-not $jdkHome) { throw "JDK 17+ not found. Set JAVA_HOME or add javac to PATH." }
$jdk = Join-Path $jdkHome "bin"

$build    = Join-Path $proj "build"
$resStage = Join-Path $build "res_stage"
$gen      = Join-Path $build "gen"
$obj      = Join-Path $build "obj"
$resZip   = Join-Path $build "res.zip"
$apkRaw   = Join-Path $build "app-unaligned.apk"
$apkAln   = Join-Path $build "app-aligned.apk"
$apkOut   = Join-Path $build $ApkName

if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force -Path $gen, $obj, $resStage | Out-Null

# Stage resources so optional build-time branding never dirties tracked files
Copy-Item -Path (Join-Path $proj "res\*") -Destination $resStage -Recurse -Force

if ($SkipLocalBootVideo) {
    $localVid = Join-Path $resStage "raw\boot_loading.mp4"
    if (Test-Path $localVid) { Remove-Item $localVid -Force }
}

if ($AppName) {
    $esc = [System.Security.SecurityElement]::Escape($AppName.Trim())
    $stringsXml = @"
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">$esc</string>
    <string name="av_sync_label">AV Sync</string>
    <string name="accessibility_service_label">$esc System Controls</string>
</resources>
"@
    $stringsPath = Join-Path $resStage "values\strings.xml"
    [System.IO.File]::WriteAllText($stringsPath, ($stringsXml -replace "`r`n", "`n"), [System.Text.UTF8Encoding]::new($false))
    Write-Host "[Brand] App label set to '$AppName'"
}

if ($BootMedia) {
    if (-not (Test-Path $BootMedia)) { throw "BootMedia file not found: $BootMedia" }
    $rawDir = Join-Path $resStage "raw"
    New-Item -ItemType Directory -Force -Path $rawDir | Out-Null
    Copy-Item -Force $BootMedia (Join-Path $rawDir "boot_loading.mp4")
    Write-Host "[Brand] Bundled startup media: $BootMedia"
}

if ($AppIcon) {
    if (-not (Test-Path $AppIcon)) { throw "AppIcon file not found: $AppIcon" }
    $ext = [System.IO.Path]::GetExtension($AppIcon).ToLowerInvariant()
    if ($ext -notin @(".png", ".webp", ".xml")) {
        throw "AppIcon must be .png, .webp, or Android vector .xml (got $ext)"
    }
    $drawDir = Join-Path $resStage "drawable"
    Get-ChildItem $drawDir -Filter "ic_stinger_logo.*" -ErrorAction SilentlyContinue | Remove-Item -Force
    Copy-Item -Force $AppIcon (Join-Path $drawDir ("ic_stinger_logo" + $ext))
    Write-Host "[Brand] Bundled launcher icon: $AppIcon"
}

Write-Host "[1/5] Compiling resources with aapt2 ($btDir)..."
& "$bt\aapt2.exe" compile --dir $resStage -o $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/5] Linking resources & generating R.java..."
& "$bt\aapt2.exe" link -o $apkRaw -I $jar --manifest (Join-Path $proj "AndroidManifest.xml") --java $gen $resZip --auto-add-overlay -0 mp4
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/5] Compiling Java sources with JDK ($jdkHome)..."
$javaFiles = @(Get-ChildItem (Join-Path $proj "src") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
$javaFiles += @(Get-ChildItem $gen -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
& "$jdk\javac.exe" -encoding UTF-8 --release 17 -cp $jar -d $obj @javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/5] Converting bytecode to DEX with d8..."
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$classesJar = Join-Path $build "classes.jar"
[System.IO.Compression.ZipFile]::CreateFromDirectory($obj, $classesJar)
$env:JAVA_HOME = $jdkHome
$env:PATH = "$jdk;$env:PATH"
$d8Jar = Join-Path $bt "lib\d8.jar"
if (Test-Path $d8Jar) {
    & "$jdk\java.exe" -Xmx512m -cp $d8Jar com.android.tools.r8.D8 --min-api 34 --lib $jar --output $build $classesJar
} else {
    & "$bt\d8.bat" --min-api 34 --lib $jar --output $build $classesJar
}
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/5] Packaging, aligning, and signing APK..."
$zip = [System.IO.Compression.ZipFile]::Open($apkRaw, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, (Join-Path $build "classes.dex"), "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $zip.Dispose()
}

& "$bt\zipalign.exe" -f -p 4 $apkRaw $apkAln
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

if (-not $Keystore) {
    $ks = Join-Path $build "debug.jks"
} else {
    $ks = $Keystore
}

if (-not (Test-Path $ks)) {
    & "$jdk\keytool.exe" -genkeypair -noprompt -keystore $ks -storepass $KeyPass -keypass $KeyPass -alias $KeyAlias -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=TboxCockpitLauncher,OU=Automotive,O=OpenSource,C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

& "$bt\apksigner.bat" sign --ks $ks --ks-pass "pass:$KeyPass" --key-pass "pass:$KeyPass" --ks-key-alias $KeyAlias --out $apkOut $apkAln
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }
$verifyOut = & "$bt\apksigner.bat" verify --verbose $apkOut
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }
$verifyOut | Select-Object -First 8

Get-Item $apkOut | Select-Object FullName, Length
