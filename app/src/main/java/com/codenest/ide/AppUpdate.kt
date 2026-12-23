package com.codenest.ide

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * CodeNest's own updates, from its public releases on GitHub. A new version is only announced (a
 * notification, once, and the panel); it is downloaded and installed when the user taps Update,
 * and can be skipped. Android asks before installing, and accepts only files signed with
 * CodeNest's own key.
 *
 * The panel reads ~/.codenest/update.json and sends codenest://update/check, get or skip.
 */
object AppUpdate {
    private const val TAG = "CodeNest/AppUpdate"
    private const val CHANNEL = "codenest_updates"
    const val NOTIF_ID = 3001
    private const val FILE = "CodeNest-update.apk"

    /** What the panel shows: none, checking, available, downloading, ready (to install) or error. */
    @Volatile private var state = "none"
    @Volatile private var message = ""
    @Volatile private var progress = 0
    @Volatile private var worker: Thread? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private fun file(ctx: Context) = File(ctx.getExternalFilesDir(null), FILE)
    fun installedVersion(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0"

    /** The newest release seen, null when the installed version is not older. */
    private fun newer(ctx: Context): JSONObject? = runCatching { JSONObject(prefs(ctx).getString("latest", "")!!) }.getOrNull()
        ?.takeIf { LinuxEnvironment.compareVersions(it.getString("version"), installedVersion(ctx)) > 0 }

    /** The version that can be installed, with what is new in it. */
    fun available(ctx: Context): Pair<String, String>? = newer(ctx)?.let {
        val size = it.optLong("size") / 1_000_000
        it.getString("version") to ctx.getString(R.string.update_about, installedVersion(ctx), size) + "\n\n" + it.optString("notes")
    }

    private fun set(ctx: Context, s: String, m: String = "") {
        if (s != state) Log.i(TAG, "📦 [State Update]: $state -> $s $m")
        state = s
        message = m
        writeState(ctx)
    }

    @Synchronized fun writeState(ctx: Context) {
        runCatching {
            val latest = newer(ctx)
            val f = File(LinuxEnvironment.userHomeDir(ctx), ".codenest/update.json")
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, ".update.json.tmp")
            tmp.writeText(JSONObject()
                .put("installed", installedVersion(ctx))
                .put("latest", latest?.getString("version") ?: "")
                .put("size", latest?.optLong("size") ?: 0)
                .put("notes", latest?.optString("notes") ?: "")
                .put("skipped", latest != null && prefs(ctx).getString("skipped", "") == latest.getString("version"))
                .put("state", if (state == "none" && latest != null) "available" else state)
                .put("message", message)
                .put("progress", progress)
                .put("checked", prefs(ctx).getLong("app_checked", 0))
                .put("agents", Updates.versions(ctx))
                .toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }.onFailure { Log.e(TAG, "🛑 [writeState]: cannot write update.json", it) }
    }

    fun command(ctx: Context, action: String) {
        val app = ctx.applicationContext
        Log.i(TAG, "👆 [command]: $action")
        when (action) {
            "check" -> background { set(app, "checking"); check(app, asked = true) }
            "get" -> background { get(app) }
            "skip" -> {
                prefs(app).edit().putString("skipped", newer(app)?.getString("version") ?: "").apply()
                app.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
                writeState(app)
            }
            else -> Log.w(TAG, "⚠️ [command]: unknown $action")
        }
    }

    @Synchronized private fun background(block: () -> Unit) {
        if (worker?.isAlive == true) { Log.i(TAG, "⚠️ [background]: still busy"); return }
        worker = Thread(block, "codenest-app-update").also { it.start() }
    }

    /** Asks GitHub for the newest release (a public page: no account, nothing about the user is sent). */
    fun check(ctx: Context, asked: Boolean = false) {
        Log.i(TAG, "🚀 [check]: ${ctx.getString(R.string.update_api)}")
        try {
            val r = JSONObject(Updates.fetch(ctx.getString(R.string.update_api)))
            val assets = r.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.first { it.getString("name").endsWith(".apk") }
            val latest = JSONObject().put("version", r.getString("tag_name").removePrefix("v"))
                .put("url", apk.getString("browser_download_url")).put("size", apk.optLong("size"))
                .put("sha256", apk.optString("digest").removePrefix("sha256:").takeIf { it.length == 64 } ?: "")
                .put("notes", r.optString("body").take(1500))
            prefs(ctx).edit().putString("latest", latest.toString()).apply()
            Updates.appChecked(ctx)
            Log.i(TAG, "✅ [check]: newest ${latest.getString("version")}, installed ${installedVersion(ctx)}")
            if (state == "checking" || state == "error") set(ctx, "none") else writeState(ctx)
            announce(ctx)
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [check]: failed", e)
            if (asked) set(ctx, "error", ctx.getString(R.string.update_no_check))
        }
    }

    /** One notification for each new version. */
    private fun announce(ctx: Context) {
        val version = newer(ctx)?.getString("version") ?: return
        val p = prefs(ctx)
        if (version == p.getString("skipped", "") || version == p.getString("announced", "")) return
        p.edit().putString("announced", version).apply()
        notify(ctx, ctx.getString(R.string.update_title, version), ctx.getString(R.string.update_text), "get", ctx.getString(R.string.update_get))
    }

    /** Downloads the newest version if it is not here yet, then installs it. */
    private fun get(ctx: Context) {
        val latest = newer(ctx) ?: return writeState(ctx)
        val f = file(ctx)
        try {
            if (!isGood(ctx, f, latest)) {
                f.delete()
                download(ctx, latest, f)
                if (!isGood(ctx, f, latest)) throw IllegalStateException(ctx.getString(R.string.update_bad_file))
            }
            set(ctx, "ready")
            if (ServerState.visible) install(ctx, f)
            else notify(ctx, ctx.getString(R.string.update_ready, latest.getString("version")), ctx.getString(R.string.update_ready_text), "get", ctx.getString(R.string.update_install))
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [get]: failed", e)
            set(ctx, "error", ctx.getString(R.string.update_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun download(ctx: Context, latest: JSONObject, f: File) {
        val url = latest.getString("url")
        Log.i(TAG, "🚀 [download]: $url")
        progress = 0
        set(ctx, "downloading")
        val dm = ctx.getSystemService(DownloadManager::class.java)
        val id = dm.enqueue(DownloadManager.Request(Uri.parse(url))
            .setTitle("CodeNest " + latest.getString("version"))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationUri(Uri.fromFile(f)))
        while (true) {
            Thread.sleep(1000)
            dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
                if (!c.moveToFirst()) throw IllegalStateException(ctx.getString(R.string.update_cancelled))
                fun value(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
                val done = value(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val total = value(DownloadManager.COLUMN_TOTAL_SIZE_BYTES).takeIf { it > 0 } ?: latest.optLong("size")
                when (value(DownloadManager.COLUMN_STATUS).toInt()) {
                    DownloadManager.STATUS_SUCCESSFUL -> { Log.i(TAG, "✅ [download]: $done bytes"); return }
                    DownloadManager.STATUS_FAILED -> {
                        val reason = value(DownloadManager.COLUMN_REASON).toInt()
                        dm.remove(id)
                        throw IllegalStateException(if (reason == DownloadManager.ERROR_INSUFFICIENT_SPACE) ctx.getString(R.string.update_no_space) else "error $reason")
                    }
                }
                val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                if (pct != progress) { progress = pct; writeState(ctx) }
            }
        }
    }

    /** Complete, really CodeNest, and newer. Android checks the signature itself when installing. */
    private fun isGood(ctx: Context, f: File, latest: JSONObject): Boolean {
        if (!f.isFile || (latest.optLong("size") > 0 && f.length() != latest.optLong("size"))) return false
        val sha = latest.optString("sha256")
        if (sha.isNotEmpty()) {
            val d = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { s -> val b = ByteArray(1 shl 16); while (true) { val n = s.read(b); if (n < 0) break; d.update(b, 0, n) } }
            if (d.digest().joinToString("") { "%02x".format(it) } != sha.lowercase()) { Log.e(TAG, "🛑 [isGood]: wrong checksum"); return false }
        }
        val info = ctx.packageManager.getPackageArchiveInfo(f.path, 0)
        val mine = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        Log.i(TAG, "📦 [isGood]: ${info?.packageName} ${info?.versionName} (${info?.longVersionCode}), installed ${mine.longVersionCode}")
        return info != null && info.packageName == ctx.packageName && info.longVersionCode > mine.longVersionCode
    }

    private fun install(ctx: Context, f: File) {
        Log.i(TAG, "🚀 [install]: handing ${f.length()} bytes to Android")
        val installer = ctx.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(f.length())
        })
        installer.openSession(id).use { s ->
            s.openWrite("CodeNest", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out, 1 shl 16) }; s.fsync(out) }
            val result = PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
            s.commit(result.intentSender)
        }
    }

    /** Android's answer: its own "Update this app?" question, or why it did not install. */
    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
            val text = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            Log.i(TAG, "📦 [InstallReceiver]: status=$status $text")
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val question = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    runCatching { ctx.startActivity(question.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { Log.e(TAG, "🛑 [InstallReceiver]: cannot ask", it) }
                }
                PackageInstaller.STATUS_SUCCESS -> { }
                PackageInstaller.STATUS_FAILURE_ABORTED -> set(ctx, "none") // the user said no: Update is still there
                else -> set(ctx, "error", ctx.getString(R.string.update_failed, text ?: "$status"))
            }
        }
    }

    /** After an update the downloaded file is of no more use. */
    fun cleanUp(ctx: Context) { if (file(ctx).exists() && newer(ctx) == null) { Log.i(TAG, "📦 [cleanUp]: ${file(ctx).delete()}") } }

    private fun notify(ctx: Context, title: String, text: String, action: String, label: String) {
        val mgr = ctx.getSystemService(NotificationManager::class.java) ?: return
        mgr.createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT))
        fun open(what: String, code: Int) = PendingIntent.getActivity(ctx, code,
            Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_UPDATE, what).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open("show", 31))
            .addAction(Notification.Action.Builder(null, label, open(action, 32)).build())
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.update_skip), open("skip", 33)).build())
            .setAutoCancel(true)
            .build()
        runCatching { mgr.notify(NOTIF_ID, n) }.onFailure { Log.e(TAG, "🛑 [notify]: failed", it) }
    }
}
