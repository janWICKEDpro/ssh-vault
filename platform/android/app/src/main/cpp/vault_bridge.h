// C23 ABI contract exported by `apps/ssh-vault-android` (`libssh_vault_android.so`),
// matching Blood's `pkg/ui/android/AndroidApp.h` plus the ssh-vault theme and platform
// action queue entry points.
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Standard Blood Android wire event kinds (1/16 dp coordinates, monotonic ns timestamps).
#define BLOOD_ANDROID_EV_TICK        1u
#define BLOOD_ANDROID_EV_RESIZE      2u
#define BLOOD_ANDROID_EV_MOVE        3u
#define BLOOD_ANDROID_EV_DOWN        4u
#define BLOOD_ANDROID_EV_UP          5u
#define BLOOD_ANDROID_EV_SCROLL      6u
#define BLOOD_ANDROID_EV_KEY         7u
#define BLOOD_ANDROID_EV_TEXT        8u
#define BLOOD_ANDROID_EV_BLUR        12u
#define BLOOD_ANDROID_EV_FOCUS       13u
#define BLOOD_ANDROID_EV_PREEDIT     15u
#define BLOOD_ANDROID_EV_COMMIT      16u
#define BLOOD_ANDROID_EV_A11Y_ACTION 17u
#define BLOOD_ANDROID_EV_KEY_UP      18u
#define BLOOD_ANDROID_EV_EDGES       257u
#define BLOOD_ANDROID_EV_PINCH       259u
#define BLOOD_ANDROID_EV_EDIT          260u
#define BLOOD_ANDROID_EV_SUBMIT        261u
#define BLOOD_ANDROID_EV_ACCESS        263u
#define BLOOD_ANDROID_EV_ACCESS_ACTION 264u
#define BLOOD_ANDROID_EV_EXTERNAL      265u
#define BLOOD_ANDROID_EV_TEXT_SCALE  266u
#define BLOOD_ANDROID_EV_BACK        267u
#define BLOOD_ANDROID_EV_IME         268u

// Request bitfield returned by `blood_android_event`.
#define BLOOD_ANDROID_REQ_WANTS_FRAME    1u
#define BLOOD_ANDROID_REQ_WANTS_KEYBOARD 2u
#define BLOOD_ANDROID_REQ_SNAPSHOT       4u
#define BLOOD_ANDROID_REQ_HANDLED        8u
#define BLOOD_ANDROID_REQ_DRAGGING       16u
#define BLOOD_ANDROID_REQ_BACK           32u
#define BLOOD_ANDROID_REQ_CAPTURE        64u
#define BLOOD_ANDROID_REQ_BACK_PREVIEW   128u

// Core `AndroidApp.h` lifecycle & wire-event entry points.
uint64_t blood_android_open(const uint8_t *snapshot, size_t snapshot_len);
bool blood_android_close(uint64_t handle);
uint64_t blood_android_view_handle(int64_t token);
uint32_t blood_android_event(
    uint64_t handle,
    uint32_t kind,
    uint32_t mods,
    int32_t a,
    int32_t b,
    uint64_t now_ns,
    bool reduce_motion,
    const uint8_t *text,
    size_t text_len);
uint64_t blood_android_snapshot(uint64_t handle, uint8_t *out, size_t cap);

// Material 3 system appearance sync entry points.
bool blood_android_set_system_theme(uint64_t handle, bool is_dark);
bool blood_android_is_dark(uint64_t handle);

// Vault platform action queue & encrypted envelope storage bridge.
uint64_t blood_vault_poll_action(uint64_t handle, uint8_t *out, size_t cap);
bool blood_vault_load_envelope(uint64_t handle, const uint8_t *envelope, size_t envelope_len);

// Blood cdylib thread-local trap inspection helpers.
int32_t blood_last_trap_code(void);
const char *blood_last_trap_msg(void);

// Function pointer typedefs for runtime `dlopen`/`dlsym` resolution in `vault_jni.c`.
typedef uint64_t (*blood_android_open_fn)(const uint8_t *snapshot, size_t snapshot_len);
typedef bool (*blood_android_close_fn)(uint64_t handle);
typedef uint64_t (*blood_android_view_handle_fn)(int64_t token);
typedef uint64_t (*blood_android_snapshot_fn)(uint64_t handle, uint8_t *out, size_t cap);
typedef bool (*blood_android_set_system_theme_fn)(uint64_t handle, bool is_dark);
typedef bool (*blood_android_is_dark_fn)(uint64_t handle);
typedef uint64_t (*blood_vault_poll_action_fn)(uint64_t handle, uint8_t *out, size_t cap);
typedef bool (*blood_vault_load_envelope_fn)(
    uint64_t handle,
    const uint8_t *envelope,
    size_t envelope_len);
typedef int32_t (*blood_last_trap_code_fn)(void);
typedef const char *(*blood_last_trap_msg_fn)(void);

#ifdef __cplusplus
}
#endif
