package ru.diary

import android.app.AlertDialog
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : FragmentActivity() {
    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private var loginWrap: LinearLayout? = null
    private var loginWeb: WebView? = null

    @Volatile private var loginHandled = false
    @Volatile private var capturedAuth = ""
    @Volatile private var capturedProfile = ""
    @Volatile private var capturedBase = ""

    private val apiUrls = java.util.Collections.synchronizedSet(linkedSetOf<String>())
    private val prefs by lazy { getSharedPreferences("d", MODE_PRIVATE) }
    private var lockedOverlay: LinearLayout? = null
    private var unlockedForForeground = false
    private var authInProgress = false
    private var pendingBackupPassword = ""

    companion object {
        private const val REQUEST_SCAN_IMAGE = 6501
        private const val REQUEST_BACKUP_EXPORT = 6502
        private const val REQUEST_BACKUP_IMPORT = 6503
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SessionSecretStore.load(this) // migrate old plaintext session into Android Keystore

        root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0E12"))
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(b.left, b.top, b.right, b.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(
                        insets.systemWindowInsetLeft,
                        insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight,
                        insets.systemWindowInsetBottom
                    )
                }
                insets
            }
        }

        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0E12"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            overScrollMode = View.OVER_SCROLL_NEVER
            addJavascriptInterface(Bridge(), "App")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    handleWidgetLaunch()
                }
            }
            loadUrl("file:///android_asset/index.html")
        }

        root.addView(
            web,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)
        // API 30+ needs a created DecorView before reading WindowInsetsController.
        applySystemBars(prefs.getString("theme", "noir") != "chalk")
        DiaryReminders.schedule(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("notification_permission_requested", false)
        ) {
            prefs.edit().putBoolean("notification_permission_requested", true).apply()
            window.decorView.post { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4202) }
        }
    }

    override fun onResume() {
        super.onResume()
        maybeLockApp()
        if (::web.isInitialized) js("if(window.render)render()")
        DiaryWidget.updateAll(this)
    }

    override fun onPause() {
        if (prefs.getBoolean("app_lock_enabled", false)) unlockedForForeground = false
        super.onPause()
    }

    private fun maybeLockApp() {
        if (!prefs.getBoolean("app_lock_enabled", false) || unlockedForForeground || !::root.isInitialized) return
        if (lockedOverlay == null) {
            lockedOverlay = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(28), dp(24), dp(28), dp(24))
                setBackgroundColor(Color.parseColor("#080B12"))
                addView(TextView(this@MainActivity).apply {
                    text = "ДНЕВНИК ЗАЩИЩЁН"
                    setTextColor(Color.WHITE)
                    textSize = 20f
                    gravity = Gravity.CENTER
                })
                addView(TextView(this@MainActivity).apply {
                    text = "Подтвердите личность, чтобы открыть оценки и расписание."
                    setTextColor(Color.LTGRAY)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(10), 0, dp(18))
                })
                addView(TextView(this@MainActivity).apply {
                    text = "Разблокировать"
                    setTextColor(Color.BLACK)
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setPadding(dp(24), dp(13), dp(24), dp(13))
                    setBackgroundColor(Color.parseColor("#C8FF00"))
                    setOnClickListener { startBiometricUnlock() }
                })
            }
            root.addView(lockedOverlay, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        startBiometricUnlock()
    }

    private fun startBiometricUnlock() {
        if (authInProgress || unlockedForForeground) return
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val status = BiometricManager.from(this).canAuthenticate(authenticators)
        if (status != BiometricManager.BIOMETRIC_SUCCESS) {
            js("toast('Настрой отпечаток или блокировку экрана Android, затем попробуй снова')")
            return
        }
        authInProgress = true
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    authInProgress = false
                    unlockedForForeground = true
                    lockedOverlay?.let { root.removeView(it) }
                    lockedOverlay = null
                    handleWidgetLaunch()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    authInProgress = false
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    ) js("toast('Не удалось разблокировать приложение')")
                }
                override fun onAuthenticationFailed() {
                    js("toast('Биометрия не распознана. Попробуй ещё раз.')")
                }
            })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Разблокировать Дневник")
            .setSubtitle("Подтвердите личность")
            .setDeviceCredentialAllowed(true)
            .build()
        prompt.authenticate(info)
    }

    private fun openHomeworkScanner() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivityForResult(intent, REQUEST_SCAN_IMAGE) }
            .onFailure { js("toast('Не удалось открыть выбор изображения')") }
    }

    private fun beginBackupExport(password: String) {
        pendingBackupPassword = password
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "diary-backup-${System.currentTimeMillis()}.diarybackup")
        }
        runCatching { startActivityForResult(intent, REQUEST_BACKUP_EXPORT) }
            .onFailure {
                pendingBackupPassword = ""
                js("if(window.onBackupResult)window.onBackupResult(false,'Не удалось открыть сохранение файла')")
            }
    }

    private fun beginBackupImport(password: String) {
        pendingBackupPassword = password
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivityForResult(intent, REQUEST_BACKUP_IMPORT) }
            .onFailure {
                pendingBackupPassword = ""
                js("if(window.onBackupResult)window.onBackupResult(false,'Не удалось открыть файл')")
            }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) {
            if (requestCode in REQUEST_SCAN_IMAGE..REQUEST_BACKUP_IMPORT) pendingBackupPassword = ""
            return
        }
        val uri = data.data!!
        when (requestCode) {
            REQUEST_SCAN_IMAGE -> {
                thread {
                    val result = runCatching { StudyAssistantApi.scanImage(this@MainActivity, uri) }
                    if (result.isSuccess) {
                        js("if(window.onScannedText)window.onScannedText(${JSONObject.quote(result.getOrNull().orEmpty())},false)")
                    } else {
                        val message = result.exceptionOrNull()?.message ?: "Gemini не смог распознать изображение."
                        js("if(window.onScannedText)window.onScannedText(${JSONObject.quote(message)},true)")
                    }
                }
            }
            REQUEST_BACKUP_EXPORT -> {
                val password = pendingBackupPassword
                pendingBackupPassword = ""
                runCatching {
                    val raw = DiaryBackup.create(this, password)
                    contentResolver.openOutputStream(uri)?.use { it.write(raw.toByteArray(Charsets.UTF_8)) }
                        ?: error("Не удалось записать файл")
                }.onSuccess {
                    js("if(window.onBackupResult)window.onBackupResult(true,'Зашифрованная резервная копия сохранена')")
                }.onFailure {
                    js("if(window.onBackupResult)window.onBackupResult(false,${JSONObject.quote(it.message ?: "Ошибка резервного копирования")})")
                }
            }
            REQUEST_BACKUP_IMPORT -> {
                val password = pendingBackupPassword
                pendingBackupPassword = ""
                runCatching {
                    val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("Не удалось прочитать файл")
                    DiaryBackup.restore(this, password, raw)
                }.onSuccess {
                    js("if(window.onBackupResult)window.onBackupResult(true,'Данные восстановлены')")
                }.onFailure {
                    js("if(window.onBackupResult)window.onBackupResult(false,${JSONObject.quote(it.message ?: "Пароль неверный или файл повреждён")})")
                }
            }
        }
    }



    private fun handleWidgetLaunch() {
        if (prefs.getBoolean("app_lock_enabled", false) && !unlockedForForeground) return
        val tab = intent.getStringExtra("open_tab").orEmpty()
        val page = intent.getStringExtra("open_more").orEmpty()
        val focus = intent.getBooleanExtra("start_focus", false)
        if (tab.isBlank() && page.isBlank() && !focus) return
        web.postDelayed({
            if (tab.isNotBlank()) js("if(window.openTabFromWidget)window.openTabFromWidget(${JSONObject.quote(tab)})")
            if (page.isNotBlank()) js("if(window.openMoreFromWidget)window.openMoreFromWidget(${JSONObject.quote(page)})")
            if (focus) js("if(window.startFocusFromWidget)window.startFocusFromWidget()")
        }, 250)
        intent.removeExtra("open_tab")
        intent.removeExtra("open_more")
        intent.removeExtra("start_focus")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::web.isInitialized) web.post { handleWidgetLaunch() }
    }

    @Suppress("DEPRECATION")
    private fun applySystemBars(dark: Boolean) {
        val bg = Color.parseColor(if (dark) "#0D0E12" else "#F2EEE6")
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = bg
            window.navigationBarColor = bg
        }

        val decor = window.decorView
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val appearance = if (dark) 0 else mask
            decor.post {
                window.insetsController?.setSystemBarsAppearance(appearance, mask)
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            decor.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }

        if (::root.isInitialized) root.setBackgroundColor(bg)
        if (::web.isInitialized) web.setBackgroundColor(bg)
    }

    inner class Bridge {
        @JavascriptInterface fun data(): String = prefs.getString("data", "{}") ?: "{}"

        @JavascriptInterface fun saveData(json: String) {
            runCatching {
                val parsed = JSONObject(json)
                prefs.edit().putString("data", parsed.toString()).apply()
                DiaryWidget.updateAll(this@MainActivity)
                DiaryReminders.schedule(this@MainActivity)
            }
        }

        @JavascriptInterface fun extras(): String = prefs.getString("extras", "{}") ?: "{}"

        @JavascriptInterface fun studyEvents(): String = StudyEvents.events(this@MainActivity)
        @JavascriptInterface fun studyArchive(): String = StudyEvents.archive(this@MainActivity)
        @JavascriptInterface fun markStudyEventsSeen() = StudyEvents.markSeen(this@MainActivity)
        @JavascriptInterface fun clearStudyEvents() = StudyEvents.clear(this@MainActivity)

        @JavascriptInterface fun scanHomeworkImage() = runOnUiThread { openHomeworkScanner() }

        @JavascriptInterface fun exportBackup(password: String): Boolean {
            if (password.length < 8) return false
            runOnUiThread { beginBackupExport(password) }
            return true
        }

        @JavascriptInterface fun importBackup(password: String): Boolean {
            if (password.length < 8) return false
            runOnUiThread { beginBackupImport(password) }
            return true
        }

        @JavascriptInterface fun securityStatus(): String {
            val status = BiometricManager.from(this@MainActivity).canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            return JSONObject()
                .put("enabled", prefs.getBoolean("app_lock_enabled", false))
                .put("available", status == BiometricManager.BIOMETRIC_SUCCESS)
                .toString()
        }

        @JavascriptInterface fun setAppLock(enabled: Boolean): Boolean {
            if (enabled) {
                val status = BiometricManager.from(this@MainActivity).canAuthenticate(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
                if (status != BiometricManager.BIOMETRIC_SUCCESS) return false
                prefs.edit().putBoolean("app_lock_enabled", true).apply()
                unlockedForForeground = false
                runOnUiThread { maybeLockApp() }
            } else {
                prefs.edit().putBoolean("app_lock_enabled", false).apply()
                unlockedForForeground = true
                runOnUiThread {
                    lockedOverlay?.let { root.removeView(it) }
                    lockedOverlay = null
                }
            }
            return true
        }

        @JavascriptInterface fun saveSmartAlarm(enabled: Boolean, minutes: Int) {
            prefs.edit().putBoolean("smart_alarm_enabled", enabled)
                .putInt("smart_alarm_minutes", minutes.coerceIn(15, 120)).apply()
            DiaryReminders.schedule(this@MainActivity)
        }

        @JavascriptInterface fun appearance(): String = prefs.getString("appearance", "{}") ?: "{}"

        @JavascriptInterface fun saveAppearance(json: String) {
            runCatching {
                val obj = JSONObject(json)
                prefs.edit().putString("appearance", obj.toString())
                    .putString("widget_accent", obj.optString("widgetAccent", "#C8FF00"))
                    .putString("widget_style", obj.optString("widgetStyle", "dark"))
                    .putBoolean("widget_show_gpa", obj.optBoolean("showGpa", true))
                    .putBoolean("widget_show_next", obj.optBoolean("showNext", true))
                    .apply()
                DiaryWidget.updateAll(this@MainActivity)
            }
        }

        @JavascriptInterface fun assistantConfig(): String {
            val storedEndpoint = prefs.getString("assistant_endpoint", null).orEmpty()
            val storedModel = prefs.getString("assistant_model", null).orEmpty()
            val migrate = storedEndpoint.isBlank() || storedEndpoint.contains("api.openai.com", ignoreCase = true)
            val endpoint = if (migrate) "https://generativelanguage.googleapis.com/v1beta" else storedEndpoint
            val model = if (migrate || storedModel.isBlank() || storedModel == "gpt-4o-mini") {
                "gemini-3.5-flash-lite"
            } else storedModel
            if (migrate || storedModel.isBlank() || storedModel == "gpt-4o-mini") {
                prefs.edit().putString("assistant_endpoint", endpoint)
                    .putString("assistant_model", model).apply()
            }
            return JSONObject()
                .put("endpoint", endpoint)
                .put("model", model)
                .put("hasKey", AssistantSecretStore.hasKey(this@MainActivity))
                .toString()
        }

        @JavascriptInterface fun saveAssistantConfig(endpoint: String, model: String, key: String): Boolean {
            val target = endpoint.trim()
            val uri = runCatching { Uri.parse(target) }.getOrNull() ?: return false
            if (uri.scheme != "https" || uri.host.isNullOrBlank() || model.isBlank()) return false
            return runCatching {
                prefs.edit().putString("assistant_endpoint", target)
                    .putString("assistant_model", model.trim()).apply()
                if (key.isNotBlank()) AssistantSecretStore.save(this@MainActivity, key)
                true
            }.getOrDefault(false)
        }

        @JavascriptInterface fun clearAssistantKey() {
            AssistantSecretStore.save(this@MainActivity, "")
        }

        @JavascriptInterface fun saveGeminiKey(key: String): Boolean {
            val value = key.trim()
            if (value.isBlank()) return false
            return runCatching {
                AssistantSecretStore.save(this@MainActivity, value)
                val oldModel = prefs.getString("assistant_model", "").orEmpty()
                prefs.edit()
                    .putString("assistant_endpoint", "https://generativelanguage.googleapis.com/v1beta")
                    .putString(
                        "assistant_model",
                        if (oldModel.isBlank() || oldModel == "gpt-4o-mini") "gemini-3.5-flash-lite" else oldModel
                    )
                    .apply()
                true
            }.getOrDefault(false)
        }

        @JavascriptInterface fun saveGeminiModel(model: String): Boolean {
            val value = model.trim()
            if (!value.matches(Regex("^[A-Za-z0-9._-]+$"))) return false
            return runCatching {
                prefs.edit().putString("assistant_model", value)
                    .putString("assistant_endpoint", "https://generativelanguage.googleapis.com/v1beta")
                    .apply()
                true
            }.getOrDefault(false)
        }

        @JavascriptInterface fun fetchGeminiModels() {
            thread {
                val result = runCatching { StudyAssistantApi.listModels(this@MainActivity) }
                if (result.isSuccess) {
                    js("if(window.onGeminiModelsResponse)window.onGeminiModelsResponse(${JSONObject.quote(result.getOrNull().orEmpty())},false)")
                } else {
                    val message = result.exceptionOrNull()?.message ?: "Не удалось загрузить модели Gemini."
                    js("if(window.onGeminiModelsResponse)window.onGeminiModelsResponse(${JSONObject.quote(message)},true)")
                }
            }
        }

        @JavascriptInterface fun askAssistant(historyJson: String) {
            thread {
                val result = runCatching { StudyAssistantApi.ask(this@MainActivity, historyJson) }
                val reply = result.getOrNull().orEmpty()
                val error = result.exceptionOrNull()?.message.orEmpty()
                if (result.isSuccess) {
                    js("if(window.onAssistantResponse)window.onAssistantResponse(${JSONObject.quote(reply)},false)")
                } else {
                    js("if(window.onAssistantResponse)window.onAssistantResponse(${JSONObject.quote(error)},true)")
                }
            }
        }

        @JavascriptInterface fun saveExtras(json: String) {
            runCatching {
                prefs.edit().putString("extras", JSONObject(json).toString()).apply()
                DiaryWidget.updateAll(this@MainActivity)
                DiaryReminders.scheduleControlCheck(this@MainActivity)
            }
        }

        @JavascriptInterface fun reminderSettings(): String = JSONObject()
            .put("enabled", prefs.getBoolean("reminders_enabled", false))
            .put("minutes", prefs.getInt("reminder_minutes", 10))
            .toString()

        @JavascriptInterface fun controlAlertsEnabled(): Boolean = prefs.getBoolean("control_alerts_enabled", true)

        @JavascriptInterface fun notificationPermissionGranted(): Boolean =
            Build.VERSION.SDK_INT < 33 || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        @JavascriptInterface fun setControlAlerts(enabled: Boolean) {
            prefs.edit()
                .putBoolean("control_alerts_enabled", enabled)
                .putBoolean("notification_permission_requested", true)
                .apply()
            if (enabled && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                runOnUiThread { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4202) }
            } else {
                DiaryReminders.scheduleControlCheck(this@MainActivity)
            }
        }

        @JavascriptInterface fun setReminders(enabled: Boolean, minutes: Int) {
            prefs.edit()
                .putBoolean("reminders_enabled", enabled)
                .putInt("reminder_minutes", minutes.coerceIn(5, 30))
                .apply()
            if (enabled && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                runOnUiThread { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4201) }
            } else {
                DiaryReminders.schedule(this@MainActivity)
            }
        }

        @JavascriptInterface fun openExternal(url: String) {
            runOnUiThread {
                val uri = runCatching { Uri.parse(url) }.getOrNull()
                if (uri != null && uri.scheme == "https" && uri.host == "chatgpt.com") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        .onFailure { js("toast('Не удалось открыть ChatGPT')") }
                } else {
                    js("toast('Разрешена только ссылка на ChatGPT')")
                }
            }
        }

        @JavascriptInterface fun doneList(): String = prefs.getString("done_hw", "[]") ?: "[]"

        @JavascriptInterface fun saveDone(json: String) {
            prefs.edit().putString("done_hw", json).apply()
            DiaryWidget.updateAll(this@MainActivity)
        }

        @JavascriptInterface fun theme(): String = prefs.getString("theme", "noir") ?: "noir"

        @JavascriptInterface fun saveTheme(t: String) {
            prefs.edit().putString("theme", t).apply()
            runOnUiThread { applySystemBars(t != "chalk") }
        }

        @JavascriptInterface fun login() = runOnUiThread { openLogin() }

        @JavascriptInterface fun sync() = runSync()

        @JavascriptInterface fun setChild(index: Int) {
            prefs.edit().putInt("child_idx", index).apply()
            runSync()
        }

        @JavascriptInterface fun hasToken(): Boolean {
            val session = SessionSecretStore.load(this@MainActivity)
            return session.optString("token").isNotBlank() || session.optString("cookie").isNotBlank()
        }

        @JavascriptInterface fun widgetCount(): Int {
            val mgr = AppWidgetManager.getInstance(this@MainActivity)
            return mgr.getAppWidgetIds(ComponentName(this@MainActivity, DiaryWidget::class.java)).size +
                mgr.getAppWidgetIds(ComponentName(this@MainActivity, NextLessonWidgetProvider::class.java)).size +
                mgr.getAppWidgetIds(ComponentName(this@MainActivity, HomeworkWidgetProvider::class.java)).size
        }

        @JavascriptInterface fun updateWidget() {
            DiaryWidget.updateAll(this@MainActivity)
            js("toast('Виджет обновлён')")
        }

        @JavascriptInterface fun pinWidget(kind: String) = runOnUiThread {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                showManualWidgetHelp()
                return@runOnUiThread
            }
            val mgr = AppWidgetManager.getInstance(this@MainActivity)
            if (!mgr.isRequestPinAppWidgetSupported) {
                showManualWidgetHelp()
                return@runOnUiThread
            }
            val providerClass = when (kind) {
                "next" -> NextLessonWidgetProvider::class.java
                "homework" -> HomeworkWidgetProvider::class.java
                else -> DiaryWidget::class.java
            }
            val preview = when (kind) {
                "next" -> NextLessonWidgetProvider.buildPreview(this@MainActivity)
                "homework" -> HomeworkWidgetProvider.buildPreview(this@MainActivity)
                else -> DiaryWidget.buildViews(this@MainActivity, refreshing = false)
            }
            val provider = ComponentName(this@MainActivity, providerClass)
            val extras = Bundle().apply {
                putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview)
            }
            val callback = Intent(this@MainActivity, DiaryWidget::class.java).apply {
                action = DiaryWidget.ACTION_PINNED
            }
            val cb = PendingIntent.getBroadcast(
                this@MainActivity, 780 + kind.hashCode().and(0x3FF), callback,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val requested = runCatching { mgr.requestPinAppWidget(provider, extras, cb) }.getOrDefault(false)
            if (!requested) showManualWidgetHelp()
        }

        @JavascriptInterface fun diagnostics(): String {
            val tok = SessionSecretStore.load(this@MainActivity).optString("token")
            val masked = when {
                tok.length > 10 -> "${tok.take(5)}…${tok.takeLast(4)}"
                tok.isNotEmpty() -> "установлен (зашифрован)"
                else -> "нет"
            }
            return JSONObject()
                .put("baseUrl", prefs.getString("base_url", DiaryApi.DEFAULT_BASE))
                .put("token", masked)
                .put("profileId", prefs.getString("profile_id", ""))
                .put("lastError", prefs.getString("last_error", ""))
                .put("urls", prefs.getString("api_urls", ""))
                .toString()
        }

        @JavascriptInterface fun copyText(text: String) {
            runOnUiThread {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("diary", text))
            }
        }

        @JavascriptInterface fun logout() = runOnUiThread {
            SessionSecretStore.clear(this@MainActivity)
            prefs.edit()
                .remove("profile_id")
                .remove("base_url")
                .remove("data")
                .remove("done_hw")
                .remove("last_error")
                .remove("api_urls")
                .apply()
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            DiaryReminders.schedule(this@MainActivity)
            DiaryWidget.updateAll(this@MainActivity)
            js("localStorage.removeItem('diary_demo_active');render();toast('Вы вышли из аккаунта')")
        }
    }

    private fun showManualWidgetHelp() {
        AlertDialog.Builder(this)
            .setTitle("Как добавить виджет")
            .setMessage(
                "1. Выйдите на рабочий стол.\n" +
                "2. Зажмите пустое место на экране.\n" +
                "3. Откройте «Виджеты» → найдите «Дневник» и перетащите на экран.\n\n" +
                "На Xiaomi/Redmi/POCO также проверьте разрешение «Ярлыки рабочего стола»."
            )
            .setPositiveButton("Понятно", null)
            .setNeutralButton("Разрешения") { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                )
            }
            .show()
    }

    private fun runSync() {
        js("setSyncing(true)")
        thread {
            val res = DiaryApi.sync(this)
            js("setSyncing(false)")
            if (res.isSuccess) {
                val warning = res.getOrNull()?.optString("sync_warning").orEmpty()
                val message = if (warning.isBlank()) "Обновлено" else "Обновлено частично — откройте диагностику API"
                js("render();toast(${JSONObject.quote(message)})")
            } else {
                val msg = res.exceptionOrNull()?.message ?: "Нет связи"
                js("toast(${JSONObject.quote(msg)})")
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun openLogin() {
        closeLogin()
        loginHandled = false
        capturedAuth = ""
        capturedProfile = ""
        capturedBase = ""
        apiUrls.clear()

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0E12"))
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#14161B"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val backBtn = TextView(this).apply {
            text = "← Закрыть"
            setTextColor(Color.parseColor("#F4F1EA"))
            textSize = 13f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { closeLogin() }
        }

        val title = TextView(this).apply {
            text = "dnevnik.edurb.ru"
            setTextColor(Color.parseColor("#9DA3AE"))
            textSize = 12f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val doneBtn = TextView(this).apply {
            text = "Готово ✓"
            setTextColor(Color.parseColor("#0D0E12"))
            textSize = 12f
            setBackgroundColor(Color.parseColor("#C8FF00"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { tryFinishLogin(loginWeb?.url ?: "", force = true) }
        }

        bar.addView(backBtn)
        bar.addView(title)
        bar.addView(doneBtn)

        val w = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.userAgentString = settings.userAgentString
                .replace("; wv", "")
                .replace("Version/4.0 ", "")

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                    runOnUiThread { title.text = hostOf(url) }
                    tryFinishLogin(url, force = false)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    runOnUiThread { title.text = hostOf(url) }
                    CookieManager.getInstance().flush()
                    tryFinishLogin(url, force = false)
                }

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    val u = request.url.toString()
                    val clean = u.substringBefore("?").lowercase(Locale.US)
                    val isStatic = clean.endsWith(".js") || clean.endsWith(".css") ||
                        clean.endsWith(".png") || clean.endsWith(".jpg") ||
                        clean.endsWith(".jpeg") || clean.endsWith(".svg") ||
                        clean.endsWith(".woff") || clean.endsWith(".woff2") ||
                        clean.endsWith(".ico") || clean.endsWith(".webp") ||
                        clean.endsWith(".map")
                    val isNoise = clean.contains("metrika") || clean.contains("yandex") ||
                        clean.contains("google") || clean.contains("fonts.")

                    if (!isStatic && !isNoise && apiUrls.size < 60 &&
                        (clean.contains("edurb.ru") || clean.contains("/api/") ||
                            clean.contains("family") || clean.contains("eventcalendar"))
                    ) {
                        apiUrls.add(u.substringBefore("?"))
                    }

                    val headers = request.requestHeaders ?: emptyMap()
                    for ((k, v) in headers) {
                        when (k.lowercase(Locale.US)) {
                            "authorization" -> if (v.startsWith("Bearer ", ignoreCase = true) && v.length > 20) {
                                capturedAuth = v.substring(7).trim()
                            }
                            "auth-token" -> if (v.length > 15) {
                                capturedAuth = v.trim()
                            }
                            "profile-id" -> if (v.isNotBlank()) {
                                capturedProfile = v.trim()
                            }
                        }
                    }

                    val host = request.url.host ?: ""
                    if (host.contains("edurb.ru") &&
                        (clean.contains("/api/family/") || clean.contains("/api/eventcalendar/") || clean.contains("/family/"))
                    ) {
                        capturedBase = "${request.url.scheme ?: "https"}://$host"
                    }

                    return null
                }
            }
        }

        wrap.addView(
            bar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        wrap.addView(
            w,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        loginWrap = wrap
        loginWeb = w
        root.addView(
            wrap,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        w.loadUrl(DiaryApi.DEFAULT_BASE)
    }

    private fun hostOf(url: String): String =
        try { URL(url).host.ifEmpty { "Вход" } } catch (_: Exception) { "Вход" }

    private fun extractToken(cookieHeader: String): String {
        val keys = listOf("aupd_token", "aupd-token", "auth_token", "access_token")
        val pairs = cookieHeader.split(";").map { it.trim() }
        for (key in keys) {
            val found = pairs.firstOrNull { it.startsWith("$key=") }?.substringAfter("=")?.trim()
            if (!found.isNullOrEmpty() && found != "null" && found != "undefined") return found
        }
        return ""
    }

    private fun tryFinishLogin(currentUrl: String, force: Boolean) {
        if (loginHandled || loginWeb == null) return
        val lower = currentUrl.lowercase(Locale.US)
        val onAuthGate = lower.contains("gosuslugi.ru") || lower.contains("/esia")
        if (onAuthGate && !force) return

        val cm = CookieManager.getInstance()
        val cookieSources = listOf(currentUrl, DiaryApi.DEFAULT_BASE, "https://edurb.ru")
            .filter { it.startsWith("http") }
            .distinct()

        var bestToken = capturedAuth
        var bestCookie = ""
        for (src in cookieSources) {
            val c = cm.getCookie(src).orEmpty()
            if (c.isNotEmpty() && bestCookie.isEmpty()) bestCookie = c
            val t = extractToken(c)
            if (t.isNotEmpty()) {
                bestToken = t
                bestCookie = c
                break
            }
        }

        if (bestToken.isEmpty() && !force) return
        if (bestToken.isEmpty() && bestCookie.isEmpty()) {
            js("toast('Сначала войдите через Госуслуги')")
            return
        }

        loginHandled = true
        cm.flush()

        val chosenBase = when {
            capturedBase.isNotEmpty() -> capturedBase
            lower.contains("dnevnik.edurb.ru") -> DiaryApi.DEFAULT_BASE
            lower.contains("edurb.ru") -> "https://${hostOf(currentUrl)}"
            else -> DiaryApi.DEFAULT_BASE
        }

        SessionSecretStore.save(this, bestToken, bestCookie)
        prefs.edit()
            .putString("base_url", chosenBase)
            .apply {
                if (capturedProfile.isNotEmpty()) putString("profile_id", capturedProfile)
                putString("api_urls", apiUrls.joinToString("\n"))
            }
            .apply()

        runOnUiThread {
            closeLogin()
            js("toast('Вход выполнен, загружаю…')")
            runSync()
        }
    }

    private fun closeLogin() {
        loginWrap?.let { wrap -> if (::root.isInitialized) root.removeView(wrap) }
        loginWeb?.let { w ->
            w.stopLoading()
            w.destroy()
        }
        loginWrap = null
        loginWeb = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = loginWeb
        if (w != null) {
            if (w.canGoBack()) w.goBack() else closeLogin()
        } else {
            super.onBackPressed()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4202) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                prefs.edit().putBoolean("control_alerts_enabled", true).apply()
                DiaryReminders.scheduleControlCheck(this)
                js("toast('Уведомления о контрольных включены')")
            } else {
                prefs.edit().putBoolean("control_alerts_enabled", false).apply()
                js("toast('Разреши уведомления в настройках Android')")
            }
        }
        if (requestCode == 4201) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                DiaryReminders.schedule(this)
                js("toast('Напоминания включены')")
            } else {
                js("toast('Разреши уведомления в настройках Android')")
            }
        }
    }

    override fun onDestroy() {
        closeLogin()
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    private fun js(code: String) = runOnUiThread {
        web.evaluateJavascript(code, null)
    }
}

