#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>

#define LOG_TAG "Zeekr-HAB"
#define HAB_LIB_PATH "/system/lib64/libHabCamera.so"
#define HAB_HUD_CHANNEL 1702u /* 0x6a6, matching libhabmanager.so */

typedef int (*hab_void_fn_t)(void);
typedef int (*hab_open_fn_t)(unsigned int);

static void sanitize_ascii(const char *src, char *dst, size_t cap) {
    if (dst == NULL || cap == 0) return;
    if (src == NULL || src[0] == '\0') {
        snprintf(dst, cap, "null");
        return;
    }
    size_t i = 0;
    size_t o = 0;
    while (src[i] != '\0' && o + 1 < cap) {
        unsigned char c = (unsigned char)src[i++];
        if (c == '\n' || c == '\r' || c == '\t') {
            dst[o++] = ' ';
        } else if (c >= 0x20u && c <= 0x7eu) {
            dst[o++] = (char)c;
        } else {
            dst[o++] = '?';
        }
    }
    dst[o] = '\0';
    while (o > 0 && dst[o - 1] == ' ') {
        dst[--o] = '\0';
    }
    if (o == 0) {
        snprintf(dst, cap, "empty");
    }
}

static void *load_sym(void *handle, const char *name) {
    if (handle == NULL || name == NULL) return NULL;
    (void)dlerror();
    return dlsym(handle, name);
}

JNIEXPORT jstring JNICALL
Java_com_shilapi_xcertplay_hud_zeekr_HabProbe_nativeProbe(JNIEnv *env, jclass clazz) {
    (void)clazz;
    if (env == NULL || *env == NULL || (*env)->NewStringUTF == NULL) {
        return NULL;
    }

    char buf[256];
    buf[0] = '\0';

    (void)dlerror();
    void *handle = dlopen(HAB_LIB_PATH, RTLD_NOW);
    if (handle == NULL) {
        char errbuf[192];
        sanitize_ascii(dlerror(), errbuf, sizeof(errbuf));
        snprintf(buf, sizeof(buf), "dl=fail dlerr=%s", errbuf);
        __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "%s", buf);
        return (*env)->NewStringUTF(env, buf);
    }

    hab_void_fn_t fn_create = NULL;
    hab_open_fn_t fn_open = NULL;
    hab_void_fn_t fn_close = NULL;
    hab_void_fn_t fn_release = NULL;

    void *s_create = load_sym(handle, "hab_camera_create");
    void *s_open = load_sym(handle, "hab_camera_open");
    void *s_close = load_sym(handle, "hab_camera_close");
    void *s_release = load_sym(handle, "hab_camera_release");

    if (s_create != NULL) memcpy(&fn_create, &s_create, sizeof(fn_create));
    if (s_open != NULL) memcpy(&fn_open, &s_open, sizeof(fn_open));
    if (s_close != NULL) memcpy(&fn_close, &s_close, sizeof(fn_close));
    if (s_release != NULL) memcpy(&fn_release, &s_release, sizeof(fn_release));

    int has_c = (fn_create != NULL) ? 1 : 0;
    int has_o = (fn_open != NULL) ? 1 : 0;
    int has_x = (fn_close != NULL) ? 1 : 0;
    int has_r = (fn_release != NULL) ? 1 : 0;

    int called_hc = 0;
    int called_ho = 0;
    int hc = -1;
    int ho = -1;
    int call_errno = 0;

    if (fn_create != NULL) {
        errno = 0;
        hc = fn_create();
        call_errno = errno;
        called_hc = 1;

        if (hc >= 0) {
            if (fn_open != NULL) {
                errno = 0;
                ho = fn_open(HAB_HUD_CHANNEL);
                call_errno = errno;
                called_ho = 1;
                if (ho >= 0) {
                    if (fn_close != NULL) (void)fn_close();
                    if (fn_release != NULL) (void)fn_release();
                } else {
                    if (fn_release != NULL) (void)fn_release();
                }
            } else {
                if (fn_release != NULL) (void)fn_release();
            }
        }
    }

    /* Intentionally keep handle loaded: vendor libraries may spawn worker threads
     * or register destructors that fault on dlclose. The HAB channel itself is
     * already closed and released above. */
    if (called_hc && called_ho) {
        snprintf(buf, sizeof(buf),
                 "dl=ok sym=C:%d,O:%d,X:%d,R:%d hc=%d ho1702=%d err=%d",
                 has_c, has_o, has_x, has_r, hc, ho, call_errno);
    } else if (called_hc) {
        snprintf(buf, sizeof(buf),
                 "dl=ok sym=C:%d,O:%d,X:%d,R:%d hc=%d ho1702=na err=%d",
                 has_c, has_o, has_x, has_r, hc, call_errno);
    } else {
        snprintf(buf, sizeof(buf),
                 "dl=ok sym=C:%d,O:%d,X:%d,R:%d hc=na ho1702=na err=0",
                 has_c, has_o, has_x, has_r);
    }

    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "%s", buf);
    return (*env)->NewStringUTF(env, buf);
}
