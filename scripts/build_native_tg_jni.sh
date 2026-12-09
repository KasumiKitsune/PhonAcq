#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CRATE_DIR="${REPO_ROOT}/native/tg-jni"
JNI_LIBS_DIR="${REPO_ROOT}/app/src/main/jniLibs"
DESKTOP_NATIVE_DIR="${REPO_ROOT}/desktop-windows/src/main/resources/native"

BUILD_ANDROID=0
BUILD_DESKTOP=0
RUST_TARGET=""
ANDROID_API_LEVEL="${ANDROID_API_LEVEL:-24}"

usage() {
  cat <<'EOF'
Usage: scripts/build_native_tg_jni.sh [--android] [--desktop] [--all] [--target <rust-triple>]

Options:
  --android             Build Android arm64-v8a (16KB page-aligned) & armeabi-v7a libtg_jni.so
                        into app/src/main/jniLibs/<abi>/libtg_jni.so
  --desktop             Build Desktop native library into desktop-windows/src/main/resources/native/<platform>/
  --all                 Build both --desktop and --android
  --target <triple>     Explicit Rust target triple for --desktop (e.g. aarch64-apple-darwin, x86_64-apple-darwin)
  -h, --help            Show this help message
EOF
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --android)
      BUILD_ANDROID=1
      shift
      ;;
    --desktop)
      BUILD_DESKTOP=1
      shift
      ;;
    --all)
      BUILD_ANDROID=1
      BUILD_DESKTOP=1
      shift
      ;;
    --target)
      if [ "$#" -lt 2 ]; then
        echo "ERROR: --target requires a value" >&2
        exit 1
      fi
      RUST_TARGET="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "ERROR: Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

if [ "$BUILD_ANDROID" -eq 0 ] && [ "$BUILD_DESKTOP" -eq 0 ]; then
  usage >&2
  exit 1
fi

if [ ! -f "${CRATE_DIR}/Cargo.toml" ]; then
  echo "ERROR: Rust JNI crate not found at ${CRATE_DIR}/Cargo.toml" >&2
  exit 1
fi

resolve_ndk_home() {
  if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "${ANDROID_NDK_HOME}" ]; then
    echo "${ANDROID_NDK_HOME}"
    return 0
  fi
  if [ -n "${ANDROID_NDK_ROOT:-}" ] && [ -d "${ANDROID_NDK_ROOT}" ]; then
    echo "${ANDROID_NDK_ROOT}"
    return 0
  fi
  local sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
  if [ -n "$sdk_root" ] && [ -d "${sdk_root}/ndk" ]; then
    local latest_ndk
    latest_ndk="$(find "${sdk_root}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1 || true)"
    if [ -n "$latest_ndk" ]; then
      echo "$latest_ndk"
      return 0
    fi
  fi
  return 1
}

