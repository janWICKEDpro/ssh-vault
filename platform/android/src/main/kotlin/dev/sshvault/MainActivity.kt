package dev.sshvault

import android.app.Activity
import android.os.Bundle
import android.view.View

/**
 * Thin Android Activity hosting Blood's Vulkan-backed `BloodView` and connecting it to
 * [VaultPlatformBridge] for native share sheets, clipboard writes, and encrypted local storage.
 */
class MainActivity : Activity() {
    private lateinit var bridge: VaultPlatformBridge

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        System.loadLibrary("ssh_vault_android")
        bridge = VaultPlatformBridge(this)

        // When Blood's `org.bloodlang.ui.BloodView` Java sources are bundled into the app
        // module, mount `BloodView(this)` here with a stable view ID for state snapshots.
        val root = View(this)
        setContentView(root)
    }
}
