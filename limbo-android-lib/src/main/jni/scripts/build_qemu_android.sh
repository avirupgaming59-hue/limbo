#!/usr/bin/env bash
# Reproducible Android NDK build pipeline for QEMU 9.1.2 LTS (TCG-only) + qemu-img
# License: GPL-2.0 (matches Limbo & QEMU)
# Usage:
#   ANDROID_NDK_HOME=/path/to/ndk BUILD_HOST=arm64-v8a BUILD_GUEST=aarch64-softmmu \
#   USE_HEADLESS=true ./build_qemu_android.sh
set -euo pipefail

QEMU_VERSION="${QEMU_VERSION:-9.1.2}"
QEMU_URL="https://download.qemu.org/qemu-${QEMU_VERSION}.tar.xz"
# Set QEMU_SHA256 from official release digest before running in CI (fail-closed if empty when STRICT_CHECKSUM=1).
QEMU_SHA256="${QEMU_SHA256:-}"
STRICT_CHECKSUM="${STRICT_CHECKSUM:-1}"

BUILD_HOST="${BUILD_HOST:-arm64-v8a}"
BUILD_GUEST="${BUILD_GUEST:-aarch64-softmmu}"
API_LEVEL="${API_LEVEL:-24}"
USE_HEADLESS="${USE_HEADLESS:-true}"
USE_VIRTFS="${USE_VIRTFS:-true}"
BUILD_THREADS="${BUILD_THREADS:-$(nproc 2>/dev/null || echo 4)}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JNI_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
WORK_DIR="${WORK_DIR:-${JNI_ROOT}/build-qemu-${BUILD_HOST}}"
SRC_DIR="${WORK_DIR}/src"
OUT_DIR="${WORK_DIR}/out"
TOOLCHAIN_MANIFEST="${OUT_DIR}/toolchain-manifest.txt"

ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${ANDROID_NDK_HOME}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME is not set or does not exist." >&2
    exit 1
fi

for tool in curl tar meson ninja cmake python3 sha256sum; do
    if ! command -v "${tool}" >/dev/null 2>&1; then
        echo "ERROR: Missing required host build tool: ${tool}" >&2
        exit 1
    fi
done

case "${BUILD_HOST}" in
    arm64-v8a)
        TARGET_TRIPLE="aarch64-linux-android"
        MESON_CPU_FAMILY="aarch64"
        MESON_CPU="cortex-a53"
        EXTRA_ARCH_FLAGS="-march=armv8-a -mtune=cortex-a53 -fPIC"
        ;;
    armeabi-v7a)
        TARGET_TRIPLE="armv7a-linux-androideabi"
        MESON_CPU_FAMILY="arm"
        MESON_CPU="armv7-a"
        EXTRA_ARCH_FLAGS="-march=armv7-a -mfpu=neon -fPIC"
        ;;
    x86_64)
        TARGET_TRIPLE="x86_64-linux-android"
        MESON_CPU_FAMILY="x86_64"
        MESON_CPU="x86_64"
        EXTRA_ARCH_FLAGS="-fPIC"
        ;;
    *)
        echo "ERROR: Unsupported BUILD_HOST ABI: ${BUILD_HOST}" >&2
        exit 1
        ;;
esac

NDK_TOOLCHAIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64"
CC="${NDK_TOOLCHAIN}/bin/${TARGET_TRIPLE}${API_LEVEL}-clang"
CXX="${NDK_TOOLCHAIN}/bin/${TARGET_TRIPLE}${API_LEVEL}-clang++"
AR="${NDK_TOOLCHAIN}/bin/llvm-ar"
STRIP="${NDK_TOOLCHAIN}/bin/llvm-strip"
SYSROOT="${NDK_TOOLCHAIN}/sysroot"

if [[ ! -x "${CC}" ]]; then
    echo "ERROR: NDK compiler not found at ${CC}" >&2
    exit 1
fi

mkdir -p "${SRC_DIR}" "${OUT_DIR}"

TARBALL="${SRC_DIR}/qemu-${QEMU_VERSION}.tar.xz"
if [[ ! -f "${TARBALL}" ]]; then
    echo "[1/5] Downloading official QEMU ${QEMU_VERSION} from ${QEMU_URL}..."
    curl --fail --location --retry 3 --output "${TARBALL}" "${QEMU_URL}"
fi

ACTUAL_SHA256="$(sha256sum "${TARBALL}" | awk '{print $1}')"
echo "[2/5] Verifying SHA-256 digest of QEMU ${QEMU_VERSION}: ${ACTUAL_SHA256}"
if [[ -n "${QEMU_SHA256}" ]]; then
    if [[ "${ACTUAL_SHA256}" != "${QEMU_SHA256}" ]]; then
        echo "ERROR: SHA-256 mismatch! Expected ${QEMU_SHA256}, got ${ACTUAL_SHA256}" >&2
        exit 1
    fi
elif [[ "${STRICT_CHECKSUM}" == "1" ]]; then
    echo "ERROR: QEMU_SHA256 must be pinned when STRICT_CHECKSUM=1." >&2
    exit 1
else
    echo "WARN: Proceeding without pinned QEMU_SHA256 (STRICT_CHECKSUM=0)." >&2
fi

QEMU_SRC="${SRC_DIR}/qemu-${QEMU_VERSION}"
if [[ ! -d "${QEMU_SRC}" ]]; then
    tar -xJf "${TARBALL}" -C "${SRC_DIR}"
fi

