#!/usr/bin/env bash
# Reproducible Android NDK build pipeline for official QEMU 9.1.2 LTS (TCG-only)
# + official SDL2 2.0.8 + Limbo JNI & SDL compat shared libraries (NO APK assembly).
# License: GPL-2.0 (matches Limbo & QEMU)
set -euo pipefail

QEMU_VERSION="${QEMU_VERSION:-9.1.2}"
if [[ "${QEMU_VERSION}" != "9.1.2" ]]; then
    echo "ERROR: This Phase 3 integration is pinned to official QEMU 9.1.2." >&2
    exit 1
fi
QEMU_URL="https://download.qemu.org/qemu-${QEMU_VERSION}.tar.xz"
# Official QEMU release-manager key (Michael Roth <michael.roth@amd.com>)
QEMU_SIGNING_KEY_FINGERPRINT="CEACC9E15534EBABB82D3FA03353C9CEF108B584"
QEMU_SHA256="${QEMU_SHA256:-19fd9d7535a54d6e044e186402aa3b3b1bdfa87c392ec8884855592c8510c96f}"

SDL2_VERSION="${SDL2_VERSION:-2.0.8}"
if [[ "${SDL2_VERSION}" != "2.0.8" ]]; then
    echo "ERROR: This Phase 3 integration is pinned to official SDL2 2.0.8." >&2
    exit 1
fi
SDL2_URL="https://www.libsdl.org/release/SDL2-${SDL2_VERSION}.tar.gz"
SDL2_SHA256="${SDL2_SHA256:-edc77c57308661d576e843344d8638e025a7818bff73f8fbfab09c3c5fd092ec}"

STRICT_CHECKSUM="${STRICT_CHECKSUM:-1}"
SKIP_GPG="${SKIP_GPG:-0}"

# Accept either BUILD_HOST or TARGET_ABI for CI compatibility
BUILD_HOST="${BUILD_HOST:-${TARGET_ABI:-arm64-v8a}}"
BUILD_GUEST="${BUILD_GUEST:-aarch64-softmmu}"
API_LEVEL="${API_LEVEL:-30}"
USE_HEADLESS="${USE_HEADLESS:-false}"
USE_SDL="${USE_SDL:-true}"
USE_VIRTFS="${USE_VIRTFS:-true}"
BUILD_THREADS="${BUILD_THREADS:-$(nproc 2>/dev/null || echo 4)}"
BUILD_QEMU="${BUILD_QEMU:-1}"
BUILD_QEMU_IMG="${BUILD_QEMU_IMG:-1}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JNI_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
PATCH_DIR="${JNI_ROOT}/patches"
WORK_DIR="${WORK_DIR:-${JNI_ROOT}/build-qemu-${BUILD_HOST}}"
SRC_DIR="${WORK_DIR}/src"
OUT_DIR="${WORK_DIR}/out"
LOG_DIR="${OUT_DIR}/logs"
LIB_OUT_DIR="${OUT_DIR}/jniLibs/${BUILD_HOST}"
PKGCONFIG_DIR="${WORK_DIR}/pkgconfig"
TOOLCHAIN_MANIFEST="${OUT_DIR}/toolchain-manifest.txt"
ABI_VERIFY_SCRIPT="${SCRIPT_DIR}/verify_qemu_jni_abi.sh"
DEPS_SCRIPT="${SCRIPT_DIR}/build_qemu_deps_android.sh"
DEPS_PREFIX="${DEPS_PREFIX:-${WORK_DIR}/deps-${BUILD_HOST}}"
DEPS_BUILD_DIR="${DEPS_BUILD_DIR:-${WORK_DIR}/deps-build}"
SKIP_DEPS_BUILD="${SKIP_DEPS_BUILD:-0}"
MESON_BIN="${MESON_BIN:-$(command -v meson)}"

ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${ANDROID_NDK_HOME}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME is not set or does not exist." >&2
    exit 1
fi

for tool in curl tar patch gpg meson ninja cmake pkg-config python3 sha256sum; do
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
    *)
        echo "ERROR: Phase 3 QEMU 9.1.2 JNI shared-library build targets arm64-v8a only (got ${BUILD_HOST})." >&2
        exit 1
        ;;
