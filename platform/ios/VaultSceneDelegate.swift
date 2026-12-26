import UIKit

/// Thin UIKit scene delegate mounting Blood's `BloodViewController` inside the app window.
final class VaultSceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?

    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        try? FileManager.default.createDirectory(at: appSupport, withIntermediateDirectories: true)
        let snapshotURL = appSupport.appendingPathComponent("ui-snapshot.json")

        let root = BloodViewController(snapshotURL: snapshotURL)
        let win = UIWindow(windowScene: windowScene)
        win.rootViewController = root
        win.makeKeyAndVisible()
        self.window = win
    }
}
