#!/usr/bin/env bash
# Reproducible Android NDK build pipeline for QEMU 9.1.2 LTS (TCG-only) + qemu-img
# License: GPL-2.0 (matches Limbo & QEMU)
# Usage:
#   ANDROID_NDK_HOME=/path/to/ndk BUILD_HOST=arm64-v8a BUILD_GUEST=aarch64-softmmu \
#   USE_HEADLESS=true ./build_qemu_android.sh
set -euo pipefail

QEMU_VERSION="${QEMU_VERSION:-9.1.2}"
if [[ "${QEMU_VERSION}" != "9.1.2" ]]; then
    echo "ERROR: This integration branch is pinned to official QEMU 9.1.2." >&2
    exit 1
fi
QEMU_URL="https://download.qemu.org/qemu-${QEMU_VERSION}.tar.xz"
# Official QEMU release-manager key, pinned by full primary-key fingerprint.
QEMU_SIGNING_KEY_FINGERPRINT="CEACC9E15534EBABB82D3FA03353C9CEF108B584"
QEMU_SHA256="${QEMU_SHA256:-}" # Optional additional digest pin.

BUILD_HOST="${BUILD_HOST:-arm64-v8a}"
BUILD_GUEST="${BUILD_GUEST:-aarch64-softmmu}"
API_LEVEL="${API_LEVEL:-24}"
USE_HEADLESS="${USE_HEADLESS:-false}"
USE_SDL="${USE_SDL:-true}"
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

for tool in curl tar patch gpg meson ninja cmake python3 sha256sum pkg-config; do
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
HOST_CC="$(command -v cc)"
export AR STRIP

if [[ ! -x "${CC}" || ! -x "${CXX}" ]]; then
    echo "ERROR: Android NDK C/C++ compiler missing (CC=${CC}, CXX=${CXX})." >&2
    exit 1
fi

if [[ "${BUILD_HOST}" != "arm64-v8a" || "${BUILD_GUEST}" != "aarch64-softmmu" ]]; then
    echo "ERROR: The QEMU 9.1.2 JNI shared-library target is currently ARM64-only." >&2
    exit 1
fi

SDL2_LIBRARY=""
if [[ "${USE_HEADLESS}" != "true" ]]; then
    if [[ "${USE_SDL}" != "true" ]]; then
        echo "ERROR: GUI mode must keep SDL enabled. Set USE_SDL=true or explicitly select USE_HEADLESS=true." >&2
        exit 1
    fi
    if [[ -z "${PKG_CONFIG_LIBDIR:-}" ]]; then
        echo "ERROR: SDL GUI mode requires PKG_CONFIG_LIBDIR pointing to Android-ABI SDL2 .pc files." >&2
        exit 1
    fi
    export PKG_CONFIG_SYSROOT_DIR="${PKG_CONFIG_SYSROOT_DIR:-${SYSROOT}}"
    if ! pkg-config --exists sdl2; then
        echo "ERROR: Android-target SDL2 was not found through pkg-config; refusing to silently build without SDL." >&2
        exit 1
    fi
    SDL2_LIBDIR="$(pkg-config --variable=libdir sdl2)"
    SDL2_LIBRARY="${SDL2_LIBDIR}/libSDL2.so"
    if [[ ! -f "${SDL2_LIBRARY}" ]]; then
        echo "ERROR: SDL2 was detected by pkg-config but libSDL2.so is missing: ${SDL2_LIBRARY}" >&2
        exit 1
    fi
fi

mkdir -p "${SRC_DIR}" "${OUT_DIR}"

TARBALL="${SRC_DIR}/qemu-${QEMU_VERSION}.tar.xz"
if [[ ! -f "${TARBALL}" ]]; then
    echo "[1/5] Downloading official QEMU ${QEMU_VERSION} from ${QEMU_URL}..."
    curl --fail --location --retry 3 --output "${TARBALL}" "${QEMU_URL}"
fi

QEMU_SIGNATURE="${TARBALL}.sig"
if [[ ! -f "${QEMU_SIGNATURE}" ]]; then
    echo "[2/5] Downloading official QEMU detached signature..."
    curl --fail --location --retry 3 --output "${QEMU_SIGNATURE}" "${QEMU_URL}.sig"
fi

GNUPGHOME="${WORK_DIR}/gnupg"
mkdir -p "${GNUPGHOME}"
chmod 700 "${GNUPGHOME}"
gpg --homedir "${GNUPGHOME}" --batch \
    --keyserver hkps://keys.openpgp.org \
    --recv-keys "${QEMU_SIGNING_KEY_FINGERPRINT}"

IMPORTED_FINGERPRINT="$(gpg --homedir "${GNUPGHOME}" --batch --with-colons \
    --fingerprint "${QEMU_SIGNING_KEY_FINGERPRINT}" \
    | awk -F: '$1 == "fpr" { print toupper($10); exit }')"
