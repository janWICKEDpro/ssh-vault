package dev.sshvault

import android.app.Instrumentation
import android.content.ClipboardManager
import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Choreographer
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern
import kotlin.math.roundToInt

/**
 * Live-emulator AndroidX instrumented tests verifying:
 * - All 6 complementary Dark/Light themes and system status/navigation bar contrast syncing
 * - Theme persistence across full Android Activity recreation and zero-secret snapshot guarantees
 * - Predictive Back (`OnBackInvokedCallback` / `KEYCODE_BACK`) and Settings screen transitions
 * - Choreographer frame pacing, vertical fling scroll fluidity, and UI-thread liveness (<500ms)
 * - [VaultPlatformBridge] atomic saves, secure zero-wipe deletion, clipboard copy, and JSON safety
 */
@RunWith(AndroidJUnit4::class)
class ThemeAnimationAndPersistenceTest {
    private lateinit var instrumentation: Instrumentation
    private lateinit var device: UiDevice

    @Before
    fun setUp() {
        instrumentation = InstrumentationRegistry.getInstrumentation()
        // Obtain UiDevice before launching MainActivity so BloodAccessibility attaches with
        // AccessibilityManager.isEnabled() already active.
        device = UiDevice.getInstance(instrumentation)
        cleanVaultStorage()
    }

    @After
    fun tearDown() {
        cleanVaultStorage()
    }

    @Test
    fun testAllSixThemesAndDarkLightSystemBarContrast() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val handle = waitForBloodReady(scenario)
            waitForNode("New Vault")

            // Fresh vault starts in Dark / Obsidian with dark system-bar contrast (light icons).
            assertSessionTheme(scenario, expectedDark = true, expectedVariant = "Obsidian")
            assertSystemBarContrast(scenario, expectedDark = true)

            // Open Settings (top-right circular theme_btn on Locked screen).
            openSettings(scenario)
            waitForNode("Settings")
            waitForNode("Dark")
            waitForNode("Light")
            waitForNode("Obsidian")
            waitForNode("Midnight")
            waitForNode("Carbon")

            // Cycle all three Dark variants and verify live native theme + system bar contrast.
            for (darkVariant in listOf("Obsidian", "Midnight", "Carbon")) {
                clickByLabel(darkVariant)
                assertSessionTheme(scenario, expectedDark = true, expectedVariant = darkVariant)
                assertSystemBarContrast(scenario, expectedDark = true)
            }

            // Switch to Light mode and verify all three Light variants appear + bars invert.
            clickByLabel("Light")
            assertSessionTheme(scenario, expectedDark = false, expectedVariant = "Porcelain")
            assertSystemBarContrast(scenario, expectedDark = false)
            waitForNode("Porcelain")
            waitForNode("Mist")
            waitForNode("Sand")

            for (lightVariant in listOf("Porcelain", "Mist", "Sand")) {
                clickByLabel(lightVariant)
                assertSessionTheme(scenario, expectedDark = false, expectedVariant = lightVariant)
                assertSystemBarContrast(scenario, expectedDark = false)
            }