esac

if [[ "${BUILD_GUEST}" != "aarch64-softmmu" ]]; then
    echo "ERROR: Phase 3 QEMU 9.1.2 JNI shared-library build targets aarch64-softmmu only (got ${BUILD_GUEST})." >&2
    exit 1
fi

NDK_TOOLCHAIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64"
CC="${NDK_TOOLCHAIN}/bin/${TARGET_TRIPLE}${API_LEVEL}-clang"
CXX="${NDK_TOOLCHAIN}/bin/${TARGET_TRIPLE}${API_LEVEL}-clang++"
AR="${NDK_TOOLCHAIN}/bin/llvm-ar"
STRIP="${NDK_TOOLCHAIN}/bin/llvm-strip"
READELF="${NDK_TOOLCHAIN}/bin/llvm-readelf"
NM="${NDK_TOOLCHAIN}/bin/llvm-nm"
SYSROOT="${NDK_TOOLCHAIN}/sysroot"
HOST_CC="$(command -v cc)"
export AR STRIP

for bin in "${CC}" "${CXX}" "${AR}" "${READELF}" "${NM}"; do
    if [[ ! -x "${bin}" ]]; then
        echo "ERROR: Required NDK tool not found: ${bin}" >&2
        exit 1
    fi
done

mkdir -p "${SRC_DIR}" "${OUT_DIR}" "${LOG_DIR}" "${LIB_OUT_DIR}" "${PKGCONFIG_DIR}"

verify_sha256() {
    local file="$1"
    local expected="$2"
    local label="$3"
    local actual
    actual="$(sha256sum "${file}" | awk '{print $1}')"
    echo "SHA-256 (${label}): ${actual}" >&2
    if [[ -n "${expected}" ]]; then
        if [[ "${actual}" != "${expected}" ]]; then
            echo "ERROR: SHA-256 mismatch for ${label}! Expected ${expected}, got ${actual}" >&2
            exit 1
        fi
    elif [[ "${STRICT_CHECKSUM}" == "1" ]]; then
        echo "ERROR: ${label} SHA-256 must be pinned when STRICT_CHECKSUM=1." >&2
        exit 1
    fi
    echo "${actual}"
}

# ---------------------------------------------------------------------------
# Stage 1: Official SDL2 2.0.8 native shared library (required in GUI mode)
# ---------------------------------------------------------------------------
SDL2_SRC=""
SDL2_SO_OUT=""
SDL2_ACTUAL_SHA256="skipped-headless"

