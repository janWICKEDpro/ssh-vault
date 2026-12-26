// C ABI contract exported by `apps/ssh-vault-ios` (`blood build ssh-vault-ios --emit staticlib --target ios-arm64`).
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

uint64_t blood_ios_open(const uint8_t *snapshot, size_t snapshot_len);
bool blood_ios_close(uint64_t handle);
uint32_t blood_ios_event(
    uint64_t handle,
    uint32_t kind,
    uint32_t mods,
    int32_t a,
    int32_t b,
    uint64_t now_ns,
    bool reduce_motion,
    const uint8_t *text,
    size_t text_len);
uint64_t blood_ios_snapshot(uint64_t handle, uint8_t *out, size_t cap);

// Vault platform bridge: drains queued JSON `vault.platform.Action` messages for Swift.
uint64_t blood_vault_poll_action(uint64_t handle, uint8_t *out, size_t cap);
bool blood_vault_load_envelope(uint64_t handle, const uint8_t *envelope, size_t envelope_len);

int32_t blood_last_trap_code(void);
const char *blood_last_trap_msg(void);

#ifdef __cplusplus
}
#endif
