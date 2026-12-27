package dev.sshvault

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Live AndroidX instrumentation tests exercising [MainActivity], `org.bloodlang.ui.BloodView`,
 * `org.bloodlang.ui.BloodEditor`, `org.bloodlang.ui.BloodAccessibility`, and [VaultPlatformBridge].
 *
 * Accessibility selector mapping from `BloodAccessibility.java`:
 * - Role 8 (`TextField` -> `android.widget.EditText`): populates `text` (hint when empty, live text
 *   otherwise) and `hintText`; `contentDescription` is unset.
 * - Roles 6/7 (`Label` -> `android.widget.TextView`, `Button` -> `android.widget.Button`) with empty
 *   value: populate `contentDescription` (derived from descendant text for clickable containers);
 *   `text` is unset.
 */
@RunWith(AndroidJUnit4::class)
class VaultInputAndLifecycleTest {

    private lateinit var device: UiDevice
    private lateinit var targetContext: Context

    private data class EditorSnapshot(
        val found: Boolean,
        val visible: Boolean,
        val focused: Boolean,
        val text: String,
        val selectionStart: Int,
        val selectionEnd: Int,
    )

    @Before
    fun setUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        targetContext = instrumentation.targetContext
        deletePersistedVaultState()
        // Initialize UiDevice before launching MainActivity so AccessibilityManager is already
        // enabled when BloodView.onAttachedToWindow() attaches BloodAccessibility.
        device = UiDevice.getInstance(instrumentation)
        if (!device.isScreenOn) {
            device.wakeUp()
        }
    }

    @After
    fun tearDown() {
        deletePersistedVaultState()
    }

    @Test
    fun testBloodViewMountsWithActiveSessionAndAccessibilityTree() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForBloodReady(scenario)

            val newVaultTitle = waitForNode(device, By.desc("New Vault"))
            val passField = waitForNode(device, editTextWithText("Choose passphrase"))
            val createVaultBtn = waitForNode(device, buttonWithDesc("Create Vault"))

            assertNotNull("Expected 'New Vault' heading in BloodAccessibility tree", newVaultTitle)
            assertNotNull("Expected 'Choose passphrase' EditText in BloodAccessibility tree", passField)
            assertNotNull("Expected 'Create Vault' button in BloodAccessibility tree", createVaultBtn)

            val editorSnap = snapshotBloodEditor(scenario)
            assertTrue("Expected BloodEditor child inside R.id.blood_surface", editorSnap.found)
            assertFalse("BloodEditor should stay hidden before focusing a field", editorSnap.visible)
        }
    }

    @Test
    fun testPassphraseFieldTypingRepeatedCharsBackspaceToEmptyAndCreateVault() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForBloodReady(scenario)
            waitForNode(device, By.desc("New Vault"))

            val passField = waitForNode(device, editTextWithText("Choose passphrase"))
            passField.click()
            waitForEditorFocused(scenario, expectedText = "")

            // Repeated characters must never duplicate across BloodEditor <-> Blood render frames.
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_A, expectedText = "a")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_A, expectedText = "aa")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_B, expectedText = "aab")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_C, expectedText = "aabc")

            // Backspace must delete cleanly all the way down to empty.
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "aab")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "aa")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "a")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "")

            // Extra Backspace on an empty field must be a safe no-op with zero crashes.
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "")

            // Type passphrase and create the encrypted vault.
            typeTextViaKeys(scenario, "emu-pass-1", initialText = "")
            settleForBloodWorkerSync(scenario, expectedText = "emu-pass-1")

            hideSoftKeyboard(scenario)
            waitForNode(device, buttonWithDesc("Create Vault")).click()

            // Argon2id mobile_default() (64 MiB x 3 iters) may take several seconds under emulator translation.
            waitForNode(device, By.desc("Keys"), timeoutMs = CRYPTO_TIMEOUT_MS)
            waitForNode(device, buttonWithDesc("New Key"), timeoutMs = CRYPTO_TIMEOUT_MS)

            val vaultFile = File(targetContext.filesDir, VAULT_FILENAME)
            waitUntil(timeoutMs = 5_000L, failureMessage = "keys.sshvault was not written after vault creation") {
                vaultFile.exists() && vaultFile.length() >= 4L
            }

            val bytes = vaultFile.readBytes()
            assertTrue("Encrypted vault file should be non-trivial in size", bytes.size >= 32)
            assertArrayEquals(
                "Vault file must start with SSHV magic header",
                "SSHV".toByteArray(Charsets.US_ASCII),
                bytes.copyOfRange(0, 4),
            )
            assertFalse(
                "Encrypted vault file must never contain plaintext passphrase",
                bytes.containsSubarray("emu-pass-1".toByteArray(Charsets.UTF_8)),
            )
        }
    }

    @Test
    fun testGenerateKeyEditBackspaceCopyAndDelete() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForBloodReady(scenario)
            createFreshVault(scenario, passphrase = "emu-pass-1")

            // Open Generate Key sheet via floating "+ New Key" FAB.
            waitForNode(device, buttonWithDesc("New Key")).click()
            val keyNameField = waitForNode(device, editTextWithText("Key name"))

            // Tap Key name, type "prod", backspace once ("pro"), then type "-box" -> "pro-box".
            keyNameField.click()
            waitForEditorFocused(scenario, expectedText = "")
            typeTextViaKeys(scenario, "prod", initialText = "")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "pro")
            typeTextViaKeys(scenario, "-box", initialText = "pro")
            settleForBloodWorkerSync(scenario, expectedText = "pro-box")

            val finalNameSnap = snapshotBloodEditor(scenario)
            assertEquals("pro-box", finalNameSnap.text)

            hideSoftKeyboard(scenario)

            // Select Production role tile and submit Generate.
            waitForNode(device, buttonWithDesc("Production")).click()
            SystemClock.sleep(150L)
            waitForNode(device, buttonWithDesc("Generate")).click()

            // Wait for key generation + encrypted re-seal (Argon2id) and return to Keys screen.
            waitForNode(device, By.desc("Keys"), timeoutMs = CRYPTO_TIMEOUT_MS)
            val createdKeyLabel = waitForNode(device, By.desc("pro-box"), timeoutMs = CRYPTO_TIMEOUT_MS)

            // Open Detail view by tapping the generated key row.
            createdKeyLabel.click()
            waitForNode(device, By.desc("FINGERPRINT"))
            waitForNode(device, By.desc("OPENSSH PUBLIC KEY"))

            // Prime clipboard with a sentinel, tap Copy, and verify an OpenSSH Ed25519 key is copied.
            setClipboardText(scenario, "sentinel-before-copy")
            waitForNode(device, buttonWithDesc("Copy")).click()

            var copiedClip = ""
            waitUntil(timeoutMs = 5_000L, failureMessage = "Clipboard did not receive OpenSSH Ed25519 public key") {
                copiedClip = readClipboardText(scenario)
                copiedClip.startsWith("ssh-ed25519 ")
            }
            assertTrue(
                "Expected clipboard text to start with 'ssh-ed25519 ', got: $copiedClip",
                copiedClip.startsWith("ssh-ed25519 "),
            )

            // Scroll to the isolated Danger button if needed and open the Delete Key modal.
            val deleteBtn = findOrScrollDownTo(scenario, buttonWithDesc("Delete Key"))
            deleteBtn.click()

            // Verify Delete Key confirmation modal renders Cancel, title, and Delete Key confirm CTA.
            waitForNode(device, By.desc("Delete pro-box?"))
            val cancelModalBtn = waitForNode(device, buttonWithDesc("Cancel"))
            val confirmDeleteBtn = waitForNode(device, buttonWithDesc("Delete Key"))
            assertNotNull("Expected Cancel button in delete confirmation modal", cancelModalBtn)
            SystemClock.sleep(150L)
            confirmDeleteBtn.click()

            // Deleting re-seals the vault envelope with Argon2id, then returns to the empty Keys screen.
            waitForNode(device, By.desc("Keys"), timeoutMs = CRYPTO_TIMEOUT_MS)
            waitForNode(device, By.desc("No SSH keys"), timeoutMs = CRYPTO_TIMEOUT_MS)
            assertNull(
                "Deleted key 'pro-box' must no longer appear in Keys list",
                device.findObject(By.desc("pro-box")),
            )
        }
    }

    @Test
    fun testDestructiveResetRequiresResetWordAndWipesVaultFile() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForBloodReady(scenario)
            createFreshVault(scenario, passphrase = "emu-pass-1")

            val vaultFile = File(targetContext.filesDir, VAULT_FILENAME)
            waitUntil(timeoutMs = 5_000L, failureMessage = "Expected keys.sshvault to exist after vault creation") {
                vaultFile.exists()
            }

            // Open Settings via top-right circular Settings button.
            openSettingsFromKeysScreen(scenario)
            waitForNode(device, By.desc("Settings"))

            // Tap Reset Vault row (derived a11y label includes subtitle) to open the destructive modal.
            val resetVaultRow = findOrScrollDownTo(
                scenario,
                By.clazz(CLASS_BUTTON).descContains("Reset Vault"),
            )
            resetVaultRow.click()

            // Wait for Reset Vault? confirmation modal and tap the RESET confirmation field.
            waitForNode(device, By.desc("Reset Vault?"))
            val confirmField = waitForNode(device, editTextWithText("RESET"))
            SystemClock.sleep(150L)
            confirmField.click()
            waitForEditorFocused(scenario, expectedText = "")

            // Type wrong confirmation word "NO" and tap Erase Vault: modal must stay open and file survive.
            typeTextViaKeys(scenario, "NO", initialText = "")
            settleForBloodWorkerSync(scenario, expectedText = "NO")
            hideSoftKeyboard(scenario)
            waitForNode(device, buttonWithDesc("Erase Vault")).click()

            SystemClock.sleep(400L)
            assertNotNull(
                "Reset Vault? modal must stay open when confirmation word is not RESET",
                device.findObject(By.desc("Reset Vault?")),
            )
            assertTrue(
                "keys.sshvault must still exist after rejected reset attempt",
                vaultFile.exists(),
            )

            // Refocus the confirmation field if tapping Erase Vault blurred BloodEditor, then edit:
            // "NO" -> "" -> "RESX" -> "RES" -> "RESET".
            ensureModalEditTextFocusedAtEnd(scenario, expectedText = "NO")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "N")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "")

            typeTextViaKeys(scenario, "RESX", initialText = "")
            sendKeyAndAssertEditorText(scenario, KeyEvent.KEYCODE_DEL, expectedText = "RES")
            typeTextViaKeys(scenario, "ET", initialText = "RES")
            settleForBloodWorkerSync(scenario, expectedText = "RESET")

            assertEquals("RESET", snapshotBloodEditor(scenario).text)

            hideSoftKeyboard(scenario)
            waitForNode(device, buttonWithDesc("Erase Vault")).click()

            // Vault must return to the fresh New Vault gate and securely delete keys.sshvault.
            waitForNode(device, By.desc("New Vault"), timeoutMs = 15_000L)
            waitForNode(device, editTextWithText("Choose passphrase"), timeoutMs = 15_000L)
            waitUntil(timeoutMs = 5_000L, failureMessage = "keys.sshvault was not deleted after confirmed vault reset") {
                !vaultFile.exists()
            }
            assertFalse("keys.sshvault must not exist after confirmed vault reset", vaultFile.exists())
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun deletePersistedVaultState() {
        val dir = targetContext.filesDir
        for (name in listOf(VAULT_FILENAME, "$VAULT_FILENAME.tmp", SNAPSHOT_FILENAME)) {
            val file = File(dir, name)
            if (file.exists()) {
                file.delete()
            }
        }
    }

    private fun waitForBloodReady(
        scenario: ActivityScenario<MainActivity>,
        timeoutMs: Long = 15_000L,
    ) {
        assertTrue(
            "VaultNative must be loaded with libssh_vault_android.so and libvault_jni.so",
            VaultNative.isAvailable,
        )
        var mounted = false
        var handle = 0L
        waitUntil(
            timeoutMs = timeoutMs,
            failureMessage = "BloodView did not mount with an active native session within ${timeoutMs}ms",
        ) {
            scenario.onActivity { activity ->
                mounted = activity.isBloodViewMountedForTest()
                handle = activity.activeSessionHandleForTest()
            }
            mounted && handle != 0L
        }
        assertTrue("BloodView must be mounted (not placeholder)", mounted)
        assertTrue("BloodView session handle must be non-zero", handle != 0L)
    }

    private fun findBloodEditor(activity: MainActivity): EditText? {
        val surface = activity.findViewById<ViewGroup>(R.id.blood_surface) ?: return null
        return findBloodEditorIn(surface)
    }

    private fun findBloodEditorIn(group: ViewGroup): EditText? {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is EditText && child.javaClass.name == BLOOD_EDITOR_CLASS) {
                return child
            }
            if (child is ViewGroup) {
                findBloodEditorIn(child)?.let { return it }
            }
        }
        return null
    }

    private fun snapshotBloodEditor(scenario: ActivityScenario<MainActivity>): EditorSnapshot {
        var result = EditorSnapshot(
            found = false,
            visible = false,
            focused = false,
            text = "",
            selectionStart = -1,
            selectionEnd = -1,
        )
        scenario.onActivity { activity ->
            val editor = findBloodEditor(activity) ?: return@onActivity
            result = EditorSnapshot(
                found = true,
                visible = editor.visibility == View.VISIBLE,
                focused = editor.hasFocus(),
                text = editor.text?.toString().orEmpty(),
                selectionStart = editor.selectionStart,
                selectionEnd = editor.selectionEnd,
            )
        }
        return result
    }

    private fun waitForNode(
        device: UiDevice,
        selector: BySelector,
        timeoutMs: Long = 10_000L,
    ): UiObject2 {
        val obj = device.wait(Until.findObject(selector), timeoutMs)
        assertNotNull("Timed out after ${timeoutMs}ms waiting for node matching $selector", obj)
        return obj!!
    }

    private fun waitForEditorFocused(
        scenario: ActivityScenario<MainActivity>,
        expectedText: String? = null,
        timeoutMs: Long = 5_000L,
    ): EditorSnapshot {
        var snap = snapshotBloodEditor(scenario)
        waitUntil(
            timeoutMs = timeoutMs,
            failureMessage = "BloodEditor did not become visible & focused (last state: $snap)",
        ) {
            snap = snapshotBloodEditor(scenario)
            snap.found && snap.visible && snap.focused && (expectedText == null || snap.text == expectedText)
        }
        assertTrue("BloodEditor must be VISIBLE", snap.visible)
        assertTrue("BloodEditor must hold focus", snap.focused)
        if (expectedText != null) {
            assertEquals(expectedText, snap.text)
        }
        return snap
    }

    private fun ensureModalEditTextFocusedAtEnd(
        scenario: ActivityScenario<MainActivity>,
        expectedText: String,
    ) {
        var snap = snapshotBloodEditor(scenario)
        if (!snap.visible || !snap.focused) {
            waitForNode(device, By.clazz(CLASS_EDIT_TEXT)).click()
            snap = waitForEditorFocused(scenario, expectedText = expectedText)
        } else {
            assertEquals(expectedText, snap.text)
        }
        if (snap.selectionStart != expectedText.length || snap.selectionEnd != expectedText.length) {
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_MOVE_END)
            waitUntil(timeoutMs = 2_000L, failureMessage = "Failed moving caret to end of '$expectedText'") {
                val cur = snapshotBloodEditor(scenario)
                cur.selectionStart == expectedText.length && cur.selectionEnd == expectedText.length
            }
        }
    }

    private fun sendKeyAndAssertEditorText(
        scenario: ActivityScenario<MainActivity>,
        keyCode: Int,
        expectedText: String,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.sendKeyDownUpSync(keyCode)
        instrumentation.waitForIdleSync()

        var snap = snapshotBloodEditor(scenario)
        waitUntil(
            timeoutMs = 2_500L,
            failureMessage = "Expected BloodEditor text '$expectedText' after keyCode=$keyCode, got '${snap.text}'",
        ) {
            snap = snapshotBloodEditor(scenario)
            snap.text == expectedText
        }
        // Allow at least 2 BloodView frames to round-trip EV_EDIT -> render -> BloodEditor.sync so
        // any frame-echo duplication bug would be caught immediately.
        SystemClock.sleep(100L)
        snap = snapshotBloodEditor(scenario)
        assertTrue("BloodEditor must stay visible during typing", snap.visible)
        assertTrue("BloodEditor must stay focused during typing", snap.focused)
        assertEquals(
            "BloodEditor text drifted after frame sync (keyCode=$keyCode)",
            expectedText,
            snap.text,
        )
        assertEquals(expectedText.length, snap.selectionStart)
        assertEquals(expectedText.length, snap.selectionEnd)
    }

    private fun typeTextViaKeys(
        scenario: ActivityScenario<MainActivity>,
        text: String,
        initialText: String,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val keyMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val expected = StringBuilder(initialText)

        for (ch in text) {
            expected.append(ch)
            val target = expected.toString()
            when {
                ch in 'a'..'z' -> {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_A + (ch - 'a'))
                }
                ch in 'A'..'Z' -> {
                    val code = KeyEvent.KEYCODE_A + (ch - 'A')
                    val downTime = SystemClock.uptimeMillis()
                    instrumentation.sendKeySync(
                        KeyEvent(
                            downTime,
                            downTime,
                            KeyEvent.ACTION_DOWN,
                            code,
                            0,
                            KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON,
                        ),
                    )
                    val upTime = SystemClock.uptimeMillis()
                    instrumentation.sendKeySync(
                        KeyEvent(
                            downTime,
                            upTime,
                            KeyEvent.ACTION_UP,
                            code,
                            0,
                            KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON,
                        ),
                    )
                }
                ch in '0'..'9' -> {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_0 + (ch - '0'))
                }
                ch == '-' -> {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MINUS)
                }
                else -> {
                    val events = keyMap.getEvents(charArrayOf(ch))
                        ?: throw AssertionError("No VIRTUAL_KEYBOARD key events for '$ch'")
                    for (ev in events) {
                        val now = SystemClock.uptimeMillis()
                        instrumentation.sendKeySync(
                            KeyEvent(
                                now,
                                now,
                                ev.action,
                                ev.keyCode,
                                0,
                                ev.metaState,
                                ev.deviceId,
                                ev.scanCode,
                                ev.flags,
                                ev.source,
                            ),
                        )
                    }
                }
            }
            instrumentation.waitForIdleSync()
            var snap = snapshotBloodEditor(scenario)
            waitUntilLazy(
                timeoutMs = 2_500L,
                failureMessage = {
                    val cur = snapshotBloodEditor(scenario)
                    "Expected BloodEditor text '$target' while typing '$text', last=$cur, modalOpen=${device.findObject(By.desc("Reset Vault?")) != null}"
                },
            ) {
                snap = snapshotBloodEditor(scenario)
                snap.text == target
            }
        }
    }

    private fun settleForBloodWorkerSync(
        scenario: ActivityScenario<MainActivity>,
        expectedText: String,
    ) {
        // BloodEditor.afterTyping holds taps for ViewConfiguration.getTapTimeout() (~100ms), and
        // EV_EDIT crosses main -> BloodView worker thread; waiting 200ms guarantees Blood's Model
        // holds the exact final value before submitting.
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        SystemClock.sleep(200L)
        val snap = snapshotBloodEditor(scenario)
        assertEquals(
            "BloodEditor text changed unexpectedly during worker sync",
            expectedText,
            snap.text,
        )
    }

    private fun hideSoftKeyboard(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            val imm = activity.getSystemService(InputMethodManager::class.java) ?: return@onActivity
            val token = findBloodEditor(activity)?.windowToken ?: activity.window.decorView.windowToken
            imm.hideSoftInputFromWindow(token, 0)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val deadline = SystemClock.uptimeMillis() + 1_500L
            while (SystemClock.uptimeMillis() < deadline) {
                var imeBottom = 0
                scenario.onActivity { activity ->
                    val insets = activity.window.decorView.rootWindowInsets
                    imeBottom = insets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0
                }
                if (imeBottom == 0) break
                SystemClock.sleep(50L)
            }
        }
        // Let BloodView finish the post-IME EV_EDGES frame and publish settled accessibility bounds.
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        SystemClock.sleep(500L)
    }

    private fun createFreshVault(
        scenario: ActivityScenario<MainActivity>,
        passphrase: String,
    ) {
        waitForNode(device, By.desc("New Vault"))
        waitForNode(device, editTextWithText("Choose passphrase")).click()
        waitForEditorFocused(scenario, expectedText = "")
        typeTextViaKeys(scenario, passphrase, initialText = "")
        settleForBloodWorkerSync(scenario, expectedText = passphrase)
        hideSoftKeyboard(scenario)
        waitForNode(device, buttonWithDesc("Create Vault")).click()
        waitForNode(device, By.desc("Keys"), timeoutMs = CRYPTO_TIMEOUT_MS)
        waitForNode(device, buttonWithDesc("New Key"), timeoutMs = CRYPTO_TIMEOUT_MS)
    }

    private fun openSettingsFromKeysScreen(scenario: ActivityScenario<MainActivity>) {
        // Prefer an explicit accessibility node if exposed; otherwise tap the exact top-right
        // 44dp circular Settings button (`theme_btn` in `keys_top_bar` has right pad 20dp + inset).
        device.findObject(By.desc("Settings"))?.let {
            it.click()
            return
        }
        val keysTitle = waitForNode(device, By.desc("Keys"))
        var tapX = 0
        var tapY = keysTitle.visibleBounds.centerY()
        scenario.onActivity { activity ->
            val surface = activity.findViewById<View>(R.id.blood_surface)
                ?: throw AssertionError("R.id.blood_surface not found")
            val loc = IntArray(2)
            surface.getLocationOnScreen(loc)
            val density = activity.resources.displayMetrics.density
            val rightInsetPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val insets = surface.rootWindowInsets
                insets?.getInsets(
                    WindowInsets.Type.statusBars() or
                        WindowInsets.Type.navigationBars() or
                        WindowInsets.Type.displayCutout(),
                )?.right ?: 0
            } else {
                0
            }
            // Right edge of `theme_btn` is inset by (rightInset + 20dp); its width is 44dp -> center at -42dp.
            tapX = (loc[0] + surface.width - rightInsetPx - 42f * density).toInt()
            if (tapY <= 0) {
                val topInsetPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val insets = surface.rootWindowInsets
                    insets?.getInsets(
                        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
                    )?.top ?: 0
                } else {
                    0
                }
                tapY = (loc[1] + topInsetPx + 36f * density).toInt()
            }
        }
        assertTrue("Expected valid Settings button coordinates ($tapX, $tapY)", tapX > 0 && tapY > 0)
        device.click(tapX, tapY)
    }

    private fun findOrScrollDownTo(
        scenario: ActivityScenario<MainActivity>,
        selector: BySelector,
        maxSwipes: Int = 5,
    ): UiObject2 {
        var minClickableHeightPx = 48
        scenario.onActivity { activity ->
            minClickableHeightPx = (24f * activity.resources.displayMetrics.density).toInt()
        }
        for (attempt in 0..maxSwipes) {
            val found = device.findObject(selector)
            if (found != null && found.visibleBounds.height() >= minClickableHeightPx) {
                return found
            }
            if (attempt < maxSwipes) {
                val cx = device.displayWidth / 2
                val startY = (device.displayHeight * 0.72f).toInt()
                val endY = (device.displayHeight * 0.28f).toInt()
                device.swipe(cx, startY, cx, endY, 16)
                SystemClock.sleep(350L)
            }
        }
        return waitForNode(device, selector, timeoutMs = 4_000L)
    }

    private fun setClipboardText(scenario: ActivityScenario<MainActivity>, text: String) {
        scenario.onActivity { activity ->
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("test-sentinel", text))
        }
    }

    private fun readClipboardText(scenario: ActivityScenario<MainActivity>): String {
        var text = ""
        scenario.onActivity { activity ->
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                text = clip.getItemAt(0).coerceToText(activity)?.toString().orEmpty()
            }
        }
        return text
    }

    private fun editTextWithText(text: String): BySelector =
        By.clazz(CLASS_EDIT_TEXT).text(text)

    private fun buttonWithDesc(desc: String): BySelector =
        By.clazz(CLASS_BUTTON).desc(desc)

    private fun waitUntil(
        timeoutMs: Long,
        pollIntervalMs: Long = 50L,
        failureMessage: String,
        condition: () -> Boolean,
    ) {
        waitUntilLazy(timeoutMs, pollIntervalMs, { failureMessage }, condition)
    }

    private fun waitUntilLazy(
        timeoutMs: Long,
        pollIntervalMs: Long = 50L,
        failureMessage: () -> String,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(pollIntervalMs)
        }
        if (condition()) return
        throw AssertionError(failureMessage())
    }

    private fun ByteArray.containsSubarray(needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (needle.size > size) return false
        outer@ for (i in 0..(size - needle.size)) {
            for (j in needle.indices) {
                if (this[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    companion object {
        private const val VAULT_FILENAME = "keys.sshvault"
        private const val SNAPSHOT_FILENAME = "ui-snapshot.json"
        private const val BLOOD_EDITOR_CLASS = "org.bloodlang.ui.BloodEditor"
        private const val CLASS_BUTTON = "android.widget.Button"
        private const val CLASS_EDIT_TEXT = "android.widget.EditText"
        private const val CRYPTO_TIMEOUT_MS = 25_000L
    }
}