if [[ "${USE_HEADLESS}" != "true" ]]; then
    if [[ "${USE_SDL}" != "true" ]]; then
        echo "ERROR: GUI mode must keep SDL enabled (USE_SDL=true or USE_HEADLESS=true)." >&2
        exit 1
    fi
    SDL2_TARBALL="${SRC_DIR}/SDL2-${SDL2_VERSION}.tar.gz"
    if [[ ! -f "${SDL2_TARBALL}" ]]; then
        echo "[1/7] Downloading official SDL2 ${SDL2_VERSION} from ${SDL2_URL}..."
        curl --fail --location --retry 3 --output "${SDL2_TARBALL}" "${SDL2_URL}"
    fi
    SDL2_ACTUAL_SHA256="$(verify_sha256 "${SDL2_TARBALL}" "${SDL2_SHA256}" "SDL2-${SDL2_VERSION}")"

    SDL2_SRC="${SRC_DIR}/SDL2-${SDL2_VERSION}"
    if [[ ! -d "${SDL2_SRC}" ]]; then
        tar -xzf "${SDL2_TARBALL}" -C "${SRC_DIR}"
        SDL2_PATCH="${PATCH_DIR}/sdl2-${SDL2_VERSION}.patch"
        if [[ -f "${SDL2_PATCH}" ]]; then
            echo "Dry-run and applying ${SDL2_PATCH}..."
            patch -d "${SDL2_SRC}" -p1 --dry-run < "${SDL2_PATCH}" 2>&1 | tee "${LOG_DIR}/sdl2-patch-dryrun.log"
            patch -d "${SDL2_SRC}" -p1 < "${SDL2_PATCH}" 2>&1 | tee "${LOG_DIR}/sdl2-patch-apply.log"
        fi
    fi

    echo "[2/7] Building libSDL2.so (${SDL2_VERSION}) for ${BUILD_HOST} (API ${API_LEVEL})..."
    SDL2_BUILD="${WORK_DIR}/sdl2-build"
    SDL2_PREFIX="${WORK_DIR}/sdl2-install"
    SDL2_CFLAGS="-D__LIMBO__ -fPIC -fstack-protector-strong -DGL_GLEXT_PROTOTYPES"
    if [[ "${API_LEVEL}" -ge 26 ]]; then
        SDL2_CFLAGS="${SDL2_CFLAGS} -D__ENABLE_AAUDIO__"
    fi
    cmake -S "${SDL2_SRC}" -B "${SDL2_BUILD}" \
        -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="${BUILD_HOST}" \
        -DANDROID_PLATFORM="android-${API_LEVEL}" \
        -DCMAKE_INSTALL_PREFIX="${SDL2_PREFIX}" \
        -DCMAKE_C_FLAGS="${SDL2_CFLAGS}" \
        -DSDL_SHARED=ON \
        -DSDL_STATIC=OFF \
        -DSDL_TEST=OFF 2>&1 | tee "${LOG_DIR}/sdl2-configure.log"
    cmake --build "${SDL2_BUILD}" -j "${BUILD_THREADS}" 2>&1 | tee "${LOG_DIR}/sdl2-build.log"
    cmake --install "${SDL2_BUILD}" 2>&1 | tee "${LOG_DIR}/sdl2-install.log"

    BUILT_SDL2_SO="$(find "${SDL2_BUILD}" "${SDL2_PREFIX}" -name 'libSDL2.so' -type f | head -n 1 || true)"
    if [[ -z "${BUILT_SDL2_SO}" || ! -f "${BUILT_SDL2_SO}" ]]; then
        echo "ERROR: libSDL2.so was not produced by CMake build." >&2
        exit 1
    fi
    SDL2_SO_OUT="${LIB_OUT_DIR}/libSDL2.so"
    cp -f "${BUILT_SDL2_SO}" "${SDL2_SO_OUT}"

    # Generate valid sdl2.pc for Android cross pkg-config discovery
    cat > "${PKGCONFIG_DIR}/sdl2.pc" <<EOF
prefix=${SDL2_PREFIX}
exec_prefix=\${prefix}
libdir=${LIB_OUT_DIR}
includedir=\${prefix}/include

Name: sdl2
Description: Simple DirectMedia Layer 2 (Android NDK ${BUILD_HOST}, API ${API_LEVEL})
Version: ${SDL2_VERSION}
Libs: -L\${libdir} -lSDL2
Libs.private: -ldl -lGLESv1_CM -lGLESv2 -llog -landroid
Cflags: -I\${includedir}/SDL2 -D_REENTRANT
EOF
    # Isolate pkg-config completely from host Linux libraries.
    # Do NOT set PKG_CONFIG_SYSROOT_DIR when .pc files already use absolute prefixes.
    unset PKG_CONFIG_SYSROOT_DIR || true
    export PKG_CONFIG_PATH=""
    export PKG_CONFIG_LIBDIR="${DEPS_PREFIX}/lib/pkgconfig:${DEPS_PREFIX}/share/pkgconfig:${PKGCONFIG_DIR}"
    if ! pkg-config --exists sdl2; then
        echo "ERROR: Generated sdl2.pc failed pkg-config validation!" >&2
        exit 1
    fi
else
    echo "[1/7] Skipping SDL2 download/build (USE_HEADLESS=true)."
    unset PKG_CONFIG_SYSROOT_DIR || true
    export PKG_CONFIG_PATH=""
    export PKG_CONFIG_LIBDIR="${DEPS_PREFIX}/lib/pkgconfig:${DEPS_PREFIX}/share/pkgconfig:${PKGCONFIG_DIR}"
