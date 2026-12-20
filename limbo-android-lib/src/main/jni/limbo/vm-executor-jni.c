/*
 Copyright (C) Max Kastanas 2012
 Upgraded for QEMU 9.x multi-instance lifecycle isolation and memory safety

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
#include <jni.h>
#include <stdio.h>
#include <string.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <errno.h>
#include <malloc.h>
#include <pthread.h>
#include <signal.h>
#include <stdlib.h>
#include <unistd.h>
#include "vm-executor-jni.h"
#include "limbo_compat.h"
#include "limbo_logutils.h"

#define MSG_BUFSIZE 1024
#define MAX_VM_INSTANCES 16
#define MAX_PARAMS 512

static pthread_mutex_t g_table_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_table_cond = PTHREAD_COND_INITIALIZER;
static VmNativeHandle g_instances[MAX_VM_INSTANCES];
static int64_t g_next_instance_id = 1;
static int64_t g_default_instance_id = 0;
/* QEMU 9.x system emulation keeps process-global state (QOM, TCG, main loop, timers). */
static int64_t g_active_qemu_handle_id = 0;

static VmNativeHandle *find_instance_locked(int64_t instance_id) {
    if (instance_id <= 0) {
        return NULL;
    }
    for (int i = 0; i < MAX_VM_INSTANCES; i++) {
        if (g_instances[i].instance_id == instance_id) {
            return &g_instances[i];
        }
    }
    return NULL;
}

static int64_t allocate_instance_locked(const char *vm_id) {
    for (int i = 0; i < MAX_VM_INSTANCES; i++) {
        if (g_instances[i].instance_id == 0) {
            memset(&g_instances[i], 0, sizeof(VmNativeHandle));
            g_instances[i].instance_id = g_next_instance_id++;
            if (vm_id != NULL) {
                snprintf(g_instances[i].vm_id, sizeof(g_instances[i].vm_id), "%s", vm_id);
            } else {
                snprintf(g_instances[i].vm_id, sizeof(g_instances[i].vm_id), "vm-%lld",
                         (long long) g_instances[i].instance_id);
            }
            return g_instances[i].instance_id;
        }
    }
    return -1;
}

static void *acquire_dl_handle(int64_t instance_id) {
    pthread_mutex_lock(&g_table_lock);
    VmNativeHandle *inst = find_instance_locked(instance_id);
    void *h = NULL;
    if (inst != NULL && inst->dl_handle != NULL && !inst->destroy_pending) {
        inst->active_calls++;
        h = inst->dl_handle;
    }
    pthread_mutex_unlock(&g_table_lock);
    return h;
}

static void release_dl_handle(int64_t instance_id) {
    pthread_mutex_lock(&g_table_lock);
    VmNativeHandle *inst = find_instance_locked(instance_id);
    if (inst != NULL && inst->active_calls > 0) {
        inst->active_calls--;
        if (inst->active_calls == 0) {
            pthread_cond_broadcast(&g_table_cond);
        }
    }
    pthread_mutex_unlock(&g_table_lock);
}

static int64_t get_default_instance_id(void) {
    pthread_mutex_lock(&g_table_lock);
    int64_t id = g_default_instance_id;
    pthread_mutex_unlock(&g_table_lock);
    return id;
}

static void finish_instance_slot_locked(VmNativeHandle *inst, int64_t instance_id) {
    if (inst != NULL) {
        inst->started = 0;
        if (inst->destroy_pending && inst->active_calls == 0) {
            memset(inst, 0, sizeof(VmNativeHandle));
            if (g_default_instance_id == instance_id) {
                g_default_instance_id = 0;
            }
        }
    }
    if (g_active_qemu_handle_id == instance_id) {
        g_active_qemu_handle_id = 0;
    }
    pthread_cond_broadcast(&g_table_cond);
}

static void free_argv(char **argv, int argc) {
    if (argv == NULL) {
        return;
    }
    for (int i = 0; i < argc; i++) {
        free(argv[i]);
    }
    free(argv);
}

