#!/usr/bin/env bash
# Static contract check between Limbo JNI, Java declarations, and QEMU 9.1.2 ABI.
# This does not build QEMU or an APK.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../../.." && pwd)"
JNI_C="${ROOT}/limbo-android-lib/src/main/jni/limbo/vm-executor-jni.c"
JNI_H="${ROOT}/limbo-android-lib/src/main/jni/limbo/vm-executor-jni.h"
JAVA_SRC="${ROOT}/limbo-android-lib/src/main/java/com/max2idea/android/limbo/jni/VMExecutor.java"

for file in "${JNI_C}" "${JNI_H}" "${JAVA_SRC}"; do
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

# Java declarations, C exports, and the native header must expose the same methods.
for method in nativeCreateInstance nativeStartInstance nativeStopInstance nativeDestroyInstance; do
    require_contains "${JAVA_SRC}" "${method}("
    require_contains "${JNI_C}" "Java_com_max2idea_android_limbo_jni_VMExecutor_${method}"
    require_contains "${JNI_H}" "Java_com_max2idea_android_limbo_jni_VMExecutor_${method}"
done

echo "PASS: QEMU 9.1.2 lifecycle ABI and per-instance JNI declarations are consistent."
