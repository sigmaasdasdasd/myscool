package ru.diary
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Bundle
import android.webkit.*
import android.webkit.CookieManager
import org.json.*
import java.net.*
import java.time.*
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var login: WebView? = null
    private val prefs by lazy { getSharedPreferences("d", 0) }
    private val apiUrls = mutableSetOf<String>()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "App")
        web.loadUrl("file:///android_asset/index.html")
        setContentView(web)
    }

    inner class Bridge {
        @JavascriptInterface fun data(): String = prefs.getString("data", "{}")!!
        @JavascriptInterface fun login() = runOnUiThread { openLogin() }
        @JavascriptInterface fun sync() { thread { load() } }
    }

    private fun openLogin() {
        apiUrls.clear()
        val w = WebView(this)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.webViewClient = object : WebViewClient() {
            override fun doUpdateVisitedHistory(v: WebView, url: String, r: Boolean) = check()
            override fun onPageFinished(v: WebView, url: String) = check()
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val u = r.url.toString()
                if (!u.endsWith(".js") && !u.endsWith(".css") && !u.endsWith(".png") && !u.endsWith(".svg") && !u.endsWith(".woff2")) {
                    if (u.contains("edurb.ru") || u.contains("/api/") || u.contains("family") || u.contains("profile") || u.contains("marks") || u.contains("events")) {
                        apiUrls.add(u.substringBefore("?"))
                    }
                }
                return super.shouldInterceptRequest(v, r)
            }
        }
        login = w
        setContentView(w)
        w.loadUrl("https://edurb.ru")
    }

    private fun check() {
        val cookies = CookieManager.getInstance().getCookie("https://edurb.ru") ?: return
        val token = cookies.split("; ").firstOrNull { it.startsWith("aupd_token=") }?.substringAfter("=") ?: return
        if (login == null) return
        prefs.edit().putString("token", token).apply()
    }

    private fun closeLogin() { login = null; setContentView(web) }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (login != null) {
            val found = apiUrls.joinToString("\n")
            android.app.AlertDialog.Builder(this)
                .setTitle("Найденные адреса")
                .setMessage(found.ifEmpty { "Пусто" })
                .setPositiveButton("Копировать") { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("urls", found))
                    closeLogin()
                }
                .setNegativeButton("Закрыть") { _, _ -> closeLogin() }
                .show()
        } else super.onBackPressed()
    }

    private fun get(path: String, profile: String = ""): JSONObject {
        val token = prefs.getString("token", "")!!
        val c = URL("https://edurb.ru$path").openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 15000
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("auth-token", token)
        c.setRequestProperty("X-mes-subsystem", "familyweb")
        if (profile.isNotEmpty()) c.setRequestProperty("Profile-Id", profile)
        if (c.responseCode != 200) error("Ошибка ${c.responseCode} на $path")
        return JSONObject(c.inputStream.bufferedReader().readText())
    }

    private fun JSONArray?.objects() = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
    private fun JSONObject.first(vararg keys: String) = keys.map { if (isNull(it)) "" else optString(it) }.firstOrNull { it.isNotEmpty() } ?: ""

    private fun load() {
        try {
            val p = get("/api/family/web/v1/profile")
            val me = p.getJSONObject("profile")
            val child = p.getJSONArray("children").getJSONObject(0)
            val pid = me.getString("id")
            val sid = child.getString("id")
            val now = LocalDate.now()
            val monday = now.with(DayOfWeek.MONDAY)
            val events = get("/api/eventcalendar/v1/api/events?person_ids=${child.getString("contingent_guid")}&begin_date=$monday&end_date=${monday.plusDays(13)}&expand=homework,marks", pid)
            val lessons = events.optJSONArray("response").objects().sortedBy { it.optString("start_at") }.map {
                JSONObject().put("date", it.optString("start_at").take(10))
                    .put("time", it.optString("start_at").drop(11).take(5))
                    .put("subject", it.first("subject_name", "title"))
                    .put("room", it.first("room_number", "room_name"))
            }
            val marks = get("/api/family/web/v1/marks?student_id=$sid&from=${now.minusDays(30)}&to=$now", pid)
                .optJSONArray("payload").objects().sortedByDescending { it.optString("date") }.map {
                    JSONObject().put("date", it.optString("date")).put("subject", it.first("subject_name")).put("value", it.first("value"))
                }
            val hw = get("/api/family/web/v1/homeworks?student_id=$sid&from=$now&to=${now.plusDays(14)}", pid)
                .optJSONArray("payload").objects().map {
                    JSONObject().put("date", it.first("date", "date_prepared_for").take(10))
                        .put("subject", it.first("subject_name")).put("text", it.first("description", "homework"))
                }
            val data = JSONObject()
                .put("name", "${me.first("first_name")} ${me.first("last_name")}".trim())
                .put("lessons", JSONArray(lessons)).put("marks", JSONArray(marks)).put("hw", JSONArray(hw))
            prefs.edit().putString("data", data.toString()).apply()
            val m = AppWidgetManager.getInstance(this)
            DiaryWidget().onUpdate(this, m, m.getAppWidgetIds(ComponentName(this, DiaryWidget::class.java)))
            js("render();toast('Обновлено')")
        } catch (e: Exception) {
            js("toast(${JSONObject.quote(e.message ?: "Нет связи")})")
        }
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }
}