static int is_safe_env_key(const char *key) {
    if (key == NULL || key[0] == '\0') {
        return 0;
    }
    /* Block dynamic linker overrides */
    if (strncmp(key, "LD_", 3) == 0) {
        return 0;
    }
    for (const char *p = key; *p != '\0'; p++) {
        if (!((*p >= 'A' && *p <= 'Z') ||
              (*p >= 'a' && *p <= 'z') ||
              (*p >= '0' && *p <= '9') ||
              *p == '_')) {
            return 0;
        }
    }
    return 1;
}

static void apply_env_vars(JNIEnv *env, jobjectArray env_vars) {
    if (env_vars == NULL) {
        return;
    }
    jsize count = (*env)->GetArrayLength(env, env_vars);
    for (jsize i = 0; i < count; i++) {
        jstring entry = (jstring) (*env)->GetObjectArrayElement(env, env_vars, i);
        if (entry == NULL) {
            continue;
        }
        const char *entry_str = (*env)->GetStringUTFChars(env, entry, NULL);
        if (entry_str != NULL) {
            const char *eq = strchr(entry_str, '=');
            if (eq != NULL && eq > entry_str) {
                size_t key_len = (size_t) (eq - entry_str);
                char key_buf[128];
                if (key_len < sizeof(key_buf)) {
                    memcpy(key_buf, entry_str, key_len);
                    key_buf[key_len] = '\0';
                    if (is_safe_env_key(key_buf)) {
                        setenv(key_buf, eq + 1, 1);
                    } else {
                        LOGE("Rejected unsafe environment key: %s", key_buf);
                    }
                }
            }
            (*env)->ReleaseStringUTFChars(env, entry, entry_str);
        }
        (*env)->DeleteLocalRef(env, entry);
    }
}

void *loadLib(const char *lib_filename, const char *lib_path_str) {
    if (lib_filename == NULL && lib_path_str == NULL) {
        return NULL;
    }
    LOGV("Loading QEMU library: %s", lib_path_str != NULL ? lib_path_str : lib_filename);
    void *ldhandle = NULL;
    if (lib_filename != NULL) {
        ldhandle = dlopen(lib_filename, RTLD_LAZY | RTLD_LOCAL);
    }
    if (ldhandle == NULL && lib_path_str != NULL) {
        ldhandle = dlopen(lib_path_str, RTLD_LAZY | RTLD_LOCAL);
    }
    return ldhandle;
}

void setup_jni(JNIEnv *env, jobject thiz, jstring storage_dir, jstring base_dir) {
    const char *base_dir_str = NULL;
    const char *storage_dir_str = NULL;

    if (base_dir != NULL) {
        base_dir_str = (*env)->GetStringUTFChars(env, base_dir, NULL);
    }
    if (storage_dir != NULL) {
        storage_dir_str = (*env)->GetStringUTFChars(env, storage_dir, NULL);
    }

    jclass c = (*env)->GetObjectClass(env, thiz);
    set_jni(env, thiz, c, storage_dir_str, base_dir_str);

    if (base_dir != NULL && base_dir_str != NULL) {
        (*env)->ReleaseStringUTFChars(env, base_dir, base_dir_str);
    }
    if (storage_dir != NULL && storage_dir_str != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_dir, storage_dir_str);
    }
}

static int get_qemu_var_for_handle(void *dl_handle, const char *var) {
    if (dl_handle == NULL || var == NULL) {
        return -1;
    }
    dlerror();
    void *obj = dlsym(dl_handle, var);
    const char *dlsym_error = dlerror();
    if (dlsym_error != NULL || obj == NULL) {
        LOGE("Cannot load symbol %s: %s", var, dlsym_error != NULL ? dlsym_error : "null");
        return -1;
    }
    return *((int *) obj);
}

static void set_qemu_var_for_handle(void *dl_handle, const char *var, jint jvalue) {
    if (dl_handle == NULL || var == NULL) {
        return;
    }
    dlerror();
    void *obj = dlsym(dl_handle, var);
    const char *dlsym_error = dlerror();
    if (dlsym_error != NULL || obj == NULL) {
        LOGE("Cannot load symbol %s: %s", var, dlsym_error != NULL ? dlsym_error : "null");
        return;
    }
    *((int *) obj) = (int) jvalue;
}

