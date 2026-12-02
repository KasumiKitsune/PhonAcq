[CmdletBinding()]
param(
    [switch]$Desktop,
    [switch]$Android,
    [string]$NdkHome = "",
    [int]$AndroidApiLevel = 24
)

$ErrorActionPreference = "Stop"

if (-not $Desktop -and -not $Android) {
    $Desktop = $true
}

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..")).Path
$CrateDir = Join-Path $RepoRoot "native\tg-jni"
$CargoToml = Join-Path $CrateDir "Cargo.toml"

if (-not (Test-Path $CargoToml)) {
    throw "Rust JNI crate not found at $CargoToml"
}

function Resolve-AndroidNdkHome {
    param([string]$ExplicitNdk)

    if ($ExplicitNdk -and (Test-Path $ExplicitNdk)) {
        return (Resolve-Path $ExplicitNdk).Path
    }
    if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) {
        return (Resolve-Path $env:ANDROID_NDK_HOME).Path
    }
    if ($env:ANDROID_NDK_ROOT -and (Test-Path $env:ANDROID_NDK_ROOT)) {
        return (Resolve-Path $env:ANDROID_NDK_ROOT).Path
    }

    $sdkCandidates = @(
        $env:ANDROID_SDK_ROOT,
        $env:ANDROID_HOME,
        (Join-Path $env:LOCALAPPDATA "Android\Sdk")
    ) | Where-Object { $_ -and (Test-Path $_) }

    foreach ($sdk in $sdkCandidates) {
        $ndkRoot = Join-Path $sdk "ndk"
        if (Test-Path $ndkRoot) {
            $dirs = Get-ChildItem -Path $ndkRoot -Directory | Sort-Object Name -Descending
            if ($dirs.Count -gt 0) {
                return $dirs[0].FullName
            }
        }
    }
    throw "Android NDK not found. Pass -NdkHome or set ANDROID_NDK_HOME / ANDROID_HOME."
}

function Test-Elf16kAlignment {
    param(
        [string]$SoPath,
        [string]$ResolvedNdkHome
    )

    if (-not (Test-Path $SoPath)) {
        throw "Missing Android native library: $SoPath"
    }

    $readelf = Get-Command "llvm-readelf.exe" -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source -First 1
    if (-not $readelf) {
        $readelf = Get-ChildItem -Path (Join-Path $ResolvedNdkHome "toolchains\llvm\prebuilt") -Filter "llvm-readelf.exe" -Recurse -ErrorAction SilentlyContinue |
            Select-Object -ExpandProperty FullName -First 1
    }
    if (-not $readelf) {
        Write-Warning "llvm-readelf.exe not found; skipping PT_LOAD 16KB alignment check for $SoPath"
        return
    }

    $output = & $readelf -lW $SoPath
    if ($LASTEXITCODE -ne 0) {
        throw "llvm-readelf failed on $SoPath"
    }

    $loadAligns = @()
    foreach ($line in $output) {
        if ($line -match '^\s*LOAD\s+') {
            $tokens = ($line.Trim() -split '\s+')
            $alignHex = $tokens[-1]
            $loadAligns += $alignHex
            $alignDec = [Convert]::ToInt64($alignHex, 16)
            if ($alignDec -lt 16384) {
                throw "$SoPath has PT_LOAD p_align=$alignHex ($alignDec bytes) < 0x4000 (16384 bytes)"
            }
        }
    }

    if ($loadAligns.Count -eq 0) {
        throw "No PT_LOAD segments found in $SoPath"
    }
    Write-Host "OK: $SoPath satisfies PT_LOAD >= 0x4000 ($($loadAligns -join ', '))"
}

if ($Desktop) {
    $destDir = Join-Path $RepoRoot "desktop-windows\src\main\resources\native\win-x64"
    New-Item -ItemType Directory -Force -Path $destDir | Out-Null

    Write-Host "Building Desktop tg_jni.dll (x86_64-pc-windows-msvc, release)..."
    Push-Location $CrateDir
    try {
        & cargo build --release --target x86_64-pc-windows-msvc
        if ($LASTEXITCODE -ne 0) {
            throw "cargo build --release failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
    }

    $builtDll = Join-Path $CrateDir "target\x86_64-pc-windows-msvc\release\tg_jni.dll"
    if (-not (Test-Path $builtDll)) {
        throw "Built DLL not found at $builtDll"
    }
    $destDll = Join-Path $destDir "tg_jni.dll"
    Copy-Item -Path $builtDll -Destination $destDll -Force
    $sizeKb = [math]::Round((Get-Item $destDll).Length / 1KB, 1)
    Write-Host "Deployed $destDll ($sizeKb KB)"
}

if ($Android) {
    & cargo ndk --version | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "cargo-ndk is required. Install with: cargo install cargo-ndk --locked"
    }

    $resolvedNdk = Resolve-AndroidNdkHome -ExplicitNdk $NdkHome
    $prevNdkHome = $env:ANDROID_NDK_HOME
    $prevNdkRoot = $env:ANDROID_NDK_ROOT
    $prevRustflags = $env:RUSTFLAGS

    $env:ANDROID_NDK_HOME = $resolvedNdk
    $env:ANDROID_NDK_ROOT = $resolvedNdk
    $pageFlag = "-C link-arg=-Wl,-z,max-page-size=16384"
    $env:RUSTFLAGS = if ($prevRustflags) { "$prevRustflags $pageFlag" } else { $pageFlag }

    $jniLibsDir = Join-Path $RepoRoot "app\src\main\jniLibs"
    New-Item -ItemType Directory -Force -Path $jniLibsDir | Out-Null

    Write-Host "Using ANDROID_NDK_HOME=$resolvedNdk"
    Write-Host "Building Android libtg_jni.so (arm64-v8a, armeabi-v7a) with 16KB page-size alignment..."
    Push-Location $CrateDir
    try {
        & cargo ndk -p $AndroidApiLevel -t arm64-v8a -t armeabi-v7a -o $jniLibsDir build --release
        if ($LASTEXITCODE -ne 0) {
            throw "cargo ndk build failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
        $env:ANDROID_NDK_HOME = $prevNdkHome
        $env:ANDROID_NDK_ROOT = $prevNdkRoot
        $env:RUSTFLAGS = $prevRustflags
    }

    foreach ($abi in @("arm64-v8a", "armeabi-v7a")) {
        $soPath = Join-Path $jniLibsDir "$abi\libtg_jni.so"
        Test-Elf16kAlignment -SoPath $soPath -ResolvedNdkHome $resolvedNdk
        $sizeKb = [math]::Round((Get-Item $soPath).Length / 1KB, 1)
        Write-Host "Built $soPath ($sizeKb KB)"
    }
}
