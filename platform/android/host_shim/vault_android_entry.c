// C23 Android BloodView host wrapper for `ssh-vault` (`libssh_vault_android.so`).
//
// Wraps Blood's unmodified `native_activity.c` + `view_jni.inc` with `BLOOD_ANDROID_VIEW`
// and exposes `vault_c_view_handle(token)` for `android_view_bridge.blood` to re-export
// as `blood_android_view_handle`, letting Kotlin's `MainActivity` attach `VaultPlatformBridge`
// directly to the live Blood session owned by `org.bloodlang.ui.BloodView`.
#define BLOOD_ANDROID_VIEW 1
#include "android/host/native_activity.c"

uint64_t vault_c_view_handle(int64_t token) {
    if (token <= 0) {
        return 0u;
    }
    BloodAndroidHost *s = blood_android_host_from_token((uint64_t)token);
    return s != NULL ? s->handle : 0u;
}
