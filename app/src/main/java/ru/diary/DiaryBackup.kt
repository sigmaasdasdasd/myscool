package ru.diary

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Password-based portable backup. Account sessions and Gemini keys are intentionally excluded. */
object DiaryBackup {
    private const val FORMAT = "diary-encrypted-backup-v1"
    private const val ITERATIONS = 180_000

    fun create(context: Context, password: String): String {
        require(password.length >= 8) { "Пароль резервной копии должен содержать не менее 8 символов." }
        val prefs = context.getSharedPreferences("d", Context.MODE_PRIVATE)
        val payload = JSONObject()
            .put("schema", 1)
            .put("createdAt", System.currentTimeMillis())
            .put("data", prefs.getString("data", "{}") ?: "{}")
            .put("extras", prefs.getString("extras", "{}") ?: "{}")
            .put("done_hw", prefs.getString("done_hw", "[]") ?: "[]")
            .put("appearance", prefs.getString("appearance", "{}") ?: "{}")
            .put("theme", prefs.getString("theme", "noir") ?: "noir")
            .put("study_events", prefs.getString("study_events", "[]") ?: "[]")
            .put("study_archive", prefs.getString("study_archive", "[]") ?: "[]")
            .put("reminders_enabled", prefs.getBoolean("reminders_enabled", false))
            .put("reminder_minutes", prefs.getInt("reminder_minutes", 10))
            .put("control_alerts_enabled", prefs.getBoolean("control_alerts_enabled", true))
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, derive(password, salt))
        val encrypted = cipher.doFinal(payload.toString().toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("format", FORMAT)
            .put("iterations", ITERATIONS)
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("payload", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .toString(2)
    }

    fun restore(context: Context, password: String, raw: String) {
        require(password.length >= 8) { "Введи пароль резервной копии (не менее 8 символов)." }
        val envelope = JSONObject(raw)
        require(envelope.optString("format") == FORMAT) { "Это не резервная копия Дневника 1.8." }
        val iterations = envelope.optInt("iterations", ITERATIONS).coerceIn(100_000, 500_000)
        val salt = Base64.decode(envelope.getString("salt"), Base64.NO_WRAP)
        val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
        val encrypted = Base64.decode(envelope.getString("payload"), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, derive(password, salt, iterations), GCMParameterSpec(128, iv))
        val payload = JSONObject(String(cipher.doFinal(encrypted), Charsets.UTF_8))
        require(payload.optInt("schema", 0) == 1) { "Версия структуры резервной копии не поддерживается." }

        val data = JSONObject(payload.optString("data", "{}"))
        val extras = JSONObject(payload.optString("extras", "{}"))
        val done = payload.optString("done_hw", "[]")
        val appearance = JSONObject(payload.optString("appearance", "{}"))
        val theme = payload.optString("theme", "noir")
        val prefs = context.getSharedPreferences("d", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("data", data.toString())
            .putString("extras", extras.toString())
            .putString("done_hw", done)
            .putString("appearance", appearance.toString())
            .putString("theme", theme)
            .putString("study_events", payload.optString("study_events", "[]"))
            .putString("study_archive", payload.optString("study_archive", "[]"))
            .putString("widget_accent", appearance.optString("widgetAccent", "#C8FF00"))
            .putString("widget_style", appearance.optString("widgetStyle", "dark"))
            .putBoolean("widget_show_gpa", appearance.optBoolean("showGpa", true))
            .putBoolean("widget_show_next", appearance.optBoolean("showNext", true))
            .putBoolean("smart_alarm_enabled", extras.optBoolean("smartAlarm", false))
            .putInt("smart_alarm_minutes", extras.optInt("smartAlarmMinutes", 30).coerceIn(15, 120))
            .putBoolean("reminders_enabled", payload.optBoolean("reminders_enabled", false))
            .putInt("reminder_minutes", payload.optInt("reminder_minutes", 10).coerceIn(5, 30))
            .putBoolean("control_alerts_enabled", payload.optBoolean("control_alerts_enabled", true))
            .apply()
        DiaryReminders.schedule(context)
        DiaryWidget.updateAll(context)
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int = ITERATIONS): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
