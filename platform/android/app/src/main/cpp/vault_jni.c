// C23 JNI bridge between Kotlin (`dev.sshvault.VaultNative`) and Blood's compiled Android
// shared library (`libssh_vault_android.so`).
//
// Symbols are resolved dynamically via `dlopen`/`dlsym` so Gradle/CMake compiles cleanly even
// before `libssh_vault_android.so` is cross-compiled and installed into `jniLibs/arm64-v8a/`.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "vault_bridge.h"

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

#define VAULT_LOG_TAG "SshVaultJni"
#define VAULT_LIB_NAME "libssh_vault_android.so"
#define VAULT_MAX_TRANSFER_BYTES (16u * 1024u * 1024u)

typedef struct {
    void *lib;
    blood_android_open_fn open_fn;
    blood_android_close_fn close_fn;
    blood_android_view_handle_fn view_handle_fn;
    blood_android_snapshot_fn snapshot_fn;
    blood_android_set_system_theme_fn set_system_theme_fn;
    blood_android_is_dark_fn is_dark_fn;
    blood_vault_poll_action_fn poll_action_fn;
    blood_vault_load_envelope_fn load_envelope_fn;
    blood_last_trap_code_fn last_trap_code_fn;
    blood_last_trap_msg_fn last_trap_msg_fn;
} VaultSymbols;

static pthread_mutex_t g_sym_lock = PTHREAD_MUTEX_INITIALIZER;
static VaultSymbols g_syms = {0};

static void resolve_symbol(void *lib, const char *name, void *dst_fn_ptr) {
    void *sym = dlsym(lib, name);
    memcpy(dst_fn_ptr, &sym, sizeof(sym));
}

static bool ensure_vault_symbols(void) {
    pthread_mutex_lock(&g_sym_lock);
    if (g_syms.lib != NULL) {
        pthread_mutex_unlock(&g_sym_lock);
        return true;
    }

    void *lib = NULL;
#ifdef RTLD_NOLOAD
    lib = dlopen(VAULT_LIB_NAME, RTLD_NOW | RTLD_NOLOAD);
#endif
    if (lib == NULL) {
        lib = dlopen(VAULT_LIB_NAME, RTLD_NOW | RTLD_LOCAL);
    }
    if (lib == NULL) {
        __android_log_print(
            ANDROID_LOG_WARN,
            VAULT_LOG_TAG,
            "Unable to load %s: %s",
            VAULT_LIB_NAME,
            dlerror());
        pthread_mutex_unlock(&g_sym_lock);
        return false;
    }

    g_syms.lib = lib;
    resolve_symbol(lib, "blood_android_open", &g_syms.open_fn);
    resolve_symbol(lib, "blood_android_close", &g_syms.close_fn);
    resolve_symbol(lib, "blood_android_view_handle", &g_syms.view_handle_fn);
    resolve_symbol(lib, "blood_android_snapshot", &g_syms.snapshot_fn);
    resolve_symbol(lib, "blood_android_set_system_theme", &g_syms.set_system_theme_fn);
    resolve_symbol(lib, "blood_android_is_dark", &g_syms.is_dark_fn);
    resolve_symbol(lib, "blood_vault_poll_action", &g_syms.poll_action_fn);
    resolve_symbol(lib, "blood_vault_load_envelope", &g_syms.load_envelope_fn);
    resolve_symbol(lib, "blood_last_trap_code", &g_syms.last_trap_code_fn);
    resolve_symbol(lib, "blood_last_trap_msg", &g_syms.last_trap_msg_fn);

    pthread_mutex_unlock(&g_sym_lock);
    return true;
}

static void log_trap_if_any(const char *op) {
    if (g_syms.last_trap_code_fn == NULL) {
        return;
    }
    int32_t code = g_syms.last_trap_code_fn();
    if (code == 0) {
        return;
    }
    const char *msg = g_syms.last_trap_msg_fn != NULL ? g_syms.last_trap_msg_fn() : "";
    __android_log_print(
        ANDROID_LOG_ERROR,
        VAULT_LOG_TAG,
        "Blood trap in %s (code=%d): %s",
        op,
        (int)code,
        msg != NULL ? msg : "");
}

