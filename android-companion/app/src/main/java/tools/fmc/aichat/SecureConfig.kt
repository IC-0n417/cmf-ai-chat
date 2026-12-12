package tools.fmc.aichat

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object SecureConfig {
    private const val ALIAS = "cmf_ai_chat_deepseek"
    private const val PREF = "cmf_ai_chat"
    const val MODE_K_CHANNEL = 0
    const val MODE_STOCK_HANDSHAKE = 1

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun encrypt(data: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(data), Base64.NO_WRAP)
    }

    private fun decrypt(packedBase64: String?): ByteArray? = runCatching {
        if (packedBase64 == null) return null
        val packed = Base64.decode(packedBase64, Base64.NO_WRAP)
        require(packed.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
        cipher.doFinal(packed.copyOfRange(12, packed.size))
    }.getOrNull()

    fun saveApiKey(context: Context, value: String) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("deepseek_api_key", encrypt(value.trim().toByteArray(Charsets.UTF_8))).apply()
    }

    fun apiKey(context: Context): String? = decrypt(
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("deepseek_api_key", null)
    )?.toString(Charsets.UTF_8)

    fun saveWatchAuthKey(context: Context, value: ByteArray) {
        require(value.size == 16)
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("watch_auth_key", encrypt(value)).apply()
    }

    fun watchAuthKey(context: Context): ByteArray? = decrypt(
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("watch_auth_key", null)
    )?.takeIf { it.size == 16 }

    fun clearWatchAuthKey(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove("watch_auth_key").apply()
    }

    fun connectionMode(context: Context): Int = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .getInt("connection_mode", MODE_K_CHANNEL).let {
            if (it == MODE_STOCK_HANDSHAKE) MODE_STOCK_HANDSHAKE else MODE_K_CHANNEL
        }

    fun setConnectionMode(context: Context, mode: Int) {
        require(mode == MODE_K_CHANNEL || mode == MODE_STOCK_HANDSHAKE)
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt("connection_mode", mode).apply()
    }

    fun setModel(context: Context, value: String) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString("model", value).apply()
    fun model(context: Context) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("model", "deepseek-flash") ?: "deepseek-flash"
    fun validModel(value: String) = value == "deepseek-flash" || value == "deepseek-v4-pro"
}
