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
import java.util.Calendar
import java.util.Locale

object DiaryReminders {
    private const val ACTION_PREFIX = "ru.diary.LESSON_REMINDER."
    private const val ACTION_CONTROL_CHECK = "ru.diary.CONTROL_CHECK_1400"
    private const val CONTROL_REQUEST_ID = 14000
    private const val SMART_ALARM_REQUEST_ID = 14600
    private const val SMART_ALARM_ACTION = "ru.diary.SMART_FIRST_LESSON"
    private const val LESSON_CHANNEL = "lesson_reminders"
    private const val CONTROL_CHANNEL = "control_work_reminders"

    fun schedule(context: Context) {
        val ctx = context.applicationContext
        scheduleControlCheck(ctx)
        scheduleSmartAlarm(ctx)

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
        val data = readData(ctx)
        val lessons = data.optJSONArray("lessons") ?: JSONArray()
        val parser = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { isLenient = false }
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

    fun scheduleSmartAlarm(context: Context) {
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)
        val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(ctx, LessonReminderReceiver::class.java).setAction(SMART_ALARM_ACTION)
        val pending = PendingIntent.getBroadcast(
            ctx, SMART_ALARM_REQUEST_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarm.cancel(pending)
        if (!prefs.getBoolean("smart_alarm_enabled", false)) {
            pending.cancel()
            return
        }
        val minutes = prefs.getInt("smart_alarm_minutes", 30).coerceIn(15, 120)
        val lessons = readData(ctx).optJSONArray("lessons") ?: JSONArray()
        val parser = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { isLenient = false }
        val now = System.currentTimeMillis()
        val next = (0 until lessons.length()).mapNotNull { i ->
            val lesson = lessons.optJSONObject(i) ?: return@mapNotNull null
            val date = lesson.optString("date")
            val time = lesson.optString("time")
            if (date.length != 10 || time.length < 5) return@mapNotNull null
            val start = runCatching { parser.parse(date + " " + time.take(5))?.time ?: 0L }.getOrDefault(0L)
            val notifyAt = start - minutes * 60_000L
            if (start <= now || notifyAt <= now + 2_000L) return@mapNotNull null
            Triple(notifyAt, lesson, start)
        }.minByOrNull { it.first } ?: return

        val launch = Intent(ctx, LessonReminderReceiver::class.java).apply {
            action = SMART_ALARM_ACTION
            putExtra("smartAlarm", true)
            putExtra("subject", next.second.optString("subject").ifBlank { "Первый урок" })
            putExtra("time", next.second.optString("time").take(5))
            putExtra("date", next.second.optString("date"))
            putExtra("minutes", minutes)
        }
        val scheduled = PendingIntent.getBroadcast(
            ctx, SMART_ALARM_REQUEST_ID, launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching { alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.first, scheduled) }
    }

    fun scheduleControlCheck(context: Context) {
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)
        val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(ctx, DailyControlReminderReceiver::class.java).setAction(ACTION_CONTROL_CHECK)
        val pending = PendingIntent.getBroadcast(
            ctx, CONTROL_REQUEST_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        if (!prefs.getBoolean("control_alerts_enabled", true)) {
            alarm.cancel(pending)
            pending.cancel()
            return
        }

        val trigger = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 14)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 1_000L) {
                add(Calendar.DAY_OF_MONTH, 1)
            }
        }
        runCatching {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger.timeInMillis, pending)
        }
    }

    fun checkTomorrowControlAndNotify(context: Context) {
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("control_alerts_enabled", true)) return

        val today = Calendar.getInstance()
        val todayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(today.time)
        if (prefs.getString("last_control_alert_date", "") == todayKey) return

        val tomorrow = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, 1) }
        val tomorrowKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(tomorrow.time)
        val data = readData(ctx)
        if (data.optBoolean("is_demo", false)) return

        val lessons = data.optJSONArray("lessons") ?: JSONArray()
        val tests = (0 until lessons.length()).mapNotNull { index ->
            lessons.optJSONObject(index)?.takeIf {
                it.optString("date") == tomorrowKey && isControlWork(it)
            }
        }.sortedBy { it.optString("time") }

        val homework = data.optJSONArray("hw") ?: JSONArray()
        val extras = runCatching { JSONObject(prefs.getString("extras", "{}") ?: "{}") }.getOrDefault(JSONObject())
        val customHomework = extras.optJSONArray("customHw") ?: JSONArray()
        val homeworkItems = (0 until homework.length()).mapNotNull { homework.optJSONObject(it) } +
            (0 until customHomework.length()).mapNotNull { customHomework.optJSONObject(it) }
        val prepTasks = homeworkItems.mapNotNull { item ->
            item.takeIf {
                it.optString("date") == tomorrowKey && isPreparationForAssessment(it)
            }
        }.sortedBy { it.optString("subject") }

        // No control work and no matching preparation text means no notification at all.
        if (tests.isEmpty() && prepTasks.isEmpty()) return

        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val lines = mutableListOf<String>()
        tests.take(4).forEach { lesson ->
            val time = lesson.optString("time").take(5)
            val subject = lesson.optString("subject").ifBlank { "Предмет" }
            val topic = lesson.optString("topic")
            val assessment = lesson.optString("assessment").ifBlank { "Контрольная / самостоятельная" }
            lines.add(listOf(time, subject, assessment, topic).filter { it.isNotBlank() }.joinToString(" · "))
        }
        prepTasks.take(4).forEach { task ->
            val subject = task.optString("subject").ifBlank { "Домашнее задание" }
            val text = task.optString("text").ifBlank { task.optString("description") }
            lines.add("Подготовка · " + subject + if (text.isNotBlank()) " · " + text else "")
        }
        val body = lines.take(6).joinToString("\n") +
            if (tests.size + prepTasks.size > 6) "\nИ ещё: " + (tests.size + prepTasks.size - 6) else ""

        val title = when {
            tests.isNotEmpty() && prepTasks.isNotEmpty() -> "Завтра контрольная и подготовка"
            tests.size == 1 -> "Завтра контрольная: " + tests.first().optString("subject", "Предмет")
            tests.size > 1 -> "Завтра контрольные · " + tests.size
            prepTasks.size == 1 -> "Не забудь подготовиться к самостоятельной"
            else -> "Завтра нужна подготовка · " + prepTasks.size
        }

        prefs.edit().putString("last_control_alert_date", todayKey).apply()
        showNotification(ctx, title, body, CONTROL_CHANNEL, 14001)
    }

    private fun isPreparationForAssessment(task: JSONObject): Boolean {
        val text = listOf(
            task.optString("text"),
            task.optString("description"),
            task.optString("homework"),
            task.optString("title")
        ).filter { it.isNotBlank() }.joinToString(" ")
        if (text.isBlank()) return false
        val target = "((самостоят\\w*|самостоял\\w*)|контрольн\\w*|проверочн\\w*|тест\\w*|к\\s*[/\\\\.]\\s*р\\.?|\\bкр\\b|\\bкт\\b)"
        val preparation = "(подготов\\w*|повтор\\w*|выуч\\w*|прореш\\w*|разобрать|повторить)"
        return Regex("(?i)" + preparation + ".{0,90}" + target + "|" + target + ".{0,90}" + preparation)
            .containsMatchIn(text)
    }

    private fun isControlWork(lesson: JSONObject): Boolean {
        if (lesson.optBoolean("is_control", false) || lesson.optBoolean("is_test", false) || lesson.optBoolean("test", false)) return true
        val values = listOf(
            lesson.optString("assessment"),
            lesson.optString("control"),
            lesson.optString("control_type"),
            lesson.optString("event_type"),
            lesson.optString("title")
        )
        val pattern = Regex(
            "(?i)(контрольн\\w*|к\\s*[/\\\\.]\\s*р\\.?|\\bкр\\b|\\bкт\\b|самостоятельн\\w*|проверочн\\w*|тест\\w*|диктант\\w*|экзамен\\w*|зач[её]т\\w*|quiz|exam|test)"
        )
        return values.any { it.isNotBlank() && pattern.containsMatchIn(it) }
    }

    private fun readData(context: Context): JSONObject {
        val prefs = context.getSharedPreferences("d", Context.MODE_PRIVATE)
        return runCatching { JSONObject(prefs.getString("data", "{}") ?: "{}") }
            .getOrDefault(JSONObject())
    }

    fun showLessonNotification(context: Context, intent: Intent) {
        val subject = intent.getStringExtra("subject").orEmpty().ifBlank { "Урок" }
        val time = intent.getStringExtra("time").orEmpty()
        val room = intent.getStringExtra("room").orEmpty()
        val minutes = intent.getIntExtra("minutes", 10)
        val smart = intent.getBooleanExtra("smartAlarm", false)
        val details = if (smart) {
            "Первый урок в ${time.ifBlank { "скоро" }}. Проверь портфель, заряд и дорогу."
        } else {
            "Начало в " + time.ifBlank { "скоро" } +
                if (room.isNotBlank()) " · кабинет " + room else ""
        }
        showNotification(
            context,
            if (smart) "Пора собираться: ${subject}" else "Через " + minutes + " мин: " + subject,
            details,
            LESSON_CHANNEL,
            if (smart) SMART_ALARM_REQUEST_ID else (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        )
        if (smart) scheduleSmartAlarm(context)
    }

    private fun showNotification(
        context: Context,
        title: String,
        details: String,
        channelId: String,
        notificationId: Int
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val channelName = if (channelId == CONTROL_CHANNEL) {
                "Контрольные работы"
            } else {
                "Напоминания об уроках"
            }
            val channel = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = if (channelId == CONTROL_CHANNEL) {
                    "Напоминания о контрольных на следующий учебный день"
                } else {
                    "Уведомления перед началом школьных уроков"
                }
            }
            manager.createNotificationChannel(channel)
        }

        val openApp = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            context, 8100, openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(details)
            .setStyle(Notification.BigTextStyle().bigText(details))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .build()
        manager.notify(notificationId, notification)
    }
}

class LessonReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        DiaryReminders.showLessonNotification(context, intent)
    }
}

class DailyControlReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        DiaryReminders.checkTomorrowControlAndNotify(context)
        DiaryReminders.scheduleControlCheck(context)
    }
}

class ReminderBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            DiaryReminders.schedule(context)
            DiaryWidget.updateAll(context)
        }
    }
}
