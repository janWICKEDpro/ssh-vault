package dev.sshvault

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Material 3 edge-to-edge Android Activity hosting Blood's Vulkan-backed `org.bloodlang.ui.BloodView`
 * (when vendored via `scripts/build-android.sh`), syncing system Dark/Light mode and status/nav bar
 * contrast, and draining queued [VaultPlatformBridge] actions on `BloodView`'s render thread so
 * Blood's thread-pinned session handle and Android's UI thread remain completely race- and ANR-free.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var bridge: VaultPlatformBridge
    private lateinit var rootContainer: FrameLayout
    private var bloodView: View? = null
    private var bloodViewWorkerField: Field? = null
    private var bloodViewTokenField: Field? = null
    private var bloodViewToken: Long = 0L
    private var pendingInitialEnvelope: ByteArray? = null
    private var envelopeDeliveredToView: Boolean = false
    private var placeholderLabel: TextView? = null

    @Volatile
    private var sessionHandle: Long = 0L

    @Volatile
    private var lastSnapshotBytes: ByteArray? = null

    private val workerDrainInFlight = AtomicBoolean(false)
    private var lastAppliedDark: Boolean? = null
    private var framePumpActive: Boolean = false

    private val frameActionPump = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!framePumpActive) return
            drainPlatformActionsAndTheme()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyEdgeToEdgeBars(isDark = true)
        super.onCreate(savedInstanceState)
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        VaultNative.ensureLoaded()

        bridge = VaultPlatformBridge(
            activity = this,
            onBiometricResult = { authenticated ->
                if (authenticated) {
                    requestSurfaceFrame()
                }
            },
        )
        pendingInitialEnvelope = bridge.loadStoredEnvelope()

        val initialSnap = savedInstanceState?.getByteArray(KEY_SNAPSHOT) ?: loadPersistedSnapshot()
        if (initialSnap != null && initialSnap.isNotEmpty()) {
            lastSnapshotBytes = initialSnap
        }

        val mountedBloodView = tryCreateBloodView()
        bloodView = mountedBloodView

        rootContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        if (mountedBloodView != null) {
            mountedBloodView.id = R.id.blood_surface
            // MainActivity manages snapshot persistence synchronously in onPause/onSaveInstanceState;
            // disable BloodView's 16ms View-level state restore so it never clobbers initialSnap.
            mountedBloodView.isSaveEnabled = false
            if (initialSnap != null && initialSnap.isNotEmpty()) {
                seedBloodViewRestoredSnapshot(mountedBloodView, initialSnap)
            }
            rootContainer.addView(
                mountedBloodView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            bridge.attachHapticView(mountedBloodView)
        } else {
            val placeholder = createPlaceholderView()
            rootContainer.addView(placeholder)
            bridge.attachHapticView(rootContainer)
            if (VaultNative.isAvailable) {
                openBridgeSession(initialSnap)
            }
        }

        setContentView(rootContainer)
        // Align status/nav bar contrast immediately with the persisted snapshot or Obsidian default.
        val initialDark = if (bloodView == null && sessionHandle != 0L) {
            VaultNative.isDark(sessionHandle)
        } else {
            inferInitialDark(initialSnap)
        }
        updateSystemBarContrast(initialDark)
    }

    override fun onResume() {
        super.onResume()
        drainPlatformActionsAndTheme()
        startFramePump()
    }

    override fun onPause() {
        stopFramePump()
        flushPendingActionsAndSnapshot()
        super.onPause()
    }

    override fun onStop() {
        flushPendingActionsAndSnapshot()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemNightMode(isSystemDark(newConfig))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        flushPendingActionsAndSnapshot()
        lastSnapshotBytes?.let { bytes ->
            outState.putByteArray(KEY_SNAPSHOT, bytes)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        stopFramePump()
        flushPendingActionsAndSnapshot()
        if (bloodView == null && sessionHandle != 0L) {
            VaultNative.close(sessionHandle)
        }
        sessionHandle = 0L
        bloodViewToken = 0L
        super.onDestroy()
    }

    @VisibleForTesting
    internal fun activeSessionHandleForTest(): Long = sessionHandle

    @VisibleForTesting
    internal fun isBloodViewMountedForTest(): Boolean = bloodView != null

    @VisibleForTesting
    internal fun readSessionSnapshotForTest(): ByteArray? {
        return runOnBloodWorkerSync(timeoutMs = 2_000L) { h ->
            VaultNative.snapshot(h)
        }
    }

    @VisibleForTesting
    internal fun readSessionIsDarkForTest(): Boolean? {
        return runOnBloodWorkerSync(timeoutMs = 2_000L) { h ->
            VaultNative.isDark(h)
        }
    }

    private fun getBloodViewWorker(view: View): Handler? {
        return try {
            val field = bloodViewWorkerField ?: view.javaClass.getDeclaredField("worker").also {
                it.isAccessible = true
                bloodViewWorkerField = it
            }
            field.get(view) as? Handler
        } catch (_: Throwable) {
            null
        }
    }

    private fun readBloodViewTokenOnWorker(view: View): Long {
        return try {
            val field = bloodViewTokenField ?: view.javaClass.getDeclaredField("token").also {
                it.isAccessible = true
                bloodViewTokenField = it
            }
            field.getLong(view)
        } catch (_: Throwable) {
            0L
        }
    }

    /**
     * Must be invoked exclusively on `BloodView`'s render thread (`worker`). Resolves `token`
     * to Blood's thread-pinned `Session` handle and injects any persisted encrypted vault file.
     */
    private fun resolveSessionHandleOnWorker(view: View): Long {
        val token = readBloodViewTokenOnWorker(view)
        if (token == 0L) {
            bloodViewToken = 0L
            sessionHandle = 0L
            return 0L
        }
        val handle = if (token == bloodViewToken && sessionHandle != 0L) {
            sessionHandle
        } else {
            VaultNative.viewHandle(token).also { resolved ->
                if (resolved != 0L) {
                    bloodViewToken = token
                    sessionHandle = resolved
                }
            }
        }
        if (handle != 0L && !envelopeDeliveredToView) {
            envelopeDeliveredToView = true
            val raw = pendingInitialEnvelope
            pendingInitialEnvelope = null
            if (raw != null && raw.isNotEmpty() && VaultNative.loadEnvelope(handle, raw)) {
                runOnUiThread { requestSurfaceFrame() }
            }
        }
        return handle
    }

    private fun <T> runOnBloodWorkerSync(
        timeoutMs: Long = 500L,
        block: (handle: Long) -> T,
    ): T? {
        val view = bloodView
        if (view == null) {
            val h = sessionHandle
            return if (h != 0L) block(h) else null
        }
        val worker = getBloodViewWorker(view) ?: return null
        if (worker.looper.isCurrentThread) {
            val h = resolveSessionHandleOnWorker(view)
            return if (h != 0L) block(h) else null
        }
        val resultRef = AtomicReference<T?>()
        val latch = CountDownLatch(1)
        val posted = worker.post {
            try {
                val h = resolveSessionHandleOnWorker(view)
                if (h != 0L) {
                    resultRef.set(block(h))
                }
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return null
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return resultRef.get()
    }

    private fun flushPendingActionsAndSnapshot() {
        val flushed = runOnBloodWorkerSync(timeoutMs = 500L) { h ->
            val actions = ArrayList<String>()
            while (actions.size < 256) {
                val json = VaultNative.pollAction(h) ?: break
                actions.add(json)
            }
            val snap = VaultNative.snapshot(h)
            Pair(actions, snap)
        } ?: return

        val (actions, snap) = flushed
        for (json in actions) {
            bridge.handleActionJson(json)
        }
        if (snap != null && snap.isNotEmpty()) {
            lastSnapshotBytes = snap
            savePersistedSnapshot(snap)
        }
    }

    private fun loadPersistedSnapshot(): ByteArray? {
        val f = File(filesDir, SNAPSHOT_FILENAME)
        if (!f.exists() || !f.isFile) return null
        return try {
            val bytes = f.readBytes()
            if (bytes.isEmpty()) null else bytes
        } catch (_: Exception) {
            null
        }
    }

    private fun savePersistedSnapshot(bytes: ByteArray) {
        try {
            File(filesDir, SNAPSHOT_FILENAME).writeBytes(bytes)
        } catch (err: Exception) {
            Log.w(TAG, "Failed persisting UI snapshot", err)
        }
    }

    private fun openBridgeSession(savedSnapshot: ByteArray?) {
        sessionHandle = VaultNative.open(savedSnapshot)
        if (sessionHandle == 0L) return
        val raw = pendingInitialEnvelope
        pendingInitialEnvelope = null
        if (raw != null && raw.isNotEmpty()) {
            VaultNative.loadEnvelope(sessionHandle, raw)
        }
    }

    private fun startFramePump() {
        if (framePumpActive) return
        framePumpActive = true
        Choreographer.getInstance().postFrameCallback(frameActionPump)
    }

    private fun stopFramePump() {
        if (!framePumpActive) return
        framePumpActive = false
        Choreographer.getInstance().removeFrameCallback(frameActionPump)
    }

    private fun drainPlatformActionsAndTheme() {
        val view = bloodView
        if (view == null) {
            if (sessionHandle == 0L) return
            bridge.drainActions(sessionHandle)
            val activeDark = VaultNative.isDark(sessionHandle)
            if (lastAppliedDark != activeDark) {
                updateSystemBarContrast(activeDark)
            }
            return
        }

        val worker = getBloodViewWorker(view) ?: return
        if (!workerDrainInFlight.compareAndSet(false, true)) return

        val posted = worker.post {
            try {
                val h = resolveSessionHandleOnWorker(view)
                if (h == 0L) return@post

                val drained = ArrayList<String>()
                while (drained.size < 64) {
                    val json = VaultNative.pollAction(h) ?: break
                    drained.add(json)
                }
                val activeDark = VaultNative.isDark(h)

                if (drained.isNotEmpty() || lastAppliedDark != activeDark) {
                    runOnUiThread {
                        for (json in drained) {
                            bridge.handleActionJson(json)
                        }
                        if (!isDestroyed && lastAppliedDark != activeDark) {
                            updateSystemBarContrast(activeDark)
                        }
                    }
                }
            } finally {
                workerDrainInFlight.set(false)
            }
        }
        if (!posted) {
            workerDrainInFlight.set(false)
        }
    }

    private fun applySystemNightMode(systemDark: Boolean) {
        if (bloodView != null) {
            postBloodEvent(
                VaultNative.EXT_SET_SYSTEM_THEME,
                byteArrayOf(if (systemDark) 1 else 0),
            )
            requestSurfaceFrame()
            // Queues behind EXT_SET_SYSTEM_THEME on BloodView's single worker thread so
            // updateSystemBarContrast reads Blood's authoritative post-event theme brightness.
            drainPlatformActionsAndTheme()
            return
        }
        val activeDark = if (sessionHandle != 0L) {
            val changed = VaultNative.setSystemTheme(sessionHandle, systemDark)
            if (changed) {
                requestSurfaceFrame()
            }
            VaultNative.isDark(sessionHandle)
        } else {
            systemDark
        }
        updateSystemBarContrast(activeDark)
    }

    private fun applyEdgeToEdgeBars(isDark: Boolean) {
        val barStyle = if (isDark) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(
            statusBarStyle = barStyle,
            navigationBarStyle = barStyle,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
    }

    private fun updateSystemBarContrast(isDark: Boolean) {
        lastAppliedDark = isDark
        val lightBars = !isDark
        applyEdgeToEdgeBars(isDark)

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = lightBars
        controller.isAppearanceLightNavigationBars = lightBars

        window.decorView.setBackgroundColor(if (isDark) COLOR_OBSIDIAN_BG else COLOR_PORCELAIN_BG)

        // Keep BloodView's own status-bar icon preference synchronized when mounted.
        bloodView?.let { view ->
            try {
                val setter = view.javaClass.getMethod(
                    "setDarkStatusBarIcons",
                    Boolean::class.javaPrimitiveType,
                )
                setter.invoke(view, lightBars)
            } catch (_: Throwable) {
                // Handled by WindowInsetsControllerCompat above.
            }
        }

        if (bloodView == null) {
            rootContainer.setBackgroundColor(if (isDark) COLOR_OBSIDIAN_BG else COLOR_PORCELAIN_BG)
            placeholderLabel?.setTextColor(if (isDark) COLOR_OBSIDIAN_TEXT else COLOR_PORCELAIN_TEXT)
        }
    }

    private fun inferInitialDark(snapshot: ByteArray?): Boolean {
        if (snapshot != null && snapshot.isNotEmpty()) {
            try {
                val mode = JSONObject(String(snapshot, Charsets.UTF_8))
                    .optJSONObject("theme_choice")
                    ?.optString("mode")
                if (mode == "Light") return false
                if (mode == "Dark") return true
            } catch (_: Exception) {
                // Fall back to Obsidian Dark default.
            }
        }
        return true
    }

    private fun seedBloodViewRestoredSnapshot(view: View, snapshot: ByteArray) {
        try {
            val field = view.javaClass.getDeclaredField("restored")
            field.isAccessible = true
            field.set(view, snapshot)
        } catch (_: Throwable) {
            // BloodView will fall back to fresh default state when restored is absent.
        }
    }

    private fun postBloodEvent(code: Int, data: ByteArray?): Boolean {
        val view = bloodView ?: return false
        return try {
            val method = view.javaClass.getMethod(
                "postEvent",
                Int::class.javaPrimitiveType,
                ByteArray::class.java,
            )
            (method.invoke(view, code, data) as? Boolean) ?: false
        } catch (err: Throwable) {
            Log.w(TAG, "Failed posting external event $code to BloodView", err)
            false
        }
    }

    private fun requestSurfaceFrame() {
        val view = bloodView ?: return
        try {
            view.javaClass.getMethod("requestFrame").invoke(view)
        } catch (_: Throwable) {
            // BloodView schedules its own frames while active.
        }
    }

    /**
     * Instantiates `org.bloodlang.ui.BloodView` reflectively so Gradle compiles cleanly both
     * before and after `scripts/build-android.sh` copies Blood's Java sources into `src/main/java/`.
     */
    private fun tryCreateBloodView(): View? {
        if (!VaultNative.isAvailable) {
            return null
        }
        return try {
            val cls = Class.forName(BLOOD_VIEW_CLASS)
            val blendingCls = Class.forName("$BLOOD_VIEW_CLASS\$Blending")
            val srgbMode = blendingCls.enumConstants?.firstOrNull { it.toString() == "SRGB" }
            val instance = if (srgbMode != null) {
                cls.getConstructor(Context::class.java, blendingCls).newInstance(this, srgbMode)
            } else {
                cls.getConstructor(Context::class.java).newInstance(this)
            }
            instance as? View
        } catch (err: Throwable) {
            Log.i(TAG, "BloodView not vendored yet; using Material 3 placeholder (${err.javaClass.simpleName})")
            null
        }
    }

    private fun createPlaceholderView(): View {
        val dark = isSystemDark(resources.configuration)
        val container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(if (dark) COLOR_OBSIDIAN_BG else COLOR_PORCELAIN_BG)
        }

        val label = TextView(this).apply {
            text = "SSH Vault\n\nRun scripts/build-android.sh to bundle BloodView and libssh_vault_android.so."
            gravity = Gravity.CENTER
            textSize = 15f
            setTextColor(if (dark) COLOR_OBSIDIAN_TEXT else COLOR_PORCELAIN_TEXT)
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        placeholderLabel = label
        container.addView(
            label,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        return container
    }

    private fun isSystemDark(config: Configuration): Boolean {
        return (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val BLOOD_VIEW_CLASS = "org.bloodlang.ui.BloodView"
        private const val KEY_SNAPSHOT = "dev.sshvault.snapshot"
        private const val SNAPSHOT_FILENAME = "ui-snapshot.json"
        private const val COLOR_OBSIDIAN_BG = 0xFF0C0813.toInt()
        private const val COLOR_OBSIDIAN_TEXT = 0xFFF8F3FC.toInt()
        private const val COLOR_PORCELAIN_BG = 0xFFECEFF8.toInt()
        private const val COLOR_PORCELAIN_TEXT = 0xFF0D1426.toInt()
    }
}