if [[ "${IMPORTED_FINGERPRINT}" != "${QEMU_SIGNING_KEY_FINGERPRINT}" ]]; then
    echo "ERROR: Imported QEMU signing key fingerprint mismatch." >&2
    exit 1
fi

echo "[2/5] Verifying official QEMU ${QEMU_VERSION} release signature..."
gpg --homedir "${GNUPGHOME}" --batch --verify "${QEMU_SIGNATURE}" "${TARBALL}"

ACTUAL_SHA256="$(sha256sum "${TARBALL}" | awk '{print $1}')"
echo "Verified QEMU ${QEMU_VERSION} SHA-256: ${ACTUAL_SHA256}"
if [[ -n "${QEMU_SHA256}" && "${ACTUAL_SHA256}" != "${QEMU_SHA256}" ]]; then
    echo "ERROR: Optional SHA-256 pin mismatch. Expected ${QEMU_SHA256}, got ${ACTUAL_SHA256}" >&2
    exit 1
fi

QEMU_SRC="${SRC_DIR}/qemu-${QEMU_VERSION}"
if [[ ! -d "${QEMU_SRC}" ]]; then
    tar -xJf "${TARBALL}" -C "${SRC_DIR}"
fi

# Apply the version-pinned upstream Meson patch that links the AArch64 system
# emulator object graph into the shared library required by the JNI dlopen bridge.
LIMBO_QEMU_PATCH="${SCRIPT_DIR}/../patches/qemu-9.1.2-limbo-shared-library.patch"
if [[ ! -f "${LIMBO_QEMU_PATCH}" ]]; then
    echo "ERROR: Missing QEMU 9.1.2 Limbo shared-library patch: ${LIMBO_QEMU_PATCH}" >&2
    exit 1
fi
if ! grep -Fq "option('limbo_android_shared'" "${QEMU_SRC}/meson_options.txt"; then
    patch --directory "${QEMU_SRC}" --strip=1 --forward < "${LIMBO_QEMU_PATCH}"
fi
if ! grep -Fq "limbo_android_shared" "${QEMU_SRC}/meson_options.txt" \
        || ! grep -Fq "shared_library(exe_name, []," "${QEMU_SRC}/meson.build"; then
    echo "ERROR: QEMU 9.1.2 Limbo shared-library patch did not apply completely." >&2
    exit 1
fi

QEMU_FLAGS=(
    # A blank cross-prefix marks this as a cross build without asking for
    # non-existent NDK gcc/g++ binaries; explicit Clang wrappers are passed below.
    "--cross-prefix="
    "--disable-pie"
    "--cc=${CC}"
    "--cxx=${CXX}"
    "--host-cc=${HOST_CC}"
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
    "--extra-cflags=${EXTRA_ARCH_FLAGS} -D__ANDROID__ -D__LIMBO__ -DANDROID_API=${API_LEVEL}"
    "--extra-cxxflags=${EXTRA_ARCH_FLAGS} -D__ANDROID__ -D__LIMBO__ -DANDROID_API=${API_LEVEL}"
)

if [[ "${USE_VIRTFS}" == "true" ]]; then
    QEMU_FLAGS+=("--enable-virtfs")
else
    QEMU_FLAGS+=("--disable-virtfs")
fi

if [[ "${USE_HEADLESS}" == "true" ]]; then
    QEMU_FLAGS+=("--disable-sdl" "--disable-sdl-image" "--disable-vnc" "--audio-drv-list=")
else
    # SDL2 target and shared library were validated before downloading QEMU.
    QEMU_FLAGS+=("--enable-sdl" "--enable-vnc" "--disable-vnc-jpeg" "--disable-vnc-sasl")
fi

echo "[3/5] Configuring QEMU ${QEMU_VERSION} for ${BUILD_HOST} (${BUILD_GUEST}, headless=${USE_HEADLESS})..."
mkdir -p "${WORK_DIR}/qemu-build"
(
    cd "${WORK_DIR}/qemu-build"
    "${QEMU_SRC}/configure" "${QEMU_FLAGS[@]}"
)

# Reconfigure Meson after QEMU's standard configure step. This toggles a
# version-pinned target definition; it does not replace or rename an executable.
meson configure "${WORK_DIR}/qemu-build" -Dlimbo_android_shared=true -Db_staticpic=true

echo "[4/5] Building QEMU JNI shared library + qemu-img with ${BUILD_THREADS} threads..."
ninja -C "${WORK_DIR}/qemu-build" -j "${BUILD_THREADS}"

