package ru.diary

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

private object ExtraWidgetData {
    fun prefs(ctx: Context) = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)
    fun data(ctx: Context): JSONObject = runCatching {
        JSONObject(prefs(ctx).getString("data", "{}") ?: "{}")
    }.getOrDefault(JSONObject())
    fun done(ctx: Context): Set<String> = runCatching {
        val a = JSONArray(prefs(ctx).getString("done_hw", "[]") ?: "[]")
        (0 until a.length()).map { a.optString(it) }.toSet()
    }.getOrDefault(emptySet())
    fun color(ctx: Context): Int = runCatching {
        Color.parseColor(prefs(ctx).getString("widget_accent", "#C8FF00") ?: "#C8FF00")
    }.getOrDefault(Color.parseColor("#C8FF00"))
    fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(System.currentTimeMillis())
    fun minutes(value: String): Int {
        if (value.length < 5) return -1
        val h = value.substring(0, 2).toIntOrNull() ?: return -1
        val m = value.substring(3, 5).toIntOrNull() ?: return -1
        return h * 60 + m
    }
    fun openIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            ctx, 720, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
    fun objects(a: JSONArray?): List<JSONObject> =
        if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    fun isControl(item: JSONObject): Boolean {
        if (item.optBoolean("is_control", false) || item.optBoolean("is_test", false)) return true
        val text = listOf("assessment", "control", "topic", "title", "text", "description")
            .joinToString(" ") { item.optString(it) }
        return Regex("(?i)(контрольн\\w*|самостоятельн\\w*|проверочн\\w*|\\bкт\\b|\\bкр\\b|тест\\w*)")
            .containsMatchIn(text)
    }
}

class NextLessonWidgetProvider : AppWidgetProvider() {
    companion object {
        fun buildPreview(ctx: Context): RemoteViews = buildViews(ctx)

        fun updateAll(ctx: Context) {
            val manager = AppWidgetManager.getInstance(ctx)
            val component = ComponentName(ctx, NextLessonWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) ids.forEach { manager.updateAppWidget(it, buildViews(ctx)) }
        }

        private fun buildViews(ctx: Context): RemoteViews {
            val data = ExtraWidgetData.data(ctx)
            val lessons = ExtraWidgetData.objects(data.optJSONArray("lessons"))
            val today = ExtraWidgetData.isoNow()
            val cal = java.util.Calendar.getInstance()
            val now = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
            val todayList = lessons.filter { it.optString("date") == today }.sortedBy { it.optString("time") }
            val currentIndex = todayList.indexOfFirst { l ->
                val start = ExtraWidgetData.minutes(l.optString("time"))
                val endRaw = ExtraWidgetData.minutes(l.optString("end_time"))
                val end = if (endRaw > start) endRaw else start + 40
                start >= 0 && now in start until end
            }
            val nextIndex = todayList.indexOfFirst { ExtraWidgetData.minutes(it.optString("time")) > now }
            val current = if (currentIndex >= 0) todayList[currentIndex] else null
            val next = if (current != null) todayList.getOrNull(currentIndex + 1)
                else if (nextIndex >= 0) todayList[nextIndex]
                else lessons.filter { it.optString("date") > today }.sortedWith(
                    compareBy<JSONObject> { it.optString("date") }.thenBy { it.optString("time") }
                ).firstOrNull()

            val accent = ExtraWidgetData.color(ctx)
            val rv = RemoteViews(ctx.packageName, R.layout.widget_next)
            rv.setOnClickPendingIntent(R.id.next_widget_root, ExtraWidgetData.openIntent(ctx))
            rv.setInt(R.id.next_widget_root, "setBackgroundResource",
                if (ExtraWidgetData.prefs(ctx).getString("widget_style", "dark") == "glass") R.drawable.widget_glass else R.drawable.widget_bg)
            rv.setTextColor(R.id.next_widget_next, accent)
            if (ExtraWidgetData.prefs(ctx).getString("widget_style", "dark") == "light") {
                rv.setInt(R.id.next_widget_root, "setBackgroundColor", Color.parseColor("#E9EDF4"))
                rv.setTextColor(R.id.next_widget_subject, Color.parseColor("#111827"))
                rv.setTextColor(R.id.next_widget_time, Color.parseColor("#4B5563"))
                rv.setTextColor(R.id.next_widget_topic, Color.parseColor("#263244"))
            }

            if (current != null) {
                val start = ExtraWidgetData.minutes(current.optString("time"))
                val endRaw = ExtraWidgetData.minutes(current.optString("end_time"))
                val end = if (endRaw > start) endRaw else start + 40
                val percent = (((now - start).toFloat() / (end - start).coerceAtLeast(1)) * 100f).toInt().coerceIn(0, 100)
                rv.setTextViewText(R.id.next_widget_status, "СЕЙЧАС · " + (end - now).coerceAtLeast(0) + " МИН")
                rv.setTextViewText(R.id.next_widget_subject, current.optString("subject", "Текущий урок"))
                rv.setTextViewText(R.id.next_widget_time, current.optString("time") + " — " + if (endRaw > start) current.optString("end_time") else String.format(Locale.US, "%02d:%02d", end / 60, end % 60))
                rv.setTextViewText(R.id.next_widget_topic, current.optString("topic").takeIf { it.isNotBlank() }?.let { "ТЕМА · $it" } ?: "ТЕМА НЕ УКАЗАНА")
                rv.setProgressBar(R.id.next_widget_progress, 100, percent, false)
                rv.setViewVisibility(R.id.next_widget_progress, View.VISIBLE)
            } else if (next != null) {
                rv.setTextViewText(R.id.next_widget_status, if (next.optString("date") == today) "СЛЕДУЮЩИЙ УРОК" else "БЛИЖАЙШИЙ УРОК")
                rv.setTextViewText(R.id.next_widget_subject, next.optString("subject", "Урок"))
                rv.setTextViewText(R.id.next_widget_time, (next.optString("date") + " · " + next.optString("time")).trim(' ', '·'))
                rv.setTextViewText(R.id.next_widget_topic, next.optString("topic").takeIf { it.isNotBlank() }?.let { "ТЕМА · $it" } ?: "Пора собираться")
                rv.setViewVisibility(R.id.next_widget_progress, View.GONE)
            } else {
                rv.setTextViewText(R.id.next_widget_status, "СВОБОДНО")
                rv.setTextViewText(R.id.next_widget_subject, "Уроков больше нет")
                rv.setTextViewText(R.id.next_widget_time, "Можно отдыхать ✨")
                rv.setTextViewText(R.id.next_widget_topic, "Новый день — новые цели")
                rv.setViewVisibility(R.id.next_widget_progress, View.GONE)
            }
            val nextLabel = next?.let { "ДАЛЕЕ · " + it.optString("time") + " " + it.optString("subject") }
                ?: "СЛЕДУЮЩЕГО УРОКА НЕТ"
            rv.setTextViewText(R.id.next_widget_next, nextLabel)
            return rv
        }
    }

