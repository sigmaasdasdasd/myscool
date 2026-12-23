package ru.diary

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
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
    private const val DEFAULT_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta"
    private const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
    private const val SYSTEM_PROMPT = "Ты — внимательный учебный наставник. Объясняй простыми словами и по шагам, не выдумывай темы из дневника, помогай понять решение, а не просто списывать ответ. При необходимости задавай короткие уточняющие вопросы. Отвечай на русском языке."

    private fun prefs(context: Context) = context.getSharedPreferences("d", Context.MODE_PRIVATE)

    fun listModels(context: Context): String {
        val apiKey = AssistantSecretStore.load(context)
        if (apiKey.isBlank()) error("Сначала сохрани Gemini API-ключ.")
        val found = linkedMapOf<String, String>()
        var pageToken = ""
        for (page in 0 until 8) {
            val query = buildString {
                append("$DEFAULT_ENDPOINT/models?pageSize=100")
                if (pageToken.isNotBlank()) {
                    append("&pageToken=")
                    append(java.net.URLEncoder.encode(pageToken, "UTF-8"))
                }
            }
            val connection = (URL(query).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("x-goog-api-key", apiKey)
                setRequestProperty("Accept", "application/json")
            }
            val json = try {
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val parsed = runCatching { JSONObject(raw) }.getOrNull()
                if (code !in 200..299) {
                    val message = parsed?.optJSONObject("error")?.optString("message").orEmpty()
                    val detail = if (message.isNotBlank()) ": $message" else ""
                    error(when (code) {
                        400, 401 -> "Gemini не принял API-ключ. Проверь его в Google AI Studio.$detail"
                        403 -> "У этого ключа нет доступа к Gemini API. Проверь настройки проекта.$detail"
                        429 -> "Лимит запросов на список моделей исчерпан. Попробуй позже.$detail"
                        else -> "Не удалось загрузить модели Gemini (HTTP $code)$detail"
                    })
                }
                parsed ?: error("Google вернул некорректный список моделей.")
            } finally {
                connection.disconnect()
            }

            val models = json.optJSONArray("models") ?: JSONArray()
            for (i in 0 until models.length()) {
                val item = models.optJSONObject(i) ?: continue
                val fullName = item.optString("name")
                val id = fullName.removePrefix("models/")
                val methods = item.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                val canGenerate = (0 until methods.length()).any {
                    methods.optString(it) == "generateContent"
                }
                if (id.startsWith("gemini-") && canGenerate) {
                    val display = item.optString("displayName").ifBlank { id }
                    found[id] = display
                }
            }
            pageToken = json.optString("nextPageToken")
            if (pageToken.isBlank()) break
        }

        if (found.isEmpty()) error("Для этого ключа Google не вернул модели, поддерживающие generateContent.")
        val result = JSONArray()
        found.entries.sortedWith(compareBy({ it.value.lowercase() }, { it.key })).forEach { entry ->
            result.put(JSONObject().put("id", entry.key).put("displayName", entry.value))
        }
        return result.toString()
    }

    fun scanImage(context: Context, uri: Uri): String {
        val apiKey = AssistantSecretStore.load(context)
        if (apiKey.isBlank()) error("Сначала добавь Gemini API-ключ в Помощнике.")
        val prefs = prefs(context)
        val savedEndpoint = prefs.getString("assistant_endpoint", null).orEmpty().trim()
        val savedModel = prefs.getString("assistant_model", null).orEmpty().trim()
        val endpoint = if (savedEndpoint.isBlank() || savedEndpoint.contains("api.openai.com", ignoreCase = true)) {
            DEFAULT_ENDPOINT
        } else savedEndpoint.trimEnd('/')
        val model = if (savedModel.isBlank() || savedModel == "gpt-4o-mini") DEFAULT_MODEL else savedModel
        if (!endpoint.startsWith("https://", ignoreCase = true)) error("Некорректный адрес Gemini API.")

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = context.contentResolver.openInputStream(uri)
            ?: error("Не удалось открыть изображение.")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("Файл не похож на изображение.")
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 1800) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) }
        val bitmap = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: error("Не удалось прочитать изображение.")
        val imageBytes = try {
            val output = java.io.ByteArrayOutputStream()
            if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 84, output)) {
                error("Не удалось подготовить изображение.")
            }
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
        if (imageBytes.size > 6 * 1024 * 1024) error("Изображение слишком большое. Выбери более компактное фото.")
        val imageBase64 = Base64.encodeToString(imageBytes, Base64.NO_WRAP)
        val encodedModel = java.net.URLEncoder.encode(model, "UTF-8")
        val url = URL("$endpoint/models/$encodedModel:generateContent")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("x-goog-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val parts = JSONArray()
                .put(JSONObject().put(
                    "text",
                    "Распознай задание на фотографии. Перепиши весь видимый текст на русском языке без решения. " +
                        "Сохраняй номера, списки, математические знаки, дроби и формулы в удобной текстовой записи. " +
                        "Не додумывай нечитаемые фрагменты: помечай их как [неразборчиво]. Верни только распознанный текст."
                ))
                .put(JSONObject().put(
                    "inlineData",
                    JSONObject().put("mimeType", "image/jpeg").put("data", imageBase64)
                ))
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                .put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 1_600))
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrNull()
            if (code !in 200..299) {
                val message = json?.optJSONObject("error")?.optString("message").orEmpty()
                val detail = if (message.isNotBlank()) " ($message)" else ""
                error(when (code) {
                    400 -> "Выбранная модель Gemini может не поддерживать изображения. Выбери мультимодальную модель.$detail"
                    401 -> "Gemini не принял API-ключ. Проверь его в настройках.$detail"
                    403 -> "Google запретил доступ к этой модели для твоего ключа.$detail"
                    404 -> "Модель не найдена. Выбери другую модель в Помощнике.$detail"
                    429 -> "Лимит Gemini исчерпан. Попробуй позже.$detail"
                    else -> "Ошибка распознавания Gemini HTTP $code$detail"
                })
            }
            val responseParts = json?.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            val result = buildString {
                for (i in 0 until responseParts.length()) {
                    val chunk = responseParts.optJSONObject(i)?.optString("text").orEmpty()
                    if (chunk.isNotBlank()) {
                        if (isNotEmpty()) append("\n")
                        append(chunk)
                    }
                }
            }.trim()
            if (result.isBlank()) error("Gemini не смог прочитать текст на фотографии.")
            return result
        } finally {
            connection.disconnect()
        }
    }

    fun ask(context: Context, historyJson: String): String {
        val apiKey = AssistantSecretStore.load(context)
        if (apiKey.isBlank()) error("Добавь Gemini API-ключ в настройках помощника.")
        val p = prefs(context)
        val savedEndpoint = p.getString("assistant_endpoint", null).orEmpty().trim()
        val savedModel = p.getString("assistant_model", null).orEmpty().trim()
        val endpoint = if (savedEndpoint.isBlank() || savedEndpoint.contains("api.openai.com", ignoreCase = true)) {
            DEFAULT_ENDPOINT
        } else {
            savedEndpoint.trimEnd('/')
        }
        val model = if (savedModel.isBlank() || savedModel == "gpt-4o-mini") DEFAULT_MODEL else savedModel
        if (!endpoint.startsWith("https://", ignoreCase = true)) error("Адрес Gemini API должен начинаться с https://")
        if (model.isBlank() || model.contains("/")) error("Укажи корректный ID модели Gemini.")

        val messages = JSONArray(historyJson)
        if (messages.length() == 0) error("Напиши вопрос помощнику.")
        val contents = JSONArray()
        val startIndex = (messages.length() - 16).coerceAtLeast(0)
        for (i in startIndex until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = when (m.optString("role")) {
                "user" -> "user"
                "assistant", "model" -> "model"
                else -> continue
            }
            val text = m.optString("content").take(8_000)
            if (text.isBlank()) continue
            contents.put(JSONObject()
                .put("role", role)
                .put("parts", JSONArray().put(JSONObject().put("text", text))))
        }
        if (contents.length() == 0) error("Пустой запрос.")

        val encodedModel = java.net.URLEncoder.encode(model, "UTF-8")
        val url = URL("$endpoint/models/$encodedModel:generateContent")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("x-goog-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val body = JSONObject()
                .put("systemInstruction", JSONObject()
                    .put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))))
                .put("contents", contents)
                .put("generationConfig", JSONObject()
                    .put("temperature", 0.65)
                    .put("maxOutputTokens", 1_200))
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrNull()

            if (code !in 200..299) {
                val message = json?.optJSONObject("error")?.optString("message").orEmpty()
                val detail = if (message.isNotBlank()) " ($message)" else ""
                error(when (code) {
                    400 -> "Gemini не принял запрос или ключ недействителен. Проверь API-ключ и ID модели.$detail"
                    401 -> "Gemini не авторизовал запрос. Проверь API-ключ.$detail"
                    403 -> "Google запретил доступ к Gemini API для этого ключа или проекта. Проверь доступность Free Tier в AI Studio.$detail"
                    404 -> "Модель Gemini не найдена. Проверь ID модели: $model.$detail"
                    429 -> "Бесплатный лимит Gemini исчерпан. Подожди сброса квоты и попробуй снова.$detail"
                    503 -> "Gemini сейчас перегружен. Попробуй отправить запрос позже.$detail"
                    else -> "Ошибка Gemini API HTTP $code$detail"
                })
            }

            val candidate = json?.optJSONArray("candidates")?.optJSONObject(0)
            val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
            val answer = buildString {
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val chunk = parts.optJSONObject(i)?.optString("text").orEmpty()
                        if (chunk.isNotBlank()) {
                            if (isNotEmpty()) append("\n")
                            append(chunk)
                        }
                    }
                }
            }.trim()
            if (answer.isNotBlank()) return answer

            val blockReason = json?.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            val finishReason = candidate?.optString("finishReason").orEmpty()
            when {
                blockReason.isNotBlank() -> error("Gemini заблокировал запрос: $blockReason")
                finishReason == "SAFETY" -> error("Gemini не смог ответить из-за ограничений безопасности. Переформулируй вопрос.")
                else -> error("Gemini вернул пустой ответ. Попробуй отправить вопрос ещё раз.")
            }
        } finally {
            connection.disconnect()
        }
    }
}
