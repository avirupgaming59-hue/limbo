# Native Dependencies & ARM64 Bionic Build Manifest

**Target ABI:** `arm64-v8a`  
**Android API Level:** `30` (Android 11+)  
**NDK:** `27.2.12479018` (r27c, Clang `18.0.3`, `/opt/android/sdk/ndk/27.2.12479018`)  
**Host Build Tools:** Meson `1.5.2` (isolated venv), Ninja `1.13.2`, CMake `3.25.1`  
**Build Scripts:** `limbo-android-lib/src/main/jni/scripts/build_qemu_deps_android.sh`, `build_qemu_android.sh`, `verify_qemu_jni_abi.sh`

## Upstream Sources & Verified Checksums

| Component | Version | Source Archive | Verification |
| --- | --- | --- | --- |
| QEMU LTS | `9.1.2` | `https://download.qemu.org/qemu-9.1.2.tar.xz` | SHA-256 `19fd9d7535a54d6e044e186402aa3b3b1bdfa87c392ec8884855592c8510c96f` + GPG key `CEACC9E15534EBABB82D3FA03353C9CEF108B584` |
| SDL2 | `2.0.8` | `https://www.libsdl.org/release/SDL2-2.0.8.tar.gz` | SHA-256 `edc77c57308661d576e843344d8638e025a7818bff73f8fbfab09c3c5fd092ec` |
| zlib | `1.3.1` | `https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.xz` | SHA-256 `38ef96b8dfe510d42707d9c781877914792541133e1870841463bfa73f883e32` |
| libffi | `3.4.6` | `https://github.com/libffi/libffi/releases/download/v3.4.6/libffi-3.4.6.tar.gz` | SHA-256 `b0dea9df23c863a7a50e825440f3ebffabd65df1497108e5d437747843895a4e` |
| PCRE2 | `10.44` | `https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.44/pcre2-10.44.tar.gz` | SHA-256 `86b9cb0aa3bcb7994faa88018292bc704cdbb708e785f7c74352ff6ea7d3175b` |
| GLib | `2.78.6` | `https://download.gnome.org/sources/glib/2.78/glib-2.78.6.tar.xz` | SHA-256 `244854654dd82c7ebcb2f8e246156d2a05eb9cd1ad07ed7a779659b4602c9fae` |
| pixman | `0.43.4` | `https://www.cairographics.org/releases/pixman-0.43.4.tar.gz` | SHA-256 `a0624db90180c7ddb79fc7a9151093dc37c646d8c38d3f232f767cf64b85a226` |
| libslirp | `4.8.0` | `https://gitlab.freedesktop.org/slirp/libslirp/-/archive/v4.8.0/libslirp-v4.8.0.tar.gz` | SHA-256 `2a98852e65666db313481943e7a1997abff0183bd9bea80caec1b5da89fda28c` |

*Script fix applied in Phase 8:* `ZLIB_URL` updated from `https://zlib.net/zlib-1.3.1.tar.xz` (404 HTML page) to the official `madler/zlib` GitHub release tarball matching the pinned SHA-256.

## Applied Patches

- `qemu-9.1.2-limbo-shared-library.patch` (builds `libqemu-system-aarch64.so` as `ET_DYN` shared library)
- `qemu-9.1.2-android-bionic.patch` (9p stat macro collision + `hostmem-shm` Android Bionic compatibility)
- `sdl2-2.0.8.patch` (Limbo SDL2 Android integration)

## Staged Libraries (`limbo-android-arm/src/main/jniLibs/arm64-v8a/`)

All libraries are stripped (`llvm-strip --strip-unneeded`), `ELF64 AArch64 ET_DYN`, totaling **42 MB** (down from 128 MB unstripped):

| File | Stripped Size | SHA-256 | `DT_NEEDED` |
| --- | --- | --- | --- |
| `libqemu-system-aarch64.so` | 38 MB | `7988ec2d05d57945db1e2f88a1cbc7ccddd9e74e05d40eb43e43fcdf0cfb9e15` | `libdl.so`, `libm.so`, `libSDL2.so`, `libc.so` |
| `libqemu-img.so` | 3.0 MB | `8559193520a565a727f4ecd82b72e7fadb4a97b823c06add8fb126a9f969044f` | `libm.so`, `libc.so` (`INTERP: /system/bin/linker64`) |
| `libSDL2.so` | 962 KB | `018a6119436dc06402aaa03d3681346d0498af28da69adee66f0e1c15c8aaf1f` | `libm.so`, `libdl.so`, `liblog.so`, `libandroid.so`, `libGLESv1_CM.so`, `libGLESv2.so`, `libc.so` |
| `libcompat-limbo.so` | 23 KB | `7111e55b72a68d673349805709d50ceccea9013a7fde40cf0e609be7eae47776` | `liblog.so`, `libandroid.so`, `libdl.so`, `libm.so`, `libc.so` |
| `liblimbo.so` | 21 KB | `5e7771032c6691426b3781e0b157127d4d084c3a3d2262d7bf910fba78b033e4` | `libcompat-limbo.so`, `liblog.so`, `libandroid.so`, `libdl.so`, `libm.so`, `libc.so` |
| `libcompat-SDL2-addons.so` | 14 KB | `d5552139d41c20f7699af50ed131836b372f0e5af4b9260336999acb2ed1438a` | `libaaudio.so`, `liblog.so`, `libm.so`, `libdl.so`, `libc.so` |
| `libcompat-SDL2-ext.so` | 6.8 KB | `5bb2d212d56c6bf4e84f33d1f02f4212e8c4565be62e8883928ffd7d7d61bf34` | `libSDL2.so`, `liblog.so`, `libandroid.so`, `libm.so`, `libdl.so`, `libc.so` |

QAPI `ShutdownCause` indices extracted from official QEMU 9.1.2 `qapi/run-state.json`: `host-signal=4`, `guest-reset=7`.
