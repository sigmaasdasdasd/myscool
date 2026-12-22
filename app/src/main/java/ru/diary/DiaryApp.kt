package ru.diary

import android.app.Application
import android.os.Build
import android.os.Process
import java.io.PrintWriter
import java.io.StringWriter
import kotlin.system.exitProcess

class DiaryApp : Application() {
    override fun onCreate() {
        super.onCreate()

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val stack = StringWriter().also { writer ->
                    error.printStackTrace(PrintWriter(writer))
                }.toString()

                val report = buildString {
                    append("Устройство: ")
                    append(Build.MANUFACTURER)
                    append(' ')
                    append(Build.MODEL)
                    append('\n')
                    append("Android: ")
                    append(Build.VERSION.RELEASE)
                    append(" (SDK ")
                    append(Build.VERSION.SDK_INT)
                    append(")\n")
                    append("Поток: ")
                    append(thread.name)
                    append("\n\n")
                    append(stack)
                }.take(20000)

                getSharedPreferences("d", MODE_PRIVATE)
                    .edit()
                    .putString("startup_crash", report)
                    .commit()
            } catch (_: Throwable) {
                // Keep the original crash handling even if saving the report fails.
            }

            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, error)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }
}