QEMU_LIBRARY="$(find "${WORK_DIR}/qemu-build" -maxdepth 4 -type f -name "libqemu-system-aarch64.so" -print -quit)"
if [[ -z "${QEMU_LIBRARY}" ]]; then
    echo "ERROR: QEMU build did not produce libqemu-system-aarch64.so from upstream objects." >&2
    exit 1
fi

# The Android JNI bridge calls these symbols via dlsym. Fail before packaging
# if the shared target did not export the lifecycle and stop/reset APIs.
LLVM_NM="${NDK_TOOLCHAIN}/bin/llvm-nm"
if [[ ! -x "${LLVM_NM}" ]]; then
    echo "ERROR: Android NDK llvm-nm is unavailable at ${LLVM_NM}." >&2
    exit 1
fi
DYNAMIC_SYMBOLS="$("${LLVM_NM}" -D "${QEMU_LIBRARY}")"
for symbol in qemu_init qemu_main_loop qemu_cleanup qemu_system_shutdown_request qemu_system_reset_request; do
    if ! grep -Eq "[[:space:]][TtWw][[:space:]]${symbol}$" <<< "${DYNAMIC_SYMBOLS}"; then
        echo "ERROR: QEMU shared library does not export JNI-required symbol: ${symbol}" >&2
        exit 1
    fi
done

echo "[5/5] Building liblimbo.so and libcompat-limbo.so via CMake..."
CMAKE_BUILD_DIR="${WORK_DIR}/cmake-build"
cmake -S "${JNI_ROOT}" -B "${CMAKE_BUILD_DIR}" \
    -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="${BUILD_HOST}" \
    -DANDROID_PLATFORM="android-${API_LEVEL}" \
    -DLIMBO_HEADLESS="$( [[ "${USE_HEADLESS}" == "true" ]] && echo ON || echo OFF )"
cmake --build "${CMAKE_BUILD_DIR}" -j "${BUILD_THREADS}"
LIBLIMBO_BINARY="$(find "${CMAKE_BUILD_DIR}" -type f -name "liblimbo.so" -print -quit)"
LIBCOMPAT_BINARY="$(find "${CMAKE_BUILD_DIR}" -type f -name "libcompat-limbo.so" -print -quit)"
if [[ -z "${LIBLIMBO_BINARY}" || -z "${LIBCOMPAT_BINARY}" ]]; then
    echo "ERROR: CMake did not produce both liblimbo.so and libcompat-limbo.so." >&2
    exit 1
fi

# Stage generated ABI libraries outside the source tree. Gradle's jniLibs source
# set consumes this directory during the later, explicitly requested APK phase.
JNI_LIBS_DIR="${OUT_DIR}/jniLibs/${BUILD_HOST}"
mkdir -p "${JNI_LIBS_DIR}"
cp -f "${QEMU_LIBRARY}" "${JNI_LIBS_DIR}/"
cp -f "${LIBLIMBO_BINARY}" "${JNI_LIBS_DIR}/"
cp -f "${LIBCOMPAT_BINARY}" "${JNI_LIBS_DIR}/"

if [[ "${USE_HEADLESS}" != "true" ]]; then
    cp -f "${SDL2_LIBRARY}" "${JNI_LIBS_DIR}/"
fi

# Write toolchain and source provenance manifest
{
    echo "qemu_version=${QEMU_VERSION}"
    echo "qemu_url=${QEMU_URL}"
    echo "qemu_tarball_sha256=${ACTUAL_SHA256}"
    echo "build_host_abi=${BUILD_HOST}"
    echo "build_guest=${BUILD_GUEST}"
    echo "qemu_shared_library=${QEMU_LIBRARY}"
    echo "qemu_shared_library_sha256=$(sha256sum "${QEMU_LIBRARY}" | awk '{print $1}')"
    echo "limbo_jni_library=${LIBLIMBO_BINARY}"
    echo "compat_library=${LIBCOMPAT_BINARY}"
    echo "jni_libs_output=${JNI_LIBS_DIR}"
    echo "android_api=${API_LEVEL}"
    echo "headless=${USE_HEADLESS}"
    echo "sdl_enabled=$([[ "${USE_HEADLESS}" == "false" ]] && echo true || echo false)"
    echo "virtfs=${USE_VIRTFS}"
    echo "ndk_path=${ANDROID_NDK_HOME}"
    echo "clang_version=$("${CC}" --version | head -n 1)"
    echo "meson_version=$(meson --version)"
    echo "ninja_version=$(ninja --version)"
    echo "cmake_version=$(cmake --version | head -n 1)"
    echo "build_timestamp_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
} > "${TOOLCHAIN_MANIFEST}"

echo "Native build complete (QEMU JNI shared library + Limbo JNI libraries)."
echo "JNI libraries staged at ${JNI_LIBS_DIR}"
echo "Manifest written to ${TOOLCHAIN_MANIFEST}"
