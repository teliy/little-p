package org.littlep.proxy

import android.app.Application
import android.content.Context
import android.util.Log
import java.io.File

/**
 * Keeps the stack trace of the last uncaught crash in a file: the in-memory
 * journal dies with the process, so the "Журнал" tab re-shows the saved
 * trace on the next launch. Java/Kotlin crashes only — native crashes are
 * not routed through the default handler.
 */
object CrashGuard {

    private const val FILE_NAME = "crash_last.txt"
    private const val MAX_LEN = 6000

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sb = StringBuilder()
                sb.append("Uncaught exception in thread '").append(thread.name).append("'\n")
                sb.append(Log.getStackTraceString(throwable))
                File(appContext.filesDir, FILE_NAME).writeText(sb.toString().take(MAX_LEN))
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Returns the saved trace (and deletes the file) or null. */
    fun consumePending(context: Context): String? {
        return runCatching {
            val f = File(context.filesDir, FILE_NAME)
            if (!f.exists()) return null
            val text = f.readText()
            f.delete()
            text.ifBlank { null }
        }.getOrNull()
    }
}

/** Application class: installs the crash guard before anything else starts. */
class LittlePApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashGuard.install(this)
    }
}
