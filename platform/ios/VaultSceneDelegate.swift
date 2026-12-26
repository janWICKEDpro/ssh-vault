import UIKit

/// UIKit window scene delegate mounting `VaultViewController` (Metal + Blood `ui.ios.Surface`)
/// wired to `VaultPlatformBridge` for encrypted vault storage, Share Sheet, clipboard, biometrics,
/// and haptics.
final class VaultSceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var bridge: VaultPlatformBridge?

    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        guard let windowScene = scene as? UIWindowScene else { return }

        let fm = FileManager.default
        let appSupport = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        try? fm.createDirectory(
            at: appSupport,
            withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.complete]
        )
        let snapshotURL = appSupport.appendingPathComponent("ui-snapshot.json")
        let vaultFileURL = appSupport.appendingPathComponent("keys.sshvault")

        let root = VaultViewController(snapshotURL: snapshotURL)
        let platformBridge = VaultPlatformBridge(presenter: root, vaultFileURL: vaultFileURL)
        root.actionDelegate = platformBridge
        self.bridge = platformBridge

        let win = UIWindow(windowScene: windowScene)
        win.rootViewController = root
        win.makeKeyAndVisible()
        self.window = win
    }
}
