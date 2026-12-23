package ru.diary

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Local change feed and rolling monthly snapshots. */
object StudyEvents {
    private const val EVENTS_KEY = "study_events"
    private const val ARCHIVE_KEY = "study_archive"

    fun events(context: Context): String =
        context.getSharedPreferences("d", Context.MODE_PRIVATE).getString(EVENTS_KEY, "[]") ?: "[]"

    fun archive(context: Context): String =
        context.getSharedPreferences("d", Context.MODE_PRIVATE).getString(ARCHIVE_KEY, "[]") ?: "[]"

    fun markSeen(context: Context) {
        val prefs = context.getSharedPreferences("d", Context.MODE_PRIVATE)
        val source = runCatching { JSONArray(prefs.getString(EVENTS_KEY, "[]") ?: "[]") }.getOrDefault(JSONArray())
        val updated = JSONArray()
        for (i in 0 until source.length()) {
            val item = source.optJSONObject(i) ?: continue
            item.put("seen", true)
            updated.put(item)
        }
        prefs.edit().putString(EVENTS_KEY, updated.toString()).apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences("d", Context.MODE_PRIVATE).edit().putString(EVENTS_KEY, "[]").apply()
    }

    fun recordSync(
        context: Context,
        previous: JSONObject,
        current: JSONObject,
        includeSchedule: Boolean,
        includeMarks: Boolean,
        includeHomework: Boolean
    ) {
        if (previous.optLong("updated_at", 0L) <= 0L ||
            previous.optBoolean("is_demo", false) || current.optBoolean("is_demo", false)
        ) {
            updateArchive(context, current)
            return
        }

        val prefs = context.getSharedPreferences("d", Context.MODE_PRIVATE)
        val stored = runCatching { JSONArray(prefs.getString(EVENTS_KEY, "[]") ?: "[]") }.getOrDefault(JSONArray())
        val additions = mutableListOf<JSONObject>()

        fun add(kind: String, title: String, message: String, date: String) {
            additions += JSONObject()
                .put("id", "study-${System.currentTimeMillis()}-${additions.size}")
                .put("kind", kind).put("title", title).put("message", message)
                .put("date", date).put("createdAt", System.currentTimeMillis()).put("seen", false)
        }

        if (includeSchedule) {
            fun lessonMap(data: JSONObject): Map<String, JSONObject> {
                val a = data.optJSONArray("lessons") ?: JSONArray()
                val out = linkedMapOf<String, JSONObject>()
                for (i in 0 until a.length()) {
                    val item = a.optJSONObject(i) ?: continue
                    val key = listOf(item.optString("date"), item.optString("time"), item.optString("subject")).joinToString("|")
                    if (key.isNotBlank()) out[key] = item
                }
                return out
            }
            val old = lessonMap(previous)
            val fresh = lessonMap(current)
            for ((key, item) in fresh) {
                val before = old[key]
                if (before == null) {
                    add("schedule", "Изменение расписания", "${item.optString("subject")} · ${item.optString("time")} · ${item.optString("date")}", item.optString("date"))
                } else {
                    val fields = listOf("room", "teacher", "topic", "end_time")
                    val changed = fields.filter { before.optString(it) != item.optString(it) }
                    if (changed.isNotEmpty()) {
                        val detail = buildString {
                            if ("room" in changed) append("Кабинет: ${before.optString("room").ifBlank { "—" }} → ${item.optString("room").ifBlank { "—" }}. ")
                            if ("teacher" in changed) append("Учитель изменён. ")
                            if ("topic" in changed) append("Изменилась тема. ")
                            if ("end_time" in changed) append("Изменилось время окончания.")
                        }.trim()
                        add("schedule", "Урок изменён: ${item.optString("subject")}", detail, item.optString("date"))
                    }
                }
            }
            for ((key, item) in old) {
                if (!fresh.containsKey(key) && item.optString("date") >= today()) {
                    add("schedule", "Урок исчез из расписания", "${item.optString("subject")} · ${item.optString("time")}", item.optString("date"))
                }
            }
        }

        if (includeMarks) {
            fun markKeys(data: JSONObject): Set<String> {
                val a = data.optJSONArray("marks") ?: JSONArray()
                return (0 until a.length()).mapNotNull { i ->
                    val item = a.optJSONObject(i) ?: return@mapNotNull null
                    listOf(item.optString("date"), item.optString("subject"), item.optString("value"), item.optString("comment")).joinToString("|")
                }.toSet()
            }
            val old = markKeys(previous)
            val a = current.optJSONArray("marks") ?: JSONArray()
            for (i in 0 until a.length()) {
                val item = a.optJSONObject(i) ?: continue
                val key = listOf(item.optString("date"), item.optString("subject"), item.optString("value"), item.optString("comment")).joinToString("|")
                if (key !in old && item.optString("date").isNotBlank()) {
                    add("grade", "Новая оценка: ${item.optString("value")}", item.optString("subject"), item.optString("date"))
                }
            }
        }

        if (includeHomework) {
            fun homeworkKeys(data: JSONObject): Set<String> {
                val a = data.optJSONArray("hw") ?: JSONArray()
                return (0 until a.length()).mapNotNull { i ->
                    val item = a.optJSONObject(i) ?: return@mapNotNull null
                    listOf(item.optString("date"), item.optString("subject"), item.optString("text")).joinToString("|")
                }.toSet()
            }
            val old = homeworkKeys(previous)
            val a = current.optJSONArray("hw") ?: JSONArray()
            for (i in 0 until a.length()) {
                val item = a.optJSONObject(i) ?: continue
                val key = listOf(item.optString("date"), item.optString("subject"), item.optString("text")).joinToString("|")
                if (key !in old) {
                    add("homework", "Новое домашнее задание", "${item.optString("subject")}: ${item.optString("text")}", item.optString("date"))
                }
            }
        }

        val merged = JSONArray()
        for (item in additions.asReversed()) merged.put(item)
        for (i in 0 until stored.length()) {
            val item = stored.optJSONObject(i) ?: continue
            if (merged.length() >= 100) break
            merged.put(item)
        }
        prefs.edit().putString(EVENTS_KEY, merged.toString()).apply()
        updateArchive(context, current)
    }