# Generate Meson cross-file for Android NDK
CROSS_FILE="${WORK_DIR}/android-${BUILD_HOST}.cross"
cat > "${CROSS_FILE}" <<EOF
[binaries]
c = '${CC}'
cpp = '${CXX}'
ar = '${AR}'
strip = '${STRIP}'
pkgconfig = 'pkg-config'

[properties]
sys_root = '${SYSROOT}'
needs_exe_wrapper = true

[built-in options]
c_args = ['--sysroot=${SYSROOT}', '-O2', '-D__ANDROID__', '-D__LIMBO__', '-DANDROID_API=${API_LEVEL}', '-fstack-protector-strong']
c_link_args = ['--sysroot=${SYSROOT}', '-Wl,-z,relro', '-Wl,-z,now', '-Wl,-z,noexecstack', '-llog', '-ldl', '-pthread']
cpp_args = ['--sysroot=${SYSROOT}', '-O2', '-D__ANDROID__', '-D__LIMBO__']
cpp_link_args = ['--sysroot=${SYSROOT}', '-Wl,-z,relro', '-Wl,-z,now', '-Wl,-z,noexecstack', '-llog', '-ldl', '-pthread']

[host_machine]
system = 'android'
cpu_family = '${MESON_CPU_FAMILY}'
cpu = '${MESON_CPU}'
endian = 'little'
EOF

QEMU_FLAGS=(
    "--cross-prefix=${NDK_TOOLCHAIN}/bin/${TARGET_TRIPLE}-"
    "--target-list=${BUILD_GUEST}"
    "--enable-tcg"
    "--disable-kvm"
    "--disable-xen"
    "--disable-hvf"
    "--disable-whpx"
    "--disable-nvmm"
    "--disable-gtk"
    "--disable-cocoa"
    "--disable-curses"
    "--disable-opengl"
    "--disable-virglrenderer"
    "--disable-spice"
    "--disable-brlapi"
    "--disable-curl"
    "--disable-libnfs"
    "--disable-libiscsi"
    "--disable-rbd"
    "--disable-glusterfs"
    "--disable-smartcard"
    "--disable-libusb"
    "--disable-usb-redir"
    "--disable-tpm"
    "--disable-docs"
    "--disable-guest-agent"
    "--disable-linux-aio"
    "--disable-linux-io-uring"
    "--disable-seccomp"
    "--disable-cap-ng"
    "--disable-numa"
    "--disable-vhost-net"
    "--disable-vhost-scsi"
    "--disable-vhost-user"
    "--disable-modules"
    "--disable-werror"
    "--disable-user"
    "--enable-slirp"
    "--enable-fdt"
    "--enable-tools"
    "--with-coroutine=sigaltstack"
    "--meson=meson"
    "--extra-cflags=${EXTRA_ARCH_FLAGS} -D__ANDROID__ -D__LIMBO__"
)

if [[ "${USE_VIRTFS}" == "true" ]]; then
    QEMU_FLAGS+=("--enable-virtfs")
else
    QEMU_FLAGS+=("--disable-virtfs")
fi

if [[ "${USE_HEADLESS}" == "true" ]]; then
    QEMU_FLAGS+=("--disable-sdl" "--disable-sdl-image" "--disable-vnc" "--audio-drv-list=")
else
    QEMU_FLAGS+=("--enable-vnc" "--disable-vnc-jpeg" "--disable-vnc-sasl")
fi

echo "[3/5] Configuring QEMU ${QEMU_VERSION} for ${BUILD_HOST} (${BUILD_GUEST}, headless=${USE_HEADLESS})..."
mkdir -p "${WORK_DIR}/qemu-build"
(
    cd "${WORK_DIR}/qemu-build"
    "${QEMU_SRC}/configure" "${QEMU_FLAGS[@]}"
)

echo "[4/5] Building QEMU + qemu-img with ${BUILD_THREADS} threads..."
ninja -C "${WORK_DIR}/qemu-build" -j "${BUILD_THREADS}"

echo "[5/5] Building liblimbo.so and libcompat-limbo.so via CMake..."
CMAKE_BUILD_DIR="${WORK_DIR}/cmake-build"
cmake -S "${JNI_ROOT}" -B "${CMAKE_BUILD_DIR}" \
    -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="${BUILD_HOST}" \
    -DANDROID_PLATFORM="android-${API_LEVEL}" \
    -DLIMBO_HEADLESS="$( [[ "${USE_HEADLESS}" == "true" ]] && echo ON || echo OFF )"
cmake --build "${CMAKE_BUILD_DIR}" -j "${BUILD_THREADS}"

# Write toolchain and source provenance manifest
{
    echo "qemu_version=${QEMU_VERSION}"
    echo "qemu_url=${QEMU_URL}"
    echo "qemu_tarball_sha256=${ACTUAL_SHA256}"
    echo "build_host_abi=${BUILD_HOST}"
    echo "build_guest=${BUILD_GUEST}"
    echo "android_api=${API_LEVEL}"
    echo "headless=${USE_HEADLESS}"
    echo "virtfs=${USE_VIRTFS}"
    echo "ndk_path=${ANDROID_NDK_HOME}"
    echo "clang_version=$("${CC}" --version | head -n 1)"
    echo "meson_version=$(meson --version)"
    echo "ninja_version=$(ninja --version)"
    echo "cmake_version=$(cmake --version | head -n 1)"
    echo "build_timestamp_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
} > "${TOOLCHAIN_MANIFEST}"

echo "Build complete. Manifest written to ${TOOLCHAIN_MANIFEST}"
