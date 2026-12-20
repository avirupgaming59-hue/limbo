# Build and Install Guide

## Prerequisites
- JDK 17
- Android SDK (`compileSdk 36`, `minSdk 24`, `targetSdk 36`)
- Android NDK r27c (`27.2.12479018`) for rebuilding native ARM64 libraries
- Python 3.11+ with isolated venv (`meson>=1.3.0,<1.6.0`, `ninja`), CMake 3.22+, `curl`, `gpg`, `pkg-config`

## Rebuilding Native ARM64 Libraries (Optional — already staged!)

All 7 stripped ARM64-v8a libraries are already staged under `limbo-android-arm/src/main/jniLibs/arm64-v8a/`. To reproduce from official upstream sources:

```bash
python3 -m venv /tmp/qvenv
/tmp/qvenv/bin/pip install 'meson>=1.3.0,<1.6.0' ninja
export PATH="/tmp/qvenv/bin:$PATH"

ANDROID_NDK_HOME=/opt/android/sdk/ndk/27.2.12479018 \
WORK_DIR=/tmp/qemu-arm64-build \
MESON_BIN=/tmp/qvenv/bin/meson \
NINJA_BIN=/tmp/qvenv/bin/ninja \
  bash limbo-android-lib/src/main/jni/scripts/build_qemu_deps_android.sh

ANDROID_NDK_HOME=/opt/android/sdk/ndk/27.2.12479018 \
WORK_DIR=/tmp/qemu-arm64-build \
MESON_BIN=/tmp/qvenv/bin/meson \
SKIP_DEPS_BUILD=1 BUILD_QEMU=1 BUILD_QEMU_IMG=1 \
  bash limbo-android-lib/src/main/jni/scripts/build_qemu_android.sh

llvm-strip --strip-unneeded /tmp/qemu-arm64-build/out/jniLibs/arm64-v8a/*.so
cp -f /tmp/qemu-arm64-build/out/jniLibs/arm64-v8a/*.so limbo-android-arm/src/main/jniLibs/arm64-v8a/
```

## Running Automated Unit Tests

```bash
./gradlew --no-daemon :limbo-android-lib:compileDebugJavaWithJavac :limbo-android-lib:testDebugUnitTest
```

## Building the Final Debug APK

```bash
./gradlew --no-daemon :limbo-android-arm:assembleDebug
```

Output APK:
`limbo-android-arm/build/outputs/apk/debug/limbo-android-arm-debug.apk`

## Installing on Android 11+ (ARM64-v8a)

Transfer `limbo-android-arm-debug.apk` to your phone and install via file manager, or via ADB:
```bash
adb install -r limbo-android-arm/build/outputs/apk/debug/limbo-android-arm-debug.apk
```
*(No root, bootloader unlock, Shizuku, or Termux required.)*
