package dev.sshvault

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Native Android platform bridge fulfilling `vault.platform.Action` JSON messages drained from
 * `libssh_vault_android.so` via [VaultNative.pollAction]:
 * - `CopyPublicKey`: copies OpenSSH public key text via [ClipboardManager]
 * - `SharePublicKey`: launches Android's native `Intent.ACTION_SEND` Share Sheet
 * - `SaveVaultEnvelope`: persists encrypted `keys.sshvault` atomically (fsync + rename)
 * - `HapticSuccess`: triggers `HapticFeedbackConstants.CONFIRM` (API 30+)
 * - `RequestBiometricUnlock`: invokes AndroidX [BiometricPrompt]
 */
class VaultPlatformBridge(
    private val activity: FragmentActivity,
    private var hapticView: View? = null,
    private val onBiometricResult: (Boolean) -> Unit = {},
) {
    private val vaultFile: File = File(activity.filesDir, VAULT_FILENAME)

    fun attachHapticView(view: View) {
        hapticView = view
    }

    fun loadStoredEnvelope(): ByteArray? {
        if (!vaultFile.exists() || !vaultFile.isFile) return null
        return try {
            val bytes = vaultFile.readBytes()
            if (bytes.isEmpty()) null else bytes
        } catch (err: Exception) {
            Log.e(TAG, "Failed reading $VAULT_FILENAME", err)
            null
        }
    }

    fun saveEnvelopeAtomically(raw: ByteArray) {
        val tmp = File(activity.filesDir, "$VAULT_FILENAME.tmp")
        FileOutputStream(tmp).use { stream ->
            stream.write(raw)
            stream.flush()
            stream.fd.sync()
        }
        try {
            try {
                Files.move(
                    tmp.toPath(),
                    vaultFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    vaultFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (err: Exception) {
            tmp.delete()
            throw err
        }
    }

    /** Drains pending platform actions from `handle` (bounded per frame tick). */
    fun drainActions(handle: Long, maxBatch: Int = MAX_ACTIONS_PER_DRAIN): Int {
        if (handle == 0L) return 0
        var count = 0
        while (count < maxBatch) {
            val json = VaultNative.pollAction(handle) ?: break
            handleActionJson(json)
            count += 1
        }
        return count
    }

    fun handleActionJson(jsonText: String) {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty()) return

        // Unit variants in Blood `@derive(std.Json)` serialize as JSON strings.
        if (trimmed == "\"HapticSuccess\"") {
            performSuccessHaptic()
            return
        }
        if (trimmed == "\"DeleteVaultEnvelope\"") {
            deleteEnvelopeSecurely()
            return
        }

        val root = try {
            JSONObject(trimmed)
        } catch (err: JSONException) {
            Log.w(TAG, "Ignoring unrecognized action payload: $trimmed", err)
            return
        }

        root.optJSONObject("CopyPublicKey")?.let { payload ->
            val label = payload.optString("label", "SSH Public Key")
            val pubLine = payload.optString("public_key_line", "")
            if (pubLine.isNotEmpty()) {
                copyToClipboard(label, pubLine)
            }
            return
        }

        root.optJSONObject("SharePublicKey")?.let { payload ->
            val label = payload.optString("label", "SSH Public Key")
            val role = payload.optString("role_label", "")
            val pubLine = payload.optString("public_key_line", "")
            if (pubLine.isNotEmpty()) {
                sharePublicKey(label, role, pubLine)
            }
            return
        }

        root.optJSONObject("SaveVaultEnvelope")?.let { payload ->
            val b64 = payload.optString("envelope_b64", "").trim()
            if (b64.isNotEmpty()) {
                try {
                    val raw = java.util.Base64.getDecoder().decode(b64)
                    if (raw.size >= 4 &&
                        raw[0] == 'S'.code.toByte() &&
                        raw[1] == 'S'.code.toByte() &&
                        raw[2] == 'H'.code.toByte() &&
                        raw[3] == 'V'.code.toByte()
                    ) {
                        saveEnvelopeAtomically(raw)
                    } else {
                        Log.w(TAG, "Ignoring SaveVaultEnvelope without valid SSHV header")
                    }
                } catch (err: Exception) {
                    Log.e(TAG, "Ignoring malformed SaveVaultEnvelope payload", err)
                }
            }
            return
        }

        root.optJSONObject("RequestBiometricUnlock")?.let { payload ->
            val reason = payload.optString("reason", "Unlock your SSH key vault")
            requestBiometricUnlock(reason)
            return
        }

        if (root.has("DeleteVaultEnvelope")) {
            deleteEnvelopeSecurely()
            return
        }

        if (root.has("HapticSuccess")) {
            performSuccessHaptic()
        }
    }

    fun deleteEnvelopeSecurely() {
        val targets = listOf(vaultFile, File(activity.filesDir, "$VAULT_FILENAME.tmp"))
        val zeros = ByteArray(64 * 1024)
        var allRemoved = true
        for (target in targets) {
            if (!target.exists() || !target.isFile) continue
            try {
                val len = target.length()
                if (len > 0L) {
                    RandomAccessFile(target, "rws").use { raf ->
                        raf.seek(0L)
                        var remaining = len
                        while (remaining > 0L) {
                            val n = remaining.coerceAtMost(zeros.size.toLong()).toInt()
                            raf.write(zeros, 0, n)
                            remaining -= n.toLong()
                        }
                        raf.setLength(0L)
                    }
                }
            } catch (err: Exception) {
                Log.w(TAG, "Best-effort zero overwrite failed for ${target.name}", err)
            }
            if (!target.delete()) {
                Log.w(TAG, "Unable to delete ${target.name}")
                allRemoved = false
            }
        }
        if (allRemoved) {
            performWarningHaptic()
        }
    }

    private fun copyToClipboard(label: String, publicKeyLine: String) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, publicKeyLine))
    }

    private fun sharePublicKey(label: String, roleLabel: String, publicKeyLine: String) {
        val subject = if (roleLabel.isEmpty()) label else "$label ($roleLabel)"
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, publicKeyLine)
        }
        val chooser = Intent.createChooser(sendIntent, "Share SSH Public Key")
        try {
            activity.startActivity(chooser)
        } catch (err: ActivityNotFoundException) {
            Log.w(TAG, "No share handler available on device", err)
        }
    }

    private fun performSuccessHaptic() {
        val target = hapticView ?: activity.window?.decorView ?: return
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        target.performHapticFeedback(constant)
    }

    private fun performWarningHaptic() {
        val target = hapticView ?: activity.window?.decorView ?: return
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        target.performHapticFeedback(constant)
    }

    private fun requestBiometricUnlock(reason: String) {
        val manager = BiometricManager.from(activity)
        val authenticators =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK
        if (manager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            onBiometricResult(false)
            return
        }

        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    performSuccessHaptic()
                    onBiometricResult(true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    Log.i(TAG, "Biometric authentication ended ($errorCode): $errString")
                    onBiometricResult(false)
                }

                override fun onAuthenticationFailed() {
                    // Android keeps the prompt open until the user cancels or hits lockout.
                }
            },
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock SSH Vault")
            .setSubtitle(reason)
            .setNegativeButtonText("Use passphrase")
            .build()

        prompt.authenticate(promptInfo)
    }

    companion object {
        private const val TAG = "VaultPlatformBridge"
        private const val VAULT_FILENAME = "keys.sshvault"
        private const val MAX_ACTIONS_PER_DRAIN = 64
    }
}
