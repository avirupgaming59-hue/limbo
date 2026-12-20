#!/usr/bin/env bash
# Reproducible Android ARM64 (API 30, NDK r27c, Bionic) static-PIC dependency
# build pipeline for official QEMU 9.1.2 LTS.
#
# Builds & installs into an isolated prefix (${DEPS_PREFIX}):
#   1. zlib 1.3.1        -> zlib.pc
#   2. libffi 3.4.6      -> libffi.pc
#   3. PCRE2 10.44       -> libpcre2-8.pc
#   4. GLib 2.78.6       -> glib-2.0.pc, gobject-2.0.pc, gio-2.0.pc, gmodule-2.0.pc
#   5. pixman 0.43.4     -> pixman-1.pc
#   6. libslirp 4.8.0    -> slirp.pc
#
# License: GPL-2.0 (matches Limbo & QEMU)
set -euo pipefail

# Pinned upstream versions, URLs, and SHA-256 checksums
ZLIB_VERSION="1.3.1"
ZLIB_URL="https://github.com/madler/zlib/releases/download/v${ZLIB_VERSION}/zlib-${ZLIB_VERSION}.tar.xz"
ZLIB_SHA256="38ef96b8dfe510d42707d9c781877914792541133e1870841463bfa73f883e32"

LIBFFI_VERSION="3.4.6"
LIBFFI_URL="https://github.com/libffi/libffi/releases/download/v${LIBFFI_VERSION}/libffi-${LIBFFI_VERSION}.tar.gz"
LIBFFI_SHA256="b0dea9df23c863a7a50e825440f3ebffabd65df1497108e5d437747843895a4e"

PCRE2_VERSION="10.44"
PCRE2_URL="https://github.com/PCRE2Project/pcre2/releases/download/pcre2-${PCRE2_VERSION}/pcre2-${PCRE2_VERSION}.tar.gz"
PCRE2_SHA256="86b9cb0aa3bcb7994faa88018292bc704cdbb708e785f7c74352ff6ea7d3175b"

GLIB_VERSION="2.78.6"
GLIB_SERIES="2.78"
GLIB_URL="https://download.gnome.org/sources/glib/${GLIB_SERIES}/glib-${GLIB_VERSION}.tar.xz"
GLIB_SHA256="244854654dd82c7ebcb2f8e246156d2a05eb9cd1ad07ed7a779659b4602c9fae"

PIXMAN_VERSION="0.43.4"
PIXMAN_URL="https://www.cairographics.org/releases/pixman-${PIXMAN_VERSION}.tar.gz"
PIXMAN_SHA256="a0624db90180c7ddb79fc7a9151093dc37c646d8c38d3f232f767cf64b85a226"

LIBSLIRP_VERSION="4.8.0"
LIBSLIRP_URL="https://gitlab.freedesktop.org/slirp/libslirp/-/archive/v${LIBSLIRP_VERSION}/libslirp-v${LIBSLIRP_VERSION}.tar.gz"
LIBSLIRP_SHA256="2a98852e65666db313481943e7a1997abff0183bd9bea80caec1b5da89fda28c"

BUILD_HOST="${BUILD_HOST:-${TARGET_ABI:-arm64-v8a}}"
API_LEVEL="${API_LEVEL:-30}"
BUILD_THREADS="${BUILD_THREADS:-$(nproc 2>/dev/null || echo 4)}"
STRICT_CHECKSUM="${STRICT_CHECKSUM:-1}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JNI_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
WORK_DIR="${WORK_DIR:-${JNI_ROOT}/build-qemu-${BUILD_HOST}}"
SRC_DIR="${DEPS_SRC_DIR:-${WORK_DIR}/src}"
DEPS_BUILD_DIR="${DEPS_BUILD_DIR:-${WORK_DIR}/deps-build}"
DEPS_PREFIX="${DEPS_PREFIX:-${WORK_DIR}/deps-${BUILD_HOST}}"
LOG_DIR="${LOG_DIR:-${WORK_DIR}/out/logs}"
MESON_BIN="${MESON_BIN:-$(command -v meson)}"
CMAKE_BIN="${CMAKE_BIN:-$(command -v cmake)}"
NINJA_BIN="${NINJA_BIN:-$(command -v ninja)}"
PKG_CONFIG_BIN="${PKG_CONFIG_BIN:-$(command -v pkg-config)}"

ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${ANDROID_NDK_HOME}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME is not set or does not exist." >&2
    exit 1
