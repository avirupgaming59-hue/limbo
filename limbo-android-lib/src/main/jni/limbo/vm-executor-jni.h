/*
 Copyright (C) Max Kastanas 2012
 Modified for QEMU 9.x multi-instance backend isolation

 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */

#ifndef VM_EXECUTOR_JNI_H
#define VM_EXECUTOR_JNI_H

#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>

typedef struct Error Error;

#ifndef LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL
/* Must be verified against official QEMU 9.1.2 qapi/run-state.json by verify_qemu_jni_abi.sh */
#define LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL 4
#endif

#ifndef LIMBO_SHUTDOWN_CAUSE_GUEST_RESET
/* Must be verified against official QEMU 9.1.2 qapi/run-state.json by verify_qemu_jni_abi.sh */
#define LIMBO_SHUTDOWN_CAUSE_GUEST_RESET 7
#endif

typedef struct VmNativeHandle {
    int64_t instance_id;
    char vm_id[128];
    void *dl_handle;
    int started;
    int restart_requested;
    int active_calls;
    int destroy_pending;
} VmNativeHandle;

void *loadLib(const char *lib_filename, const char *lib_path_str);
void setup_jni(JNIEnv *env, jobject thiz, jstring storage_dir, jstring base_dir);
int get_qemu_var(JNIEnv *env, jobject thiz, const char *var);
void set_qemu_var(JNIEnv *env, jobject thiz, const char *var, jint jvalue);

/* Legacy single-instance JNI entry points (kept backward-compatible) */
JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeRefreshScreen(
        JNIEnv *env, jobject thiz, jint jvalue);
JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_setvncrefreshrate(
        JNIEnv *env, jobject thiz, jint jvalue);
JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_setSDLRefreshRateDefault(
        JNIEnv *env, jobject thiz, jint jvalue);
JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_setSDLRefreshRateIdle(
        JNIEnv *env, jobject thiz, jint jvalue);
JNIEXPORT jint JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_getSDLRefreshRateDefault(
        JNIEnv *env, jobject thiz);
JNIEXPORT jint JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_getSDLRefreshRateIdle(
        JNIEnv *env, jobject thiz);
JNIEXPORT jint JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_getvncrefreshrate(
        JNIEnv *env, jobject thiz);
JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeIgnoreBreakpointInvalidate(
        JNIEnv *env, jobject thiz, jint jvalue);
JNIEXPORT jstring JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_start(
        JNIEnv *env, jobject thiz,
        jstring storage_dir, jstring base_dir,
        jstring lib_filename, jstring lib_path,
        jint sdl_scale_hint,
        jobjectArray params);
JNIEXPORT jstring JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_stop(
        JNIEnv *env, jobject thiz, jint jint_restart);

/* Multi-VM isolated handle JNI entry points */
JNIEXPORT jlong JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeCreateInstance(
        JNIEnv *env, jobject thiz, jstring vm_id);
JNIEXPORT jstring JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeStartInstance(
        JNIEnv *env, jobject thiz,
        jlong instance_id,
        jstring storage_dir, jstring base_dir,
        jstring lib_filename, jstring lib_path,
        jint sdl_scale_hint,
        jobjectArray params,
        jobjectArray env_vars);
JNIEXPORT jstring JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeStopInstance(
        JNIEnv *env, jobject thiz, jlong instance_id, jint jint_restart);
JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeDestroyInstance(
        JNIEnv *env, jobject thiz, jlong instance_id);

#endif