    override fun onUpdate(ctx: Context, manager: AppWidgetManager, ids: IntArray) {
        DiaryWidget.updateAll(ctx)
    }
}

class HomeworkWidgetProvider : AppWidgetProvider() {
    companion object {
        fun buildPreview(ctx: Context): RemoteViews = buildViews(ctx)

        fun updateAll(ctx: Context) {
            val manager = AppWidgetManager.getInstance(ctx)
            val component = ComponentName(ctx, HomeworkWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) ids.forEach { manager.updateAppWidget(it, buildViews(ctx)) }
        }

        private fun buildViews(ctx: Context): RemoteViews {
            val data = ExtraWidgetData.data(ctx)
            val done = ExtraWidgetData.done(ctx)
            val extras = runCatching {
                JSONObject(ExtraWidgetData.prefs(ctx).getString("extras", "{}") ?: "{}")
            }.getOrDefault(JSONObject())
            val all = ExtraWidgetData.objects(data.optJSONArray("hw")) +
                ExtraWidgetData.objects(extras.optJSONArray("customHw"))
            val todo = all.filter { it.optString("id") !in done }.sortedBy { it.optString("date") }
            val lessons = ExtraWidgetData.objects(data.optJSONArray("lessons"))
            val control = lessons.filter { it.optString("date") >= ExtraWidgetData.isoNow() && ExtraWidgetData.isControl(it) }
                .sortedWith(compareBy<JSONObject> { it.optString("date") }.thenBy { it.optString("time") })
                .firstOrNull()

            val rv = RemoteViews(ctx.packageName, R.layout.widget_homework)
            rv.setOnClickPendingIntent(R.id.homework_widget_root, ExtraWidgetData.openIntent(ctx))
            rv.setInt(R.id.homework_widget_root, "setBackgroundResource",
                if (ExtraWidgetData.prefs(ctx).getString("widget_style", "dark") == "glass") R.drawable.widget_glass else R.drawable.widget_bg)
            val accent = ExtraWidgetData.color(ctx)
            rv.setTextColor(R.id.homework_widget_count, accent)
            if (ExtraWidgetData.prefs(ctx).getString("widget_style", "dark") == "light") {
                rv.setInt(R.id.homework_widget_root, "setBackgroundColor", Color.parseColor("#E9EDF4"))
                rv.setTextColor(R.id.homework_widget_row1, Color.parseColor("#F4F1EA"))
                rv.setTextColor(R.id.homework_widget_row2, Color.parseColor("#F4F1EA"))
                rv.setTextColor(R.id.homework_widget_row3, Color.parseColor("#F4F1EA"))
                rv.setTextColor(R.id.homework_widget_hint, Color.parseColor("#4B5563"))
            }
            rv.setTextViewText(R.id.homework_widget_count, todo.size.toString() + " осталось")
            rv.setProgressBar(R.id.homework_widget_progress, all.size.coerceAtLeast(1), (all.size - todo.size), false)
            val ids = listOf(R.id.homework_widget_row1, R.id.homework_widget_row2, R.id.homework_widget_row3)
            ids.forEachIndexed { index, id ->
                val item = todo.getOrNull(index)
                if (item == null) {
                    rv.setViewVisibility(id, View.GONE)
                } else {
                    rv.setViewVisibility(id, View.VISIBLE)
                    val due = item.optString("date").takeLast(5)
                    rv.setTextViewText(id, "• " + item.optString("subject") + " · " + due + "\n" + item.optString("text"))
                }
            }
            if (todo.isEmpty()) {
                rv.setTextViewText(R.id.homework_widget_hint, "Всё выполнено. Отличная работа! ✨")
            } else {
                rv.setTextViewText(R.id.homework_widget_hint, todo.size.toString() + " заданий ждут. Закрой хотя бы одно сегодня.")
            }
            if (control != null) {
                rv.setViewVisibility(R.id.homework_widget_control, View.VISIBLE)
                rv.setTextViewText(
                    R.id.homework_widget_control,
                    "БЛИЖАЙШАЯ КОНТРОЛЬНАЯ · " + control.optString("date").takeLast(5) + " · " + control.optString("subject")
                )
                rv.setTextColor(R.id.homework_widget_control, Color.parseColor("#FFB16B"))
            } else {
                rv.setViewVisibility(R.id.homework_widget_control, View.GONE)
            }
            return rv
        }
    }

    override fun onUpdate(ctx: Context, manager: AppWidgetManager, ids: IntArray) {
        DiaryWidget.updateAll(ctx)
    }
}