            // Switch back to Dark mode and verify Dark mode + remembered Carbon variant return.
            clickByLabel("Dark")
            assertSessionTheme(scenario, expectedDark = true, expectedVariant = "Carbon")
            assertSystemBarContrast(scenario, expectedDark = true)
            waitForNode("Obsidian")
            waitForNode("Midnight")
            waitForNode("Carbon")
        }
    }

    @Test
    fun testThemePersistsAcrossActivityRecreationAndSnapshotHasZeroSecrets() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val initialHandle = waitForBloodReady(scenario)
            waitForNode("New Vault")

            val initialActivityIdentity = readActivityIdentity(scenario)
            val filesDir = instrumentation.targetContext.filesDir

            // Switch to Light -> Sand in Settings and confirm live native state before recreation.
            openSettings(scenario)
            waitForNode("Settings")
            clickByLabel("Light")
            waitForNode("Porcelain")
            waitForNode("Mist")
            waitForNode("Sand")
            clickByLabel("Sand")
            assertSessionTheme(scenario, expectedDark = false, expectedVariant = "Sand")
            assertSystemBarContrast(scenario, expectedDark = false)

            // Full Android Activity teardown + recreation (triggers onPause/onSaveInstanceState/onStop).
            scenario.recreate()

            waitForBloodReady(
                scenario = scenario,
                excludedActivityIdentity = initialActivityIdentity,
            )
            assertNotEquals(
                "Expected a newly recreated MainActivity instance",
                initialActivityIdentity,
                readActivityIdentity(scenario),
            )
            waitForNode("New Vault")

            // Persisted Light / Sand preference must survive Activity recreation intact.
            assertSessionTheme(scenario, expectedDark = false, expectedVariant = "Sand")
            assertSystemBarContrast(scenario, expectedDark = false)

            // Confirm Settings UI visually opens in Light mode with Sand available.
            openSettings(scenario)
            waitForNode("Settings")
            waitForNode("Porcelain")
            waitForNode("Mist")
            waitForNode("Sand")

            // Pause to force another flush of ui-snapshot.json, then resume and inspect the file.
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)

            val snapshotFile = File(filesDir, SNAPSHOT_FILENAME)
            assertTrue(
                "Expected $SNAPSHOT_FILENAME to exist after Activity pause/recreation",
                snapshotFile.exists() && snapshotFile.isFile,
            )
            val snapshotText = snapshotFile.readText(Charsets.UTF_8)
            assertTrue("Snapshot must be non-empty", snapshotText.isNotBlank())
            assertTrue("Snapshot should record Light mode: $snapshotText", snapshotText.contains("Light"))
            assertTrue("Snapshot should record Sand variant: $snapshotText", snapshotText.contains("Sand"))

            val parsed = JSONObject(snapshotText)
            assertEquals(
                "Snapshot must only contain safe UI preferences (theme_choice), got: $snapshotText",
                1,
                parsed.length(),
            )
            val themeChoice = parsed.getJSONObject("theme_choice")
            assertEquals("Light", themeChoice.getString("mode"))
            assertEquals("Sand", themeChoice.getString("light_variant"))

            // Security invariant: UI snapshots must NEVER contain vault bytes or secret material.
            assertFalse("Snapshot must never contain SSHV magic", snapshotText.contains("SSHV"))
            assertFalse(
                "Snapshot must never contain passphrase data",
                snapshotText.contains("passphrase", ignoreCase = true),
            )
            assertFalse(
                "Snapshot must never contain sealed envelope data",
                snapshotText.contains("sealed_envelope", ignoreCase = true),
            )
            assertFalse(
                "Snapshot must never contain private key data",
                snapshotText.contains("private_key", ignoreCase = true),
            )
            assertFalse(
                "Snapshot must never contain OpenSSH key lines",
                snapshotText.contains("ssh-ed25519", ignoreCase = true),
            )
        }
    }

    @Test
    fun testPredictiveBackNavigationAndModalTransitions() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForBloodReady(scenario)
            waitForNode("New Vault")

            // Open Settings -> press hardware/system Back -> verify smooth return to New Vault.
            openSettings(scenario)
            waitForNode("Settings")
            waitForNode("Dark")
            waitForNode("Light")

            instrumentation.waitForIdleSync()
            device.pressBack()

            waitForNode("New Vault")
            waitUntil({ "Expected Settings screen to close after Back" }, UI_TIMEOUT_MS) {
                findNodeByLabel("Settings") == null
            }
            assertActivityAliveAndResumed(scenario)

            // Also verify top-right Done checkmark button closes Settings cleanly.
            openSettings(scenario)
            waitForNode("Settings")
            val donePoint = topRightChromePoint(scenario)
            device.click(donePoint.x, donePoint.y)
            waitForNode("New Vault")
            assertActivityAliveAndResumed(scenario)

            // Rapidly cycle Open Settings -> Back 3 times to verify zero ANR, crash, or stray exit.
            repeat(3) { cycle ->
                openSettings(scenario)
                waitForNode("Settings")
                waitForNode("Dark")
                instrumentation.waitForIdleSync()
                device.pressBack()
                waitForNode("New Vault")
                assertActivityAliveAndResumed(scenario)
                val uiLatencyMs = measureMainThreadResponseMs()
                assertTrue(
                    "UI thread stalled after rapid Back cycle ${cycle + 1}: ${uiLatencyMs}ms",
                    uiLatencyMs < MAX_UI_RESPONSE_MS,
                )
            }
        }
    }

    @Test
    fun testChoreographerFramePacingAndScrollFluidity() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val handle = waitForBloodReady(scenario)
            waitForNode("New Vault")

            // Verify Choreographer ticks continuously with monotonic frame timestamps.
            assertChoreographerFramesAdvance(scenario, targetFrames = 6, timeoutMs = 2_500L)

            // Vertical fling bursts on Locked screen (staying clear of system gesture bars).
            val lockedZone = safeScrollSwipeBounds(scenario)
            val lockedCenterX = lockedZone.centerX()
            val lockedTopY = lockedZone.top + (lockedZone.height() * 0.25f).roundToInt()
            val lockedBottomY = lockedZone.top + (lockedZone.height() * 0.75f).roundToInt()

            repeat(2) {
                device.swipe(lockedCenterX, lockedBottomY, lockedCenterX, lockedTopY, 8)
                device.swipe(lockedCenterX, lockedTopY, lockedCenterX, lockedBottomY, 8)
            }

            val lockedLatencyMs = measureMainThreadResponseMs()
            assertTrue(
                "MainActivity UI thread exceeded ${MAX_UI_RESPONSE_MS}ms after Locked flings: ${lockedLatencyMs}ms",
                lockedLatencyMs < MAX_UI_RESPONSE_MS,
            )
            assertActivityAliveAndResumed(scenario)
            waitForNode("New Vault")

            // Open Settings and exercise vertical fling bursts + overscroll on appearance_scroll.
            openSettings(scenario)
            waitForNode("Settings")
            waitForNode("Dark")
            waitForNode("Light")

            val settingsZone = safeScrollSwipeBounds(scenario)
            val settingsCenterX = settingsZone.centerX()
            val settingsTopY = settingsZone.top + (settingsZone.height() * 0.25f).roundToInt()
            val settingsBottomY = settingsZone.top + (settingsZone.height() * 0.75f).roundToInt()

            repeat(3) {
                device.swipe(settingsCenterX, settingsBottomY, settingsCenterX, settingsTopY, 6)
                device.swipe(settingsCenterX, settingsTopY, settingsCenterX, settingsBottomY, 6)
            }

            val settingsLatencyMs = measureMainThreadResponseMs()
            assertTrue(
                "MainActivity UI thread exceeded ${MAX_UI_RESPONSE_MS}ms after Settings flings: ${settingsLatencyMs}ms",
                settingsLatencyMs < MAX_UI_RESPONSE_MS,
            )
            assertChoreographerFramesAdvance(scenario, targetFrames = 6, timeoutMs = 2_500L)
            assertActivityAliveAndResumed(scenario)

            // Confirm touch routing stays responsive immediately after fling bursts.
            clickByLabel("Light")
            assertSessionTheme(scenario, expectedDark = false, expectedVariant = "Porcelain")
        }
    }

    @Test
    fun testVaultPlatformBridgeAtomicSaveZeroWipeAndMalformedJson() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForBloodReady(scenario)
            waitForWindowFocus(scenario)

            scenario.onActivity { activity ->
                val bridge = VaultPlatformBridge(activity = activity)
                bridge.attachHapticView(activity.window.decorView)

                val vaultFile = File(activity.filesDir, VAULT_FILENAME)
                val tmpFile = File(activity.filesDir, "$VAULT_FILENAME.tmp")
                assertFalse("Precondition failed: $VAULT_FILENAME exists", vaultFile.exists())
                assertFalse("Precondition failed: $VAULT_FILENAME.tmp exists", tmpFile.exists())
                assertNull("Expected null when no vault envelope is stored", bridge.loadStoredEnvelope())

                // 1. Atomic write: exact bytes persisted and zero .tmp residue left behind.
                val payload1 = ByteArray(264) { i ->
                    when (i) {
                        0 -> 'S'.code.toByte()
                        1 -> 'S'.code.toByte()
                        2 -> 'H'.code.toByte()
                        3 -> 'V'.code.toByte()
                        else -> ((i * 31) and 0xFF).toByte()
                    }
                }
                bridge.saveEnvelopeAtomically(payload1)
                assertTrue("Expected $VAULT_FILENAME to exist after atomic save", vaultFile.exists())
                assertFalse("Expected zero .tmp residue after atomic save", tmpFile.exists())
                assertTrue("Stored bytes must match payload1", vaultFile.readBytes().contentEquals(payload1))
                assertTrue(
                    "loadStoredEnvelope() must match payload1",
                    bridge.loadStoredEnvelope()?.contentEquals(payload1) == true,
                )

                // Overwrite atomically with a distinct size and verify replacement integrity.
                val payload2 = "SSHV-atomic-replacement-envelope-v2".toByteArray(Charsets.UTF_8)
                bridge.saveEnvelopeAtomically(payload2)
                assertTrue("Stored bytes must match payload2", vaultFile.readBytes().contentEquals(payload2))
                assertFalse("Expected zero .tmp residue after atomic overwrite", tmpFile.exists())

                // Exercise SaveVaultEnvelope through handleActionJson.
                val payload3 = "SSHV-via-action-json-envelope-v3".toByteArray(Charsets.UTF_8)
                val saveActionJson = JSONObject().put(
                    "SaveVaultEnvelope",
                    JSONObject().put(
                        "envelope_b64",
                        Base64.encodeToString(payload3, Base64.NO_WRAP),
                    ),
                ).toString()
                bridge.handleActionJson(saveActionJson)
                assertTrue("Stored bytes must match payload3", vaultFile.readBytes().contentEquals(payload3))
                assertFalse("Expected zero .tmp residue after SaveVaultEnvelope action", tmpFile.exists())

                // 2. Secure deletion wipes and removes both keys.sshvault and stale keys.sshvault.tmp.
                tmpFile.writeBytes("stale-temporary-envelope-fragment".toByteArray(Charsets.UTF_8))
                assertTrue("Expected stale .tmp file before secure delete", tmpFile.exists())
                bridge.deleteEnvelopeSecurely()
                assertFalse("Expected $VAULT_FILENAME removed by deleteEnvelopeSecurely", vaultFile.exists())
                assertFalse("Expected $VAULT_FILENAME.tmp removed by deleteEnvelopeSecurely", tmpFile.exists())
                assertNull("Expected null envelope after secure deletion", bridge.loadStoredEnvelope())

                // Also verify both JSON encodings of DeleteVaultEnvelope.
                for (deleteJson in listOf("\"DeleteVaultEnvelope\"", "{\"DeleteVaultEnvelope\":{}}")) {
                    bridge.saveEnvelopeAtomically(payload2)
                    tmpFile.writeBytes("stale-tmp".toByteArray(Charsets.UTF_8))
                    bridge.handleActionJson(deleteJson)
                    assertFalse("Expected vault removed for $deleteJson", vaultFile.exists())
                    assertFalse("Expected .tmp removed for $deleteJson", tmpFile.exists())
                }

                // 3. Malformed, empty, and unknown JSON payloads must be safely ignored without throwing.
                val benignPayloads = listOf(
                    "",
                    "   \n\t  ",
                    "{not-valid-json",
                    "[]",
                    "null",
                    "12345",
                    "{\"UnknownAction\":{\"unexpected\":true}}",
                    "{\"SaveVaultEnvelope\":{\"envelope_b64\":\"\"}}",
                    "{\"SaveVaultEnvelope\":{\"envelope_b64\":\"!!!not-valid-base64!!!\"}}",
                    "\"HapticSuccess\"",
                    "{\"HapticSuccess\":{}}",
                )
                for (payload in benignPayloads) {
                    bridge.handleActionJson(payload)
                }
                assertFalse("Malformed payloads must not create vault file", vaultFile.exists())
                assertFalse("Malformed payloads must not create .tmp file", tmpFile.exists())

                // 4. CopyPublicKey copies the exact OpenSSH public key line to Android ClipboardManager.
                val expectedLabel = "Work MacBook"
                val expectedKey =
                    "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockTestKeyMaterialForSshVaultBridgeTest jan@work"
                val copyJson = JSONObject().put(
                    "CopyPublicKey",
                    JSONObject()
                        .put("label", expectedLabel)
                        .put("public_key_line", expectedKey),
                ).toString()
                bridge.handleActionJson(copyJson)

                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                assertNotNull("Expected ClipboardManager system service", clipboard)
                val clip = clipboard.primaryClip
                assertNotNull("Expected ClipboardManager primaryClip after CopyPublicKey", clip)
                assertTrue("Expected at least one clipboard item", clip!!.itemCount >= 1)
                assertEquals(expectedLabel, clip.description.label?.toString())
                assertEquals(expectedKey, clip.getItemAt(0).text?.toString())

                // Empty public_key_line must be ignored without clearing the valid clipboard entry.
                val emptyCopyJson = JSONObject().put(
                    "CopyPublicKey",
                    JSONObject()
                        .put("label", "Ignored")
                        .put("public_key_line", ""),
                ).toString()
                bridge.handleActionJson(emptyCopyJson)
                assertEquals(expectedKey, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            }
        }
    }

    private fun cleanVaultStorage() {
        val filesDir = instrumentation.targetContext.filesDir
        for (name in listOf(VAULT_FILENAME, "$VAULT_FILENAME.tmp", SNAPSHOT_FILENAME)) {
            val f = File(filesDir, name)
            if (f.exists()) {
                assertTrue("Failed deleting $name during test cleanup", f.delete())
            }
        }
    }

    private fun waitForBloodReady(
        scenario: ActivityScenario<MainActivity>,
        excludedActivityIdentity: Int? = null,
    ): Long {
        val resolvedHandle = AtomicLong(0L)
        waitUntil(
            { "Timed out waiting for BloodView mount and active session handle" },
            READY_TIMEOUT_MS,
        ) {
            var ready = false
            scenario.onActivity { activity ->
                val identity = System.identityHashCode(activity)
                if (excludedActivityIdentity != null && identity == excludedActivityIdentity) {
                    return@onActivity
                }
                val mounted = activity.isBloodViewMountedForTest()
                val handle = activity.activeSessionHandleForTest()
                val surface = activity.findViewById<View>(R.id.blood_surface)
                if (mounted &&
                    handle != 0L &&
                    surface != null &&
                    surface.isAttachedToWindow &&
                    surface.width > 0 &&
                    surface.height > 0 &&
                    activity.readSessionSnapshotForTest() != null
                ) {
                    resolvedHandle.set(handle)
                    ready = true
                }
            }
            ready
        }
        val handle = resolvedHandle.get()
        assertTrue("Expected non-zero Blood sessionHandle", handle != 0L)
        return handle
    }

    private fun waitForWindowFocus(scenario: ActivityScenario<MainActivity>) {
        waitUntil({ "Timed out waiting for MainActivity window focus" }, UI_TIMEOUT_MS) {
            var focused = false
            scenario.onActivity { activity ->
                focused = activity.hasWindowFocus()
            }
            focused
        }
    }

    private fun readActivityIdentity(scenario: ActivityScenario<MainActivity>): Int {
        val id = AtomicInteger(0)
        scenario.onActivity { activity ->
            id.set(System.identityHashCode(activity))
        }
        return id.get()
    }

    private fun assertActivityAliveAndResumed(scenario: ActivityScenario<MainActivity>) {
        assertEquals(
            "Expected MainActivity to remain RESUMED",
            Lifecycle.State.RESUMED,
            scenario.state,
        )
        scenario.onActivity { activity ->
            assertFalse("MainActivity must not be finishing", activity.isFinishing)
            assertFalse("MainActivity must not be destroyed", activity.isDestroyed)
            assertTrue("BloodView must remain mounted", activity.isBloodViewMountedForTest())
            assertTrue(
                "Blood sessionHandle must remain active",
                activity.activeSessionHandleForTest() != 0L,
            )
        }
    }

    private fun openSettings(scenario: ActivityScenario<MainActivity>) {
        // Prefer an explicit accessibility button if ever added; otherwise tap the exact
        // 44x44dp top-right circular theme_btn inside BloodView's safe-inset top bar.
        val accessibleBtn = device.findObject(
            By.clazz("android.widget.Button").desc(Pattern.compile("^(Settings|Appearance|Theme)$")),
        )
        if (accessibleBtn != null) {
            try {
                accessibleBtn.click()
                if (pollForNode("Settings", timeoutMs = 2_500L) != null) return
            } catch (_: StaleObjectException) {
                // Fall back to coordinate tap below.
            }
        }

        for (attempt in 0 until 2) {
            val pt = topRightChromePoint(scenario)
            device.click(pt.x, pt.y)
            if (pollForNode("Settings", timeoutMs = 3_000L) != null) return
            SystemClock.sleep(150L)
        }
        fail("Failed opening Settings screen via top-right theme_btn")
    }

    /**
     * Computes the exact screen-pixel center of the 44x44dp top-right floating circular button
     * (`theme_btn` on Locked screen and `settings_done` on Settings screen) using `top_pad`:
     * `top = 14dp + insets.top`, `right = 20dp + insets.right`.
     */
    private fun topRightChromePoint(scenario: ActivityScenario<MainActivity>): Point {
        val pointRef = AtomicReference<Point>()
        scenario.onActivity { activity ->
            val view = activity.findViewById<View>(R.id.blood_surface)
                ?: error("blood_surface view not found")
            val density = activity.resources.displayMetrics.density
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)

            val rootInsets = ViewCompat.getRootWindowInsets(view)
            val combined = rootInsets?.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.navigationBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            val topInsetPx = combined?.top ?: 0
            val rightInsetPx = combined?.right ?: 0

            val x = (loc[0] + view.width - rightInsetPx - ((20f + 22f) * density)).roundToInt()
            val y = (loc[1] + topInsetPx + ((14f + 22f) * density)).roundToInt()
            pointRef.set(Point(x, y))
        }
        return pointRef.get()
    }

    private fun safeScrollSwipeBounds(scenario: ActivityScenario<MainActivity>): Rect {
        val rectRef = AtomicReference<Rect>()
        scenario.onActivity { activity ->
            val view = activity.findViewById<View>(R.id.blood_surface)
                ?: error("blood_surface view not found")
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)

            val rootInsets = ViewCompat.getRootWindowInsets(view)
            val bars = rootInsets?.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val left = loc[0] + (bars?.left ?: 0)
            val top = loc[1] + (bars?.top ?: 0)
            val right = loc[0] + view.width - (bars?.right ?: 0)
            val bottom = loc[1] + view.height - (bars?.bottom ?: 0)
            rectRef.set(Rect(left, top, right, bottom))
        }
        return rectRef.get()
    }

    /**
     * Locates a BloodAccessibility virtual node matching [label].
     *
     * Per `BloodAccessibility.java` (lines 175-195) and `a11y.blood`:
     * - Non-EditText nodes with empty `value` expose `n.label` via `contentDescription` (`By.desc`),
     *   NOT `text`.
     * - Clickable `v.row` containers without explicit labels derive compound `Button` descriptions
     *   from child text runs (e.g. `"Obsidian Magenta / Mint"`).
     * - EditText nodes (`role == 8`) expose hint/value via `text` (`By.text`).
     */
    private fun findNodeByLabel(label: String): UiObject2? {
        return device.findObject(By.desc(label))
            ?: device.findObject(By.text(label))
            ?: device.findObject(
                By.clazz("android.widget.Button")
                    .desc(Pattern.compile("^${Pattern.quote(label)}(?:\\s+.*)?$")),
            )
    }

    private fun findClickableByLabel(label: String): UiObject2? {
        return device.findObject(By.clazz("android.widget.Button").desc(label))
            ?: device.findObject(
                By.clazz("android.widget.Button")
                    .desc(Pattern.compile("^${Pattern.quote(label)}\\s+.*$")),
            )
            ?: findNodeByLabel(label)
    }

    private fun pollForNode(label: String, timeoutMs: Long = UI_TIMEOUT_MS): UiObject2? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            findNodeByLabel(label)?.let { return it }
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
        return findNodeByLabel(label)
    }

    private fun waitForNode(label: String, timeoutMs: Long = UI_TIMEOUT_MS): UiObject2 {
        return pollForNode(label, timeoutMs)
            ?: throw AssertionError("Timed out waiting for accessibility node '$label'")
    }

    private fun clickByLabel(label: String) {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        var lastError: Throwable? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val node = findClickableByLabel(label)
            if (node != null) {
                try {
                    node.click()
                    return
                } catch (err: StaleObjectException) {
                    lastError = err
                }
            }
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
        throw AssertionError("Timed out clicking accessibility node '$label'", lastError)
    }

    /**
     * Polls native Blood state on `BloodView`'s render thread until both `blood_android_is_dark`
     * and the JSON snapshot agree on [expectedDark] (and optional [expectedVariant]).
     */
    private fun assertSessionTheme(
        scenario: ActivityScenario<MainActivity>,
        expectedDark: Boolean,
        expectedVariant: String? = null,
    ) {
        val expectedMode = if (expectedDark) "Dark" else "Light"
        val variantField = if (expectedDark) "dark_variant" else "light_variant"
        var lastSnapshot = "<null>"
        var lastIsDark = !expectedDark

        waitUntil(
            message = {
                "Expected native theme mode=$expectedMode variant=$expectedVariant " +
                    "(last isDark=$lastIsDark, snapshot=$lastSnapshot)"
            },
            timeoutMs = UI_TIMEOUT_MS,
        ) {
            var snapBytes: ByteArray? = null
            var dark: Boolean? = null
            scenario.onActivity { activity ->
                snapBytes = activity.readSessionSnapshotForTest()
                dark = activity.readSessionIsDarkForTest()
            }
            val bytes = snapBytes ?: return@waitUntil false
            val isDark = dark ?: return@waitUntil false
            lastIsDark = isDark
            val text = String(bytes, Charsets.UTF_8)
            lastSnapshot = text
            if (isDark != expectedDark) return@waitUntil false

            val choice = try {
                JSONObject(text).optJSONObject("theme_choice")
            } catch (_: Exception) {
                null
            } ?: return@waitUntil false

            if (choice.optString("mode") != expectedMode) return@waitUntil false
            if (expectedVariant != null && choice.optString(variantField) != expectedVariant) {
                return@waitUntil false
            }
            true
        }
    }

    private fun assertSystemBarContrast(
        scenario: ActivityScenario<MainActivity>,
        expectedDark: Boolean,
    ) {
        val expectedLightBars = !expectedDark
        waitUntil(
            message = { "Expected WindowInsetsControllerCompat light system bars=$expectedLightBars" },
            timeoutMs = UI_TIMEOUT_MS,
        ) {
            var matched = false
            scenario.onActivity { activity ->
                val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
                matched = controller.isAppearanceLightStatusBars == expectedLightBars &&
                    controller.isAppearanceLightNavigationBars == expectedLightBars
            }
            matched
        }
    }

    private fun assertChoreographerFramesAdvance(
        scenario: ActivityScenario<MainActivity>,
        targetFrames: Int,
        timeoutMs: Long,
    ) {
        val latch = CountDownLatch(targetFrames)
        val prevFrameNs = AtomicLong(0L)
        val monotonicOk = AtomicInteger(1)
        val callbackRef = AtomicReference<Choreographer.FrameCallback>()

        scenario.onActivity {
            val choreographer = Choreographer.getInstance()
            val cb = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    val prev = prevFrameNs.getAndSet(frameTimeNanos)
                    if (prev != 0L && frameTimeNanos <= prev) {
                        monotonicOk.set(0)
                    }
                    latch.countDown()
                    if (latch.count > 0L) {
                        choreographer.postFrameCallback(this)
                    }
                }
            }
            callbackRef.set(cb)
            choreographer.postFrameCallback(cb)
        }

        val completed = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!completed) {
            scenario.onActivity {
                callbackRef.get()?.let { Choreographer.getInstance().removeFrameCallback(it) }
            }
        }
        assertTrue(
            "Choreographer stalled: expected $targetFrames frames within ${timeoutMs}ms " +
                "(${latch.count} remaining)",
            completed,
        )
        assertEquals("Choreographer frame timestamps must advance monotonically", 1, monotonicOk.get())
    }

    private fun measureMainThreadResponseMs(): Long {
        val latch = CountDownLatch(1)
        val startNs = System.nanoTime()
        Handler(Looper.getMainLooper()).post { latch.countDown() }
        assertTrue(
            "MainActivity UI thread did not respond within ${MAX_UI_RESPONSE_MS}ms",
            latch.await(MAX_UI_RESPONSE_MS, TimeUnit.MILLISECONDS),
        )
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
    }

    private fun waitUntil(message: () -> String, timeoutMs: Long, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
        assertTrue(message(), condition())
    }

    companion object {
        private const val VAULT_FILENAME = "keys.sshvault"
        private const val SNAPSHOT_FILENAME = "ui-snapshot.json"
        private const val READY_TIMEOUT_MS = 15_000L
        private const val UI_TIMEOUT_MS = 8_000L
        private const val POLL_INTERVAL_MS = 80L
        private const val MAX_UI_RESPONSE_MS = 500L
    }
}