fi

for tool in curl tar sha256sum make "${MESON_BIN}" "${CMAKE_BIN}" "${NINJA_BIN}" "${PKG_CONFIG_BIN}"; do
    if ! command -v "${tool}" >/dev/null 2>&1; then
        echo "ERROR: Missing required host tool: ${tool}" >&2
        exit 1
    fi
done

case "${BUILD_HOST}" in
    arm64-v8a)
        TARGET_TRIPLE="aarch64-linux-android"
        MESON_CPU_FAMILY="aarch64"
        MESON_CPU="cortex-a53"
        ARCH_FLAGS="-march=armv8-a -mtune=cortex-a53 -fPIC -O2"
        ;;
    *)
        echo "ERROR: build_qemu_deps_android.sh targets arm64-v8a only (got ${BUILD_HOST})." >&2
        exit 1
        ;;
esac

NDK_TOOLCHAIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64"
CC="${NDK_TOOLCHAIN}/bin/${TARGET_TRIPLE}${API_LEVEL}-clang"
CXX="${NDK_TOOLCHAIN}/bin/${TARGET_TRIPLE}${API_LEVEL}-clang++"
AR="${NDK_TOOLCHAIN}/bin/llvm-ar"
RANLIB="${NDK_TOOLCHAIN}/bin/llvm-ranlib"
STRIP="${NDK_TOOLCHAIN}/bin/llvm-strip"
NM="${NDK_TOOLCHAIN}/bin/llvm-nm"
READELF="${NDK_TOOLCHAIN}/bin/llvm-readelf"
SYSROOT="${NDK_TOOLCHAIN}/sysroot"

for bin in "${CC}" "${CXX}" "${AR}" "${RANLIB}" "${STRIP}" "${NM}" "${READELF}"; do
    if [[ ! -x "${bin}" ]]; then
        echo "ERROR: Required NDK tool not found: ${bin}" >&2
        exit 1
    fi
done

mkdir -p "${SRC_DIR}" "${DEPS_BUILD_DIR}" "${DEPS_PREFIX}/lib/pkgconfig" "${DEPS_PREFIX}/share/pkgconfig" "${LOG_DIR}"

# Isolate pkg-config completely from host Linux libraries.
# NOTE: Do NOT set PKG_CONFIG_SYSROOT_DIR when prefix=${DEPS_PREFIX}, otherwise pkg-config doubles paths.
unset PKG_CONFIG_SYSROOT_DIR || true
export PKG_CONFIG_PATH=""
export PKG_CONFIG_LIBDIR="${DEPS_PREFIX}/lib/pkgconfig:${DEPS_PREFIX}/share/pkgconfig"

fetch_and_verify() {
    local url="$1"
    local file="$2"
    local expected_sha="$3"
    local label="$4"

    if [[ ! -f "${file}" ]]; then
        echo "Downloading ${label} from ${url}..." >&2
        curl --fail --location --retry 3 --output "${file}" "${url}"
    fi
    local actual_sha
    actual_sha="$(sha256sum "${file}" | awk '{print $1}')"
    echo "SHA-256 (${label}): ${actual_sha}" >&2
    if [[ "${actual_sha}" != "${expected_sha}" ]]; then
        if [[ "${STRICT_CHECKSUM}" == "1" ]]; then
            echo "ERROR: SHA-256 mismatch for ${label}! Expected ${expected_sha}, got ${actual_sha}" >&2
            exit 1
        fi
        echo "WARNING: SHA-256 mismatch for ${label} (continuing because STRICT_CHECKSUM!=1)" >&2
    fi
}

extract_tar() {
    local tarball="$1"
    local dest="$2"
    local expected_dir="$3"
    if [[ -d "${expected_dir}" ]]; then
        rm -rf "${expected_dir}"
    fi
    mkdir -p "${dest}"
    case "${tarball}" in
        *.tar.xz) tar -xJf "${tarball}" -C "${dest}" ;;
        *.tar.gz) tar -xzf "${tarball}" -C "${dest}" ;;
        *)
            echo "ERROR: Unsupported archive format: ${tarball}" >&2
            exit 1
            ;;
    esac
}