verify_elf_align() {
  local so_file="$1"
  local min_align_bytes="${2:-16384}"
  local min_align_hex
  min_align_hex="$(printf '0x%x' "$min_align_bytes")"
  if [ ! -f "$so_file" ]; then
    echo "ERROR: Missing Android native library: $so_file" >&2
    exit 1
  fi

  local readelf_bin=""
  if command -v readelf >/dev/null 2>&1; then
    readelf_bin="readelf"
  elif command -v llvm-readelf >/dev/null 2>&1; then
    readelf_bin="llvm-readelf"
  elif [ -n "${ANDROID_NDK_HOME:-}" ]; then
    readelf_bin="$(find "${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt" -name llvm-readelf -type f 2>/dev/null | head -n 1 || true)"
  fi

  if [ -z "$readelf_bin" ]; then
    echo "ERROR: Neither readelf nor llvm-readelf found; cannot verify ELF PT_LOAD alignment for $so_file" >&2
    exit 1
  fi

  echo "Verifying ELF PT_LOAD alignment (>= ${min_align_hex}) for $so_file ($readelf_bin):"
  "$readelf_bin" -lW "$so_file"

  local load_aligns
  load_aligns="$("$readelf_bin" -lW "$so_file" | awk '$1 == "LOAD" { print $NF }')"
  if [ -z "$load_aligns" ]; then
    echo "ERROR: No PT_LOAD segments found in $so_file" >&2
    exit 1
  fi

  while IFS= read -r align_hex; do
    [ -z "$align_hex" ] && continue
    local align_dec
    align_dec=$((align_hex))
    if [ "$align_dec" -lt "$min_align_bytes" ]; then
      echo "ERROR: $so_file has PT_LOAD p_align=$align_hex ($align_dec bytes) < ${min_align_hex} (${min_align_bytes} bytes)" >&2
      exit 1
    fi
  done <<< "$load_aligns"

  echo "OK: $so_file meets PT_LOAD alignment >= ${min_align_hex} (${min_align_bytes} bytes)."
}

build_android() {
  if ! command -v cargo >/dev/null 2>&1; then
    echo "ERROR: cargo not found in PATH" >&2
    exit 1
  fi
  if ! cargo ndk --version >/dev/null 2>&1; then
    echo "ERROR: cargo-ndk is required. Install with: cargo install cargo-ndk --locked" >&2
    exit 1
  fi

  local ndk_home
  if ! ndk_home="$(resolve_ndk_home)"; then
    echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME or install NDK r27+ in \$ANDROID_HOME/ndk/." >&2
    exit 1
  fi
  export ANDROID_NDK_HOME="$ndk_home"
  export ANDROID_NDK_ROOT="$ndk_home"
  echo "Using ANDROID_NDK_HOME=${ANDROID_NDK_HOME}"

  mkdir -p "${JNI_LIBS_DIR}"
  local page_flag="-C link-arg=-Wl,-z,max-page-size=16384"
  local base_rustflags="${RUSTFLAGS:-}"
  local aarch64_rustflags="${base_rustflags:+${base_rustflags} }${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS:+${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS} }${page_flag}"
  local armv7_rustflags="${base_rustflags:+${base_rustflags} }${CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS:-}"
  armv7_rustflags="${armv7_rustflags% }"

  echo "Building Android tg_jni (arm64-v8a with 16KB page-size alignment, armeabi-v7a)..."
  (
    cd "${CRATE_DIR}"
    # Apply 16KB page-size alignment strictly to aarch64-linux-android; unset global RUSTFLAGS
    # so it neither overrides target-specific rustflags nor injects 16KB alignment into 32-bit armeabi-v7a.
    unset RUSTFLAGS
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="${aarch64_rustflags}"
    if [ -n "${armv7_rustflags}" ]; then
      export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="${armv7_rustflags}"
    fi
    cargo ndk \
      --platform "${ANDROID_API_LEVEL}" \
      -t arm64-v8a \
      -t armeabi-v7a \
      -o "${JNI_LIBS_DIR}" \
      build --release
  )

  # 64-bit arm64-v8a must satisfy Android 15 16KB page-size alignment (0x4000);
  # 32-bit armeabi-v7a is not a 16KB page target ABI and only requires >= 4KB (0x1000).
  verify_elf_align "${JNI_LIBS_DIR}/arm64-v8a/libtg_jni.so" 16384
  verify_elf_align "${JNI_LIBS_DIR}/armeabi-v7a/libtg_jni.so" 4096
  ls -lh "${JNI_LIBS_DIR}/arm64-v8a/libtg_jni.so" "${JNI_LIBS_DIR}/armeabi-v7a/libtg_jni.so"
}

build_desktop() {
  if ! command -v cargo >/dev/null 2>&1; then
    echo "ERROR: cargo not found in PATH" >&2
    exit 1
  fi

  local target="$RUST_TARGET"
  if [ -z "$target" ]; then
    local uname_s uname_m
    uname_s="$(uname -s)"
    uname_m="$(uname -m)"
    case "${uname_s}:${uname_m}" in
      Darwin:arm64|Darwin:aarch64) target="aarch64-apple-darwin" ;;
      Darwin:x86_64)               target="x86_64-apple-darwin" ;;
      Linux:x86_64)                target="x86_64-unknown-linux-gnu" ;;
      Linux:aarch64|Linux:arm64)   target="aarch64-unknown-linux-gnu" ;;
      *)
        echo "ERROR: Unsupported host ${uname_s}/${uname_m}; pass --target explicitly." >&2
        exit 1
        ;;
    esac
  fi

  local platform_dir lib_name deploy_target_env=""
  case "$target" in
    aarch64-apple-darwin)
      platform_dir="macos-arm64"
      lib_name="libtg_jni.dylib"
      deploy_target_env="${MACOSX_DEPLOYMENT_TARGET:-11.0}"
      ;;
    x86_64-apple-darwin)
      platform_dir="macos-x64"
      lib_name="libtg_jni.dylib"
      deploy_target_env="${MACOSX_DEPLOYMENT_TARGET:-10.15}"
      ;;
    x86_64-unknown-linux-gnu)
      platform_dir="linux-x64"
      lib_name="libtg_jni.so"
      ;;
    aarch64-unknown-linux-gnu)
      platform_dir="linux-arm64"
      lib_name="libtg_jni.so"
      ;;
    *)
      echo "ERROR: Unsupported desktop target: $target" >&2
      exit 1
      ;;
  esac

  echo "Building Desktop tg_jni for ${target} -> ${platform_dir}/${lib_name}..."
  (
    cd "${CRATE_DIR}"
    if [ -n "$deploy_target_env" ]; then
      export MACOSX_DEPLOYMENT_TARGET="$deploy_target_env"
    fi
    cargo build --release --target "${target}"
  )

  local built_lib="${CRATE_DIR}/target/${target}/release/${lib_name}"
  if [ ! -f "$built_lib" ]; then
    echo "ERROR: Expected built library not found at $built_lib" >&2
    exit 1
  fi

  local dest_dir="${DESKTOP_NATIVE_DIR}/${platform_dir}"
  mkdir -p "${dest_dir}"
  cp -f "${built_lib}" "${dest_dir}/${lib_name}"
  ls -lh "${dest_dir}/${lib_name}"
  if command -v file >/dev/null 2>&1; then
    file "${dest_dir}/${lib_name}"
  fi
}

if [ "$BUILD_DESKTOP" -eq 1 ]; then
  build_desktop
fi
if [ "$BUILD_ANDROID" -eq 1 ]; then
  build_android
fi