int get_qemu_var(JNIEnv *env, jobject thiz, const char *var) {
    int64_t id = get_default_instance_id();
    void *h = acquire_dl_handle(id);
    if (h == NULL) {
        return -1;
    }
    int val = get_qemu_var_for_handle(h, var);
    release_dl_handle(id);
    return val;
}

void set_qemu_var(JNIEnv *env, jobject thiz, const char *var, jint jvalue) {
    int64_t id = get_default_instance_id();
    void *h = acquire_dl_handle(id);
    if (h == NULL) {
        return;
    }
    set_qemu_var_for_handle(h, var, jvalue);
    release_dl_handle(id);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *pvt) {
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeRefreshScreen(
        JNIEnv *env, jobject thiz, jint jvalue) {
    int64_t id = get_default_instance_id();
    void *h = acquire_dl_handle(id);
    if (h != NULL) {
        set_qemu_var_for_handle(h, "limbo_vga_full_update", jvalue);
        release_dl_handle(id);
    }
}

JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_setvncrefreshrate(
        JNIEnv *env, jobject thiz, jint jvalue) {
    int64_t id = get_default_instance_id();
    void *h = acquire_dl_handle(id);
    if (h != NULL) {
        set_qemu_var_for_handle(h, "vnc_refresh_interval_inc", jvalue);
        set_qemu_var_for_handle(h, "vnc_refresh_interval_base", jvalue);
        release_dl_handle(id);
    }
}

JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_setSDLRefreshRateDefault(
        JNIEnv *env, jobject thiz, jint jvalue) {
    set_qemu_var(env, thiz, "gui_refresh_interval_default", jvalue);
}

JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_setSDLRefreshRateIdle(
        JNIEnv *env, jobject thiz, jint jvalue) {
    set_qemu_var(env, thiz, "gui_refresh_interval_idle", jvalue);
}

JNIEXPORT jint JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_getSDLRefreshRateDefault(
        JNIEnv *env, jobject thiz) {
    return get_qemu_var(env, thiz, "gui_refresh_interval_default");
}

JNIEXPORT jint JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_getSDLRefreshRateIdle(
        JNIEnv *env, jobject thiz) {
    return get_qemu_var(env, thiz, "gui_refresh_interval_idle");
}

JNIEXPORT jint JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_getvncrefreshrate(
        JNIEnv *env, jobject thiz) {
    return get_qemu_var(env, thiz, "vnc_refresh_interval_inc");
}

JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeIgnoreBreakpointInvalidate(
        JNIEnv *env, jobject thiz, jint jvalue) {
    int64_t id = get_default_instance_id();
    void *h = acquire_dl_handle(id);
    if (h != NULL) {
        set_qemu_var_for_handle(h, "limbo_ignore_breakpoint_invalidate", jvalue);
        release_dl_handle(id);
    }
}

JNIEXPORT jlong JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeCreateInstance(
        JNIEnv *env, jobject thiz, jstring vm_id) {
    const char *vm_id_str = (vm_id != NULL) ? (*env)->GetStringUTFChars(env, vm_id, NULL) : NULL;
    pthread_mutex_lock(&g_table_lock);
    int64_t id = allocate_instance_locked(vm_id_str);
    pthread_mutex_unlock(&g_table_lock);
    if (vm_id != NULL && vm_id_str != NULL) {
        (*env)->ReleaseStringUTFChars(env, vm_id, vm_id_str);
    }
    return (jlong) id;
}

JNIEXPORT jstring JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeStartInstance(
        JNIEnv *env, jobject thiz,
        jlong instance_id,
        jstring storage_dir, jstring base_dir,
        jstring lib_filename, jstring lib_path,
        jint sdl_scale_hint,
        jobjectArray params,
        jobjectArray env_vars) {
    char res_msg[MSG_BUFSIZE];
    memset(res_msg, 0, sizeof(res_msg));

    if (params == NULL) {
        snprintf(res_msg, sizeof(res_msg), "Invalid null QEMU parameter list");
        return (*env)->NewStringUTF(env, res_msg);
    }

    jsize argc = (*env)->GetArrayLength(env, params);
    if (argc <= 0 || argc > MAX_PARAMS) {
        snprintf(res_msg, sizeof(res_msg), "Invalid QEMU argument count: %d", (int) argc);
        return (*env)->NewStringUTF(env, res_msg);
    }

    pthread_mutex_lock(&g_table_lock);
    VmNativeHandle *inst = find_instance_locked((int64_t) instance_id);
    if (inst == NULL || inst->destroy_pending) {
        pthread_mutex_unlock(&g_table_lock);
        snprintf(res_msg, sizeof(res_msg), "Unknown or destroyed VM instance handle: %lld",
                 (long long) instance_id);
        return (*env)->NewStringUTF(env, res_msg);
    }
    if (inst->started) {
        pthread_mutex_unlock(&g_table_lock);
        snprintf(res_msg, sizeof(res_msg), "VM instance already started: %s", inst->vm_id);
        return (*env)->NewStringUTF(env, res_msg);
    }
    if (g_active_qemu_handle_id != 0 && g_active_qemu_handle_id != (int64_t) instance_id) {
        long long active_id = (long long) g_active_qemu_handle_id;
        pthread_mutex_unlock(&g_table_lock);
        snprintf(res_msg, sizeof(res_msg),
                 "Another QEMU system VM instance (handle %lld) is already active in this process; "
                 "QEMU uses process-global state and requires a separate process per concurrent VM.",
                 active_id);
        return (*env)->NewStringUTF(env, res_msg);
    }
    inst->started = 1;
    inst->restart_requested = 0;
    g_active_qemu_handle_id = (int64_t) instance_id;
    pthread_mutex_unlock(&g_table_lock);

    char **argv = (char **) calloc((size_t) argc + 1, sizeof(char *));
    if (argv == NULL) {
        pthread_mutex_lock(&g_table_lock);
        finish_instance_slot_locked(inst, (int64_t) instance_id);
        pthread_mutex_unlock(&g_table_lock);
        snprintf(res_msg, sizeof(res_msg), "Out of memory allocating QEMU argv");
        return (*env)->NewStringUTF(env, res_msg);
    }

    for (jsize i = 0; i < argc; i++) {
        jstring str = (jstring) (*env)->GetObjectArrayElement(env, params, i);
        const char *param_str = (str != NULL) ? (*env)->GetStringUTFChars(env, str, NULL) : "";
        size_t len = strlen(param_str) + 1;
        argv[i] = (char *) malloc(len);
        if (argv[i] == NULL) {
            if (str != NULL) {
                (*env)->ReleaseStringUTFChars(env, str, param_str);
                (*env)->DeleteLocalRef(env, str);
            }
            free_argv(argv, i);
            pthread_mutex_lock(&g_table_lock);
            finish_instance_slot_locked(inst, (int64_t) instance_id);
            pthread_mutex_unlock(&g_table_lock);
            snprintf(res_msg, sizeof(res_msg), "Out of memory copying QEMU parameter %d", (int) i);
            return (*env)->NewStringUTF(env, res_msg);
        }
        memcpy(argv[i], param_str, len);
        if (str != NULL) {
            (*env)->ReleaseStringUTFChars(env, str, param_str);
            (*env)->DeleteLocalRef(env, str);
        }
    }
    argv[argc] = NULL;

    apply_env_vars(env, env_vars);

    const char *lib_filename_str = (lib_filename != NULL) ? (*env)->GetStringUTFChars(env, lib_filename, NULL) : NULL;
    const char *lib_path_str = (lib_path != NULL) ? (*env)->GetStringUTFChars(env, lib_path, NULL) : NULL;

    void *dl_handle = loadLib(lib_filename_str, lib_path_str);
    if (dl_handle == NULL) {
        const char *err = dlerror();
        snprintf(res_msg, sizeof(res_msg), "Error opening lib: %s : %s",
                 lib_path_str != NULL ? lib_path_str : "(null)",
                 err != NULL ? err : "unknown dlopen error");
        LOGE("%s", res_msg);
        if (lib_filename != NULL && lib_filename_str != NULL) {
            (*env)->ReleaseStringUTFChars(env, lib_filename, lib_filename_str);
        }
        if (lib_path != NULL && lib_path_str != NULL) {
            (*env)->ReleaseStringUTFChars(env, lib_path, lib_path_str);
        }
        free_argv(argv, argc);
        pthread_mutex_lock(&g_table_lock);
        finish_instance_slot_locked(inst, (int64_t) instance_id);
        pthread_mutex_unlock(&g_table_lock);
        return (*env)->NewStringUTF(env, res_msg);
    }

    pthread_mutex_lock(&g_table_lock);
    inst->dl_handle = dl_handle;
    pthread_mutex_unlock(&g_table_lock);

    setup_jni(env, thiz, storage_dir, base_dir);
    set_qemu_var_for_handle(dl_handle, "limbo_sdl_scale_hint", sdl_scale_hint);

    /* QEMU 9.1.2 lifecycle API:
     *   void qemu_init(int argc, char **argv);
     *   int qemu_main_loop(void);
     *   void qemu_cleanup(int status);
     */
    typedef void (*qemu_init_t)(int argc, char **argv);
    typedef void (*qemu_init_legacy_t)(int argc, char **argv, char **envp);
    typedef int (*qemu_main_loop_t)(void);
    typedef void (*qemu_cleanup_t)(int status);
    typedef int (*qemu_legacy_main_t)(int argc, char **argv, char **envp);

    dlerror();
    void *qemu_init_sym = dlsym(dl_handle, "qemu_init");
    const char *dlsym_error = dlerror();
    if (dlsym_error == NULL && qemu_init_sym != NULL) {
        qemu_main_loop_t qemu_main_loop = (qemu_main_loop_t) dlsym(dl_handle, "qemu_main_loop");
        qemu_cleanup_t qemu_cleanup = (qemu_cleanup_t) dlsym(dl_handle, "qemu_cleanup");
        if (qemu_main_loop == NULL || qemu_cleanup == NULL) {
            snprintf(res_msg, sizeof(res_msg), "Missing qemu_main_loop/qemu_cleanup symbols");
        } else {
#if defined(LIMBO_TARGET_QEMU_MAJOR) && LIMBO_TARGET_QEMU_MAJOR >= 8
            ((qemu_init_t) qemu_init_sym)((int) argc, argv);
#else
            ((qemu_init_legacy_t) qemu_init_sym)((int) argc, argv, NULL);
#endif
            int qemu_status = qemu_main_loop();
            qemu_cleanup(qemu_status);
            if (qemu_status == EXIT_SUCCESS) {
                snprintf(res_msg, sizeof(res_msg), "VM shutdown");
            } else {
                snprintf(res_msg, sizeof(res_msg), "VM shutdown with exit status %d", qemu_status);
            }
        }
    } else {
        qemu_legacy_main_t legacy_main = (qemu_legacy_main_t) dlsym(dl_handle, "main");
        if (legacy_main != NULL) {
            (void) legacy_main((int) argc, argv, NULL);
            snprintf(res_msg, sizeof(res_msg), "VM shutdown");
        } else {
            snprintf(res_msg, sizeof(res_msg), "Cannot find qemu_init or main symbol");
        }
    }

    /* Detach dl_handle and drain concurrent dlsym/stop callers before dlclose. */
    pthread_mutex_lock(&g_table_lock);
    inst->dl_handle = NULL;
    while (inst->active_calls > 0) {
        pthread_cond_wait(&g_table_cond, &g_table_lock);
    }
    pthread_mutex_unlock(&g_table_lock);

    dlclose(dl_handle);

    pthread_mutex_lock(&g_table_lock);
    inst->started = 0;
    if (g_active_qemu_handle_id == (int64_t) instance_id) {
        g_active_qemu_handle_id = 0;
    }
    if (inst->destroy_pending) {
        memset(inst, 0, sizeof(VmNativeHandle));
        if (g_default_instance_id == (int64_t) instance_id) {
            g_default_instance_id = 0;
        }
    }
    pthread_cond_broadcast(&g_table_cond);
    pthread_mutex_unlock(&g_table_lock);

    free_argv(argv, argc);
    if (lib_filename != NULL && lib_filename_str != NULL) {
        (*env)->ReleaseStringUTFChars(env, lib_filename, lib_filename_str);
    }
    if (lib_path != NULL && lib_path_str != NULL) {
        (*env)->ReleaseStringUTFChars(env, lib_path, lib_path_str);
    }

    LOGV("%s", res_msg);
    return (*env)->NewStringUTF(env, res_msg);
}

JNIEXPORT jstring JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeStopInstance(
        JNIEnv *env, jobject thiz, jlong instance_id, jint jint_restart) {
    char res_msg[MSG_BUFSIZE];
    memset(res_msg, 0, sizeof(res_msg));

    void *dl_handle = acquire_dl_handle((int64_t) instance_id);
    if (dl_handle == NULL) {
        snprintf(res_msg, sizeof(res_msg), "VM instance not running");
        return (*env)->NewStringUTF(env, res_msg);
    }

    if (jint_restart) {
        typedef void (*reset_vm_t)(int);
        reset_vm_t fn = (reset_vm_t) dlsym(dl_handle, "qemu_system_reset_request");
        if (fn != NULL) {
            fn(LIMBO_SHUTDOWN_CAUSE_GUEST_RESET);
            snprintf(res_msg, sizeof(res_msg), "VM Restart Request");
        } else {
            snprintf(res_msg, sizeof(res_msg), "Missing symbol qemu_system_reset_request");
        }
    } else {
        typedef void (*stop_vm_t)(int);
        stop_vm_t fn = (stop_vm_t) dlsym(dl_handle, "qemu_system_shutdown_request");
        if (fn != NULL) {
            fn(LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL);
            snprintf(res_msg, sizeof(res_msg), "VM Stop Request");
        } else {
            snprintf(res_msg, sizeof(res_msg), "Missing symbol qemu_system_shutdown_request");
        }
    }

    release_dl_handle((int64_t) instance_id);
    return (*env)->NewStringUTF(env, res_msg);
}

JNIEXPORT void JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_nativeDestroyInstance(
        JNIEnv *env, jobject thiz, jlong instance_id) {
    void *handle_to_close = NULL;
    pthread_mutex_lock(&g_table_lock);
    VmNativeHandle *inst = find_instance_locked((int64_t) instance_id);
    if (inst != NULL) {
        if (inst->started || inst->active_calls > 0) {
            inst->destroy_pending = 1;
            pthread_cond_broadcast(&g_table_cond);
        } else {
            handle_to_close = inst->dl_handle;
            memset(inst, 0, sizeof(VmNativeHandle));
            if (g_default_instance_id == (int64_t) instance_id) {
                g_default_instance_id = 0;
            }
            if (g_active_qemu_handle_id == (int64_t) instance_id) {
                g_active_qemu_handle_id = 0;
            }
        }
    }
    pthread_mutex_unlock(&g_table_lock);

    if (handle_to_close != NULL) {
        dlclose(handle_to_close);
    }
}

/* Legacy wrappers route through the isolated handle table */
JNIEXPORT jstring JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_start(
        JNIEnv *env, jobject thiz,
        jstring storage_dir, jstring base_dir,
        jstring lib_filename, jstring lib_path,
        jint sdl_scale_hint,
        jobjectArray params) {
    pthread_mutex_lock(&g_table_lock);
    if (g_default_instance_id <= 0 || find_instance_locked(g_default_instance_id) == NULL) {
        g_default_instance_id = allocate_instance_locked("default-legacy-vm");
    }
    jlong id = g_default_instance_id;
    pthread_mutex_unlock(&g_table_lock);

    return Java_com_max2idea_android_limbo_jni_VMExecutor_nativeStartInstance(
            env, thiz, id, storage_dir, base_dir, lib_filename, lib_path, sdl_scale_hint, params, NULL);
}

JNIEXPORT jstring JNICALL Java_com_max2idea_android_limbo_jni_VMExecutor_stop(
        JNIEnv *env, jobject thiz, jint jint_restart) {
    pthread_mutex_lock(&g_table_lock);
    jlong id = g_default_instance_id;
    pthread_mutex_unlock(&g_table_lock);

    return Java_com_max2idea_android_limbo_jni_VMExecutor_nativeStopInstance(env, thiz, id, jint_restart);
}