fi

# ---------------------------------------------------------------------------
# Stage 2: Official QEMU 9.1.2 source, GPG signature & SHA-256 verification
# ---------------------------------------------------------------------------
QEMU_TARBALL="${SRC_DIR}/qemu-${QEMU_VERSION}.tar.xz"
if [[ ! -f "${QEMU_TARBALL}" ]]; then
    echo "[3/7] Downloading official QEMU ${QEMU_VERSION} from ${QEMU_URL}..."
    curl --fail --location --retry 3 --output "${QEMU_TARBALL}" "${QEMU_URL}"
fi
QEMU_ACTUAL_SHA256="$(verify_sha256 "${QEMU_TARBALL}" "${QEMU_SHA256}" "qemu-${QEMU_VERSION}")"

if [[ "${SKIP_GPG}" != "1" ]]; then
    QEMU_SIGNATURE="${TARBALL_SIG:-${QEMU_TARBALL}.sig}"
    if [[ ! -f "${QEMU_SIGNATURE}" ]]; then
        echo "Downloading official QEMU detached signature..."
        curl --fail --location --retry 3 --output "${QEMU_SIGNATURE}" "${QEMU_URL}.sig"
    fi
    GNUPGHOME="${WORK_DIR}/gnupg"
    mkdir -p "${GNUPGHOME}"
    chmod 700 "${GNUPGHOME}"
    gpg --homedir "${GNUPGHOME}" --batch \
        --keyserver hkps://keys.openpgp.org \
        --recv-keys "${QEMU_SIGNING_KEY_FINGERPRINT}" 2>&1 | tee "${LOG_DIR}/qemu-gpg-recv.log"
    IMPORTED_FPR="$(gpg --homedir "${GNUPGHOME}" --batch --with-colons \
        --fingerprint "${QEMU_SIGNING_KEY_FINGERPRINT}" \
        | awk -F: '$1 == "fpr" { print toupper($10); exit }')"
    if [[ "${IMPORTED_FPR}" != "${QEMU_SIGNING_KEY_FINGERPRINT}" ]]; then
        echo "ERROR: Imported QEMU signing key fingerprint mismatch: ${IMPORTED_FPR}" >&2
        exit 1
    fi
    gpg --homedir "${GNUPGHOME}" --batch --verify "${QEMU_SIGNATURE}" "${QEMU_TARBALL}" \
        2>&1 | tee "${LOG_DIR}/qemu-gpg-verify.log"
fi

QEMU_SRC="${SRC_DIR}/qemu-${QEMU_VERSION}"
if [[ ! -d "${QEMU_SRC}" ]]; then
    tar -xJf "${QEMU_TARBALL}" -C "${SRC_DIR}"
fi

# Verify QEMU 9.1.2 lifecycle declarations & QAPI ShutdownCause indices
SHUTDOWN_ENV="${WORK_DIR}/qemu-shutdown-cause.env"
"${ABI_VERIFY_SCRIPT}" --qemu-src "${QEMU_SRC}" --env-out "${SHUTDOWN_ENV}" \
    --report "${LOG_DIR}/qemu-src-verify.log"
# shellcheck disable=SC1090
source "${SHUTDOWN_ENV}"

# Dry-run & apply official Meson shared-library patch
QEMU_PATCH="${PATCH_DIR}/qemu-${QEMU_VERSION}-limbo-shared-library.patch"
if [[ ! -f "${QEMU_PATCH}" ]]; then
    echo "ERROR: Missing QEMU 9.1.2 Limbo shared-library patch: ${QEMU_PATCH}" >&2
    exit 1
fi
echo "[4/7] Dry-run checking ${QEMU_PATCH} against official QEMU ${QEMU_VERSION}..."
if ! grep -Fq "option('limbo_android_shared'" "${QEMU_SRC}/meson_options.txt"; then
    patch -d "${QEMU_SRC}" -p1 --forward --dry-run < "${QEMU_PATCH}" 2>&1 | tee "${LOG_DIR}/qemu-patch-dryrun.log"
    patch -d "${QEMU_SRC}" -p1 --forward < "${QEMU_PATCH}" 2>&1 | tee "${LOG_DIR}/qemu-patch-apply.log"
