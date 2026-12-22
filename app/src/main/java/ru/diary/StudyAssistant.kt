package ru.diary

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object AssistantSecretStore {
    private const val ALIAS = "diary_assistant_api_key_v1"
    private const val PREFS = "d"
    private const val CIPHER_KEY = "assistant_key_ciphertext"

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun save(context: Context, value: String) {
        val key = value.trim()
        if (key.isEmpty()) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(CIPHER_KEY).apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(key.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + encrypted
        val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(CIPHER_KEY, encoded).apply()
    }

    fun load(context: Context): String {
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(CIPHER_KEY, null) ?: return ""
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            require(combined.size > 12)
            val iv = combined.copyOfRange(0, 12)
            val payload = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(payload), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun hasKey(context: Context): Boolean = load(context).isNotBlank()
}

object StudyAssistantApi {
    private fun prefs(context: Context) = context.getSharedPreferences("d", Context.MODE_PRIVATE)

    fun ask(context: Context, historyJson: String): String {
        val apiKey = AssistantSecretStore.load(context)
        if (apiKey.isBlank()) error("Добавь API-ключ в настройках помощника.")
        val p = prefs(context)
        val endpoint = p.getString("assistant_endpoint", "https://api.openai.com/v1/chat/completions")
            .orEmpty().trim()
        val model = p.getString("assistant_model", "gpt-4o-mini").orEmpty().trim()
        if (!endpoint.startsWith("https://", ignoreCase = true)) {
            error("API endpoint должен начинаться с https://")
        }
        if (model.isBlank()) error("Укажи название модели.")
        val messages = JSONArray(historyJson)
        if (messages.length() == 0) error("Напиши вопрос помощнику.")
        val safeMessages = JSONArray().put(JSONObject()
            .put("role", "system")
            .put("content", "Ты — внимательный учебный наставник. Объясняй простыми словами и по шагам, не выдумывай темы из дневника, помогай понять решение, а не просто списывать ответ. При необходимости задавай короткие уточняющие вопросы. Отвечай на русском языке.")
        )
        val start = (messages.length() - 16).coerceAtLeast(0)
        for (i in start until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = m.optString("role")
            val text = m.optString("content").take(8_000)
            if (role !in setOf("user", "assistant") || text.isBlank()) continue
            safeMessages.put(JSONObject().put("role", role).put("content", text))
        }
        if (safeMessages.length() == 0) error("Пустой запрос.")

        val url = URL(endpoint)
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val body = JSONObject()
                .put("model", model)
                .put("messages", safeMessages)
                .put("temperature", 0.65)
                .put("max_tokens", 1_200)
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val result = runCatching {
                val json = JSONObject(raw)
                json.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content")
                    ?.takeIf { it.isNotBlank() }
                    ?: json.optString("output_text").takeIf { it.isNotBlank() }
            }.getOrNull()
            if (code !in 200..299) {
                val message = runCatching {
                    JSONObject(raw).optJSONObject("error")?.optString("message")
                }.getOrNull().orEmpty()
                error(
                    when (code) {
                        401, 403 -> "API отклонил ключ. Проверь ключ и endpoint."
                        429 -> "Лимит запросов API исчерпан. Попробуй позже."
                        else -> "Ошибка API HTTP $code" + if (message.isNotBlank()) ": $message" else ""
                    }
                )
            }
            return result ?: error("API вернул пустой ответ или неподдерживаемый формат.")
        } finally {
            connection.disconnect()
        }
    }
}