# Generate Meson cross file for Android ARM64 Bionic static PIC builds
CROSS_FILE="${DEPS_BUILD_DIR}/android-arm64.cross"
cat > "${CROSS_FILE}" <<EOF
[binaries]
c = '${CC}'
cpp = '${CXX}'
ar = '${AR}'
strip = '${STRIP}'
ranlib = '${RANLIB}'
pkg-config = '${PKG_CONFIG_BIN}'

[built-in options]
c_args = ['-march=armv8-a', '-mtune=cortex-a53', '-fPIC', '-O2', '-fstack-protector-strong']
cpp_args = ['-march=armv8-a', '-mtune=cortex-a53', '-fPIC', '-O2', '-fstack-protector-strong']
c_link_args = ['-Wl,-z,relro', '-Wl,-z,now', '-Wl,-z,noexecstack']
cpp_link_args = ['-Wl,-z,relro', '-Wl,-z,now', '-Wl,-z,noexecstack']

[properties]
pkg_config_libdir = '${DEPS_PREFIX}/lib/pkgconfig:${DEPS_PREFIX}/share/pkgconfig'
growing_stack = false
have_c99_vsnprintf = true
have_c99_snprintf = true
have_unix98_printf = true
strlcpy_safe = true
needs_exe_wrapper = true

[host_machine]
system = 'android'
cpu_family = '${MESON_CPU_FAMILY}'
cpu = '${MESON_CPU}'
endian = 'little'
EOF

echo "=== Building QEMU 9.1.2 Android ARM64 dependencies into ${DEPS_PREFIX} ==="
echo "Meson: $("${MESON_BIN}" --version) (${MESON_BIN})"
echo "CMake: $("${CMAKE_BIN}" --version | head -n 1)"
echo "Clang: $("${CC}" --version | head -n 1)"
echo "PKG_CONFIG_LIBDIR: ${PKG_CONFIG_LIBDIR}"

# ---------------------------------------------------------------------------
# 1. zlib 1.3.1 (static PIC)
# ---------------------------------------------------------------------------
if "${PKG_CONFIG_BIN}" --exists zlib 2>/dev/null && [[ -f "${DEPS_PREFIX}/lib/libz.a" ]]; then
    echo "[1/6] zlib ${ZLIB_VERSION} already built in ${DEPS_PREFIX}"
else
    echo "[1/6] Building zlib ${ZLIB_VERSION} (static PIC)..."
    ZLIB_TAR="${SRC_DIR}/zlib-${ZLIB_VERSION}.tar.xz"
    fetch_and_verify "${ZLIB_URL}" "${ZLIB_TAR}" "${ZLIB_SHA256}" "zlib-${ZLIB_VERSION}"
    ZLIB_SRC="${DEPS_BUILD_DIR}/zlib-${ZLIB_VERSION}"
    extract_tar "${ZLIB_TAR}" "${DEPS_BUILD_DIR}" "${ZLIB_SRC}"
    (
        cd "${ZLIB_SRC}"
        CC="${CC}" AR="${AR}" RANLIB="${RANLIB}" \
            CFLAGS="${ARCH_FLAGS}" \
            ./configure --prefix="${DEPS_PREFIX}" --static
        make -j "${BUILD_THREADS}"
        make install
    ) 2>&1 | tee "${LOG_DIR}/deps-zlib.log"
fi

# ---------------------------------------------------------------------------
# 2. libffi 3.4.6 (static PIC)
# ---------------------------------------------------------------------------
if "${PKG_CONFIG_BIN}" --exists libffi 2>/dev/null && [[ -f "${DEPS_PREFIX}/lib/libffi.a" ]]; then
    echo "[2/6] libffi ${LIBFFI_VERSION} already built in ${DEPS_PREFIX}"
