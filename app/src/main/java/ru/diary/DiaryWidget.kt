package ru.diary

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.min

class DiaryWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_TAB = "ru.diary.WIDGET_TAB"
        const val ACTION_REFRESH = "ru.diary.WIDGET_REFRESH"
        const val ACTION_PINNED = "ru.diary.WIDGET_PINNED"
        const val ACTION_TICK = "ru.diary.WIDGET_TICK"
        const val EXTRA_TAB = "tab"

        fun updateAll(ctx: Context, refreshing: Boolean = false) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, DiaryWidget::class.java))
            ids.forEach { mgr.updateAppWidget(it, buildViews(ctx, refreshing)) }
            NextLessonWidgetProvider.updateAll(ctx)
            HomeworkWidgetProvider.updateAll(ctx)
            val hasAnyWidget = ids.isNotEmpty() ||
                mgr.getAppWidgetIds(ComponentName(ctx, NextLessonWidgetProvider::class.java)).isNotEmpty() ||
                mgr.getAppWidgetIds(ComponentName(ctx, HomeworkWidgetProvider::class.java)).isNotEmpty()
            if (!hasAnyWidget) { cancelClockTick(ctx); return }
            scheduleClockTick(ctx)
        }

        private fun clockTickIntent(ctx: Context): PendingIntent {
            val intent = Intent(ctx, DiaryWidget::class.java).apply { action = ACTION_TICK }
            return PendingIntent.getBroadcast(ctx, 98, intent, piFlags())
        }

        private fun cancelClockTick(ctx: Context) {
            val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pending = clockTickIntent(ctx)
            alarm.cancel(pending)
            pending.cancel()
        }

        private fun scheduleClockTick(ctx: Context) {
            val prefs = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)
            val data = runCatching { JSONObject(prefs.getString("data", "{}") ?: "{}") }.getOrDefault(JSONObject())
            val lessons = data.optJSONArray("lessons").objects()
            val parser = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val now = System.currentTimeMillis()
            var active = false
            var nextStart = Long.MAX_VALUE
            for (lesson in lessons) {
                val date = lesson.optString("date")
                val time = lesson.optString("time")
                if (date.length != 10 || time.length < 5) continue
                val start = runCatching { parser.parse(date + " " + time.take(5))?.time ?: 0L }.getOrDefault(0L)
                if (start <= 0L) continue
                val startMin = toMinutes(time)
                val rawEnd = toMinutes(lesson.optString("end_time"))
                val endMin = if (rawEnd > startMin) rawEnd else startMin + 40
                val end = start + (endMin - startMin).coerceAtLeast(1) * 60_000L
                if (now in start until end) active = true
                if (start > now && start < nextStart) nextStart = start
            }
            val nextAt = when {
                active -> (now / 60_000L + 1L) * 60_000L
                nextStart != Long.MAX_VALUE -> if (nextStart - now <= 3_600_000L) (now / 60_000L + 1L) * 60_000L else nextStart - 3_600_000L
                else -> 0L
            }
            val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pending = clockTickIntent(ctx)
            if (nextAt <= now || nextAt == 0L) { alarm.cancel(pending); return }
            runCatching { alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pending) }
        }

        private fun piFlags(): Int =
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

        private fun tabIntent(ctx: Context, tab: String, reqCode: Int): PendingIntent {
            val i = Intent(ctx, DiaryWidget::class.java).apply {
                action = ACTION_TAB
                putExtra(EXTRA_TAB, tab)
            }
            return PendingIntent.getBroadcast(ctx, reqCode, i, piFlags())
        }

        private fun quickActionIntent(
            ctx: Context,
            requestCode: Int,
            tab: String? = null,
            page: String? = null,
            startFocus: Boolean = false
        ): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (!tab.isNullOrBlank()) putExtra("open_tab", tab)
                if (!page.isNullOrBlank()) putExtra("open_more", page)
                if (startFocus) putExtra("start_focus", true)
            }
            return PendingIntent.getActivity(ctx, requestCode, i, piFlags())
        }

        private fun refreshIntent(ctx: Context): PendingIntent {
            val i = Intent(ctx, DiaryWidget::class.java).apply { action = ACTION_REFRESH }
            return PendingIntent.getBroadcast(ctx, 99, i, piFlags())
        }

        private fun openAppIntent(ctx: Context): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(ctx, 1, i, piFlags())
        }

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

        private fun toMinutes(hhmm: String): Int {
            if (hhmm.length < 5) return -1
            val h = hhmm.substring(0, 2).toIntOrNull() ?: return -1
            val m = hhmm.substring(3, 5).toIntOrNull() ?: return -1
            return h * 60 + m
        }

        private fun gradeColor(v: Int): Int = when {
            v >= 5 -> Color.parseColor("#C8FF00")
            v == 4 -> Color.parseColor("#4D8BFF")
            v == 3 -> Color.parseColor("#FFB321")
            else -> Color.parseColor("#FF5A3C")
        }

        private fun drawGpaRing(gpa: Double, hasData: Boolean): Bitmap {
            val size = 192
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val stroke = 18f
            val pad = stroke / 2f + 10f
            val oval = RectF(pad, pad, size - pad, size - pad)

            val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = stroke
                color = Color.parseColor("#E1DCD2")
                strokeCap = Paint.Cap.ROUND
            }
            c.drawArc(oval, 0f, 360f, false, track)

            if (hasData) {
                val frac = ((gpa - 2.0) / 3.0).coerceIn(0.06, 1.0).toFloat()
                val arcColor = when {
                    gpa >= 4.5 -> Color.parseColor("#111216")
                    gpa >= 3.5 -> Color.parseColor("#2A62FF")
                    gpa >= 2.5 -> Color.parseColor("#E08B00")
                    else -> Color.parseColor("#E84125")
                }
                if (gpa >= 4.5) {
                    val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = stroke + 6f
                        color = Color.parseColor("#C8FF00")
                        strokeCap = Paint.Cap.ROUND
                    }
                    c.drawArc(oval, -90f, 360f * frac, false, glow)
                }
                val active = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = stroke - if (gpa >= 4.5) 4f else 0f
                    color = arcColor
                    strokeCap = Paint.Cap.ROUND
                }
                c.drawArc(oval, -90f, 360f * frac, false, active)
            }

            val mainTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#111216")
                textSize = if (hasData) 46f else 36f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }
            c.drawText(
                if (hasData) String.format(Locale.US, "%.2f", gpa) else "—",
                size / 2f,
                size / 2f + 10f,
                mainTxt
            )

            val subTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#6E6B64")
                textSize = 18f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            c.drawText("СР. БАЛЛ", size / 2f, size / 2f + 36f, subTxt)
            return bmp
        }

        private fun drawMarksSpark(recent: List<Int>): Bitmap {
            val w = 380
            val h = 76
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val slots = min(recent.size, 10)
            if (slots == 0) {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#4D525E")
                    textSize = 18f
                    typeface = Typeface.MONOSPACE
                }
                c.drawText("Оценок пока нет", 4f, h / 2f + 6f, p)
                return bmp
            }

            val items = recent.take(slots).reversed()
            val gap = 10f
            val barW = (w - gap * (10 - 1)) / 10f
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 19f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }
            val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val startX = (10 - items.size) * (barW + gap)

            items.forEachIndexed { idx, v ->
                val x = startX + idx * (barW + gap)
                val barH = when {
                    v >= 5 -> h - 8f
                    v == 4 -> h * 0.78f
                    v == 3 -> h * 0.56f
                    else -> h * 0.38f
                }
                val top = h - barH
                barPaint.color = gradeColor(v)
                c.drawRoundRect(RectF(x, top, x + barW, h.toFloat()), 10f, 10f, barPaint)
                labelPaint.color = if (v >= 5 || v == 3) Color.parseColor("#0D0E12") else Color.WHITE
                c.drawText(v.toString(), x + barW / 2f, h - 9f, labelPaint)
            }
            return bmp
        }

        fun buildViews(ctx: Context, refreshing: Boolean): RemoteViews {
            val prefs = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)
            val raw = prefs.getString("data", "{}").orEmpty()
            val data = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            val tab = prefs.getString("widget_tab", "lessons") ?: "lessons"
            val doneIds = runCatching {
                val arr = JSONArray(prefs.getString("done_hw", "[]"))
                (0 until arr.length()).map { arr.optString(it) }.toSet()
            }.getOrDefault(emptySet())

            val lessons = data.optJSONArray("lessons").objects()
            val marks = data.optJSONArray("marks").objects()
            val custom = runCatching { JSONObject(prefs.getString("extras", "{}") ?: "{}") }.getOrDefault(JSONObject()).optJSONArray("customHw")
            val hw = (data.optJSONArray("hw").objects() + custom.objects())
                .filter { it.optString("id") !in doneIds }.sortedBy { it.optString("date") }

            val numericMarks = marks.filter { !it.optBoolean("is_point", false) }
                .mapNotNull { m ->
                    val v = m.optString("value").toIntOrNull()
                    if (v != null && v in 1..5) v to m.optInt("weight", 1).coerceAtLeast(1) else null
                }
            val totalW = numericMarks.sumOf { it.second }
            val gpa = if (totalW > 0) numericMarks.sumOf { it.first * it.second }.toDouble() / totalW else 0.0

            val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val ruShort = SimpleDateFormat("E, d MMM", Locale("ru"))
            val todayCal = Calendar.getInstance()
            val todayStr = iso.format(todayCal.time)
            val nowMin = todayCal.get(Calendar.HOUR_OF_DAY) * 60 + todayCal.get(Calendar.MINUTE)

            val todayLessons = lessons.filter { it.optString("date") == todayStr }
                .sortedBy { it.optString("time") }
            val currentIdx = todayLessons.indexOfFirst { l ->
                val s = toMinutes(l.optString("time"))
                val e = toMinutes(l.optString("end_time")).let { if (it > s) it else s + 40 }
                s >= 0 && nowMin in s until e
            }
            val nextTodayIdx = todayLessons.indexOfFirst { l -> toMinutes(l.optString("time")) > nowMin }

            val upcomingDate = when {
                currentIdx >= 0 || nextTodayIdx >= 0 -> todayStr
                else -> lessons.map { it.optString("date") }.filter { it > todayStr }.minOrNull() ?: todayStr
            }
            val dayLessons = lessons.filter { it.optString("date") == upcomingDate }
                .sortedBy { it.optString("time") }

            val views = RemoteViews(ctx.packageName, R.layout.widget)
            val widgetAccent = runCatching { Color.parseColor(prefs.getString("widget_accent", "#C8FF00") ?: "#C8FF00") }.getOrDefault(Color.parseColor("#C8FF00"))
            val widgetStyle = prefs.getString("widget_style", "dark") ?: "dark"
            val showGpa = prefs.getBoolean("widget_show_gpa", true)
            val showNext = prefs.getBoolean("widget_show_next", true)
            views.setTextColor(R.id.w_btn_refresh, widgetAccent)
            views.setTextColor(R.id.w_next_lesson, widgetAccent)
            views.setViewVisibility(R.id.w_gpa_ring, if (showGpa) View.VISIBLE else View.GONE)
            views.setInt(R.id.widget_root, "setBackgroundResource", if (widgetStyle == "glass") R.drawable.widget_glass else R.drawable.widget_bg)
            if (widgetStyle == "light") {
                views.setInt(R.id.widget_root, "setBackgroundColor", Color.parseColor("#E9EDF4"))
                views.setInt(R.id.w_hero, "setBackgroundColor", Color.parseColor("#FFFFFF"))
                views.setTextColor(R.id.w_hero_title, Color.parseColor("#111827"))
            }
            views.setOnClickPendingIntent(R.id.widget_root, openAppIntent(ctx))
            views.setOnClickPendingIntent(R.id.w_btn_refresh, refreshIntent(ctx))
            views.setOnClickPendingIntent(R.id.w_tab_lessons, tabIntent(ctx, "lessons", 10))
            views.setOnClickPendingIntent(R.id.w_tab_hw, tabIntent(ctx, "hw", 11))
            views.setOnClickPendingIntent(R.id.w_tab_marks, tabIntent(ctx, "marks", 12))
            views.setOnClickPendingIntent(R.id.w_quick_hw, quickActionIntent(ctx, 131, tab = "hw"))
            views.setOnClickPendingIntent(R.id.w_quick_focus, quickActionIntent(ctx, 132, page = "ai", startFocus = true))

            when {
                lessons.isEmpty() && marks.isEmpty() -> {
                    views.setTextViewText(R.id.w_status_pill, "● НЕ ВОШЛИ")
                    views.setTextViewText(R.id.w_hero_title, "Открой\nДневник")
                    views.setTextViewText(R.id.w_hero_sub, "dnevnik.edurb.ru")
                    views.setTextViewText(R.id.w_hero_topic, "")
                    views.setViewVisibility(R.id.w_hero_topic, View.GONE)
                    views.setTextViewText(R.id.w_next_lesson, "")
                    views.setViewVisibility(R.id.w_next_lesson, View.GONE)
                    views.setViewVisibility(R.id.w_hero_progress, View.GONE)
                }
                currentIdx >= 0 -> {
                    val cur = todayLessons[currentIdx]
                    val s = toMinutes(cur.optString("time"))
                    val e = toMinutes(cur.optString("end_time")).let { if (it > s) it else s + 40 }
                    val left = (e - nowMin).coerceAtLeast(1)
                    val pct = (((nowMin - s).toFloat() / (e - s).coerceAtLeast(1)) * 100f).toInt().coerceIn(0, 100)
                    val room = cur.optString("room").let { if (it.isNotEmpty()) " · к.$it" else "" }
                    views.setTextViewText(R.id.w_status_pill, "● СЕЙЧАС · $left м")
                    views.setTextViewText(R.id.w_hero_title, cur.optString("subject"))
                    views.setTextViewText(R.id.w_hero_sub, cur.optString("time") + room)
                    val topic = cur.optString("topic")
                    views.setTextViewText(R.id.w_hero_topic, if (topic.isBlank()) "" else "ТЕМА · " + topic)
                    views.setViewVisibility(R.id.w_hero_topic, if (topic.isBlank()) View.GONE else View.VISIBLE)
                    val nextLesson = todayLessons.getOrNull(currentIdx + 1)
                    views.setTextViewText(R.id.w_next_lesson, if (nextLesson != null) "ДАЛЕЕ · " + nextLesson.optString("time") + " " + nextLesson.optString("subject") else "ПОСЛЕ ЭТОГО УРОКА ЗАНЯТИЙ НЕТ")
                    views.setTextColor(R.id.w_next_lesson, widgetAccent)
                    views.setViewVisibility(R.id.w_next_lesson, if (showNext) View.VISIBLE else View.GONE)
                    views.setViewVisibility(R.id.w_hero_progress, View.VISIBLE)
                    views.setProgressBar(R.id.w_hero_progress, 100, pct, false)
                }
                nextTodayIdx >= 0 -> {
                    val nxt = todayLessons[nextTodayIdx]
                    val s = toMinutes(nxt.optString("time"))
                    val wait = (s - nowMin).coerceAtLeast(1)
                    val room = nxt.optString("room").let { if (it.isNotEmpty()) " · к.$it" else "" }
                    views.setTextViewText(R.id.w_status_pill, "● ЧЕРЕЗ $wait МИН")
                    views.setTextViewText(R.id.w_hero_title, nxt.optString("subject"))
                    views.setTextViewText(R.id.w_hero_sub, nxt.optString("time") + room)
                    val topic = nxt.optString("topic")
                    views.setTextViewText(R.id.w_hero_topic, if (topic.isBlank()) "" else "ТЕМА · " + topic)
                    views.setViewVisibility(R.id.w_hero_topic, if (topic.isBlank()) View.GONE else View.VISIBLE)
                    val afterNext = todayLessons.getOrNull(nextTodayIdx + 1)
                    views.setTextViewText(R.id.w_next_lesson, if (afterNext != null) "ПОТОМ · " + afterNext.optString("time") + " " + afterNext.optString("subject") else "ЭТО ПЕРВЫЙ И ПОСЛЕДНИЙ УРОК")
                    views.setTextColor(R.id.w_next_lesson, widgetAccent)
                    views.setViewVisibility(R.id.w_next_lesson, if (showNext) View.VISIBLE else View.GONE)
                    views.setViewVisibility(R.id.w_hero_progress, View.GONE)
                }
                dayLessons.isNotEmpty() -> {
                    val first = dayLessons.first()
                    val dateLbl = runCatching {
                        ruShort.format(iso.parse(upcomingDate)!!).replace(".", "").uppercase(Locale("ru"))
                    }.getOrDefault(upcomingDate)
                    views.setTextViewText(R.id.w_status_pill, "● $dateLbl")
                    views.setTextViewText(R.id.w_hero_title, first.optString("subject"))
                    views.setTextViewText(R.id.w_hero_sub, first.optString("time") + " · " + dayLessons.size + " ур.")
                    val topic = first.optString("topic")
                    views.setTextViewText(R.id.w_hero_topic, if (topic.isBlank()) "" else "ТЕМА · " + topic)
                    views.setViewVisibility(R.id.w_hero_topic, if (topic.isBlank()) View.GONE else View.VISIBLE)
                    val afterFirst = dayLessons.getOrNull(1)
                    views.setTextViewText(R.id.w_next_lesson, if (afterFirst != null) "ПОТОМ · " + afterFirst.optString("time") + " " + afterFirst.optString("subject") else "РАСПИСАНИЕ НА ЭТОТ ДЕНЬ")
                    views.setTextColor(R.id.w_next_lesson, widgetAccent)
                    views.setViewVisibility(R.id.w_next_lesson, if (showNext) View.VISIBLE else View.GONE)
                    views.setViewVisibility(R.id.w_hero_progress, View.GONE)
                }
                else -> {
                    views.setTextViewText(R.id.w_status_pill, "● СВОБОДНО")
                    views.setTextViewText(R.id.w_hero_title, "Уроков нет")
                    views.setTextViewText(R.id.w_hero_sub, hw.size.toString() + " ДЗ впереди")
                    views.setTextViewText(R.id.w_hero_topic, "")
                    views.setViewVisibility(R.id.w_hero_topic, View.GONE)
                    views.setTextViewText(R.id.w_next_lesson, "СЛЕДУЮЩИЙ УРОК НЕ ЗАПЛАНИРОВАН")
                    views.setViewVisibility(R.id.w_next_lesson, View.VISIBLE)
                    views.setViewVisibility(R.id.w_hero_progress, View.GONE)
                }
            }

            views.setImageViewBitmap(R.id.w_gpa_ring, drawGpaRing(gpa, totalW > 0))
            views.setImageViewBitmap(R.id.w_marks_chart, drawMarksSpark(numericMarks.map { it.first }))

            fun styleTab(id: Int, active: Boolean) {
                views.setInt(id, "setBackgroundResource", if (active) R.drawable.widget_tab_active else R.drawable.widget_tab_idle)
                views.setTextColor(id, Color.parseColor(if (active) "#0D0E12" else "#A2A8B4"))
            }
            styleTab(R.id.w_tab_lessons, tab == "lessons")
            styleTab(R.id.w_tab_hw, tab == "hw")
            styleTab(R.id.w_tab_marks, tab == "marks")

            views.setTextViewText(R.id.w_btn_refresh, if (refreshing) "…" else "↻")
            val upd = data.optLong("updated_at", 0L)
            views.setTextViewText(
                R.id.w_updated,
                if (upd > 0L) SimpleDateFormat("HH:mm", Locale.US).format(Date(upd)) else "--:--"
            )

            val rowIds = listOf(
                Triple(R.id.w_row_1, R.id.w_row_1_left, Pair(R.id.w_row_1_title, R.id.w_row_1_right)),
                Triple(R.id.w_row_2, R.id.w_row_2_left, Pair(R.id.w_row_2_title, R.id.w_row_2_right)),
                Triple(R.id.w_row_3, R.id.w_row_3_left, Pair(R.id.w_row_3_title, R.id.w_row_3_right)),
                Triple(R.id.w_row_4, R.id.w_row_4_left, Pair(R.id.w_row_4_title, R.id.w_row_4_right))
            )

            data class RowItem(val left: String, val leftColor: Int, val title: String, val right: String, val active: Boolean)
            val rows: List<RowItem>
            val heading: String

            when (tab) {
                "hw" -> {
                    heading = if (hw.isEmpty()) "ВСЁ СДЕЛАНО" else "ОСТАЛОСЬ ДЗ · ${hw.size}"
                    rows = hw.take(4).map { h ->
                        val d = h.optString("date").let { ds ->
                            runCatching { SimpleDateFormat("dd.MM", Locale.US).format(iso.parse(ds)!!) }.getOrDefault(ds.takeLast(5))
                        }
                        RowItem(d, Color.parseColor("#FF5A3C"), h.optString("subject"), h.optString("text"), false)
                    }
                }
                "marks" -> {
                    heading = "ПОСЛЕДНИЕ ОЦЕНКИ"
                    rows = marks.take(4).map { m ->
                        val vStr = m.optString("value")
                        val vInt = vStr.toIntOrNull()
                        val col = if (vInt != null) gradeColor(vInt) else Color.parseColor("#B8BDC7")
                        val w = m.optInt("weight", 1)
                        val rTxt = if (w > 1) "×$w ${m.optString("date").takeLast(5)}" else m.optString("date").takeLast(5)
                        RowItem(vStr, col, m.optString("subject"), rTxt, false)
                    }
                }
                else -> {
                    val dLbl = runCatching {
                        ruShort.format(iso.parse(upcomingDate)!!).replace(".", "")
                    }.getOrDefault(upcomingDate)
                    heading = if (dayLessons.isEmpty()) "РАСПИСАНИЕ" else "$dLbl · ${dayLessons.size} ур."
                    val offset = when {
                        upcomingDate == todayStr && currentIdx >= 0 -> currentIdx + 1
                        upcomingDate == todayStr && nextTodayIdx >= 0 -> nextTodayIdx + 1
                        else -> 0
                    }
                    rows = dayLessons.drop(offset).take(4).mapIndexed { i, l ->
                        val isNow = upcomingDate == todayStr && currentIdx >= 0 && i == 0
                        val room = l.optString("room").let { if (it.isNotEmpty()) "к.$it" else "" }
                        RowItem(
                            l.optString("time"),
                            Color.parseColor(if (isNow) "#C8FF00" else "#8E95A2"),
                            l.optString("subject"),
                            room,
                            isNow
                        )
                    }
                }
            }

            views.setTextViewText(R.id.w_rows_title, heading.uppercase(Locale("ru")))
            if (rows.isEmpty()) {
                views.setViewVisibility(R.id.w_empty, View.VISIBLE)
                views.setTextViewText(
                    R.id.w_empty,
                    when (tab) {
                        "hw" -> "Домашних заданий нет — отдыхаем!"
                        "marks" -> "Новых оценок пока нет"
                        else -> if (upcomingDate == todayStr && (currentIdx >= 0 || nextTodayIdx >= 0)) "После следующего урока больше занятий нет" else "Нажмите, чтобы войти или включить демо"
                    }
                )
            } else {
                views.setViewVisibility(R.id.w_empty, View.GONE)
            }

            rowIds.forEachIndexed { idx, (containerId, leftId, titleRight) ->
                val item = rows.getOrNull(idx)
                if (item == null) {
                    views.setViewVisibility(containerId, View.GONE)
                } else {
                    views.setViewVisibility(containerId, View.VISIBLE)
                    views.setInt(
                        containerId,
                        "setBackgroundResource",
                        if (item.active) R.drawable.widget_row_active else R.drawable.widget_row_bg
                    )
                    views.setTextViewText(leftId, item.left)
                    views.setTextColor(leftId, item.leftColor)
                    views.setTextViewText(titleRight.first, item.title)
                    views.setTextViewText(titleRight.second, item.right)
                }
            }

            return views
        }
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        updateAll(ctx)
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        when (intent.action) {
            ACTION_TICK -> updateAll(ctx)
            ACTION_TAB -> {
                val tab = intent.getStringExtra(EXTRA_TAB) ?: return
                ctx.getSharedPreferences("d", Context.MODE_PRIVATE).edit().putString("widget_tab", tab).apply()
                updateAll(ctx)
            }
            ACTION_REFRESH -> {
                val pending = goAsync()
                updateAll(ctx, refreshing = true)
                thread {
                    try {
                        DiaryApi.sync(ctx)
                    } finally {
                        updateAll(ctx, refreshing = false)
                        runCatching { pending.finish() }
                    }
                }
            }
            ACTION_PINNED -> {
                updateAll(ctx)
                Toast.makeText(ctx, "Виджет добавлен на рабочий стол!", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
