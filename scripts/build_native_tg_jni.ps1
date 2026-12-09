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
            $dirs = Get-ChildItem -Path $ndkRoot -Directory | Sort-Object -Property @(
                @{ Expression = {
                    $parsed = $null
                    if ([version]::TryParse(($_.Name -replace '[^0-9.].*$', ''), [ref]$parsed)) {
                        $parsed
                    } else {
                        [version]"0.0"
                    }
                }; Descending = $true },
                @{ Expression = { $_.Name }; Descending = $true }
            )
            if ($dirs.Count -gt 0) {
                return $dirs[0].FullName
            }
        }
    }
    throw "Android NDK not found. Pass -NdkHome or set ANDROID_NDK_HOME / ANDROID_HOME."
}

function Test-ElfAlignment {
    param(
        [string]$SoPath,
        [string]$ResolvedNdkHome,
        [int]$MinAlignBytes = 16384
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
        throw "llvm-readelf.exe not found in PATH or under $ResolvedNdkHome\toolchains\llvm\prebuilt; cannot verify PT_LOAD alignment for $SoPath"
    }

    $output = & $readelf -lW $SoPath
    if ($LASTEXITCODE -ne 0) {
        throw "llvm-readelf failed on $SoPath"
    }

    $minAlignHex = "0x{0:x}" -f $MinAlignBytes
    $loadAligns = @()
    foreach ($line in $output) {
        if ($line -match '^\s*LOAD\s+') {
            $tokens = ($line.Trim() -split '\s+')
            $alignHex = $tokens[-1]
            $loadAligns += $alignHex
            $alignDec = [Convert]::ToInt64($alignHex, 16)
            if ($alignDec -lt $MinAlignBytes) {
                throw "$SoPath has PT_LOAD p_align=$alignHex ($alignDec bytes) < $minAlignHex ($MinAlignBytes bytes)"
            }
        }
    }

    if ($loadAligns.Count -eq 0) {
        throw "No PT_LOAD segments found in $SoPath"
    }
    Write-Host "OK: $SoPath satisfies PT_LOAD >= $minAlignHex ($($loadAligns -join ', '))"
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
    $prevAarch64Rustflags = $env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS
    $prevArmv7Rustflags = $env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS

    $env:ANDROID_NDK_HOME = $resolvedNdk
    $env:ANDROID_NDK_ROOT = $resolvedNdk
    $pageFlag = "-C link-arg=-Wl,-z,max-page-size=16384"
    $aarch64Parts = @($prevRustflags, $prevAarch64Rustflags, $pageFlag) | Where-Object { $_ -and $_.Trim() }
    $armv7Parts = @($prevRustflags, $prevArmv7Rustflags) | Where-Object { $_ -and $_.Trim() }
    # Apply 16KB page-size alignment strictly to aarch64-linux-android; clear global RUSTFLAGS
    # (whose precedence would otherwise override target-specific rustflags or leak into 32-bit armeabi-v7a).
    Remove-Item Env:RUSTFLAGS -ErrorAction SilentlyContinue
    $env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = ($aarch64Parts -join " ")
    if ($armv7Parts.Count -gt 0) {
        $env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS = ($armv7Parts -join " ")
    }

    $jniLibsDir = Join-Path $RepoRoot "app\src\main\jniLibs"
    New-Item -ItemType Directory -Force -Path $jniLibsDir | Out-Null

    Write-Host "Using ANDROID_NDK_HOME=$resolvedNdk"
    Write-Host "Building Android libtg_jni.so (arm64-v8a with 16KB page-size alignment, armeabi-v7a)..."
    Push-Location $CrateDir
    try {
        & cargo ndk --platform $AndroidApiLevel -t arm64-v8a -t armeabi-v7a -o $jniLibsDir build --release
        if ($LASTEXITCODE -ne 0) {
            throw "cargo ndk build failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
        $env:ANDROID_NDK_HOME = $prevNdkHome
        $env:ANDROID_NDK_ROOT = $prevNdkRoot
        $env:RUSTFLAGS = $prevRustflags
        $env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = $prevAarch64Rustflags
        $env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS = $prevArmv7Rustflags
    }

    # 64-bit arm64-v8a must satisfy Android 15 16KB page-size alignment (0x4000);
    # 32-bit armeabi-v7a is not a 16KB page target ABI and only requires >= 4KB (0x1000).
    $abiMinAlign = @{
        "arm64-v8a" = 16384
        "armeabi-v7a" = 4096
    }
    foreach ($abi in @("arm64-v8a", "armeabi-v7a")) {
        $soPath = Join-Path $jniLibsDir "$abi\libtg_jni.so"
        Test-ElfAlignment -SoPath $soPath -ResolvedNdkHome $resolvedNdk -MinAlignBytes $abiMinAlign[$abi]
        $sizeKb = [math]::Round((Get-Item $soPath).Length / 1KB, 1)
        Write-Host "Built $soPath ($sizeKb KB)"
    }
}
