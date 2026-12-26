package dev.sshvault

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Base64
import org.json.JSONObject
import java.io.File

/**
 * Native Android platform bridge fulfilling `vault.platform.Action` JSON messages drained from
 * `libssh_vault_android.so` (`blood_vault_poll_action`).
 */
class VaultPlatformBridge(private val context: Context) {
    private val vaultFile: File = File(context.filesDir, "keys.sshvault")

    fun loadStoredEnvelope(): ByteArray? {
        if (!vaultFile.exists()) return null
        return vaultFile.readBytes()
    }

    fun handleActionJson(jsonText: String) {
        val root = JSONObject(jsonText)

        if (root.has("CopyPublicKey")) {
            val payload = root.getJSONObject("CopyPublicKey")
            val label = payload.optString("label", "SSH Public Key")
            val pubLine = payload.getString("public_key_line")
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, pubLine))
            return
        }

        if (root.has("SharePublicKey")) {
            val payload = root.getJSONObject("SharePublicKey")
            val label = payload.optString("label", "SSH Public Key")
            val role = payload.optString("role_label", "")
            val pubLine = payload.getString("public_key_line")
            val subject = if (role.isEmpty()) label else "$label ($role)"

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, pubLine)
            }
            val chooser = Intent.createChooser(sendIntent, "Share SSH Public Key")
            context.startActivity(chooser)
            return
        }

        if (root.has("SaveVaultEnvelope")) {
            val payload = root.getJSONObject("SaveVaultEnvelope")
            val raw = Base64.decode(payload.getString("envelope_b64"), Base64.DEFAULT)
            val tmp = File(context.filesDir, "keys.sshvault.tmp")
            tmp.writeBytes(raw)
            if (!tmp.renameTo(vaultFile)) {
                vaultFile.writeBytes(raw)
                tmp.delete()
            }
        }
    }
}