else
    echo "[2/6] Building libffi ${LIBFFI_VERSION} (static PIC)..."
    LIBFFI_TAR="${SRC_DIR}/libffi-${LIBFFI_VERSION}.tar.gz"
    fetch_and_verify "${LIBFFI_URL}" "${LIBFFI_TAR}" "${LIBFFI_SHA256}" "libffi-${LIBFFI_VERSION}"
    LIBFFI_SRC="${DEPS_BUILD_DIR}/libffi-${LIBFFI_VERSION}"
    extract_tar "${LIBFFI_TAR}" "${DEPS_BUILD_DIR}" "${LIBFFI_SRC}"
    LIBFFI_BUILD="${DEPS_BUILD_DIR}/libffi-build"
    rm -rf "${LIBFFI_BUILD}"
    mkdir -p "${LIBFFI_BUILD}"
    (
        cd "${LIBFFI_BUILD}"
        CC="${CC}" CXX="${CXX}" AR="${AR}" RANLIB="${RANLIB}" STRIP="${STRIP}" \
            CFLAGS="${ARCH_FLAGS}" \
            "${LIBFFI_SRC}/configure" \
                --host="${TARGET_TRIPLE}" \
                --prefix="${DEPS_PREFIX}" \
                --disable-shared \
                --enable-static \
                --with-pic \
                --disable-docs \
                --disable-multi-os-directory
        make -j "${BUILD_THREADS}"
        make install
    ) 2>&1 | tee "${LOG_DIR}/deps-libffi.log"
fi

# ---------------------------------------------------------------------------
# 3. PCRE2 10.44 (static PIC via CMake + Ninja)
# ---------------------------------------------------------------------------
if "${PKG_CONFIG_BIN}" --exists libpcre2-8 2>/dev/null && [[ -f "${DEPS_PREFIX}/lib/libpcre2-8.a" ]]; then
    echo "[3/6] PCRE2 ${PCRE2_VERSION} already built in ${DEPS_PREFIX}"
else
    echo "[3/6] Building PCRE2 ${PCRE2_VERSION} (static PIC)..."
    PCRE2_TAR="${SRC_DIR}/pcre2-${PCRE2_VERSION}.tar.gz"
    fetch_and_verify "${PCRE2_URL}" "${PCRE2_TAR}" "${PCRE2_SHA256}" "pcre2-${PCRE2_VERSION}"
    PCRE2_SRC="${DEPS_BUILD_DIR}/pcre2-${PCRE2_VERSION}"
    extract_tar "${PCRE2_TAR}" "${DEPS_BUILD_DIR}" "${PCRE2_SRC}"
    PCRE2_BUILD="${DEPS_BUILD_DIR}/pcre2-build"
    rm -rf "${PCRE2_BUILD}"
    (
        "${CMAKE_BIN}" -S "${PCRE2_SRC}" -B "${PCRE2_BUILD}" \
            -G Ninja \
            -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" \
            -DANDROID_ABI="${BUILD_HOST}" \
            -DANDROID_PLATFORM="android-${API_LEVEL}" \
            -DCMAKE_INSTALL_PREFIX="${DEPS_PREFIX}" \
            -DCMAKE_BUILD_TYPE=Release \
            -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
            -DCMAKE_C_FLAGS="-march=armv8-a -mtune=cortex-a53 -O2" \
            -DBUILD_SHARED_LIBS=OFF \
            -DPCRE2_BUILD_PCRE2_8=ON \
            -DPCRE2_BUILD_PCRE2_16=OFF \
            -DPCRE2_BUILD_PCRE2_32=OFF \
            -DPCRE2_BUILD_TESTS=OFF \
            -DPCRE2_BUILD_PCRE2GREP=OFF \
            -DPCRE2_SUPPORT_UNICODE=ON \
            -DPCRE2_SUPPORT_JIT=OFF
        "${CMAKE_BIN}" --build "${PCRE2_BUILD}" -j "${BUILD_THREADS}"
        "${CMAKE_BIN}" --install "${PCRE2_BUILD}"
    ) 2>&1 | tee "${LOG_DIR}/deps-pcre2.log"
fi

# ---------------------------------------------------------------------------
# 4. GLib 2.78.6 (static PIC via Meson)
# ---------------------------------------------------------------------------
if "${PKG_CONFIG_BIN}" --exists glib-2.0 gobject-2.0 gio-2.0 gmodule-2.0 2>/dev/null \
        && [[ -f "${DEPS_PREFIX}/lib/libglib-2.0.a" ]]; then
    echo "[4/6] GLib ${GLIB_VERSION} already built in ${DEPS_PREFIX}"
