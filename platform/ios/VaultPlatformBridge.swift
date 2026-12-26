import Foundation
import LocalAuthentication
import UIKit

/// Native iOS platform bridge fulfilling `vault.platform.Action` JSON messages drained from the
/// Blood static library (`blood_vault_poll_action`) and persisting the encrypted `SSHV` vault
/// under iOS Data Protection (`.completeFileProtection`).
@MainActor
final class VaultPlatformBridge: NSObject, VaultActionDelegate {
    private let vaultFileURL: URL
    private weak var presenter: UIViewController?
    private let hapticGenerator = UINotificationFeedbackGenerator()

    init(presenter: UIViewController, vaultFileURL: URL? = nil) {
        self.presenter = presenter
        self.vaultFileURL = vaultFileURL ?? Self.defaultVaultFileURL()
        super.init()
    }

    /// Resolves `Application Support/keys.sshvault` and ensures the directory exists with
    /// `.complete` file protection.
    static func defaultVaultFileURL() -> URL {
        let fm = FileManager.default
        let appSupport = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        try? fm.createDirectory(
            at: appSupport,
            withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.complete]
        )
        return appSupport.appendingPathComponent("keys.sshvault")
    }

    // MARK: - VaultActionDelegate

    @objc(vaultDidOpenHandle:)
    func vaultDidOpenHandle(_ handle: UInt64) {
        loadStoredVault(into: handle)
    }

    @objc(vaultShouldDrainActionsForHandle:)
    func vaultShouldDrainActions(forHandle handle: UInt64) {
        drainActions(from: handle)
    }

    // MARK: - Vault Persistence & Action Pump

    func loadStoredVault(into handle: UInt64) {
        guard handle != 0 else { return }
        let fm = FileManager.default
        guard fm.fileExists(atPath: vaultFileURL.path) else { return }
        // Ensure stored vault file remains under complete file protection.
        try? fm.setAttributes(
            [.protectionKey: FileProtectionType.complete],
            ofItemAtPath: vaultFileURL.path
        )
        guard let data = try? Data(contentsOf: vaultFileURL), !data.isEmpty else { return }
        data.withUnsafeBytes { raw in
            guard let ptr = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            _ = blood_vault_load_envelope(handle, ptr, data.count)
        }
    }

    func drainActions(from handle: UInt64, maxBatch: Int = 64) {
        guard handle != 0 else { return }
        let maxPayloadBytes: UInt64 = 16 * 1024 * 1024
        var buffer = [UInt8](repeating: 0, count: 4096)
        var processed = 0
        while processed < maxBatch {
            var needed = buffer.withUnsafeMutableBufferPointer { buf in
                blood_vault_poll_action(handle, buf.baseAddress, buf.count)
            }
            if needed == 0 || needed > maxPayloadBytes { break }
            if needed > UInt64(buffer.count) {
                buffer = [UInt8](repeating: 0, count: Int(needed))
                needed = buffer.withUnsafeMutableBufferPointer { buf in
                    blood_vault_poll_action(handle, buf.baseAddress, buf.count)
                }
                if needed == 0 || needed > UInt64(buffer.count) { break }
            }
            let payload = Data(buffer.prefix(Int(needed)))
            handleActionJSON(payload)
            processed += 1
        }
    }

    // MARK: - Action Dispatch

    private func handleActionJSON(_ data: Data) {
        guard let rawJSON = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]) else {
            return
        }

        // Blood `@derive(std.Json)` encodes unit enum variants (`Action.HapticSuccess`,
        // `Action.DeleteVaultEnvelope`) as bare JSON strings.
        if let unitVariant = rawJSON as? String {
            switch unitVariant {
            case "HapticSuccess":
                triggerSuccessHaptic()
            case "DeleteVaultEnvelope":
                deleteVaultEnvelope()
            default:
                break
            }
            return
        }

        guard let obj = rawJSON as? [String: Any] else { return }

        if let copy = obj["CopyPublicKey"] as? [String: Any],
           let pubLine = copy["public_key_line"] as? String {
            UIPasteboard.general.string = pubLine
            return
        }

        if let share = obj["SharePublicKey"] as? [String: Any],
           let pubLine = share["public_key_line"] as? String {
            let label = (share["label"] as? String) ?? "SSH Public Key"
            let role = (share["role_label"] as? String) ?? ""
            let subject = role.isEmpty ? label : "\(label) (\(role))"
            presentShareSheet(publicKeyLine: pubLine, subject: subject)
            return
        }

        if let save = obj["SaveVaultEnvelope"] as? [String: Any],
           let b64 = save["envelope_b64"] as? String,
           let raw = Data(base64Encoded: b64) {
            saveVaultEnvelope(raw)
            return
        }

        if let bio = obj["RequestBiometricUnlock"] as? [String: Any],
           let reason = bio["reason"] as? String {
            requestBiometricUnlock(reason: reason)
            return
        }

        if obj["DeleteVaultEnvelope"] != nil {
            deleteVaultEnvelope()
            return
        }

        if obj["HapticSuccess"] != nil {
            triggerSuccessHaptic()
        }
    }

    private func presentShareSheet(publicKeyLine: String, subject: String) {
        guard let presenter, presenter.presentedViewController == nil else { return }
        let sheet = UIActivityViewController(activityItems: [publicKeyLine], applicationActivities: nil)
        sheet.setValue(subject, forKey: "subject")
        if let popover = sheet.popoverPresentationController {
            popover.sourceView = presenter.view
            popover.sourceRect = CGRect(
                x: presenter.view.bounds.midX,
                y: presenter.view.bounds.midY,
                width: 1,
                height: 1
            )
            popover.permittedArrowDirections = []
        }
        presenter.present(sheet, animated: true)
    }

    private func saveVaultEnvelope(_ raw: Data) {
        let dir = vaultFileURL.deletingLastPathComponent()
        do {
            try FileManager.default.createDirectory(
                at: dir,
                withIntermediateDirectories: true,
                attributes: [.protectionKey: FileProtectionType.complete]
            )
            try raw.write(to: vaultFileURL, options: [.atomic, .completeFileProtection])
        } catch {
            NSLog("SSH Vault iOS: failed to save encrypted vault: %@", error.localizedDescription)
        }
    }

    /// Chunk-overwrites in place, truncates, and removes `keys.sshvault` from Application Support
    /// after destructive vault reset, emitting a warning haptic once removal succeeds.
    private func deleteVaultEnvelope() {
        let fm = FileManager.default
        guard fm.fileExists(atPath: vaultFileURL.path) else {
            triggerWarningHaptic()
            return
        }
        do {
            let attrs = try fm.attributesOfItem(atPath: vaultFileURL.path)
            let size = (attrs[.size] as? NSNumber)?.uint64Value ?? 0
            if size > 0 {
                let handle = try FileHandle(forWritingTo: vaultFileURL)
                defer { try? handle.close() }
                let chunkSize = 64 * 1024
                let zeros = Data(repeating: 0, count: chunkSize)
                var remaining = size
                try handle.seek(toOffset: 0)
                while remaining > 0 {
                    let n = Int(min(remaining, UInt64(chunkSize)))
                    try handle.write(contentsOf: n == chunkSize ? zeros : zeros.prefix(n))
                    remaining -= UInt64(n)
                }
                try handle.synchronize()
                try handle.truncate(atOffset: 0)
            }
        } catch {
            NSLog("SSH Vault iOS: best-effort zero overwrite failed: %@", error.localizedDescription)
        }
        do {
            try fm.removeItem(at: vaultFileURL)
            triggerWarningHaptic()
        } catch {
            NSLog("SSH Vault iOS: failed to delete vault file: %@", error.localizedDescription)
        }
    }

    private func requestBiometricUnlock(reason: String) {
        let context = LAContext()
        var error: NSError?
        if context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &error) {
            context.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, localizedReason: reason) { success, _ in
                if success {
                    Task { @MainActor [weak self] in
                        self?.triggerSuccessHaptic()
                    }
                }
            }
        }
    }

    private func triggerSuccessHaptic() {
        hapticGenerator.prepare()
        hapticGenerator.notificationOccurred(.success)
    }

    private func triggerWarningHaptic() {
        hapticGenerator.prepare()
        hapticGenerator.notificationOccurred(.warning)
    }
}