object DiaryApi {
    const val DEFAULT_BASE = "https://dnevnik.edurb.ru"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)

    private fun fmtDate(cal: Calendar): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun requestRaw(
        baseUrl: String,
        path: String,
        token: String,
        extraCookie: String,
        profileId: String,
        subsystem: String,
        clientType: String?,
        mesRole: String?
    ): Pair<Int, String> {
        val conn = URL("${baseUrl.trimEnd('/')}$path").openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("X-Mes-Subsystem", subsystem)
            if (token.isNotEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("auth-token", token)
            }
            if (!clientType.isNullOrBlank()) conn.setRequestProperty("Client-Type", clientType)
            if (!mesRole.isNullOrBlank()) conn.setRequestProperty("X-Mes-Role", mesRole)

            val cookie = when {
                extraCookie.isNotEmpty() -> extraCookie
                token.isNotEmpty() -> "aupd_token=$token"
                else -> ""
            }
            if (cookie.isNotEmpty()) conn.setRequestProperty("Cookie", cookie)
            if (profileId.isNotEmpty()) conn.setRequestProperty("Profile-Id", profileId)

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchFirstOk(
        bases: List<String>,
        paths: List<String>,
        token: String,
        extraCookie: String,
        profileId: String,
        clientType: String? = null,
        mesRole: String? = null
    ): Triple<String, String, String>? {
        var authErr = ""
        var lastErr = ""
        for (base in bases) {
            for (path in paths) {
                for (subsystem in listOf("familymp", "familyweb")) {
                    try {
                        val (code, body) = requestRaw(
                            base, path, token, extraCookie, profileId,
                            subsystem, clientType, mesRole
                        )
                        if (code in 200..299 && body.trimStart().let {
                                it.startsWith("{") || it.startsWith("[")
                            }) {
                            return Triple(base, path, body)
                        }
                        if (code == 401 || code == 403) {
                            authErr = "Сессия истекла или API отклонил доступ (HTTP $code)"
                        } else {
                            lastErr = "HTTP $code на $base$path"
                        }
                    } catch (e: Exception) {
                        lastErr = "${e.javaClass.simpleName}: ${e.message}"
                    }
                }
            }
        }
        val err = authErr.ifEmpty { lastErr }
        if (err.isNotEmpty()) throw RuntimeException(err)
        return null
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.first(vararg keys: String): String {
        for (k in keys) {
            if (!has(k) || isNull(k)) continue
            val v = opt(k)
            val s = when (v) {
                is String -> v.trim()
                is Number, is Boolean -> v.toString()
                else -> ""
            }
            if (s.isNotEmpty() && s != "null") return s
        }
        return ""
    }

    private fun extractArray(raw: String, vararg keys: String): List<JSONObject> {
        val t = raw.trim()
        if (t.startsWith("[")) return JSONArray(t).objects()
        if (!t.startsWith("{")) return emptyList()
        val obj = JSONObject(t)
        for (k in keys) {
            val arr = obj.optJSONArray(k)
            if (arr != null) return arr.objects()
        }
        return emptyList()
    }

    private fun extractHwText(obj: JSONObject): String {
        val direct = obj.first("description", "homework", "text")
        if (direct.isNotEmpty()) return direct

        val descriptions = obj.optJSONArray("descriptions")
        if (descriptions != null) {
            val text = (0 until descriptions.length())
                .map { descriptions.optString(it).trim() }
                .filter { it.isNotEmpty() && it != "null" }
                .distinct()
                .joinToString(" • ")
            if (text.isNotEmpty()) return text
        }

        val entries = obj.optJSONArray("entries")
        if (entries != null) {
            val text = (0 until entries.length()).mapNotNull { index ->
                val entry = entries.optJSONObject(index) ?: return@mapNotNull null
                extractHwText(entry).takeIf { it.isNotBlank() }
            }.distinct().joinToString(" • ")
            if (text.isNotEmpty()) return text
        }

        obj.optJSONObject("homework_entry")?.let { entry ->
            val text = extractHwText(entry)
            if (text.isNotEmpty()) return text
        }
        return ""
    }

    private fun extractEventHomework(value: Any?): String = when (value) {
        is String -> value.trim()
        is JSONObject -> extractHwText(value)
        is JSONArray -> (0 until value.length()).mapNotNull { index ->
            when (val item = value.opt(index)) {
                is String -> item.trim().takeIf { it.isNotEmpty() }
                is JSONObject -> extractHwText(item).takeIf { it.isNotEmpty() }
                else -> null
            }
        }.distinct().joinToString(" • ")
        else -> ""
    }

    private fun datePart(raw: String): String {
        val value = raw.trim()
        if (value.length >= 10 && value[4] == '-' && value[7] == '-') return value.substring(0, 10)
        val parts = value.split(".")
        if (parts.size == 3 && parts[2].take(4).length == 4) {
            return "${parts[2].take(4)}-${parts[1].padStart(2, '0')}-${parts[0].padStart(2, '0')}"
        }
        return ""
    }

    private fun timePart(raw: String): String {
        val value = raw.trim()
        val separator = maxOf(value.lastIndexOf('T'), value.lastIndexOf(' '))
        val candidate = if (separator >= 0 && value.length >= separator + 6) {
            value.substring(separator + 1, separator + 6)
        } else if (value.length >= 5) {
            value.substring(0, 5)
        } else {
            ""
        }
        return if (
            candidate.length == 5 &&
            candidate[0].isDigit() && candidate[1].isDigit() &&
            candidate[2] == ':' &&
            candidate[3].isDigit() && candidate[4].isDigit()
        ) candidate else ""
    }

    private fun readText(obj: JSONObject, key: String): String {
        return when (val value = obj.opt(key)) {
            is String -> value.trim()
            is Number, is Boolean -> value.toString()
            is JSONObject -> value.first("name", "title", "text", "value", "description")
            is JSONArray -> (0 until value.length()).mapNotNull { i ->
                when (val item = value.opt(i)) {
                    is String -> item.trim().takeIf { it.isNotEmpty() }
                    is JSONObject -> item.first("name", "title", "text", "value")
                        .takeIf { it.isNotEmpty() }
                    else -> null
                }
            }.distinct().joinToString(" · ")
            else -> ""
        }.takeIf { it != "null" }.orEmpty()
    }

    private fun extractLessonTopic(event: JSONObject): String {
        val keys = arrayOf(
            "topic", "topic_name", "lesson_topic", "theme", "theme_name",
            "lesson_theme", "topic_text", "topic_of_lesson", "theme_title", "lesson_topic_title", "topic_description", "lesson_content", "content_name"
        )
        for (key in keys) {
            val value = readText(event, key)
            if (value.isNotBlank()) return value
        }
        for (containerKey in arrayOf("lesson", "subject", "content")) {
            val nested = event.optJSONObject(containerKey) ?: continue
            for (key in keys) {
                val value = readText(nested, key)
                if (value.isNotBlank()) return value
            }
        }
        val topicObject = event.optJSONObject("topic") ?: event.optJSONObject("theme")
        if (topicObject != null) {
            val value = topicObject.first("name", "title", "text", "description")
            if (value.isNotBlank()) return value
        }
        return ""
    }

    private fun extractAssessment(event: JSONObject, marks: JSONArray): String {
        val pattern = Regex("(?i)(контрольн\\w*|к\\s*[/\\\\.]\\s*р\\.?|\\bкр\\b|\\bкт\\b|самостоятельн\\w*|проверочн\\w*|тест\\w*|диктант\\w*|экзамен\\w*|зач[её]т\\w*|quiz|exam|test)")
        val keys = arrayOf(
            "assessment_type", "control_type", "control_form_name", "control_work",
            "control_work_name", "work_type", "event_type", "type_name",
            "evaluation_type", "assessment", "control", "type", "test_type", "exam_type"
        )
        for (key in keys) {
            val value = readText(event, key)
            if (value.isNotBlank() && pattern.containsMatchIn(value)) return value
        }
        for (mark in marks.objects()) {
            val value = mark.first("control_form_name", "control_type", "assessment_type", "work_type")
            if (value.isNotBlank() && pattern.containsMatchIn(value)) return value
        }
        for (key in arrayOf("title", "name", "event_name", "description")) {
            val value = readText(event, key)
            if (value.isNotBlank() && pattern.containsMatchIn(value)) return value
        }
        if (event.optBoolean("is_control", false) || event.optBoolean("is_test", false) || event.optBoolean("test", false) || event.optBoolean("control_work", false)) {
            return "Контрольная работа"
        }
        return ""
    }

    fun sync(ctx: Context): Result<JSONObject> = runCatching {
        val p = prefs(ctx)
        val session = SessionSecretStore.load(ctx)
        val token = session.optString("token")
        val extraCookie = session.optString("cookie")
        if (token.isEmpty() && extraCookie.isEmpty()) {
            error("Сначала войдите в дневник")
        }

        val savedBase = p.getString("base_url", DEFAULT_BASE).orEmpty().ifEmpty { DEFAULT_BASE }
        val savedPid = p.getString("profile_id", "").orEmpty()
        val bases = listOf(savedBase, DEFAULT_BASE).map { it.trimEnd('/') }.distinct()

        val profileHit = fetchFirstOk(
            bases,
            listOf(
                "/api/family/mobile/v1/profile",
                "/api/family/web/v1/profile"
            ),
            token, extraCookie, savedPid
        ) ?: error("Профиль не найден")

        val activeBase = profileHit.first
        p.edit().putString("base_url", activeBase).apply()

        val profileJson = JSONObject(profileHit.third)
        val me = profileJson.optJSONObject("profile") ?: profileJson
        val childrenRaw = (profileJson.optJSONArray("children") ?: me.optJSONArray("children")).objects()
        val childIdx = if (childrenRaw.isNotEmpty()) {
            p.getInt("child_idx", 0).coerceIn(0, childrenRaw.lastIndex)
        } else 0
        val child = if (childrenRaw.isNotEmpty()) childrenRaw[childIdx] else me

        val pid = me.first("id", "profile_id").ifEmpty { savedPid }
        val sid = child.first("id", "student_id")
        val guid = child.first("contingent_guid", "person_id", "guid")
            .ifEmpty { me.first("contingent_guid", "person_id", "guid") }
        if (pid.isNotEmpty()) p.edit().putString("profile_id", pid).apply()

        val childrenOut = JSONArray()
        childrenRaw.forEachIndexed { idx, c ->
            val cname = "${c.first("first_name")} ${c.first("last_name")}".trim()
                .ifEmpty { c.first("short_name", "name").ifEmpty { "Ученик ${idx + 1}" } }
            childrenOut.put(
                JSONObject()
                    .put("id", c.first("id"))
                    .put("name", cname)
                    .put("class_name", c.first("class_name", "class_level_name"))
            )
        }

        val today = Calendar.getInstance()
        val monday = (today.clone() as Calendar).apply {
            val dow = get(Calendar.DAY_OF_WEEK)
            val diff = if (dow == Calendar.SUNDAY) -6 else Calendar.MONDAY - dow
            add(Calendar.DAY_OF_MONTH, diff)
        }
        val endEvents = (monday.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, 13) }
        val marksFrom = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -60) }
        val hwTo = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, 14) }

        val cachedData = runCatching { JSONObject(p.getString("data", "{}").orEmpty()) }
            .getOrDefault(JSONObject())
        val warnings = mutableListOf<String>()
        val lessonsList = mutableListOf<JSONObject>()
        val marksList = mutableListOf<JSONObject>()
        val hwList = mutableListOf<JSONObject>()
        val hwKeys = mutableSetOf<String>()
        var scheduleLoaded = false
        var marksLoaded = false
        var homeworksLoaded = false

        if (guid.isNotEmpty()) {
            try {
                val evHit = fetchFirstOk(
                    listOf(activeBase),
                    listOf(
                        "/api/eventcalendar/v1/api/events?person_ids=${enc(guid)}&begin_date=${fmtDate(monday)}&end_date=${fmtDate(endEvents)}&expand=homework,marks"
                    ),
                    token, extraCookie, pid,
                    clientType = "diary-mobile",
                    mesRole = "student"
                )
                if (evHit != null) {
                    scheduleLoaded = true
                    val events = extractArray(evHit.third, "response", "payload", "items")
                        .sortedBy { it.first("start_at", "start", "date") }

                    for (ev in events) {
                        val startRaw = ev.first("start_at", "start", "begin_at", "begin_time", "date")
                        val finishRaw = ev.first("finish_at", "end_at", "end", "finish", "end_time")
                        val date = datePart(startRaw).ifEmpty { datePart(ev.first("date")) }
                        val time = timePart(startRaw).ifEmpty { timePart(ev.first("time")) }
                        val endTime = timePart(finishRaw)
                        val subject = ev.first("subject_name", "lesson_name", "title", "name")
                            .ifEmpty { ev.optJSONObject("subject")?.first("name").orEmpty() }
                        val room = ev.first("room_number", "room_name", "place", "room")
                        val teacher = ev.first("teacher_name", "author_name")
                            .ifEmpty { ev.optJSONObject("teacher")?.first("full_name", "name").orEmpty() }
                        val inlineHw = extractEventHomework(ev.opt("homework"))
                        val topic = extractLessonTopic(ev)

                        val inlineMarks = JSONArray()
                        for (mark in ev.optJSONArray("marks").objects()) {
                            val value = mark.first("value", "grade")
                            if (value.isNotEmpty()) {
                                inlineMarks.put(
                                    JSONObject()
                                        .put("value", value)
                                        .put("weight", mark.optInt("weight", 1).coerceAtLeast(1))
                                        .put("comment", mark.first("comment"))
                                        .put("control", mark.first("control_form_name", "control_type"))
                                        .put("is_point", mark.optBoolean("is_point", false))
                                )
                            }
                        }

                        val assessment = extractAssessment(ev, ev.optJSONArray("marks") ?: JSONArray())
                        val isControl = assessment.isNotBlank()

                        if (subject.isNotEmpty() && date.isNotEmpty()) {
                            lessonsList.add(
                                JSONObject()
                                    .put("date", date)
                                    .put("time", time)
                                    .put("end_time", endTime)
                                    .put("subject", subject)
                                    .put("room", room)
                                    .put("teacher", teacher)
                                    .put("topic", topic)
                                    .put("assessment", assessment)
                                    .put("is_control", isControl)
                                    .put("hw", inlineHw)
                                    .put("marks", inlineMarks)
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                warnings.add("Расписание: ${e.message ?: e.javaClass.simpleName}")
            }
        } else {
            warnings.add("Расписание: в профиле не найден ID ученика (contingent_guid)")
        }
        if (!scheduleLoaded) {
            cachedData.optJSONArray("lessons").objects().forEach { lessonsList.add(it) }
        }

        if (sid.isNotEmpty()) {
            try {
                val marksHit = fetchFirstOk(
                    listOf(activeBase),
                    listOf(
                        "/api/family/mobile/v1/marks?student_id=${enc(sid)}&from=${fmtDate(marksFrom)}&to=${fmtDate(today)}",
                        "/api/family/web/v1/marks?student_id=${enc(sid)}&from=${fmtDate(marksFrom)}&to=${fmtDate(today)}"
                    ),
                    token, extraCookie, pid
                )
                if (marksHit != null) {
                    marksLoaded = true
                    val items = extractArray(marksHit.third, "payload", "response", "items")
                        .sortedByDescending { it.first("date", "created_at", "updated_at") }
                    for (mark in items) {
                        val value = mark.first("value", "grade")
                        if (value.isEmpty()) continue
                        val isPoint = mark.optBoolean("is_point", false) || value == "•" || value == "."
                        marksList.add(
                            JSONObject()
                                .put("date", datePart(mark.first("date", "created_at", "updated_at")))
                                .put("subject", mark.first("subject_name").ifEmpty { "Предмет" })
                                .put("value", value)
                                .put("weight", mark.optInt("weight", 1).coerceAtLeast(1))
                                .put("comment", mark.first("comment"))
                                .put("control", mark.first("control_form_name"))
                                .put("is_point", isPoint)
                        )
                    }
                }
            } catch (e: Exception) {
                warnings.add("Оценки: ${e.message ?: e.javaClass.simpleName}")
            }
        } else {
            warnings.add("Оценки: в профиле не найден ID ученика")
        }
        if (!marksLoaded) {
            cachedData.optJSONArray("marks").objects().forEach { marksList.add(it) }
        }

        if (sid.isNotEmpty()) {
            try {
                val homeworkHit = fetchFirstOk(
                    listOf(activeBase),
                    listOf(
                        "/api/family/mobile/v1/homeworks?student_id=${enc(sid)}&from=${fmtDate(today)}&to=${fmtDate(hwTo)}&sort_column=date&sort_direction=asc",
                        "/api/family/web/v1/homeworks?student_id=${enc(sid)}&from=${fmtDate(today)}&to=${fmtDate(hwTo)}"
                    ),
                    token, extraCookie, pid
                )
                if (homeworkHit != null) {
                    homeworksLoaded = true
                    for (homework in extractArray(homeworkHit.third, "payload", "response", "items")) {
                        val date = datePart(homework.first("date_prepared_for", "date", "date_assigned_on"))
                        val subject = homework.first("subject_name").ifEmpty { "Предмет" }
                        val text = extractHwText(homework)
                        if (text.isEmpty()) continue
                        val key = "${date}_${subject}_${text.take(40).hashCode()}"
                        if (hwKeys.add(key)) {
                            hwList.add(
                                JSONObject()
                                    .put("id", key)
                                    .put("date", date)
                                    .put("subject", subject)
                                    .put("text", text)
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                warnings.add("Домашние задания: ${e.message ?: e.javaClass.simpleName}")
            }
        } else {
            warnings.add("Домашние задания: в профиле не найден ID ученика")
        }
        if (!homeworksLoaded) {
            cachedData.optJSONArray("hw").objects().forEach { hwList.add(it) }
        }

        if (hwList.isEmpty()) {
            val todayStr = fmtDate(today)
            for (l in lessonsList) {
                val txt = l.optString("hw")
                val date = l.optString("date")
                val subj = l.optString("subject")
                if (txt.isNotEmpty() && date >= todayStr) {
                    val key = "${date}_${subj}_${txt.take(40).hashCode()}"
                    if (hwKeys.add(key)) {
                        hwList.add(
                            JSONObject()
                                .put("id", key)
                                .put("date", date)
                                .put("subject", subj)
                                .put("text", txt)
                        )
                    }
                }
            }
        }

        if (marksList.isEmpty()) {
            for (l in lessonsList) {
                val subj = l.optString("subject")
                val date = l.optString("date")
                for (m in l.optJSONArray("marks").objects()) {
                    val v = m.optString("value")
                    marksList.add(
                        JSONObject()
                            .put("date", date)
                            .put("subject", subj)
                            .put("value", v)
                            .put("weight", m.optInt("weight", 1))
                            .put("comment", m.optString("comment"))
                            .put("control", "")
                            .put("is_point", v == "•" || v == ".")
                    )
                }
            }
        }

        val displayName = "${child.first("first_name")} ${child.first("last_name")}".trim()
            .ifEmpty { "${me.first("first_name")} ${me.first("last_name")}".trim() }
            .ifEmpty { "Ученик" }

        val data = JSONObject()
            .put("updated_at", System.currentTimeMillis())
            .put("is_demo", false)
            .put("name", displayName)
            .put("role", if (childrenRaw.isNotEmpty()) "parent" else "student")
            .put("child_idx", childIdx)
            .put("children", childrenOut)
            .put("lessons", JSONArray(lessonsList))
            .put("marks", JSONArray(marksList))
            .put("hw", JSONArray(hwList.distinctBy { it.optString("id") }.sortedBy { it.optString("date") }))
            .put("sync_warning", warnings.distinct().joinToString("\n"))

        StudyEvents.recordSync(ctx, cachedData, data, scheduleLoaded, marksLoaded, homeworksLoaded)
        p.edit()
            .putString("data", data.toString())
            .putString("last_error", warnings.distinct().joinToString("\n"))
            .apply()

        DiaryReminders.schedule(ctx)
        DiaryWidget.updateAll(ctx)
        data
    }.onFailure { err ->
        prefs(ctx).edit().putString("last_error", err.message ?: "Ошибка").apply()
    }
}
