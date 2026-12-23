package ru.diary

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores the ESIA-derived session in Android Keystore-backed encrypted storage. */
object SessionSecretStore {
    private const val ALIAS = "diary_session_aes_v1"
    private const val PREFS = "d"
    private const val CIPHER_TEXT = "session_ciphertext"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    @Synchronized
    fun load(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encoded = prefs.getString(CIPHER_TEXT, "").orEmpty()
        if (encoded.isNotBlank()) {
            return runCatching {
                val packed = Base64.decode(encoded, Base64.NO_WRAP)
                require(packed.size > 12)
                val iv = packed.copyOfRange(0, 12)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                JSONObject(String(cipher.doFinal(packed.copyOfRange(12, packed.size)), Charsets.UTF_8))
            }.getOrDefault(JSONObject())
        }
        val token = prefs.getString("token", "").orEmpty()
        val cookie = prefs.getString("extra_cookie", "").orEmpty()
        if (token.isNotBlank() || cookie.isNotBlank()) {
            runCatching { save(context, token, cookie) }
            return JSONObject().put("token", token).put("cookie", cookie)
        }
        return JSONObject()
    }

    @Synchronized
    fun save(context: Context, token: String, cookie: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ciphertext = cipher.doFinal(
            JSONObject().put("token", token).put("cookie", cookie).toString().toByteArray(Charsets.UTF_8)
        )
        val packed = cipher.iv + ciphertext
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(CIPHER_TEXT, Base64.encodeToString(packed, Base64.NO_WRAP))
            .remove("token").remove("extra_cookie").apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(CIPHER_TEXT).remove("token").remove("extra_cookie").apply()
    }
}