fi
if ! grep -Fq "limbo_android_shared" "${QEMU_SRC}/meson_options.txt" \
        || ! grep -Fq "shared_library(exe_name, []," "${QEMU_SRC}/meson.build"; then
    echo "ERROR: QEMU 9.1.2 Limbo shared-library patch did not apply completely." >&2
    exit 1
fi

# Dry-run & apply Android Bionic compatibility patch (9p stat macro collision + hostmem-shm)
QEMU_BIONIC_PATCH="${PATCH_DIR}/qemu-${QEMU_VERSION}-android-bionic.patch"
if [[ ! -f "${QEMU_BIONIC_PATCH}" ]]; then
    echo "ERROR: Missing QEMU 9.1.2 Android Bionic patch: ${QEMU_BIONIC_PATCH}" >&2
    exit 1
fi
echo "Dry-run checking ${QEMU_BIONIC_PATCH} against official QEMU ${QEMU_VERSION}..."
if ! grep -Fq "st_atime_nsec_;" "${QEMU_SRC}/fsdev/9p-marshal.h"; then
    patch -d "${QEMU_SRC}" -p1 --forward --dry-run < "${QEMU_BIONIC_PATCH}" 2>&1 | tee "${LOG_DIR}/qemu-bionic-patch-dryrun.log"
    patch -d "${QEMU_SRC}" -p1 --forward < "${QEMU_BIONIC_PATCH}" 2>&1 | tee "${LOG_DIR}/qemu-bionic-patch-apply.log"
fi
if ! grep -Fq "st_atime_nsec_;" "${QEMU_SRC}/fsdev/9p-marshal.h" \
        || ! grep -Fq "POSIX shm_open memory backend is unavailable on Android Bionic" "${QEMU_SRC}/backends/hostmem-shm.c"; then
    echo "ERROR: QEMU 9.1.2 Android Bionic patch did not apply completely." >&2
    exit 1
fi

# ---------------------------------------------------------------------------
# Stage 3: Build Limbo JNI + SDL2 compat shared libraries via CMake
# ---------------------------------------------------------------------------
echo "[5/7] Building libcompat-limbo.so, liblimbo.so, and SDL2 compat libs via CMake..."
CMAKE_BUILD_DIR="${WORK_DIR}/cmake-build"
CMAKE_ARGS=(
    "-S" "${JNI_ROOT}"
    "-B" "${CMAKE_BUILD_DIR}"
    "-G" "Ninja"
    "-DCMAKE_TOOLCHAIN_FILE=${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake"
    "-DANDROID_ABI=${BUILD_HOST}"
    "-DANDROID_PLATFORM=android-${API_LEVEL}"
    "-DLIMBO_HEADLESS=$( [[ "${USE_HEADLESS}" == "true" ]] && echo ON || echo OFF )"
    "-DLIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL=${LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL}"
    "-DLIMBO_SHUTDOWN_CAUSE_GUEST_RESET=${LIMBO_SHUTDOWN_CAUSE_GUEST_RESET}"
)
if [[ "${USE_HEADLESS}" != "true" ]]; then
    CMAKE_ARGS+=(
        "-DLIMBO_BUILD_SDL_EXT=ON"
        "-DSDL2_SRC_DIR=${SDL2_SRC}"
        "-DSDL2_BUILD_INCLUDE_DIR=${SDL2_BUILD}/include"
        "-DSDL2_LIB_PATH=${SDL2_SO_OUT}"
    )
fi

cmake "${CMAKE_ARGS[@]}" 2>&1 | tee "${LOG_DIR}/cmake-configure.log"
cmake --build "${CMAKE_BUILD_DIR}" -j "${BUILD_THREADS}" 2>&1 | tee "${LOG_DIR}/cmake-build.log"

