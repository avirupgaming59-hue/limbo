#!/usr/bin/env bash
# Static contract check between Limbo JNI, Java declarations, and QEMU 9.1.2 ABI.
# This does not build QEMU or an APK.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../../.." && pwd)"
JNI_C="${ROOT}/limbo-android-lib/src/main/jni/limbo/vm-executor-jni.c"
JNI_H="${ROOT}/limbo-android-lib/src/main/jni/limbo/vm-executor-jni.h"
JAVA_SRC="${ROOT}/limbo-android-lib/src/main/java/com/max2idea/android/limbo/jni/VMExecutor.java"
QEMU_BUILD="${ROOT}/limbo-android-lib/src/main/jni/scripts/build_qemu_android.sh"
QEMU_PATCH="${ROOT}/limbo-android-lib/src/main/jni/patches/qemu-9.1.2-limbo-shared-library.patch"
ANDROID_GRADLE="${ROOT}/limbo-android-lib/build.gradle"

for file in "${JNI_C}" "${JNI_H}" "${JAVA_SRC}" "${QEMU_BUILD}" "${QEMU_PATCH}" "${ANDROID_GRADLE}"; do
    if [[ ! -f "${file}" ]]; then
        echo "ERROR: Expected JNI contract file is missing: ${file}" >&2
        exit 1
    fi
done

require_contains() {
    local file="$1"
    local token="$2"
    if ! grep -Fq -- "${token}" "${file}"; then
        echo "ERROR: JNI ABI contract mismatch in ${file}: missing ${token}" >&2
        exit 1
    fi
}

# QEMU v9.1.2 include/sysemu/sysemu.h:
# void qemu_init(int, char **); int qemu_main_loop(void); void qemu_cleanup(int).
require_contains "${JNI_C}" 'typedef void (*qemu_init_t)(int argc, char **argv);'
require_contains "${JNI_C}" 'typedef int (*qemu_main_loop_t)(void);'
require_contains "${JNI_C}" 'typedef void (*qemu_cleanup_t)(int status);'
require_contains "${JNI_C}" 'int qemu_status = qemu_main_loop();'
require_contains "${JNI_C}" 'qemu_cleanup(qemu_status);'
require_contains "${JNI_C}" 'fn(7); /* QEMU 9.1.2 ShutdownCause::guest-reset */'
require_contains "${JNI_C}" 'fn(4); /* QEMU 9.1.2 ShutdownCause::host-signal */'
require_contains "${JNI_C}" 'static int64_t g_qemu_active_instance_id = 0;'
require_contains "${JNI_C}" 'only one in-process system VM is supported.'
require_contains "${JNI_C}" 'Refusing to destroy active QEMU VM handle'

# Java declarations, C exports, and the native header must expose the same methods.
for method in nativeCreateInstance nativeStartInstance nativeStopInstance nativeDestroyInstance; do
    require_contains "${JAVA_SRC}" "${method}("
    require_contains "${JNI_C}" "Java_com_max2idea_android_limbo_jni_VMExecutor_${method}"
    require_contains "${JNI_H}" "Java_com_max2idea_android_limbo_jni_VMExecutor_${method}"
done

# Ensure the native build creates a true shared library from QEMU's upstream
# system-emulator object graph, verifies release provenance, and stages it for
# the later APK phase without renaming a standalone executable.
require_contains "${QEMU_PATCH}" "option('limbo_android_shared'"
require_contains "${QEMU_PATCH}" "shared_library(exe_name, [],"
require_contains "${QEMU_BUILD}" 'meson configure "${WORK_DIR}/qemu-build" -Dlimbo_android_shared=true -Db_staticpic=true'
require_contains "${QEMU_BUILD}" '"--disable-pie"'
require_contains "${QEMU_BUILD}" 'libqemu-system-aarch64.so'
require_contains "${QEMU_BUILD}" '--verify "${QEMU_SIGNATURE}" "${TARBALL}"'
require_contains "${QEMU_BUILD}" 'qemu_system_shutdown_request qemu_system_reset_request'
require_contains "${ANDROID_GRADLE}" 'jniLibs.srcDirs += file("src/main/jni/build-qemu-arm64-v8a/out/jniLibs")'

echo "PASS: QEMU 9.1.2 lifecycle ABI, per-instance JNI declarations, and native staging contract are consistent."
