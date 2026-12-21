package org.littlep.proxy

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Self-updater: asks GitHub Releases (repo [REPO]) for the latest build,
 * compares versionCode with the installed one, downloads the APK through
 * DownloadManager and hands the file to the Android package installer.
 *
 * CI publishes the assets for every build of `main` (a pre-release tagged
 * "latest"): version.json {"versionCode":…, "versionName":…, "apk":…} plus
 * little-p-&lt;version&gt;-release.apk / little-p-&lt;version&gt;-debug.apk.
 */
object Updater {

    const val REPO = "teliy/little-p"

    class Info(
        val versionCode: Long,
        val versionName: String,
        val apkUrl: String,
        val apkName: String,
        val notes: String?
    )

    sealed class Result {
        object UpToDate : Result()
        data class UpdateAvailable(val info: Info) : Result()
        data class Error(val message: String) : Result()
    }

    @Volatile var pendingDownloadId: Long = -1L
        private set
    @Volatile var pendingFile: File? = null
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    fun installedVersionCode(context: Context): Long = try {
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    } catch (e: Exception) {
        0L
    }

    fun installedVersionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    /** Checks GitHub Releases; the callback runs on the main thread. */
    fun check(context: Context, callback: (Result) -> Unit) {
        val ctx = context.applicationContext
        val installedCode = installedVersionCode(ctx)
        executor.execute {
            val result: Result = try {
                // NOTE: /releases/latest never returns pre-releases (it 404s on
                // repos that publish only those) — walk the release list instead,
                // newest first, and take the first release that has assets.
                val releases = JSONArray(httpGet("https://api.github.com/repos/$REPO/releases?per_page=10"))
                var release: JSONObject? = null
                for (i in 0 until releases.length()) {
                    val r = releases.getJSONObject(i)
                    if (r.optBoolean("draft")) continue
                    if (r.getJSONArray("assets").length() > 0) {
                        release = r
                        break
                    }
                }
                release = requireNotNull(release) { "no releases with assets" }
                val assets = release.getJSONArray("assets")

                var meta: JSONObject? = null
                var apkUrl: String? = null
                var apkName: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name")
                    when {
                        name == "version.json" ->
                            try { meta = JSONObject(httpGet(a.getString("browser_download_url"))) }
                            catch (e: Exception) { }
                        name.endsWith(".apk") ->
                            if (apkUrl == null || name.contains("release")) {
                                apkUrl = a.getString("browser_download_url")
                                apkName = name
                            }
                    }
                }

                val code = meta?.optLong("versionCode", -1L) ?: -1L
                val wanted = meta?.optString("apk")?.takeIf { it.isNotEmpty() }
                if (wanted != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name") == wanted) {
                            apkUrl = a.getString("browser_download_url")
                            apkName = wanted
                        }
                    }
                }

                val versionName = meta?.optString("versionName")?.takeIf { it.isNotEmpty() }
                    ?: apkName?.removePrefix("little-p-")
                        ?.removeSuffix("-release.apk")?.removeSuffix("-debug.apk")
                    ?: "?"

                when {
                    code <= 0L || apkUrl == null ->
                        Result.Error("release assets missing")
                    code <= installedCode ->
                        Result.UpToDate
                    else ->
                        Result.UpdateAvailable(
                            Info(code, versionName, apkUrl, apkName ?: "little-p.apk",
                                release.optString("body").takeIf { it.isNotBlank() })
                        )
                }
            } catch (e: Exception) {
                Result.Error(e.message ?: e.javaClass.simpleName)
            }
            when (result) {
                is Result.UpToDate ->
                    LogJournal.i("update", ctx.getString(R.string.log_update_up_to_date))
                is Result.UpdateAvailable ->
                    LogJournal.i("update", ctx.getString(R.string.log_update_available, result.info.versionName))
                is Result.Error ->
                    LogJournal.w("update", ctx.getString(R.string.log_update_check_failed, result.message))
            }
            mainHandler.post { callback(result) }
        }
    }

    /** Starts the download in DownloadManager. Returns false if it could not start. */
    fun download(context: Context, info: Info): Boolean {
        return try {
            val ctx = context.applicationContext
            val base = ctx.getExternalFilesDir(null) ?: return false
            val file = File(File(base, "update"), info.apkName)
            file.delete() // DownloadManager refuses an existing destination
            val dm = ctx.getSystemService(DownloadManager::class.java)
            val request = DownloadManager.Request(Uri.parse(info.apkUrl))
                .setTitle(info.apkName)
                .setDescription("little-p")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(ctx, null, "update/" + info.apkName)
            pendingFile = file
            pendingDownloadId = dm.enqueue(request)
            LogJournal.i("update", ctx.getString(R.string.log_update_downloading, info.versionName))
            true
        } catch (e: Exception) {
            LogJournal.w(
                "update",
                context.getString(R.string.log_update_download_failed)
            )
            false
        }
    }

    /** True when the finished download (matched by id) succeeded. */
    fun isDownloadOk(context: Context, id: Long): Boolean {
        if (id <= 0 || id != pendingDownloadId) return false
        return try {
            val dm = context.getSystemService(DownloadManager::class.java)
            val cursor = dm.query(DownloadManager.Query().setFilterById(id))
            cursor.use { c ->
                if (c.moveToFirst()) {
                    val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    status == DownloadManager.STATUS_SUCCESSFUL
                } else {
                    false
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Clears the pending-download state (called after the install was offered). */
    fun clearPending() {
        pendingDownloadId = -1L
        pendingFile = null
    }

    /**
     * Checks a pending finished download: if it succeeded, opens the installer
     * once and clears the state. Safe to call repeatedly (e.g. from onStart) —
     * it is a no-op while nothing is pending. This covers the case when the
     * download finished while the app was in the background.
     */
    fun consumePendingInstall(context: Context) {
        val id = pendingDownloadId
        if (id <= 0) return
        val ok = isDownloadOk(context, id)
        LogJournal.i(
            "update",
            context.getString(if (ok) R.string.log_update_downloaded else R.string.log_update_download_failed)
        )
        if (ok) {
            promptInstall(context)
        } else {
            clearPending()
        }
    }

    /** Opens the downloaded APK with the system installer (needs FileProvider). */
    fun promptInstall(context: Context) {
        val file = pendingFile ?: return
        clearPending()
        installApk(context, file)
    }

    private fun installApk(context: Context, file: File) {
        if (!file.exists()) return
        try {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Exception) {
            // installer not reachable — ignore
        }
    }

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "little-p-android")
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            return text
        } finally {
            conn.disconnect()
        }
    }
}