else
    echo "[4/6] Building GLib ${GLIB_VERSION} (static PIC)..."
    GLIB_TAR="${SRC_DIR}/glib-${GLIB_VERSION}.tar.xz"
    fetch_and_verify "${GLIB_URL}" "${GLIB_TAR}" "${GLIB_SHA256}" "glib-${GLIB_VERSION}"
    GLIB_SRC="${DEPS_BUILD_DIR}/glib-${GLIB_VERSION}"
    extract_tar "${GLIB_TAR}" "${DEPS_BUILD_DIR}" "${GLIB_SRC}"
    GLIB_BUILD="${DEPS_BUILD_DIR}/glib-build"
    rm -rf "${GLIB_BUILD}"
    (
        "${MESON_BIN}" setup "${GLIB_BUILD}" "${GLIB_SRC}" \
            --cross-file "${CROSS_FILE}" \
            --prefix="${DEPS_PREFIX}" \
            --libdir=lib \
            --buildtype=release \
            --default-library=static \
            -Db_staticpic=true \
            -Dtests=false \
            -Dinstalled_tests=false \
            -Dxattr=false \
            -Dselinux=disabled \
            -Dlibmount=disabled \
            -Dlibelf=disabled \
            -Dman=false \
            -Dgtk_doc=false \
            -Dnls=disabled \
            -Dsysprof=disabled \
            -Ddtrace=false \
            -Dsystemtap=false
        "${NINJA_BIN}" -C "${GLIB_BUILD}" -j "${BUILD_THREADS}"
        "${NINJA_BIN}" -C "${GLIB_BUILD}" install
    ) 2>&1 | tee "${LOG_DIR}/deps-glib.log"
fi

# ---------------------------------------------------------------------------
# 5. pixman 0.43.4 (static PIC via Meson)
# ---------------------------------------------------------------------------
if "${PKG_CONFIG_BIN}" --exists pixman-1 2>/dev/null && [[ -f "${DEPS_PREFIX}/lib/libpixman-1.a" ]]; then
    echo "[5/6] pixman ${PIXMAN_VERSION} already built in ${DEPS_PREFIX}"
else
    echo "[5/6] Building pixman ${PIXMAN_VERSION} (static PIC)..."
    PIXMAN_TAR="${SRC_DIR}/pixman-${PIXMAN_VERSION}.tar.gz"
    fetch_and_verify "${PIXMAN_URL}" "${PIXMAN_TAR}" "${PIXMAN_SHA256}" "pixman-${PIXMAN_VERSION}"
    PIXMAN_SRC="${DEPS_BUILD_DIR}/pixman-${PIXMAN_VERSION}"
    extract_tar "${PIXMAN_TAR}" "${DEPS_BUILD_DIR}" "${PIXMAN_SRC}"
    PIXMAN_BUILD="${DEPS_BUILD_DIR}/pixman-build"
    rm -rf "${PIXMAN_BUILD}"
    (
        "${MESON_BIN}" setup "${PIXMAN_BUILD}" "${PIXMAN_SRC}" \
            --cross-file "${CROSS_FILE}" \
            --prefix="${DEPS_PREFIX}" \
            --libdir=lib \
            --buildtype=release \
            --default-library=static \
            -Db_staticpic=true \
            -Dtests=disabled \
            -Ddemos=disabled \
            -Dlibpng=disabled \
            -Dgtk=disabled \
            -Dopenmp=disabled
        "${NINJA_BIN}" -C "${PIXMAN_BUILD}" -j "${BUILD_THREADS}"
        "${NINJA_BIN}" -C "${PIXMAN_BUILD}" install
    ) 2>&1 | tee "${LOG_DIR}/deps-pixman.log"
fi

# ---------------------------------------------------------------------------
# 6. libslirp 4.8.0 (static PIC via Meson)
# ---------------------------------------------------------------------------
if "${PKG_CONFIG_BIN}" --exists slirp 2>/dev/null && [[ -f "${DEPS_PREFIX}/lib/libslirp.a" ]]; then
    echo "[6/6] libslirp ${LIBSLIRP_VERSION} already built in ${DEPS_PREFIX}"
