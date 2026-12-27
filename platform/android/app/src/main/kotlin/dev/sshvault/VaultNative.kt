package dev.sshvault

import android.util.Log

/**
 * Kotlin JNI bindings into `libvault_jni.so`, which dynamically resolves the C23 ABI
 * exported by Blood's `libssh_vault_android.so` via `dlopen`/`dlsym`.
 */
object VaultNative {
    private const val TAG = "VaultNative"

    const val EXT_LOAD_ENVELOPE = 1
    const val EXT_SET_SYSTEM_THEME = 2

    @Volatile
    private var jniBridgeLoaded: Boolean = false

    @Volatile
    private var bloodLibLoaded: Boolean = false

    init {
        ensureLoaded()
    }

    /**
     * Attempts to load `libssh_vault_android.so` (if bundled in `jniLibs/arm64-v8a`) and
     * `libvault_jni.so`. Safe to call before the Blood shared library has been cross-compiled.
     */
    fun ensureLoaded() {
        if (!bloodLibLoaded) {
            bloodLibLoaded = try {
                System.loadLibrary("ssh_vault_android")
                true
            } catch (err: UnsatisfiedLinkError) {
                Log.i(TAG, "libssh_vault_android.so not yet bundled: ${err.message}")
                false
            }
        }
        if (!jniBridgeLoaded) {
            jniBridgeLoaded = try {
                System.loadLibrary("vault_jni")
                true
            } catch (err: UnsatisfiedLinkError) {
                Log.w(TAG, "libvault_jni.so unavailable: ${err.message}")
                false
            }
        }
    }

    /** True once both `libvault_jni.so` and `libssh_vault_android.so` symbols are available. */
    val isAvailable: Boolean
        get() = jniBridgeLoaded && nativeIsLoaded()

    fun open(snapshot: ByteArray? = null): Long {
        if (!jniBridgeLoaded) return 0L
        return nativeOpen(snapshot)
    }

    fun close(handle: Long): Boolean {
        if (!jniBridgeLoaded || handle == 0L) return false
        return nativeClose(handle)
    }

    /** Resolves a `BloodView` native token to its underlying Blood `Session` handle. */
    fun viewHandle(token: Long): Long {
        if (!jniBridgeLoaded || token == 0L) return 0L
        return nativeViewHandle(token)
    }

    fun snapshot(handle: Long): ByteArray? {
        if (!jniBridgeLoaded || handle == 0L) return null
        return nativeSnapshot(handle)
    }

    fun loadEnvelope(handle: Long, envelope: ByteArray): Boolean {
        if (!jniBridgeLoaded || handle == 0L || envelope.isEmpty()) return false
        return nativeLoadEnvelope(handle, envelope)
    }

    /** Pops the next queued `vault.platform.Action` JSON string, or null when idle. */
    fun pollAction(handle: Long): String? {
        if (!jniBridgeLoaded || handle == 0L) return null
        val bytes = nativePollAction(handle) ?: return null
        if (bytes.isEmpty()) return null
        return String(bytes, Charsets.UTF_8)
    }

    /** Aligns the Blood session's Light/Dark mode with Android's system night mode. */
    fun setSystemTheme(handle: Long, isDark: Boolean): Boolean {
        if (!jniBridgeLoaded || handle == 0L) return false
        return nativeSetSystemTheme(handle, isDark)
    }

    /** Reports whether the active Blood session theme is currently Dark. */
    fun isDark(handle: Long): Boolean {
        if (!jniBridgeLoaded || handle == 0L) return false
        return nativeIsDark(handle)
    }

    @JvmStatic
    private external fun nativeIsLoaded(): Boolean

    @JvmStatic
    private external fun nativeOpen(snapshot: ByteArray?): Long

    @JvmStatic
    private external fun nativeClose(handle: Long): Boolean

    @JvmStatic
    private external fun nativeViewHandle(token: Long): Long

    @JvmStatic
    private external fun nativeSnapshot(handle: Long): ByteArray?

    @JvmStatic
    private external fun nativeLoadEnvelope(handle: Long, envelope: ByteArray): Boolean

    @JvmStatic
    private external fun nativePollAction(handle: Long): ByteArray?

    @JvmStatic
    private external fun nativeSetSystemTheme(handle: Long, isDark: Boolean): Boolean

    @JvmStatic
    private external fun nativeIsDark(handle: Long): Boolean
}
