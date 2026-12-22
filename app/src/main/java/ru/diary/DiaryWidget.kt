package ru.diary
import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.widget.RemoteViews
import org.json.*
import java.time.LocalDate

class DiaryWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        val data = JSONObject(c.getSharedPreferences("d", 0).getString("data", "{}")!!)
        val all = data.optJSONArray("lessons") ?: JSONArray()
        val today = (0 until all.length()).map { all.getJSONObject(it) }
            .filter { it.optString("date") == LocalDate.now().toString() }
        val text = today.joinToString("\n") { "${it.optString("time")}  ${it.optString("subject")}  ${it.optString("room")}" }
        val v = RemoteViews(c.packageName, R.layout.widget)
        v.setTextViewText(R.id.body, text.ifEmpty { "Нет загруженных уроков на сегодня" })
        v.setOnClickPendingIntent(R.id.root, PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        ids.forEach { m.updateAppWidget(it, v) }
    }
}
