#include <jni.h>
#include <malloc.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include "limbo_logutils.h"
#include "limbo_compat.h"

JavaVM *jvm = NULL;
jobject jobj = NULL;
jclass jcls = NULL;
pthread_mutex_t fd_lock = PTHREAD_MUTEX_INITIALIZER;
const char *storage_base_dir = NULL;
const char *limbo_base_dir = NULL;

static pthread_mutex_t g_jni_state_lock = PTHREAD_MUTEX_INITIALIZER;

static char *dup_cstr(const char *s) {
    if (s == NULL) {
        return NULL;
    }
    size_t len = strlen(s) + 1;
    char *copy = (char *) malloc(len);
    if (copy != NULL) {
        memcpy(copy, s, len);
    }
    return copy;
}

void set_jni(JNIEnv *env, jobject obj1, jclass jclass1,
             const char *storage_dir, const char *base_dir) {
    pthread_mutex_lock(&g_jni_state_lock);

    if (jobj != NULL) {
        (*env)->DeleteGlobalRef(env, jobj);
        jobj = NULL;
    }
    if (jcls != NULL) {
        (*env)->DeleteGlobalRef(env, jcls);
        jcls = NULL;
    }

    (*env)->GetJavaVM(env, &jvm);
    jobj = (*env)->NewGlobalRef(env, obj1);
    jcls = (jclass) (*env)->NewGlobalRef(env, jclass1);

    free((void *) limbo_base_dir);
    free((void *) storage_base_dir);
    limbo_base_dir = dup_cstr(base_dir);
    storage_base_dir = dup_cstr(storage_dir);

    pthread_mutex_unlock(&g_jni_state_lock);
}

void *valloc(size_t size) {
    return memalign((size_t) getpagesize(), size);
}

const char *strchrnul(const char *s, int c) {
    if (s == NULL) {
        return NULL;
    }
    const char *str = strchr(s, c);
    return (str != NULL) ? str : (s + strlen(s));
}