static jbyteArray read_sized_bytes(
    JNIEnv *env,
    uint64_t handle,
    uint64_t (*reader)(uint64_t, uint8_t *, size_t),
    const char *op_name) {
    if (handle == 0u || reader == NULL) {
        return NULL;
    }
    uint64_t needed = reader(handle, NULL, 0u);
    log_trap_if_any(op_name);
    if (needed == 0u || needed > VAULT_MAX_TRANSFER_BYTES) {
        return NULL;
    }

    uint8_t *buf = (uint8_t *)malloc((size_t)needed);
    if (buf == NULL) {
        return NULL;
    }

    uint64_t written = reader(handle, buf, (size_t)needed);
    log_trap_if_any(op_name);

    jbyteArray result = NULL;
    if (written > 0u && written <= needed) {
        result = (*env)->NewByteArray(env, (jsize)written);
        if (result != NULL) {
            (*env)->SetByteArrayRegion(env, result, 0, (jsize)written, (const jbyte *)buf);
        }
    }
    free(buf);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_dev_sshvault_VaultNative_nativeIsLoaded(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return ensure_vault_symbols() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_dev_sshvault_VaultNative_nativeOpen(JNIEnv *env, jclass clazz, jbyteArray snapshot) {
    (void)clazz;
    if (!ensure_vault_symbols() || g_syms.open_fn == NULL) {
        return 0;
    }

    jsize len = snapshot != NULL ? (*env)->GetArrayLength(env, snapshot) : 0;
    if (len < 0) {
        return 0;
    }
    jbyte *bytes = len > 0 ? (*env)->GetByteArrayElements(env, snapshot, NULL) : NULL;
    if (len > 0 && bytes == NULL) {
        return 0;
    }

    uint64_t handle = g_syms.open_fn((const uint8_t *)bytes, (size_t)len);
    log_trap_if_any("blood_android_open");

    if (bytes != NULL) {
        (*env)->ReleaseByteArrayElements(env, snapshot, bytes, JNI_ABORT);
    }
    return (jlong)handle;
}

JNIEXPORT jboolean JNICALL
Java_dev_sshvault_VaultNative_nativeClose(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle == 0 || !ensure_vault_symbols() || g_syms.close_fn == NULL) {
        return JNI_FALSE;
    }
    bool closed = g_syms.close_fn((uint64_t)handle);
    log_trap_if_any("blood_android_close");
    return closed ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_dev_sshvault_VaultNative_nativeViewHandle(JNIEnv *env, jclass clazz, jlong token) {
    (void)env;
    (void)clazz;
    if (token == 0 || !ensure_vault_symbols() || g_syms.view_handle_fn == NULL) {
        return 0;
    }
    return (jlong)g_syms.view_handle_fn((int64_t)token);
}

JNIEXPORT jbyteArray JNICALL
Java_dev_sshvault_VaultNative_nativeSnapshot(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    if (handle == 0 || !ensure_vault_symbols()) {
        return NULL;
    }
    return read_sized_bytes(env, (uint64_t)handle, g_syms.snapshot_fn, "blood_android_snapshot");
}

JNIEXPORT jboolean JNICALL
Java_dev_sshvault_VaultNative_nativeLoadEnvelope(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jbyteArray envelope) {
    (void)clazz;
    if (handle == 0 || envelope == NULL || !ensure_vault_symbols() ||
        g_syms.load_envelope_fn == NULL) {
        return JNI_FALSE;
    }

    jsize len = (*env)->GetArrayLength(env, envelope);
    if (len <= 0) {
        return JNI_FALSE;
    }
    jbyte *bytes = (*env)->GetByteArrayElements(env, envelope, NULL);
    if (bytes == NULL) {
        return JNI_FALSE;
    }

    bool ok = g_syms.load_envelope_fn((uint64_t)handle, (const uint8_t *)bytes, (size_t)len);
    log_trap_if_any("blood_vault_load_envelope");

    (*env)->ReleaseByteArrayElements(env, envelope, bytes, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_dev_sshvault_VaultNative_nativePollAction(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    if (handle == 0 || !ensure_vault_symbols()) {
        return NULL;
    }
    return read_sized_bytes(
        env,
        (uint64_t)handle,
        g_syms.poll_action_fn,
        "blood_vault_poll_action");
}

JNIEXPORT jboolean JNICALL
Java_dev_sshvault_VaultNative_nativeSetSystemTheme(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jboolean is_dark) {
    (void)env;
    (void)clazz;
    if (handle == 0 || !ensure_vault_symbols() || g_syms.set_system_theme_fn == NULL) {
        return JNI_FALSE;
    }
    bool changed = g_syms.set_system_theme_fn((uint64_t)handle, is_dark == JNI_TRUE);
    log_trap_if_any("blood_android_set_system_theme");
    return changed ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_sshvault_VaultNative_nativeIsDark(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle == 0 || !ensure_vault_symbols() || g_syms.is_dark_fn == NULL) {
        return JNI_FALSE;
    }
    bool dark = g_syms.is_dark_fn((uint64_t)handle);
    log_trap_if_any("blood_android_is_dark");
    return dark ? JNI_TRUE : JNI_FALSE;
}
