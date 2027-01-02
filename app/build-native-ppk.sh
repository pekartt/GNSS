#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CPP_DIR="$SCRIPT_DIR/src/main/cpp"
RTK_SRC="$CPP_DIR/rtklib/src"
RTK_RCV="$RTK_SRC/rcv"
RTK_APP="$CPP_DIR/rtklib/app"
CRX_SRC="$CPP_DIR/rnxcmp/crx2rnx.c"

OUT_JNI_DIR="${1:-$SCRIPT_DIR/build/generated/ppkJniLibs}"
OUT_HOST_DIR="${2:-$SCRIPT_DIR/build/generated/ppkHostBin}"

# Hitta installerad Android NDK
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
NDK_DIR="${ANDROID_NDK_HOME:-}"
if [[ -z "$NDK_DIR" ]] && [[ -d "$SDK_DIR/ndk" ]]; then
    NDK_DIR="$(find "$SDK_DIR/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
fi
if [[ -z "$NDK_DIR" || ! -d "$NDK_DIR" ]]; then
    echo "ERROR: Android NDK hittades inte i $SDK_DIR/ndk" >&2
    exit 1
fi

TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
STRIP="$TOOLCHAIN/llvm-strip"

RTK_DEFINES=(
    -DTRACE
    -DENAGLO
    -DENAQZS
    -DENAGAL
    -DENACMP
    -DENAIRN
    -DNFREQ=4
    -DNEXOBS=3
)

COMMON_CFLAGS=(
    -std=c99
    -O2
    -fPIE
    -Wno-unused-but-set-variable
    -Wno-unused-function
    -Wno-unused-variable
    -Wno-deprecated-declarations
    -Wno-format-security
    -Wno-pointer-sign
    "-I$RTK_SRC"
    "${RTK_DEFINES[@]}"
)

CONVBIN_SRCS=(
    "$RTK_APP/convbin.c"
    "$RTK_SRC/rtkcmn.c"
    "$RTK_SRC/trace.c"
    "$RTK_SRC/rinex.c"
    "$RTK_SRC/sbas.c"
    "$RTK_SRC/preceph.c"
    "$RTK_SRC/rcvraw.c"
    "$RTK_SRC/convrnx.c"
    "$RTK_SRC/rtcm.c"
    "$RTK_SRC/rtcm2.c"
    "$RTK_SRC/rtcm3.c"
    "$RTK_SRC/rtcm3e.c"
    "$RTK_SRC/pntpos.c"
    "$RTK_SRC/ephemeris.c"
    "$RTK_SRC/ionex.c"
    "$RTK_SRC/sofa.c"
    "$RTK_RCV/novatel.c"
    "$RTK_RCV/ublox.c"
    "$RTK_RCV/crescent.c"
    "$RTK_RCV/skytraq.c"
    "$RTK_RCV/javad.c"
    "$RTK_RCV/nvs.c"
    "$RTK_RCV/binex.c"
    "$RTK_RCV/rt17.c"
    "$RTK_RCV/septentrio.c"
    "$RTK_RCV/swiftnav.c"
    "$RTK_RCV/unicore.c"
)

RNX2RTKP_SRCS=(
    "$RTK_APP/rnx2rtkp.c"
    "$RTK_SRC/rtkcmn.c"
    "$RTK_SRC/trace.c"
    "$RTK_SRC/rinex.c"
    "$RTK_SRC/rtkpos.c"
    "$RTK_SRC/postpos.c"
    "$RTK_SRC/solution.c"
    "$RTK_SRC/lambda.c"
    "$RTK_SRC/geoid.c"
    "$RTK_SRC/sbas.c"
    "$RTK_SRC/preceph.c"
    "$RTK_SRC/pntpos.c"
    "$RTK_SRC/ephemeris.c"
    "$RTK_SRC/options.c"
    "$RTK_SRC/ppp.c"
    "$RTK_SRC/ppp_ar.c"
    "$RTK_SRC/rtcm.c"
    "$RTK_SRC/rtcm2.c"
    "$RTK_SRC/rtcm3.c"
    "$RTK_SRC/rtcm3e.c"
    "$RTK_SRC/ionex.c"
    "$RTK_SRC/tides.c"
    "$RTK_SRC/sofa.c"
)

build_target() {
    local abi="$1"
    local cc="$2"
    local out_dir="$3"
    local extra_ldflags="$4"
    local strip_bin="$5"

    mkdir -p "$out_dir"
    echo "[PPK Native] Building $abi..."

    "$cc" "${COMMON_CFLAGS[@]}" -pie $extra_ldflags \
        "${CONVBIN_SRCS[@]}" -lm -o "$out_dir/libconvbin.so"

    "$cc" "${COMMON_CFLAGS[@]}" -pie $extra_ldflags \
        "${RNX2RTKP_SRCS[@]}" -lm -o "$out_dir/librnx2rtkp.so"

    "$cc" -O2 -fPIE -pie $extra_ldflags -Wno-unused-result -Wno-format-security \
        "$CRX_SRC" -o "$out_dir/libcrx2rnx.so"

    if [[ -n "$strip_bin" && -x "$strip_bin" ]]; then
        "$strip_bin" "$out_dir/libconvbin.so" "$out_dir/librnx2rtkp.so" "$out_dir/libcrx2rnx.so"
    fi
}

build_target "arm64-v8a"   "$TOOLCHAIN/aarch64-linux-android26-clang"  "$OUT_JNI_DIR/arm64-v8a"   "-Wl,-z,max-page-size=16384" "$STRIP"
build_target "armeabi-v7a" "$TOOLCHAIN/armv7a-linux-androideabi26-clang" "$OUT_JNI_DIR/armeabi-v7a" "-Wl,-z,max-page-size=16384" "$STRIP"
build_target "x86_64"      "$TOOLCHAIN/x86_64-linux-android26-clang"   "$OUT_JNI_DIR/x86_64"      "-Wl,-z,max-page-size=16384" "$STRIP"

# Bygg även värdbinärer för JVM-enhetstester om clang eller gcc finns
HOST_CC=""
if command -v clang >/dev/null 2>&1; then
    HOST_CC="clang"
elif command -v gcc >/dev/null 2>&1; then
    HOST_CC="gcc"
fi
if [[ -n "$HOST_CC" ]]; then
    build_target "linux-host" "$HOST_CC" "$OUT_HOST_DIR" "" ""
fi

echo "[PPK Native] Klar:"
ls -lh "$OUT_JNI_DIR"/*/*.so