else
    echo "[6/6] Building libslirp ${LIBSLIRP_VERSION} (static PIC)..."
    SLIRP_TAR="${SRC_DIR}/libslirp-v${LIBSLIRP_VERSION}.tar.gz"
    fetch_and_verify "${LIBSLIRP_URL}" "${SLIRP_TAR}" "${LIBSLIRP_SHA256}" "libslirp-${LIBSLIRP_VERSION}"
    SLIRP_SRC="${DEPS_BUILD_DIR}/libslirp-v${LIBSLIRP_VERSION}"
    extract_tar "${SLIRP_TAR}" "${DEPS_BUILD_DIR}" "${SLIRP_SRC}"
    SLIRP_BUILD="${DEPS_BUILD_DIR}/libslirp-build"
    rm -rf "${SLIRP_BUILD}"
    (
        "${MESON_BIN}" setup "${SLIRP_BUILD}" "${SLIRP_SRC}" \
            --cross-file "${CROSS_FILE}" \
            --prefix="${DEPS_PREFIX}" \
            --libdir=lib \
            --buildtype=release \
            --default-library=static \
            -Db_staticpic=true
        "${NINJA_BIN}" -C "${SLIRP_BUILD}" -j "${BUILD_THREADS}"
        "${NINJA_BIN}" -C "${SLIRP_BUILD}" install
    ) 2>&1 | tee "${LOG_DIR}/deps-libslirp.log"
fi

# ---------------------------------------------------------------------------
# Strict pkg-config + static archive verification + manifest generation
# ---------------------------------------------------------------------------
echo "=== Verifying pkg-config resolution inside isolated prefix ==="
REQUIRED_PCS=(zlib libffi libpcre2-8 glib-2.0 gobject-2.0 gio-2.0 gmodule-2.0 pixman-1 slirp)
for pc in "${REQUIRED_PCS[@]}"; do
    "${PKG_CONFIG_BIN}" --exists --print-errors "${pc}"
    modver="$("${PKG_CONFIG_BIN}" --modversion "${pc}")"
    cflags="$("${PKG_CONFIG_BIN}" --cflags "${pc}")"
    libs="$("${PKG_CONFIG_BIN}" --libs --static "${pc}")"
    echo "[OK-PC] ${pc} == ${modver} | cflags=${cflags} | libs=${libs}"
done

# Ensure no .pc file accidentally references host /usr/lib or /lib/x86_64-linux-gnu
if grep -rnE "/usr/lib/x86_64-linux-gnu|/lib/x86_64-linux-gnu" "${DEPS_PREFIX}/lib/pkgconfig" "${DEPS_PREFIX}/share/pkgconfig" 2>/dev/null; then
    echo "ERROR: Detected host x86_64 library path leak inside generated .pc files!" >&2
    exit 1
fi

MANIFEST_FILE="${DEPS_PREFIX}/deps-manifest.txt"
{
    echo "# QEMU 9.1.2 Android ARM64 Dependency Manifest"
    echo "build_host=${BUILD_HOST}"
    echo "android_api=${API_LEVEL}"
    echo "ndk_path=${ANDROID_NDK_HOME}"
    echo "clang_version=$("${CC}" --version | head -n 1)"
    echo "meson_version=$("${MESON_BIN}" --version)"
    echo "cmake_version=$("${CMAKE_BIN}" --version | head -n 1)"
    echo "prefix=${DEPS_PREFIX}"
    echo "build_timestamp_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo ""
    echo "[sources]"
    echo "zlib=${ZLIB_VERSION}|${ZLIB_URL}|${ZLIB_SHA256}"
    echo "libffi=${LIBFFI_VERSION}|${LIBFFI_URL}|${LIBFFI_SHA256}"
    echo "pcre2=${PCRE2_VERSION}|${PCRE2_URL}|${PCRE2_SHA256}"
    echo "glib=${GLIB_VERSION}|${GLIB_URL}|${GLIB_SHA256}"
    echo "pixman=${PIXMAN_VERSION}|${PIXMAN_URL}|${PIXMAN_SHA256}"
    echo "libslirp=${LIBSLIRP_VERSION}|${LIBSLIRP_URL}|${LIBSLIRP_SHA256}"
    echo ""
    echo "[pkgconfig]"
    for pc in "${REQUIRED_PCS[@]}"; do
        echo "${pc}=$("${PKG_CONFIG_BIN}" --modversion "${pc}")"
    done
    echo ""
    echo "[archives]"
    (cd "${DEPS_PREFIX}/lib" && sha256sum ./*.a)
} > "${MANIFEST_FILE}"

echo "=== All 6 QEMU dependencies built and verified! Manifest: ${MANIFEST_FILE} ==="
