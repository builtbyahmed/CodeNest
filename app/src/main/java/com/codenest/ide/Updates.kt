package com.codenest.ide

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Once a day: newer versions of Claude Code and Antigravity are installed by themselves, on Wi-Fi
 * only, and [AppUpdate] looks whether CodeNest has one (which it never installs by itself).
 */
object Updates {
    private const val TAG = "CodeNest/Updates"
    private const val DAY_MS = 24 * 60 * 60_000L
    private const val LOOK_MS = 30 * 60_000L
    private const val CLAUDE = "anthropic.claude-code"
    private const val ANTIGRAVITY = "google.google-antigravity"
    @Volatile private var thread: Thread? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updates", Context.MODE_PRIVATE)

    fun start(context: Context) {
        if (thread != null) return
        val ctx = context.applicationContext
        AppUpdate.writeState(ctx)
        thread = Thread({
            Thread.sleep(60_000) // the editor starts first
            while (true) {
                try {
                    val now = System.currentTimeMillis()
                    if (now - prefs(ctx).getLong("app_checked", 0) >= DAY_MS) AppUpdate.check(ctx)
                    if (now - prefs(ctx).getLong("agents_checked", 0) >= DAY_MS && unmetered(ctx) && !ServerState.agentsInstalling) updateAgents(ctx)
                } catch (e: Exception) {
                    Log.e(TAG, "🛑 [loop]: failed, trying again later", e)
                }
                Thread.sleep(LOOK_MS)
            }
        }, "codenest-updates").apply { isDaemon = true; start() }
    }

    fun appChecked(ctx: Context) = prefs(ctx).edit().putLong("app_checked", System.currentTimeMillis()).apply()

    private fun unmetered(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm?.activeNetwork != null && !cm.isActiveNetworkMetered
    }

    fun fetch(url: String): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "CodeNest")
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (c.responseCode == 404) throw java.io.FileNotFoundException("HTTP 404 from ${URL(url).host}")
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode} from ${URL(url).host}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun isNewer(newest: String, installed: String?) = installed != null && LinuxEnvironment.compareVersions(newest, installed) > 0

    private fun updateAgents(ctx: Context) {
        Log.i(TAG, "⚙️ [updateAgents]: looking for newer versions")
        var extensions = false
        for (id in listOf(CLAUDE, ANTIGRAVITY)) {
            val newest = AgentDownloads.newest(id).version
            val installed = LinuxEnvironment.extensionVersion(ctx, id)
            Log.i(TAG, "📦 [updateAgents]: $id $installed, newest $newest")
            if (!isNewer(newest, installed)) continue
            LinuxEnvironment.updateExtension(ctx, id)
            if (isNewer(LinuxEnvironment.extensionVersion(ctx, id) ?: "0", installed)) extensions = true
        }
        if (extensions) {
            // An update brings the original files back: CodeNest's changes again, then a reload when nothing runs.
            LinuxEnvironment.ensureAntigravityOnRight(ctx)
            LinuxEnvironment.linkAntigravityIcon(ctx)
            ServerState.agentsUpdated = true
        }
        val newest = JSONObject(fetch("https://registry.npmjs.org/@anthropic-ai/claude-code/latest")).getString("version")
        val installed = LinuxEnvironment.claudeCliVersion(ctx)
        Log.i(TAG, "📦 [updateAgents]: claude command $installed, newest $newest")
        if (isNewer(newest, installed)) LinuxEnvironment.installClaudeCli(ctx, newest)
        prefs(ctx).edit().putLong("agents_checked", System.currentTimeMillis()).apply()
        AppUpdate.writeState(ctx)
        Log.i(TAG, "✅ [updateAgents]: done, editor reload needed=$extensions")
    }

    /** For the panel. */
    fun versions(ctx: Context): JSONObject = JSONObject()
        .put("claude", LinuxEnvironment.extensionVersion(ctx, CLAUDE) ?: "")
        .put("antigravity", LinuxEnvironment.extensionVersion(ctx, ANTIGRAVITY) ?: "")
        .put("checked", prefs(ctx).getLong("agents_checked", 0))
}
