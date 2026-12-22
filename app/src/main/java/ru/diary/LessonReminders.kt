package ru.diary

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

object DiaryReminders {
    private const val ACTION_PREFIX = "ru.diary.LESSON_REMINDER."
    private const val CHANNEL_ID = "lesson_reminders"

    fun schedule(context: Context) {
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)
        val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val oldIds = runCatching {
            JSONArray(prefs.getString("reminder_alarm_ids", "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        for (i in 0 until oldIds.length()) {
            val id = oldIds.optInt(i, -1)
            if (id < 0) continue
            val oldIntent = Intent(ctx, LessonReminderReceiver::class.java).setAction(ACTION_PREFIX + id)
            val oldPending = PendingIntent.getBroadcast(
                ctx, id, oldIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarm.cancel(oldPending)
            oldPending.cancel()
        }

        val ids = JSONArray()
        if (!prefs.getBoolean("reminders_enabled", false)) {
            prefs.edit().putString("reminder_alarm_ids", ids.toString()).apply()
            return
        }

        val minutes = prefs.getInt("reminder_minutes", 10).coerceIn(5, 30)
        val data = runCatching {
            JSONObject(prefs.getString("data", "{}") ?: "{}")
        }.getOrDefault(JSONObject())
        val lessons = data.optJSONArray("lessons") ?: JSONArray()
        val parser = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            isLenient = false
        }
        val now = System.currentTimeMillis()
        val seen = mutableSetOf<Int>()

        for (i in 0 until lessons.length()) {
            val lesson = lessons.optJSONObject(i) ?: continue
            val date = lesson.optString("date")
            val time = lesson.optString("time")
            val subject = lesson.optString("subject").ifBlank { "Урок" }
            if (date.length != 10 || time.length < 5) continue

            val startsAt = runCatching { parser.parse(date + " " + time.take(5))?.time ?: 0L }
                .getOrDefault(0L)
            if (startsAt <= now) continue
            val notifyAt = startsAt - minutes * 60_000L
            if (notifyAt <= now + 2_000L) continue

            val key = date + "|" + time + "|" + subject
            val requestId = (key.hashCode() and 0x7fffffff).coerceAtLeast(1)
            if (!seen.add(requestId)) continue

            val intent = Intent(ctx, LessonReminderReceiver::class.java).apply {
                action = ACTION_PREFIX + requestId
                putExtra("subject", subject)
                putExtra("time", time.take(5))
                putExtra("room", lesson.optString("room"))
                putExtra("minutes", minutes)
            }
            val pending = PendingIntent.getBroadcast(
                ctx, requestId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, notifyAt, pending)
                ids.put(requestId)
            }
        }

        prefs.edit().putString("reminder_alarm_ids", ids.toString()).apply()
    }

    fun showNotification(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Напоминания об уроках",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Уведомления перед началом школьных уроков"
            }
            manager.createNotificationChannel(channel)
        }

        val subject = intent.getStringExtra("subject").orEmpty().ifBlank { "Урок" }
        val time = intent.getStringExtra("time").orEmpty()
        val room = intent.getStringExtra("room").orEmpty()
        val minutes = intent.getIntExtra("minutes", 10)
        val details = buildString {
            append("Начало в ")
            append(time.ifBlank { "скоро" })
            if (room.isNotBlank()) append(" · кабинет " + room)
        }
        val openApp = Intent(context, MainActivity::class.java)
        val contentIntent = PendingIntent.getActivity(
            context, 8100, openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Через " + minutes + " мин: " + subject)
            .setContentText(details)
            .setStyle(Notification.BigTextStyle().bigText(details))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .build()
        manager.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), notification)
    }
}

class LessonReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        DiaryReminders.showNotification(context, intent)
    }
}

class ReminderBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            DiaryReminders.schedule(context)
        }
    }
}
