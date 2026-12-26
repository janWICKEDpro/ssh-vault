# ssh-vault

ssh-vault is a cross-platform mobile SSH key manager written in Blood, targeting iOS and Android.

It lets you generate SSH keys directly on your phone, label each key with a role when you create it, browse your keys and their roles, and copy or share a public key through the native share sheet. Private keys stay encrypted in a local vault on the device.

Right now everything is stored locally on the device. The sync layer is already separated out so we can plug in our own remote vault backend and session sync later without rewriting the app or storage format.

## Layout

- `pkg/vault`: Core domain types, OpenSSH Ed25519 key encoding, SHA256 fingerprints, encrypted vault format, and the pluggable crypto boundary.
- `pkg/vault/store`: Local atomic file storage and an in-memory store for tests.
- `pkg/vault/sync`: Session-based sync protocol and a local-only transport layer for now.
- `pkg/vault/platform`: Mobile platform interfaces for clipboard, native share sheet, and keychain storage.
- `pkg/vault/ui`: Shared mobile UI built on Blood's GPU UI toolkit.
- `apps/ssh-vault-ios`: iOS static library entry point for UIKit and Metal.
- `apps/ssh-vault-android`: Android shared library entry point for BloodView and Vulkan.
- `apps/ssh-vault-cli`: Command-line tool for creating and inspecting local vaults on desktop.
- `platform/ios` and `platform/android`: Thin native shells that host the Blood view and handle the OS share sheet, clipboard, and secure storage.

## Security note

Blood is pre-alpha and its standard library cryptography has not been independently audited. All crypto operations in this repo sit behind the `vault.Crypto` service interface so development builds can use `std.crypto` while production mobile builds can swap in audited native implementations backed by the iOS Secure Enclave and Android Keystore.

## Development

Requires Blood `0.0.23` and Clang 16 or newer.

```sh
blood pkg lock
blood check
blood lint
blood test
```

To run the local CLI against a test vault:

```sh
blood run ssh-vault-cli -- init --vault ./demo.vault --passphrase "change-me"
blood run ssh-vault-cli -- generate --vault ./demo.vault --passphrase "change-me" --label "laptop" --role work
blood run ssh-vault-cli -- list --vault ./demo.vault --passphrase "change-me"
```