for libname in libcompat-limbo.so liblimbo.so; do
    found="$(find "${CMAKE_BUILD_DIR}" -maxdepth 2 -type f -name "${libname}" | head -n 1 || true)"
    if [[ -z "${found}" ]]; then
        echo "ERROR: CMake did not produce ${libname}" >&2
        exit 1
    fi
    cp -f "${found}" "${LIB_OUT_DIR}/${libname}"
done
if [[ "${USE_HEADLESS}" != "true" ]]; then
    for libname in libcompat-SDL2-ext.so libcompat-SDL2-addons.so; do
        found="$(find "${CMAKE_BUILD_DIR}" -maxdepth 2 -type f -name "${libname}" | head -n 1 || true)"
        if [[ -z "${found}" ]]; then
            echo "ERROR: CMake did not produce ${libname}" >&2
            exit 1
        fi
        cp -f "${found}" "${LIB_OUT_DIR}/${libname}"
    done
fi

# ---------------------------------------------------------------------------
# Stage 4: Build QEMU Android ARM64 dependencies, configure & build QEMU 9.1.2
# ---------------------------------------------------------------------------
QEMU_SO_OUT=""
if [[ "${BUILD_QEMU}" == "1" ]]; then
    if [[ "${SKIP_DEPS_BUILD}" != "1" ]]; then
        echo "[6a/7] Building Android ARM64 static-PIC QEMU dependencies..."
        ANDROID_NDK_HOME="${ANDROID_NDK_HOME}" \
        BUILD_HOST="${BUILD_HOST}" \
        API_LEVEL="${API_LEVEL}" \
        BUILD_THREADS="${BUILD_THREADS}" \
        STRICT_CHECKSUM="${STRICT_CHECKSUM}" \
        DEPS_SRC_DIR="${SRC_DIR}" \
        DEPS_BUILD_DIR="${DEPS_BUILD_DIR}" \
        DEPS_PREFIX="${DEPS_PREFIX}" \
        LOG_DIR="${LOG_DIR}" \
        MESON_BIN="${MESON_BIN}" \
            "${DEPS_SCRIPT}"
    else
        echo "[6a/7] Skipping dependency build (SKIP_DEPS_BUILD=1); using ${DEPS_PREFIX}."
    fi

    if [[ -f "${DEPS_PREFIX}/deps-manifest.txt" ]]; then
        cp -f "${DEPS_PREFIX}/deps-manifest.txt" "${OUT_DIR}/deps-manifest.txt"
    fi

    # Re-assert strict cross pkg-config isolation including newly built deps + sdl2.pc
    unset PKG_CONFIG_SYSROOT_DIR || true
    export PKG_CONFIG_PATH=""
    export PKG_CONFIG_LIBDIR="${DEPS_PREFIX}/lib/pkgconfig:${DEPS_PREFIX}/share/pkgconfig:${PKGCONFIG_DIR}"
    for req_pc in zlib libffi libpcre2-8 glib-2.0 gobject-2.0 gio-2.0 gmodule-2.0 pixman-1 slirp; do
        if ! pkg-config --exists --print-errors "${req_pc}"; then
            echo "ERROR: Required Android ARM64 dependency '${req_pc}' missing from ${PKG_CONFIG_LIBDIR}" >&2
            exit 1
        fi
    done
    if [[ "${USE_HEADLESS}" != "true" ]]; then
        pkg-config --exists --print-errors sdl2
    fi
    QEMU_FLAGS=(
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
        "--disable-vhost-user"
        "--disable-modules"
        "--disable-werror"
        "--disable-user"
        "--enable-slirp"
        "--enable-fdt"
        "--enable-tools"
        "--with-coroutine=sigaltstack"
        "--extra-cflags=${EXTRA_ARCH_FLAGS} -D__ANDROID__ -D__LIMBO__ -DANDROID_API=${API_LEVEL} -I${DEPS_PREFIX}/include -fstack-protector-strong"
        "--extra-cxxflags=${EXTRA_ARCH_FLAGS} -D__ANDROID__ -D__LIMBO__ -DANDROID_API=${API_LEVEL} -I${DEPS_PREFIX}/include -fstack-protector-strong"
        "--extra-ldflags=-L${DEPS_PREFIX}/lib -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack -llog -ldl"
    )

    if [[ "${USE_VIRTFS}" == "true" ]]; then
        QEMU_FLAGS+=("--enable-virtfs")
    else
        QEMU_FLAGS+=("--disable-virtfs")
    fi

    if [[ "${USE_HEADLESS}" == "true" ]]; then
        QEMU_FLAGS+=("--disable-sdl" "--disable-sdl-image" "--disable-vnc" "--audio-drv-list=")
    else
        QEMU_FLAGS+=("--enable-sdl" "--disable-sdl-image" "--enable-vnc" "--disable-vnc-jpeg" "--disable-vnc-sasl")
    fi

    echo "[6/7] Configuring QEMU ${QEMU_VERSION} for ${BUILD_HOST} (${BUILD_GUEST}, headless=${USE_HEADLESS})..."
    mkdir -p "${WORK_DIR}/qemu-build"
    (
        cd "${WORK_DIR}/qemu-build"
        "${QEMU_SRC}/configure" "${QEMU_FLAGS[@]}"
    ) 2>&1 | tee "${LOG_DIR}/qemu-configure.log"

    QEMU_MESON="${WORK_DIR}/qemu-build/pyvenv/bin/meson"
    if [[ ! -x "${QEMU_MESON}" ]]; then
        QEMU_MESON="${MESON_BIN}"
    fi
    "${QEMU_MESON}" configure "${WORK_DIR}/qemu-build" -Dlimbo_android_shared=true -Db_staticpic=true \
        2>&1 | tee "${LOG_DIR}/qemu-meson-configure.log"

    QEMU_SO_NAME="libqemu-system-aarch64.so"
    echo "Building QEMU ${QEMU_VERSION} target ${QEMU_SO_NAME} with ${BUILD_THREADS} threads..."
    ninja -C "${WORK_DIR}/qemu-build" -j "${BUILD_THREADS}" "${QEMU_SO_NAME}" 2>&1 | tee "${LOG_DIR}/qemu-build.log"

    BUILT_QEMU_SO="$(find "${WORK_DIR}/qemu-build" -maxdepth 4 -type f -name "${QEMU_SO_NAME}" -print -quit || true)"
    if [[ -z "${BUILT_QEMU_SO}" || ! -f "${BUILT_QEMU_SO}" ]]; then
        echo "ERROR: QEMU build did not produce ${QEMU_SO_NAME} (refusing to rename executable)." >&2
        exit 1
    fi
    QEMU_SO_OUT="${LIB_OUT_DIR}/${QEMU_SO_NAME}"
    cp -f "${BUILT_QEMU_SO}" "${QEMU_SO_OUT}"

    # Build and stage genuine qemu-img tool as libqemu-img.so (matches QemuImgManager.java)
    QEMU_IMG_OUT=""
    if [[ "${BUILD_QEMU_IMG}" == "1" ]]; then
        echo "Building QEMU ${QEMU_VERSION} target qemu-img with ${BUILD_THREADS} threads..."
        ninja -C "${WORK_DIR}/qemu-build" -j "${BUILD_THREADS}" qemu-img 2>&1 | tee "${LOG_DIR}/qemu-img-build.log"
        BUILT_QEMU_IMG="$(find "${WORK_DIR}/qemu-build" -maxdepth 3 -type f -name 'qemu-img' -print -quit || true)"
        if [[ -z "${BUILT_QEMU_IMG}" || ! -f "${BUILT_QEMU_IMG}" ]]; then
            echo "ERROR: QEMU build did not produce qemu-img binary." >&2
            exit 1
        fi
        IMG_HDR="$("${READELF}" -h "${BUILT_QEMU_IMG}")"
        if ! echo "${IMG_HDR}" | grep -q "ELF64" || ! echo "${IMG_HDR}" | grep -q "AArch64"; then
            echo "ERROR: Built qemu-img is not an ELF64 AArch64 binary!" >&2
            exit 1
        fi
        IMG_NEEDED="$("${READELF}" -d "${BUILT_QEMU_IMG}" | grep NEEDED || true)"
        if echo "${IMG_NEEDED}" | grep -qE "libc\.so\.6|libpthread\.so\.0"; then
            echo "ERROR: Built qemu-img leaks glibc DT_NEEDED dependencies!" >&2
            exit 1
        fi
        QEMU_IMG_OUT="${LIB_OUT_DIR}/libqemu-img.so"
        cp -f "${BUILT_QEMU_IMG}" "${QEMU_IMG_OUT}"
        chmod 0755 "${QEMU_IMG_OUT}"
        echo "[OK-ELF] Staged ELF64 AArch64 qemu-img -> ${QEMU_IMG_OUT}"
    fi
