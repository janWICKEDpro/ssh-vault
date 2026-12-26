import Foundation
import LocalAuthentication
import UIKit

/// Native iOS platform bridge fulfilling `vault.platform.Action` JSON messages drained from the
/// Blood static library (`blood_vault_poll_action`).
@MainActor
final class VaultPlatformBridge {
    private let vaultFileURL: URL
    private weak var presenter: UIViewController?

    init(presenter: UIViewController, vaultFileURL: URL) {
        self.presenter = presenter
        self.vaultFileURL = vaultFileURL
    }

    func loadStoredVault(into handle: UInt64) {
        guard let data = try? Data(contentsOf: vaultFileURL), !data.isEmpty else { return }
        data.withUnsafeBytes { raw in
            guard let ptr = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            _ = blood_vault_load_envelope(handle, ptr, data.count)
        }
    }

    func drainActions(from handle: UInt64) {
        var buffer = [UInt8](repeating: 0, count: 4096)
        while true {
            var needed = buffer.withUnsafeMutableBufferPointer { buf in
                blood_vault_poll_action(handle, buf.baseAddress, buf.count)
            }
            if needed == 0 { break }
            if needed > UInt64(buffer.count) {
                buffer = [UInt8](repeating: 0, count: Int(needed))
                needed = buffer.withUnsafeMutableBufferPointer { buf in
                    blood_vault_poll_action(handle, buf.baseAddress, buf.count)
                }
            }
            let payload = Data(buffer.prefix(Int(needed)))
            handleActionJSON(payload)
        }
    }

    private func handleActionJSON(_ data: Data) {
        guard
            let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return }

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
            let sheet = UIActivityViewController(activityItems: [pubLine], applicationActivities: nil)
            sheet.setValue(subject, forKey: "subject")
            presenter?.present(sheet, animated: true)
            return
        }

        if let save = obj["SaveVaultEnvelope"] as? [String: Any],
           let b64 = save["envelope_b64"] as? String,
           let raw = Data(base64Encoded: b64) {
            try? raw.write(to: vaultFileURL, options: [.atomic, .completeFileProtection])
            return
        }

        if let bio = obj["RequestBiometricUnlock"] as? [String: Any],
           let reason = bio["reason"] as? String {
            let context = LAContext()
            var error: NSError?
            if context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &error) {
                context.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, localizedReason: reason) { _, _ in
                    // Keychain-wrapped master key retrieval hooks in here for production builds.
                }
            }
            return
        }

        if obj["HapticSuccess"] != nil {
            let generator = UINotificationFeedbackGenerator()
            generator.notificationOccurred(.success)
        }
    }
}
