package com.codenest.ide

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.codenest.ide.phone.PhoneControl
import java.io.File

/**
 * Foreground service that keeps the code-server backend alive for the whole
 * lifetime of the app: it unpacks the rootfs on first run, launches proot +
 * code-server, holds a wake lock so screen-off never drops the server, and
 * restarts the process if it ever dies.
 */
class ServerService : Service() {

    private val tag = "CodeNest/Service"
    @Volatile private var stopRequested = false
    @Volatile private var worker: Thread? = null
    private var process: Process? = null
    @Volatile private var watcher: Thread? = null
    @Volatile private var agentsThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.i(tag, "⚙️ [onCreate]: creating notification channel")
        createChannel()
        instance = this
    }

    /**
     * Stops the running proot + code-server; [runLoop] starts it again at once,
     * re-reading the binds (e.g. after storage access was granted).
     */
    private fun restartEditorProcess(reason: String) {
        val p = process
        Log.i(tag, "🚀 [restartEditor]: $reason (running=${p?.isAlive == true})")
        // proot ignores SIGTERM while it traces the guest, so a plain destroy()
        // leaves the old editor running. Kill the whole guest tree instead.
        Thread({
            runCatching { p?.destroy() }
            killGuestProcesses()
            runCatching { p?.destroyForcibly() }
            Log.i(tag, "✅ [restartEditor]: old editor stopped (alive=${p?.isAlive == true})")
        }, "codenest-restart").start()
    }

    /**
     * `codenest relink` (in the guest) asks for a restart by writing
     * /root/.codenest/requests/restart; checked every 2 seconds.
     */
    private fun startRestartWatcher() {
        if (watcher != null) return
        val request = SharedStorage.restartRequest(LinuxEnvironment.userHomeDir(this))
        watcher = Thread({
            Log.i(tag, "⚙️ [restartWatcher]: watching ${request.path}")
            while (!stopRequested) {
                try {
                    Thread.sleep(2000)
                    if (request.exists()) {
                        request.delete()
                        restartEditorProcess("restart requested from the terminal (codenest relink)")
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(tag, "🛑 [restartWatcher]: ${e.message}", e)
                }
            }
        }, "codenest-restart-watcher").apply { isDaemon = true; start() }
    }

    /**
     * Sends SIGKILL to every process of this app's uid except the app itself:
     * proot and everything running inside it (code-server, node, the agents).
     * The background agent download is spared (see [isAgentInstaller]), so a
     * restart (e.g. storage access granted on the first start) does not cut it.
     */
    private fun killGuestProcesses() {
        val myPid = android.os.Process.myPid()
        val myUid = android.os.Process.myUid()
        var killed = 0
        var spared = 0
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid == myPid) return@forEach
            val uid = procStatus(pid, "Uid:")?.split(Regex("\\s+"))?.getOrNull(0)?.toIntOrNull()
            if (uid != myUid) return@forEach
            if (isAgentInstaller(pid, myPid)) { spared++; return@forEach }
            runCatching { android.os.Process.sendSignal(pid, 9) }
            killed++
        }
        Log.i(tag, "🛑 [killGuestProcesses]: sent SIGKILL to $killed guest process(es), spared $spared installer process(es)")
    }

    private fun procStatus(pid: Int, key: String): String? = runCatching {
        File("/proc/$pid/status").readLines().firstOrNull { it.startsWith(key) }?.substringAfter(key)?.trim()
    }.getOrNull()

    /** True if [pid] or one of its parents runs the agent download commands. */
    private fun isAgentInstaller(pid: Int, myPid: Int): Boolean {
        var p = pid
        repeat(12) {
            if (p <= 1 || p == myPid) return false
            val cmd = runCatching { File("/proc/$p/cmdline").readText().replace('\u0000', ' ') }.getOrDefault("")
            if (AGENT_MARKERS.any { cmd.contains(it) }) return true
            p = procStatus(p, "PPid:")?.toIntOrNull() ?: return false
        }
        return false
    }

    /**
     * Installs the missing AI agents in the background while the editor runs: Antigravity (small),
     * then Claude Code (186 MB), then the terminal commands. The editor takes the agents in without
     * a reload; meanwhile their progress is in the agents area and in the notification.
     * What does not arrive is tried again on the next start.
     */
    private fun startAgentInstall() {
        if (agentsThread != null) return
        val missingExt = LinuxEnvironment.missingExtensions(this)
        val needGemini = !LinuxEnvironment.hasGeminiCli(this)
        val needClaude = !LinuxEnvironment.hasClaudeCli(this)
        if (missingExt.isEmpty() && !needGemini && !needClaude) {
            Log.i(tag, "✅ [agents]: all AI agents already installed")
            return
        }
        Log.i(tag, "🚀 [agents]: installing in the background: extensions=$missingExt gemini=$needGemini claude=$needClaude")
        ServerState.agentsInstalling = true
        val agents = AgentDownloads.NAMES.keys.filter { it in missingExt }
        AgentDownloads.listener = ::showAgentProgress
        for (id in agents) AgentDownloads.report(this, AgentDownloads.Progress(id, AgentDownloads.Step.WAITING))
        updateNotification(getString(R.string.notif_agents_installing), progress = -1)
        if (agents.isNotEmpty()) toast(R.string.toast_agents_installing)
        agentsThread = Thread({
            try {
                // While one agent is being installed, the next one is already downloading.
                val files = java.util.concurrent.Executors.newSingleThreadExecutor()
                val downloads = agents.map { id -> id to files.submit<File?> { AgentDownloads.download(this, id, show = true) { stopRequested } } }
                files.shutdown()
                for ((id, download) in downloads) {
                    val file = download.get()
                    if (stopRequested) return@Thread
                    AgentDownloads.report(this, AgentDownloads.Progress(id, AgentDownloads.Step.INSTALLING))
                    val ok = (file != null && LinuxEnvironment.installExtensionFile(this, id, file)) ||
                        LinuxEnvironment.ensureEditorExtensions(this, listOf(id)) // code-server's own download
                    LinuxEnvironment.ensureAntigravityOnRight(this)
                    LinuxEnvironment.linkAntigravityIcon(this)
                    AgentDownloads.report(this, AgentDownloads.Progress(id, if (ok) AgentDownloads.Step.READY else AgentDownloads.Step.FAILED))
                }
                updateNotification(getString(R.string.notif_agents_commands), progress = -1)
                LinuxEnvironment.ensureEditorExtensions(this) // Gemini's companion (small)
                if (needClaude) LinuxEnvironment.installClaudeCli(this)
                if (needGemini) LinuxEnvironment.ensureGeminiCli(this)
                val stillExt = LinuxEnvironment.missingExtensions(this)
                val stillGemini = !LinuxEnvironment.hasGeminiCli(this)
                val stillClaude = !LinuxEnvironment.hasClaudeCli(this)
                Log.i(tag, "📦 [agents]: done; still missing extensions=$stillExt gemini=$stillGemini claude=$stillClaude")
                if (stillExt.isNotEmpty() || stillGemini || stillClaude) toast(R.string.toast_agents_failed)
            } catch (e: Exception) {
                Log.e(tag, "🛑 [agents]: background install failed", e)
                toast(R.string.toast_agents_failed)
            } finally {
                ServerState.agentsInstalling = false
                AgentDownloads.listener = null
                agentsThread = null
                updateNotification(getString(R.string.notif_text))
                AppUpdate.writeState(this)
            }
        }, "codenest-agents").also { it.start() }
    }

    private var shownProgress = ""

    /** The notification names what is being downloaded, with its percentage and size. */
    private fun showAgentProgress(p: AgentDownloads.Progress) {
        val mb = 1_000_000
        val (title, text, bar) = when (p.step) {
            AgentDownloads.Step.DOWNLOADING -> Triple(getString(R.string.notif_agent_downloading, p.name, p.percent), getString(R.string.notif_agent_size, p.done / mb, p.total / mb), p.percent)
            AgentDownloads.Step.OFFLINE -> Triple(getString(R.string.notif_agent_offline), getString(R.string.notif_agent_offline_text, p.name), p.percent)
            AgentDownloads.Step.INSTALLING -> Triple(getString(R.string.notif_agent_installing, p.name), getString(R.string.notif_agent_installing_text), -1)
            else -> return
        }
        // Android drops notifications that change too often: only when there is something new to see.
        if (shownProgress == "$title$bar") return
        shownProgress = "$title$bar"
        updateNotification(text, title, bar)
    }

    private fun toast(res: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(this, res, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** [progress]: a bar, -1 for one without a percentage; null: none. */
    private fun updateNotification(text: String, title: String = getString(R.string.notif_title), progress: Int? = null) {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text, title, progress))
        }.onFailure { Log.e(tag, "🛑 [updateNotification]: ${it.message}", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(tag, "🚀 [onStartCommand]: starting foreground")
        startForeground(NOTIF_ID, buildNotification())
        acquireWakeLock()
        if (worker == null) {
            stopRequested = false
            worker = Thread({ runLoop() }, "codenest-server").also { it.start() }
        }
        return START_STICKY
    }

    private fun runLoop() {
        try {
            if (!LinuxEnvironment.isInstalled(this)) {
                ServerState.phase = ServerState.Phase.INSTALLING
                ServerState.message = "Preparing the environment for first use…"
                Log.i(tag, "⚙️ [runLoop]: first-run install")
                LinuxEnvironment.install(this) { pct ->
                    ServerState.installProgress = pct
                    ServerState.message = "Preparing the environment… $pct%"
                }
                ServerState.installProgress = -1
                ServerState.message = "Starting the editor…"
            }

            // The persistent /root must be migrated BEFORE anything writes into it.
            LinuxEnvironment.ensureUserHome(this)

            // First-run editor setup: friendly defaults. Each step is skipped once done.
            LinuxEnvironment.ensureDefaultSettings(this)
            LinuxEnvironment.ensureAgentLayoutSettings(this)
            // Antigravity is the main agent: right-hand side bar, like Antigravity IDE.
            LinuxEnvironment.ensureAntigravityOnRight(this)

            // CodeNest status bar button (📱/⚡) and project menu (local, seconds).
            LinuxEnvironment.ensureCodenestExtension(this)
            LinuxEnvironment.linkAntigravityIcon(this)
            startRestartWatcher()

            // Phone control (ADB): restarts CodeNest's shell helper when it is on.
            PhoneControl.onServiceStarted(this)

            // The AI agents (Antigravity, Claude Code, Gemini CLI) download from
            // the internet - minutes on a new install - so the editor opens first
            // and they install meanwhile, shown in the agents area.
            startAgentInstall()
            // Later on: newer versions of the two agents, and a word when CodeNest has one.
            Updates.start(this)

            var notesDone = false
            while (!stopRequested) {
                ServerState.phase = ServerState.Phase.STARTING
                ServerState.message = "Starting the editor…"
                Log.i(tag, "🚀 [runLoop]: launching proot + code-server")
                val p = LinuxEnvironment.buildProcess(this).start()
                process = p
                if (!notesDone) {
                    notesDone = true
                    // CodeNest-links.md in every project, in the background.
                    Thread({ LinuxEnvironment.refreshProjectNotes(this) }, "codenest-notes").start()
                }
                val code = p.waitFor()
                Log.w(tag, "🛑 [runLoop]: server exited code=$code stopRequested=$stopRequested")
                if (stopRequested) break
                // Crashed/exited unexpectedly: brief backoff, then relaunch.
                ServerState.phase = ServerState.Phase.STARTING
                ServerState.message = "Reconnecting the editor…"
                Thread.sleep(1500)
            }
        } catch (t: Throwable) {
            Log.e(tag, "🛑 [runLoop]: fatal", t)
            ServerState.phase = ServerState.Phase.ERROR
            ServerState.message = "Server error: ${t.message}"
        }
    }

    override fun onDestroy() {
        Log.w(tag, "🛑 [onDestroy]")
        if (instance === this) instance = null
        stopRequested = true
        runCatching { process?.destroy() }
        releaseWakeLock()
        super.onDestroy()
    }

    // --- helpers -----------------------------------------------------------

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "codenest:server").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String = getString(R.string.notif_text), title: String = getString(R.string.notif_title), progress: Int? = null): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { if (progress != null) setProgress(100, maxOf(progress, 0), progress < 0) }
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "codenest_server"
        private const val NOTIF_ID = 1001
        // Command-line pieces of the agent downloads (see LinuxEnvironment).
        private val AGENT_MARKERS = listOf("--install-extension ${AgentDownloads.GUEST_DIR}/", "--install-extension google.", "--install-extension anthropic.", "@google/gemini-cli", "install -g @anthropic-ai/claude-code")

        @Volatile private var instance: ServerService? = null

        /** Restarts the editor backend if it is running (no-op otherwise). */
        fun restartEditor(reason: String): Boolean {
            val s = instance ?: return false
            s.restartEditorProcess(reason)
            return true
        }

        fun start(ctx: Context) {
            val i = Intent(ctx, ServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }
    }
}