fi

# ---------------------------------------------------------------------------
# Stage 5: Verify ELF64 AArch64 ET_DYN, exported symbols, DT_NEEDED & digests
# ---------------------------------------------------------------------------
echo "[7/7] Running ABI/ELF verification and generating SHA256SUMS + manifest..."
VERIFY_ARGS=(
    "--java" "${JNI_ROOT}/../java/com/max2idea/android/limbo/jni/VMExecutor.java"
    "--jni" "${JNI_ROOT}/limbo/vm-executor-jni.c"
    "--readelf" "${READELF}"
    "--nm" "${NM}"
    "--report" "${OUT_DIR}/abi-verify-report.txt"
)
if [[ -n "${QEMU_SO_OUT}" && -f "${QEMU_SO_OUT}" ]]; then
    VERIFY_ARGS+=("--qemu-so" "${QEMU_SO_OUT}")
fi
if [[ -n "${SDL2_SO_OUT}" && -f "${SDL2_SO_OUT}" ]]; then
    VERIFY_ARGS+=("--sdl-so" "${SDL2_SO_OUT}")
fi
"${ABI_VERIFY_SCRIPT}" "${VERIFY_ARGS[@]}" 2>&1 | tee "${LOG_DIR}/abi-verify.log"

(
    cd "${LIB_OUT_DIR}"
    sha256sum ./*.so > "${OUT_DIR}/SHA256SUMS"
)

{
    echo "qemu_version=${QEMU_VERSION}"
    echo "qemu_url=${QEMU_URL}"
    echo "qemu_tarball_sha256=${QEMU_ACTUAL_SHA256}"
    echo "qemu_gpg_key=${QEMU_SIGNING_KEY_FINGERPRINT}"
    echo "sdl2_version=${SDL2_VERSION}"
    echo "sdl2_url=${SDL2_URL}"
    echo "sdl2_tarball_sha256=${SDL2_ACTUAL_SHA256}"
    echo "shutdown_cause_host_signal=${LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL}"
    echo "shutdown_cause_guest_reset=${LIMBO_SHUTDOWN_CAUSE_GUEST_RESET}"
    echo "build_host_abi=${BUILD_HOST}"
    echo "build_guest=${BUILD_GUEST}"
    echo "android_api=${API_LEVEL}"
    echo "headless=${USE_HEADLESS}"
    echo "virtfs=${USE_VIRTFS}"
    echo "ndk_path=${ANDROID_NDK_HOME}"
    echo "clang_version=$("${CC}" --version | head -n 1)"
    echo "meson_version=$("${MESON_BIN}" --version)"
    echo "ninja_version=$(ninja --version)"
    echo "cmake_version=$(cmake --version | head -n 1)"
    echo "deps_prefix=${DEPS_PREFIX}"
    echo "qemu_shared_lib_patch=$(basename "${QEMU_PATCH}")"
    echo "qemu_bionic_patch=$(basename "${QEMU_BIONIC_PATCH}")"
    echo "qemu_img_staged=$( [[ -n "${QEMU_IMG_OUT:-}" && -f "${QEMU_IMG_OUT:-}" ]] && echo true || echo false )"
    echo "build_timestamp_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
} > "${TOOLCHAIN_MANIFEST}"

echo "Phase 3 native build complete (no APK built). Staged libs: ${LIB_OUT_DIR}"