    private fun updateArchive(context: Context, data: JSONObject) {
        if (data.optBoolean("is_demo", false)) return
        val prefs = context.getSharedPreferences("d", Context.MODE_PRIVATE)
        val existing = runCatching { JSONArray(prefs.getString(ARCHIVE_KEY, "[]") ?: "[]") }.getOrDefault(JSONArray())
        val month = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
        val marks = data.optJSONArray("marks") ?: JSONArray()
        val homework = data.optJSONArray("hw") ?: JSONArray()
        val extras = runCatching { JSONObject(prefs.getString("extras", "{}") ?: "{}") }.getOrDefault(JSONObject())
        val customHomework = extras.optJSONArray("customHw") ?: JSONArray()
        val allHomework = JSONArray().apply {
            for (i in 0 until homework.length()) homework.optJSONObject(i)?.let { put(it) }
            for (i in 0 until customHomework.length()) customHomework.optJSONObject(i)?.let { put(it) }
        }
        val gradeCounts = JSONObject()
        val subjectSums = linkedMapOf<String, Pair<Int, Int>>()
        var gradeCount = 0
        for (i in 0 until marks.length()) {
            val item = marks.optJSONObject(i) ?: continue
            if (!item.optString("date").startsWith(month) || item.optBoolean("is_point", false)) continue
            val value = item.optString("value").toIntOrNull() ?: continue
            if (value !in 1..5) continue
            gradeCount++
            gradeCounts.put(value.toString(), gradeCounts.optInt(value.toString()) + 1)
            val subject = item.optString("subject").ifBlank { "Предмет" }
            val old = subjectSums[subject] ?: (0 to 0)
            val weight = item.optInt("weight", 1).coerceAtLeast(1)
            subjectSums[subject] = (old.first + value * weight) to (old.second + weight)
        }
        var homeworkCount = 0
        for (i in 0 until allHomework.length()) {
            val item = allHomework.optJSONObject(i) ?: continue
            if (item.optString("date").startsWith(month)) homeworkCount++
        }
        val subjects = JSONArray()
        subjectSums.forEach { (name, totals) ->
            subjects.put(JSONObject().put("name", name).put("average", if (totals.second > 0) totals.first.toDouble() / totals.second else 0.0))
        }
        val snapshot = JSONObject().put("month", month).put("capturedAt", System.currentTimeMillis())
            .put("gradeCount", gradeCount).put("grades", gradeCounts)
            .put("subjects", subjects).put("homeworkCount", homeworkCount)
        val out = JSONArray()
        var replaced = false
        for (i in 0 until existing.length()) {
            val item = existing.optJSONObject(i) ?: continue
            if (item.optString("month") == month) {
                out.put(snapshot)
                replaced = true
            } else out.put(item)
        }
        if (!replaced) out.put(snapshot)
        val trimmed = JSONArray()
        val start = (out.length() - 24).coerceAtLeast(0)
        for (i in start until out.length()) trimmed.put(out.getJSONObject(i))
        prefs.edit().putString(ARCHIVE_KEY, trimmed.toString()).apply()
    }

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
}
