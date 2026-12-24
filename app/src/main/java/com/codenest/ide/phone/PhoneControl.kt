package com.codenest.ide.phone

import com.codenest.ide.BuildConfig
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.codenest.ide.LinuxEnvironment
import com.codenest.ide.MainActivity
import com.codenest.ide.R
import com.codenest.ide.SharedStorage
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

/**
 * Phone control: gives the agents ADB ("shell") rights on this phone.
 *
 * Wireless debugging is used only for a few seconds, to start [ShellHelper]
 * with the shell identity; then it is switched off again. The helper listens
 * on 127.0.0.1 only and accepts nothing without the token kept here, so no
 * other device ever sees an open port, and it keeps working on mobile data or
 * offline until the phone restarts (after which one Wi-Fi moment restarts it).
 *
 * One-time setup: pairing with wireless debugging (code typed into a
 * notification while Settings shows it), then CodeNest grants itself
 * WRITE_SECURE_SETTINGS so it can switch wireless debugging on and off alone.
 *
 * Everything runs on one background thread; the state is mirrored to
 * ~/.codenest/phone/state.json for the CodeNest panel and the `adb` command.
 */
object PhoneControl {
    private const val TAG = "CodeNest/Phone"
    private const val PREFS = "phone_control"
    private const val CHANNEL = "codenest_phone"
    private const val NOTIF_PAIR = 2001
    private const val NOTIF_RESULT = 2002
    const val ACTION_PAIR_CODE = "com.codenest.ide.phone.PAIR_CODE"
    const val ACTION_PAIR_CANCEL = "com.codenest.ide.phone.PAIR_CANCEL"
    const val KEY_CODE = "code"
    private const val ADB_WIFI = "adb_wifi_enabled"
    private const val PAIRING_MINUTES = 10L
    private const val ERROR_RETRY_MS = 5 * 60_000L
    private const val HELPER_DIR = "/data/local/tmp/codenest"

    enum class State(val text: String) {
        OFF("Off."),
        UNSUPPORTED("Phone control needs Android 11 or newer (it starts through Wireless debugging, which Android 10 does not have)."),
        NEEDS_DEV_OPTIONS("Developer options are off. Turn them on once:"),
        NEEDS_PAIRING("Not set up yet. Tap Turn on and follow the steps (one time only)."),
        PAIRING("Waiting for the pairing code: open Wireless debugging › Pair device with pairing code, then type the code into the CodeNest notification."),
        WAITING_WIFI("Waiting for Wi-Fi. After a phone restart it needs Wi-Fi once to start; afterwards it works on mobile data or offline."),
        NEEDS_WIRELESS_DEBUGGING("Turn on Wireless debugging once (Settings › Developer options), then tap Retry."),
        NEEDS_NETWORK_APPROVAL("Android asks whether to allow wireless debugging on this Wi-Fi: tick \"Always allow on this network\" and tap Allow, then tap Retry."),
        NEEDS_USB_DEBUGGING("USB debugging is off, and Android stops phone control without it. Tap Turn on to switch it on again."),
        STARTING("Starting…"),
        READY("On. Claude and Antigravity can use adb in the terminal."),
        ERROR("Could not start."),
    }

    @Volatile var state: State = State.OFF
        private set
    @Volatile private var detail: String = ""

    private lateinit var app: Context
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "codenest-phone") }
    private val queued = AtomicBoolean(false)
    @Volatile private var lastErrorAt = 0L
    @Volatile private var pairingPort = -1
    @Volatile private var pairingHost: String? = null
    /** Pairing ports already closed by Android: some phones go on announcing them. */
    private val deadPairingPorts = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private var pairingMdns: AdbMdns? = null
    private var pairingGen = 0
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var monitor: Thread? = null

    /** Turned off (or forgotten), or a manual step is waiting: the running attempt stops at its next step. */
    private fun aborted() = !isEnabled(app) || manualWaiting
    @Volatile private var manualWaiting = false

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun isEnabled(ctx: Context): Boolean { init(ctx); return prefs().getBoolean("enabled", false) }
    private fun isPaired() = prefs().getBoolean("paired", false)
    private fun setPaired(v: Boolean) = prefs().edit().putBoolean("paired", v).apply()

    fun init(ctx: Context) {
        if (!::app.isInitialized) app = ctx.applicationContext
    }

    // ---- Entry points ----------------------------------------------------------

    /** Called by ServerService at every start (app opened, boot, update). */
    fun onServiceStarted(ctx: Context) {
        init(ctx)
        Log.i(TAG, "⚙️ [onServiceStarted]: enabled=${isEnabled(app)} paired=${isPaired()}")
        createChannel()
        if (isEnabled(app)) {
            worker.execute { ensureAgentRules() } // an update may bring newer rules
            request("service started", force = false)
        } else worker.execute {
            // Closed by Android in the middle of a "Turn off"? Then finish it now.
            if (!isEnabled(app)) { if (adminInfo() != null) sleepHelper(); setState(State.OFF) }
        }
        startMonitor()
    }

    /** What the user must do first, checked on the UI thread before turning on. */
    enum class Need { NOTHING, UNSUPPORTED, DEV_OPTIONS, PAIRING, USB_DEBUGGING }

    /** Wireless debugging exists from Android 11 (API 30). */
    private fun supported() = android.os.Build.VERSION.SDK_INT >= 30

    fun need(ctx: Context): Need {
        init(ctx)
        return when {
            !supported() -> Need.UNSUPPORTED
            !devOptionsOn() -> Need.DEV_OPTIONS
            // Started over the cable, then turned off: the helper only sleeps, no pairing needed.
            !isPaired() && !canTryStoredKey() && !prefs().getBoolean("asleep", false) -> Need.PAIRING
            !usbDebuggingOn() && !prefs().getBoolean("usb_consent", false) -> Need.USB_DEBUGGING
            else -> Need.NOTHING
        }
    }

    /**
     * The user agreed (in the setup dialog) that CodeNest keeps USB debugging on. The
     * helper is a child of Android's ADB service: with USB debugging AND wireless
     * debugging off, Android stops that service and kills everything it started.
     * USB debugging opens no network port.
     */
    fun allowUsbDebugging(ctx: Context) {
        init(ctx)
        Log.i(TAG, "👆 [allowUsbDebugging]: agreed")
        prefs().edit().putBoolean("usb_consent", true).apply()
    }

    /** A key that was never refused may still be paired: worth one try before asking for a code. */
    private fun canTryStoredKey() =
        canWriteSecureSettings() && PhoneAdb.hasIdentity(app) && !prefs().getBoolean("key_refused", false)

    /**
     * The on/off switch of the CodeNest panel. Off: [done] gets true once the agents' commands
     * have really ended, false when that is not certain (called on a background thread).
     */
    fun setEnabled(ctx: Context, on: Boolean, done: (Boolean) -> Unit = {}) {
        init(ctx)
        Log.i(TAG, "👆 [setEnabled]: $on")
        // Off is on the disk before anything else: it must hold even if Android closes the app now.
        prefs().edit().putBoolean("enabled", on).apply { if (on) apply() else commit() }
        if (on) {
            stopUnsure = false
            worker.execute { ensureAgentRules() }
            request("turned on", force = true)
        } else {
            // At once, not after whatever the worker is doing: this is also the agents' Stop button.
            writeState() // the agents' adb tells them why their command ended
            Thread({
                val ok = synchronized(keyLock) { isEnabled(app) || withdrawKey() != false } // on again already: turnOff() does it, in its turn
                Log.i(TAG, "🛑 [setEnabled]: the agents' commands stopped=$ok")
                if (!ok) toast(app.getString(R.string.phone_stop_unsure))
                done(ok)
            }, "codenest-stop").start()
            worker.execute { turnOff() }
        }
    }

    /**
     * "Stop agent": ends everything the agents run on the phone and closes the hidden screen; phone control
     * stays connected. If the helper does not confirm it, phone control is turned off instead: Stop always
     * stops. [done]: did it stop, and is phone control still on (called on a background thread).
     */
    fun stopAgent(ctx: Context, done: (Boolean, Boolean) -> Unit) {
        init(ctx)
        Log.i(TAG, "👆 [stopAgent]")
        Thread({
            for (i in 1..2) {
                val r = call(JSONObject().put("op", "halt"), 3000)
                if (r != null && r.optInt("left") == 0) {
                    Log.i(TAG, "✅ [stopAgent]: stopped, phone control stays on")
                    done(true, true)
                    return@Thread
                }
                Log.w(TAG, "⚠️ [stopAgent]: try $i: ${r ?: "no answer"}")
            }
            setEnabled(ctx, false) { done(it, false) }
        }, "codenest-halt").start()
    }

    /** One key change at a time: a late "off" must not undo a newer "on". */
    private val keyLock = Any()

    /** Takes the agents' key back and ends their commands. True: done. Null: no helper runs. False: not certain. */
    private fun withdrawKey(): Boolean? {
        val port = adminInfo()?.optInt("port") ?: return null
        for (i in 1..3) {
            try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1500) } }
            catch (e: java.net.ConnectException) { return null }
            catch (e: Exception) { Log.e(TAG, "🛑 [withdrawKey]: try $i", e); continue }
            val r = call(JSONObject().put("op", "rekey").put("newToken", ""), 3000)
            if (r != null && r.optInt("left") == 0) return true
            Log.w(TAG, "⚠️ [withdrawKey]: try $i: ${r ?: "no answer"}")
        }
        return false
    }

    /** The helper goes on running without a key for the agents: "Turn on" wakes it offline. */
    private fun sleepHelper(): Unit = synchronized(keyLock) {
        val r = withdrawKey()
        Log.i(TAG, "📦 [sleepHelper]: helper ${if (r != null) "asleep" else "not running"}")
        prefs().edit().putBoolean("asleep", r != null).apply()
        helperFile().delete()
        if (stopUnsure && r != false) toast(app.getString(R.string.watch_stopped))
        stopUnsure = r == false
        if (stopUnsure) Thread({
            Thread.sleep(5_000)
            worker.execute { if (stopUnsure && !isEnabled(app)) sleepHelper() }
        }, "codenest-stop-again").apply { isDaemon = true; start() }
    }

    /** The last "off" could not be confirmed: [sleepHelper] goes on trying. */
    @Volatile private var stopUnsure = false

    // ---- The owner's settings for the agents' work --------------------------------------

    private val MODES = listOf("auto", "hidden", "owner")
    private val MINUTES = listOf(1, 5, 10, 30)
    private fun mode() = prefs().getString("screen_mode", "auto")!!
    private fun idleMinutes() = prefs().getInt("idle_minutes", 5)

    /** From the panel: "mode-auto", "mode-hidden", "mode-owner", or "idle-5" (minutes). */
    fun setOption(ctx: Context, option: String) {
        init(ctx)
        val value = option.substringAfter('-')
        Log.i(TAG, "👆 [setOption]: $option")
        when {
            option.startsWith("mode-") && value in MODES -> prefs().edit().putString("screen_mode", value).apply()
            option.startsWith("idle-") && value.toIntOrNull() in MINUTES -> prefs().edit().putInt("idle_minutes", value.toInt()).apply()
            else -> { Log.w(TAG, "⚠️ [setOption]: unknown option $option"); return }
        }
        writeState()
        worker.execute { if (isEnabled(app)) sendOptions() }
    }

    private fun sendOptions() {
        val req = JSONObject().put("op", "options").put("mode", mode()).put("idle", idleMinutes()).put("bars", WatchActivity.barsPx(app))
        val ok = call(req, 1500) != null
        Log.i(TAG, "📦 [sendOptions]: mode=${mode()} idle=${idleMinutes()} ok=$ok")
    }

    /** What the panel shows may have changed outside CodeNest (a permission in Android's settings). */
    fun refreshState(ctx: Context) { init(ctx); worker.execute { writeState() } }

    /** Shows the bubble while the agents' hidden screen is open. */
    private fun followScreen() {
        while (true) {
            if (isEnabled(app) && state == State.READY) try {
                openStream(app, "screen", 90_000).use { s ->
                    val input = java.io.DataInputStream(s.getInputStream())
                    while (true) when (input.readInt()) { 1 -> AgentBubble.screen(app, true); 0 -> AgentBubble.screen(app, false) }
                }
            } catch (e: Exception) {
                Log.i(TAG, "📦 [followScreen]: ${e.javaClass.simpleName}: ${e.message}")
            }
            AgentBubble.screen(app, false)
            Thread.sleep(3000)
        }
    }

    /** Pictures of the agents' hidden screen (see ShellHelper's "watch"), until the socket is closed. */
    fun openWatch(ctx: Context): Socket = openStream(ctx, "watch", 10_000)

    private fun openStream(ctx: Context, op: String, timeoutMs: Int): Socket {
        init(ctx)
        val info = adminInfo()?.takeIf { isEnabled(app) } ?: throw IllegalStateException("phone control is off")
        val s = Socket()
        try {
            s.connect(InetSocketAddress("127.0.0.1", info.getInt("port")), 1500)
            s.soTimeout = timeoutMs
            s.getOutputStream().apply {
                write((JSONObject().put("token", info.getString("token")).put("op", op).toString() + "\n").toByteArray())
                flush()
            }
            return s
        } catch (e: Exception) {
            s.close()
            throw e
        }
    }

    /** Starts the one-time pairing: the code is typed into a notification. */
    fun startPairing(ctx: Context) {
        init(ctx)
        prefs().edit().putBoolean("enabled", true).apply()
        worker.execute { ensureAgentRules() }
        worker.execute { beginPairing() }
    }

    fun onPairingCode(ctx: Context, code: String) {
        init(ctx)
        Log.i(TAG, "👆 [onPairingCode]: code received (${code.length} chars)")
        worker.execute { pairWith(code) }
    }

    /**
     * "Forget pairing": back to a phone that never had phone control. The
     * helper (shell) withdraws WRITE_SECURE_SETTINGS - an app cannot revoke
     * its own - then stops; CodeNest's ADB key is deleted, so pairing is
     * needed again. Android's "Paired devices" entry can be removed by the
     * user in Wireless debugging (an app cannot touch that list).
     */
    fun forget(ctx: Context) {
        init(ctx)
        Log.i(TAG, "👆 [forget]")
        prefs().edit().putBoolean("enabled", false).putBoolean("paired", false)
            .putBoolean("key_refused", false).putBoolean("usb_consent", false).putBoolean("asleep", false).apply()
        worker.execute {
            stopPairingDiscovery()
            cancelNotification(NOTIF_PAIR)
            unregisterWifi()
            closeWirelessDebugging()
            if (canWriteSecureSettings()) {
                val rc = helperExec(listOf("pm", "revoke", app.packageName, Manifest.permission.WRITE_SECURE_SETTINGS))
                Log.i(TAG, "📦 [forget]: revoke exit=$rc, still granted=${canWriteSecureSettings()}")
            }
            if (prefs().getBoolean("opened_usb", false)) {
                // CodeNest had switched USB debugging on: put it back off (this ends the helper too).
                if (canWriteSecureSettings()) runCatching { Settings.Global.putInt(app.contentResolver, Settings.Global.ADB_ENABLED, 0) }
                else helperExec(listOf("settings", "put", "global", Settings.Global.ADB_ENABLED, "0"))
                Log.i(TAG, "🔒 [forget]: USB debugging on=${usbDebuggingOn()}")
                prefs().edit().putBoolean("opened_usb", false).apply()
            }
            runCatching { call(JSONObject().put("op", "stop"), 3000) }
            helperFile().delete()
            adminFile().delete()
            PhoneAdb.forget(app)
            setState(State.OFF)
        }
    }

    fun cancelPairing(ctx: Context) {
        init(ctx)
        Log.i(TAG, "👆 [cancelPairing]")
        worker.execute {
            stopPairingDiscovery()
            cancelNotification(NOTIF_PAIR)
            if (state == State.PAIRING) setState(State.NEEDS_PAIRING)
        }
    }

    /** Queues one check/start (several requests while one is pending collapse into it). */
    fun request(reason: String, force: Boolean) {
        if (force) lastErrorAt = 0L
        if (!queued.compareAndSet(false, true)) return
        worker.execute {
            queued.set(false)
            try { ensure(reason, force) } catch (t: Throwable) {
                Log.e(TAG, "🛑 [ensure]: crashed", t)
                fail("Unexpected error: ${t.message}")
            }
        }
    }

    // ---- The state machine (worker thread only) -----------------------------------

    private fun ensure(reason: String, force: Boolean) {
        Log.i(TAG, "⚙️ [ensure]: $reason (state=$state force=$force)")
        if (!isEnabled(app)) { setState(State.OFF); return }
        if (!supported()) { setState(State.UNSUPPORTED); return }
        if (state == State.PAIRING) return
        var ping = ping()
        if (ping != null && ping.optInt("protocol") != ShellHelper.PROTOCOL) ping = replaceHelper(ping.optInt("protocol"))
        if (ping != null && ping.optInt("protocol") == ShellHelper.PROTOCOL) {
            if (state != State.READY) Log.i(TAG, "✅ [ensure]: helper alive (uid=${ping.optInt("uid")} pid=${ping.optInt("pid")})")
            unregisterWifi()
            cableScript()?.delete() // it holds the helper's keys and has done its work
            if (force && !canWriteSecureSettings()) grantThroughHelper() // maybe allowed by now
            if (prefs().getBoolean("opened_wifi", false)) closeWirelessDebugging()
            val known = runCatching { JSONObject(helperFile().readText()).getString("token") }.getOrNull()
            if (known == null || call(JSONObject().put("op", "ping"), 1500, known) == null) {
                // Turned off earlier (the helper kept running asleep), or the agents' key does
                // not work any more. Wake it with a new key - no Wi-Fi or ADB needed.
                val woken = synchronized(keyLock) {
                    if (!isEnabled(app)) return // turned off meanwhile: turnOff() is next in the queue
                    val agent = newToken()
                    (call(JSONObject().put("op", "rekey").put("newToken", agent), 1500) != null)
                        .also { if (it) writeHelperInfo(adminInfo()!!.getInt("port"), agent) }
                }
                if (!woken) { Log.e(TAG, "🛑 [ensure]: rekey failed"); fail("The helper did not accept the new key."); return }
                Log.i(TAG, "🔑 [ensure]: helper woken with a new agent key")
            }
            setState(State.READY, readyNote())
            return
        }
        prefs().edit().putBoolean("asleep", false).apply() // it is gone (phone restarted)
        if (!devOptionsOn()) {
            val english = android.content.res.Configuration(app.resources.configuration).apply { setLocale(java.util.Locale.ENGLISH) }
            setState(State.NEEDS_DEV_OPTIONS, app.createConfigurationContext(english).getString(devOptionsPath()))
            return
        }
        if (!isPaired() && !(force && canTryStoredKey())) { setState(State.NEEDS_PAIRING); return }
        if (!usbDebuggingOn()) {
            // Only after the user agreed, and only on their tap: someone who switches USB
            // debugging off later is told, not overruled.
            if (!force || !prefs().getBoolean("usb_consent", false)) { setState(State.NEEDS_USB_DEBUGGING); return }
            if (canWriteSecureSettings()) enableUsbDebugging(null)
        }
        if (!force) {
            // Don't hammer Android: errors retry every few minutes, and the
            // "allow on this network" question is not asked again by itself.
            if (state == State.ERROR && System.currentTimeMillis() - lastErrorAt < ERROR_RETRY_MS) return
            if (state == State.NEEDS_NETWORK_APPROVAL && !adbWifiOn()) return
            if (state == State.NEEDS_WIRELESS_DEBUGGING && !adbWifiOn()) return
        }
        if (!wifiConnected()) {
            setState(State.WAITING_WIFI)
            registerWifi()
            return
        }
        bootstrap()
    }

    private fun bootstrap() {
        setState(State.STARTING, "Connecting through wireless debugging…")
        var turnedOn = false
        if (!adbWifiOn()) {
            if (!canWriteSecureSettings()) { setState(State.NEEDS_WIRELESS_DEBUGGING); return }
            Log.i(TAG, "⚙️ [bootstrap]: switching wireless debugging on")
            Settings.Global.putInt(app.contentResolver, ADB_WIFI, 1)
            prefs().edit().putBoolean("opened_wifi", true).apply()
            turnedOn = true
        }
        val port = findConnectPort()
        if (aborted()) return // what the user asked for is next in the queue
        if (port <= 0) {
            if (turnedOn && !adbWifiOn()) {
                // Android turned it back off: this Wi-Fi was never approved (a
                // question is on the screen), or the Wi-Fi just dropped.
                setState(if (wifiConnected()) State.NEEDS_NETWORK_APPROVAL else State.WAITING_WIFI)
                if (state == State.WAITING_WIFI) registerWifi()
                return
            }
            if (adbWifiOn() && wifiConnected() && prefs().getBoolean("opened_wifi", false)) {
                // Newer Android leaves the switch on while it asks "Allow wireless debugging on
                // this network?". Leave it on for the answer; the next check goes on by itself.
                // Still nothing by then: switch it off, so the question is not asked again and again.
                Log.w(TAG, "⚠️ [bootstrap]: no port, this Wi-Fi is probably not approved yet (first try=$turnedOn)")
                if (!turnedOn) closeWirelessDebugging()
                setState(State.NEEDS_NETWORK_APPROVAL)
                return
            }
            closeWirelessDebugging()
            fail(if (adbWifiOn()) "Wireless debugging is on but did not answer (no port found)." else "Wireless debugging is off.")
            return
        }
        Log.i(TAG, "🚀 [bootstrap]: wireless debugging on port $port, connecting")
        var adb: PhoneAdb
        val c = connectWithRetries(port)
        if (aborted()) {
            Log.i(TAG, "🛑 [bootstrap]: attempt dropped")
            if (c is Conn.Ok) runCatching { c.adb.close() }
            return
        }
        when (c) {
            is Conn.Ok -> { adb = c.adb; setPaired(true) }
            is Conn.NotPaired -> {
                // Refused CodeNest's key every time, over ~20 s: the pairing is really gone
                // (removed under Paired devices, or the phone was reset).
                Log.w(TAG, "⚠️ [bootstrap]: wireless debugging keeps refusing CodeNest's key (${c.why})")
                setPaired(false)
                prefs().edit().putBoolean("key_refused", true).apply()
                closeWirelessDebugging()
                setState(State.NEEDS_PAIRING, "Wireless debugging did not accept CodeNest's key. Open Wireless debugging › Paired devices, remove \"CodeNest\", then tap Turn on to pair again. (${c.why})")
                return
            }
            is Conn.Failed -> {
                closeWirelessDebugging()
                fail("Connection failed: ${c.why}")
                return
            }
        }
        try {
            if (!canWriteSecureSettings()) {
                val r = shell(adb, "pm grant ${app.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}")
                Log.i(TAG, "📦 [bootstrap]: WRITE_SECURE_SETTINGS granted=${canWriteSecureSettings()} ($r)")
            }
            if (!usbDebuggingOn()) {
                enableUsbDebugging(adb)
                if (!usbDebuggingOn()) {
                    runCatching { adb.close() }
                    closeWirelessDebugging()
                    fail("USB debugging could not be switched on. Turn it on in Developer options, then tap Turn on.")
                    return
                }
                // The change can restart Android's ADB service: start the helper on a fresh connection.
                runCatching { adb.close() }
                val again = connectWithRetries(port)
                if (again !is Conn.Ok) {
                    closeWirelessDebugging()
                    fail("Connection lost after switching USB debugging on. Tap Turn on again.")
                    return
                }
                adb = again.adb
            }
            launchHelper(adb)
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [bootstrap]: failed", e)
            runCatching { adb.close() }
            closeWirelessDebugging()
            fail("Connection failed: ${e.message}")
            return
        }
        // Keep the ADB connection (and wireless debugging) until the helper answers.
        var ok = waitForHelper()
        Log.i(TAG, "📦 [bootstrap]: helper answered=${ok != null}, closing the ADB connection")
        val startedOk = ok != null
        // The helper's own log is readable only by the shell: fetch it while ADB is still open.
        val startLog = if (startedOk) "" else
            runCatching { shell(adb, "tail -c 400 $HELPER_DIR/helper.log", 5_000) }.getOrDefault("").replace("__CN_RC=0", "").trim()
        if (startedOk && !canWriteSecureSettings()) {
            // `pm grant` over ADB did not work (some phones need an extra developer
            // switch for it); try once more through the helper, which is the same shell.
            grantThroughHelper()
        }
        runCatching { adb.close() }
        Thread.sleep(500)
        closeWirelessDebugging()
        // Make sure it survived the door being closed.
        if (ok != null) {
            Thread.sleep(2000)
            ok = ping()
        }
        if (ok == null) {
            Log.e(TAG, "🛑 [bootstrap]: helper gone (started=$startedOk usbDebugging=${usbDebuggingOn()}). helper.log: $startLog")
            fail(if (startedOk)
                "The helper stopped when wireless debugging was switched off: this phone ends ADB programs when debugging goes off."
            else
                "The helper did not start. ${startLog.takeLast(200)}".trim())
            return
        }
        Log.i(TAG, "✅ [bootstrap]: helper running as uid ${ok.optInt("uid")}")
        unregisterWifi()
        setState(State.READY, readyNote())
    }

    private fun grantThroughHelper() {
        val rc = helperExec(listOf("pm", "grant", app.packageName, Manifest.permission.WRITE_SECURE_SETTINGS))
        Log.i(TAG, "📦 [grantThroughHelper]: exit=$rc granted=${canWriteSecureSettings()}")
    }

    /** Xiaomi and some others keep a second developer switch: without it ADB may not change settings or tap. */
    private fun readyNote() = if (canWriteSecureSettings()) "" else
        "This phone limits ADB: turn on \"USB debugging (Security settings)\" in Developer options (Xiaomi, Redmi, POCO), then tap Turn off and Turn on. " +
            "Until then you can switch Wireless debugging off yourself; CodeNest stays connected."

    /** Gives the helper new keys and returns the shell command that starts it. */
    private fun newHelperCommand(): String {
        val admin = newToken()
        val token = newToken()
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val apk = app.applicationInfo.sourceDir
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode }.getOrDefault(0L)
        val d = HELPER_DIR
        cableScript()?.delete() // its keys are no longer valid
        writeAdminInfo(port, admin)
        writeHelperInfo(port, token)
        Log.i(TAG, "🔑 [newHelperCommand]: new keys, 127.0.0.1:$port")
        return "mkdir -p $d && chmod 700 $d; pkill -f '^${ShellHelper.NICE_NAME}$' 2>/dev/null; " +
            "(CLASSPATH='$apk' CODENEST_PORT=$port CODENEST_ADMIN_TOKEN=$admin CODENEST_TOKEN=$token CODENEST_VERSION=$version " +
            "setsid app_process /system/bin --nice-name=${ShellHelper.NICE_NAME} ${ShellHelper.MAIN_CLASS} " +
            "</dev/null >>$d/helper.log 2>&1 &); sleep 2" // adbd kills the command's process group when it ends: give setsid time
    }

    /** After an update the old helper starts the new one itself: no Wi-Fi, cable or ADB needed. */
    private fun replaceHelper(old: Int): JSONObject? {
        Log.i(TAG, "🚀 [replaceHelper]: protocol $old -> ${ShellHelper.PROTOCOL}")
        val through = adminInfo() // newHelperCommand() writes the new helper's keys over these
        helperExec(listOf("/system/bin/sh", "-c", newHelperCommand()), through) // -1: the old helper ends before it can answer
        return waitForHelper().also {
            if (it == null) Log.e(TAG, "🛑 [replaceHelper]: the new helper does not answer")
            else Log.i(TAG, "✅ [replaceHelper]: new helper, pid=${it.optInt("pid")}")
        }
    }

    private fun launchHelper(adb: PhoneAdb) {
        // Stop an older helper first (an older-protocol one is killed by pkill in the command).
        runCatching { call(JSONObject().put("op", "stop"), 1500) }
        val cmd = newHelperCommand()
        Log.i(TAG, "🚀 [launchHelper]: starting the helper")
        val r = shell(adb, cmd)
        Log.i(TAG, "📦 [launchHelper]: $r")
    }

    /** Waits until the helper answers: its Java runtime needs a moment to start. */
    private fun waitForHelper(): JSONObject? {
        for (i in 0 until 60) {
            ping()?.let { return it }
            Thread.sleep(250)
        }
        return null
    }

    // ---- Manual connection (ManualAdbActivity) --------------------------------------

    /** Started from a computer: needs no Wi-Fi, code or port. */
    const val CABLE_COMMAND = "adb shell sh /sdcard/Android/data/${BuildConfig.APPLICATION_ID}/files/start.sh"

    private fun cableScript() = app.getExternalFilesDir(null)?.let { File(it, "start.sh") }

    private fun text(id: Int, vararg args: Any) = app.getString(id, *args)

    /** Runs a manual step on the worker; [done] always gets an outcome. */
    private fun manualStep(ctx: Context, name: String, done: (Boolean, String) -> Unit, step: () -> Pair<Boolean, String>) {
        init(ctx)
        Log.i(TAG, "👆 [$name]")
        manualWaiting = true
        worker.execute {
            manualWaiting = false
            val (ok, message) = try {
                // The automatic pairing must not go on waiting for a code meanwhile.
                if (state == State.PAIRING) { stopPairingDiscovery(); cancelNotification(NOTIF_PAIR); setState(State.NEEDS_PAIRING) }
                if (supported()) step() else false to State.UNSUPPORTED.text
            } catch (e: Exception) {
                Log.e(TAG, "🛑 [$name]: failed", e)
                false to "${e.javaClass.simpleName}: ${e.message ?: e.cause?.message ?: ""}"
            }
            done(ok, message)
        }
    }

    fun manualPair(ctx: Context, port: Int, code: String, done: (Boolean, String) -> Unit) = manualStep(ctx, "manualPair", done) {
        if (port !in 1..65535 || !code.matches(Regex("\\d{6}"))) return@manualStep false to text(R.string.manual_pair_fields)
        runCatching { PhoneAdb.create(app).close() }
        val error = tryPair(port, code)
        if (error != null) return@manualStep false to
            text(if (notPairingWindow(error)) R.string.manual_pair_closed else R.string.manual_pair_refused) + "\n(${error.message})"
        setPaired(true)
        prefs().edit().putBoolean("key_refused", false).apply()
        true to text(R.string.manual_paired)
    }

    fun manualConnect(ctx: Context, port: Int, done: (Boolean, String) -> Unit) = manualStep(ctx, "manualConnect", done) {
        prefs().edit().putBoolean("enabled", true).putBoolean("usb_consent", true).apply()
        ensureAgentRules()
        if (ping() == null) {
            if (port !in 1..65535) return@manualStep false to text(R.string.manual_connect_field)
            if (!usbDebuggingOn()) return@manualStep false to text(R.string.manual_usb_off)
            if (!isAdbd(port)) return@manualStep false to text(R.string.manual_connect_closed, port)
            setState(State.STARTING)
            val adb = PhoneAdb.create(app)
            try {
                adb.connect("127.0.0.1", port)
                shell(adb, "pm grant ${app.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}")
                launchHelper(adb)
                if (waitForHelper() == null) {
                    val log = runCatching { shell(adb, "tail -c 400 $HELPER_DIR/helper.log", 5_000) }.getOrDefault("")
                    fail("The helper did not start.")
                    return@manualStep false to text(R.string.manual_no_helper) + "\n$log"
                }
            } catch (e: Exception) {
                Log.e(TAG, "🛑 [manualConnect]: failed", e)
                val refused = e is AdbPairingRequiredException || e is SSLException || e.cause is SSLException
                if (refused) { setPaired(false); setState(State.NEEDS_PAIRING) } else fail("Connection failed: ${e.message}")
                return@manualStep false to text(if (refused) R.string.manual_not_paired else R.string.manual_connect_failed) + "\n(${e.message})"
            } finally {
                runCatching { adb.close() }
            }
            setPaired(true)
            Thread.sleep(500)
            closeWirelessDebugging()
            Thread.sleep(2000) // it must survive the door being closed
        }
        ensure("manual", force = false)
        if (state == State.READY) true to text(R.string.manual_connected) + "\n$detail" else false to state.text + " " + detail
    }

    /** Writes the script the computer starts. It holds the helper's keys: other apps cannot read that folder. */
    fun prepareCable(ctx: Context, done: (Boolean, String) -> Unit) = manualStep(ctx, "prepareCable", done) {
        prefs().edit().putBoolean("enabled", true).putBoolean("usb_consent", true).apply()
        ensureAgentRules()
        if (ping() != null) {
            ensure("cable", force = false)
            return@manualStep false to text(R.string.manual_already)
        }
        val cmd = newHelperCommand()
        val f = cableScript() ?: return@manualStep false to text(R.string.manual_no_storage)
        f.writeText("$cmd\npm grant ${app.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS} 2>/dev/null\n" +
            "if pgrep -f '^${ShellHelper.NICE_NAME}$' >/dev/null; then echo 'CodeNest: connected. You can unplug the cable.'; " +
            "else echo 'CodeNest: the helper did not start.'; tail -c 400 $HELPER_DIR/helper.log; fi\n")
        Log.i(TAG, "📦 [prepareCable]: script ready (${f.length()} bytes)")
        true to text(R.string.manual_cable_ready)
    }

    /** What the manual page shows, checked every two seconds (not on the UI thread). */
    fun checklist(ctx: Context): String {
        init(ctx)
        val connected = isEnabled(app) && ping() != null
        // Started from the computer: take it over right away instead of at the next check.
        if (connected && state != State.READY) request("helper found", force = false)
        fun line(ok: Boolean, id: Int) = (if (ok) "✅ " else "❌ ") + text(id)
        return listOf(
            line(devOptionsOn(), R.string.manual_check_dev) + if (devOptionsOn()) "" else "\n     " + text(devOptionsPath()),
            line(usbDebuggingOn(), R.string.manual_check_usb),
            line(wifiConnected(), R.string.manual_check_wifi),
            line(adbWifiOn(), R.string.manual_check_wireless),
            line(isPaired(), R.string.manual_check_paired),
            line(connected, R.string.manual_check_connected),
        ).joinToString("\n")
    }

    /** For sending to someone who can help: no keys, codes or personal data. */
    fun report(ctx: Context): String {
        init(ctx)
        val v = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
        return "CodeNest $v, ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}\n" +
            "state=$state $detail\ndev=${devOptionsOn()} usb=${usbDebuggingOn()} wifi=${wifiConnected()} wireless=${adbWifiOn()} " +
            "paired=${isPaired()} permission=${canWriteSecureSettings()}"
    }

    /** Developer options at Wireless debugging, or "About phone" while they are still off. */
    fun settingsIntent(ctx: Context): Intent {
        init(ctx)
        if (!devOptionsOn()) return Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
        val key = ":settings:fragment_args_key"
        return Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(key, "toggle_adb_wireless")
            .putExtra(":settings:show_fragment_args", android.os.Bundle().apply { putString(key, "toggle_adb_wireless") })
    }

    /** Where this maker hides the line that is tapped 7 times to get Developer options. */
    fun devOptionsPath(): Int = when ((android.os.Build.MANUFACTURER + " " + android.os.Build.BRAND).lowercase()) {
        in Regex("samsung") -> R.string.phone_path_samsung
        in Regex("xiaomi|redmi|poco") -> R.string.phone_path_xiaomi
        in Regex("oppo|realme|oneplus") -> R.string.phone_path_oppo
        in Regex("vivo|iqoo") -> R.string.phone_path_vivo
        else -> R.string.phone_path_other
    }

    private operator fun Regex.contains(s: String) = containsMatchIn(s)

    private fun turnOff() {
        // The helper is NOT stopped: restarting it needs Wi-Fi. It only loses the agents'
        // key, so the agents' adb stops working, and "Turn on" wakes it offline.
        Log.i(TAG, "🛑 [turnOff]: withdrawing the agents' key (helper stays asleep)")
        stopPairingDiscovery()
        cancelNotification(NOTIF_PAIR)
        unregisterWifi()
        sleepHelper()
        closeWirelessDebugging()
        setState(State.OFF)
    }

    private fun fail(message: String) {
        if (state == State.STARTING && !wifiConnected()) {
            // The Wi-Fi went away while connecting: not an error, go on when it is back.
            Log.w(TAG, "📶 [fail]: Wi-Fi lost while connecting ($message)")
            setState(State.WAITING_WIFI)
            registerWifi()
            return
        }
        lastErrorAt = System.currentTimeMillis()
        setState(State.ERROR, message)
    }

    // ---- Pairing (worker thread) -----------------------------------------------

    private fun beginPairing() {
        Log.i(TAG, "⚙️ [beginPairing]: looking for the pairing window")
        setState(State.PAIRING)
        prefs().edit().putBoolean("opened_wifi", true).apply()
        stopPairingDiscovery()
        pairingPort = -1
        pairingHost = null
        val gen = ++pairingGen
        deadPairingPorts.clear()
        startPairingDiscovery()
        notifyPairing()
        // Live guide: the notification always shows the NEXT step, found by
        // watching Android (Wireless debugging on? pairing window open?).
        Thread({
            var last = pairingStep()
            while (gen == pairingGen && state == State.PAIRING) {
                val step = pairingStep()
                if (step != last) {
                    last = step
                    Log.i(TAG, "📦 [pairing guide]: step $step")
                    worker.execute { if (gen == pairingGen && state == State.PAIRING) notifyPairing() }
                }
                Thread.sleep(1000)
            }
        }, "pairing-guide").apply { isDaemon = true }.start()
        Thread({
            Thread.sleep(TimeUnit.MINUTES.toMillis(PAIRING_MINUTES))
            worker.execute {
                if (gen == pairingGen && state == State.PAIRING) {
                    Log.w(TAG, "⚠️ [beginPairing]: timed out")
                    stopPairingDiscovery()
                    cancelNotification(NOTIF_PAIR)
                    setState(State.NEEDS_PAIRING)
                }
            }
        }, "pairing-timeout").apply { isDaemon = true }.start()
    }

    /**
     * What was typed: the 6-digit code, optionally with the port shown under
     * "IP address & Port" (for phones where the pairing window is not found by
     * itself), e.g. "123456", "37145 123456" or "192.168.1.5:37145 123456".
     */
    private fun parsePairingInput(raw: String): Pair<String, Int>? {
        val tokens = raw.trim().split(Regex("[\\s,;]+")).filter { it.isNotEmpty() }
        val codeTok = tokens.firstOrNull { it.matches(Regex("\\d{6}")) }
        val code = codeTok ?: raw.filter { it.isDigit() }.takeIf { it.length == 6 } ?: return null
        val port = tokens.filter { it != codeTok }
            .firstNotNullOfOrNull { Regex("^(?:[\\d.]+:)?(\\d{2,5})$").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?.takeIf { it in 1..65535 } ?: -1
        return code to port
    }

    private fun pairWith(raw: String) {
        if (state != State.PAIRING) {
            // Already paired, or the user turned it off: a late or repeated code.
            if (isPaired() || !isEnabled(app)) { Log.w(TAG, "⚠️ [pairWith]: not pairing now"); return }
            // Android ended and restarted the app while its notification stayed on the
            // screen: the code is still good as long as the pairing window is open.
            Log.i(TAG, "⚙️ [pairWith]: the app was restarted during pairing, going on")
            beginPairing()
        }
        val parsed = parsePairingInput(raw)
        if (parsed == null) {
            Log.w(TAG, "⚠️ [pairWith]: no 6-digit code in what was typed")
            notifyPairing(error = app.getString(R.string.phone_pair_wrong))
            return
        }
        val (code, typedPort) = parsed
        var waited = 0
        while (typedPort <= 0 && pairingPort <= 0 && waited < 5_000) { Thread.sleep(250); waited += 250 }
        // Make the key first (slow on some phones), so it does not eat into the pairing time.
        runCatching { PhoneAdb.create(app).close() }
        var error: Exception? = java.net.ConnectException("no pairing port announced")
        if (typedPort > 0) error = tryPair(typedPort, code, 8_000)
        val announced = pairingPort
        // Also when another port was typed: a mistyped port must not hide the announced one.
        if (error != null && announced > 0 && announced != typedPort) error = tryPair(announced, code)
        if (error != null) {
            if (typedPort > 0) deadPairingPorts.add(typedPort)
            if (announced > 0) forgetPairingPort(announced)
        }
        if (error != null && (typedPort > 0 || notPairingWindow(error))) {
            // Not announced, a stale port, or mistyped: the window is on this phone, so try
            // the ports open on it.
            val ports = openLocalPorts()
            val open = ports - adbdAmong(ports).toSet() - deadPairingPorts
            Log.i(TAG, "📦 [pairWith]: trying ${open.size} local ports")
            val deadline = System.currentTimeMillis() + 60_000
            for (p in open) {
                if (System.currentTimeMillis() > deadline || aborted()) break
                val e = tryPair(p, code, 3_000)
                if (e == null) { error = null; break }
            }
        }
        if (error != null) {
            notifyPairing(error = app.getString(if (notPairingWindow(error)) R.string.phone_pair_not_found else R.string.phone_pair_wrong))
            return
        }
        try {
            Log.i(TAG, "✅ [pairWith]: paired")
            setPaired(true)
            prefs().edit().putBoolean("key_refused", false).apply()
            stopPairingDiscovery()
            cancelNotification(NOTIF_PAIR)
            setState(State.STARTING, "Paired. Connecting…")
            // Android stores the new key in the background: give it a moment.
            Thread.sleep(2000)
            ensure("paired", force = true)
            if (state == State.READY) notifyResult(true, app.getString(R.string.phone_ready_text))
            else notifyResult(false, state.text + (if (detail.isNotEmpty()) " $detail" else ""))
        } catch (e: Exception) {
            // Paired fine; the start after it failed. Report it, never as a wrong code.
            Log.e(TAG, "🛑 [pairWith]: start after pairing failed", e)
            fail("Unexpected error: ${e.message}")
            notifyResult(false, state.text + " " + detail)
        }
    }

    private fun startPairingDiscovery() {
        pairingMdns = AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port ->
            Log.i(TAG, "📦 [pairing mDNS]: ${host?.hostAddress}:$port${if (port in deadPairingPorts) " (closed, ignored)" else ""}")
            if (port !in deadPairingPorts) {
                pairingPort = if (host != null) port else -1
                if (host != null) pairingHost = host.hostAddress
            }
        }.also { it.start() }
    }

    /** Android closed the pairing window behind [port] (used, or wrong code): look for the next one. */
    private fun forgetPairingPort(port: Int) {
        Log.i(TAG, "📦 [forgetPairingPort]: $port is closed, looking for a new pairing window")
        deadPairingPorts.add(port)
        pairingPort = -1
        stopPairingDiscovery()
        startPairingDiscovery()
    }

    private fun isRefused(e: Exception) = e is java.net.ConnectException || e.cause is java.net.ConnectException

    /** Nothing that pairs is behind the port: closed, or another app that stays silent. */
    private fun notPairingWindow(e: Exception) = isRefused(e) || e is java.net.SocketTimeoutException

    /**
     * Pairs through a small relay on 127.0.0.1. libadb's pairing has no time limit, so a
     * silent port of another app would block it for ever; closing the relay after
     * [timeoutMs] ends the attempt completely (no thread or socket stays behind).
     */
    private fun pairWithin(host: String, port: Int, code: String, timeoutMs: Long) {
        Socket().use { target ->
            target.connect(InetSocketAddress(host, port), 2_000) // refused: the window is closed
            target.tcpNoDelay = true
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { relay ->
                relay.soTimeout = 5_000
                val local = java.util.concurrent.atomic.AtomicReference<Socket?>()
                fun pump(from: Socket, to: Socket) = Thread({
                    try { from.getInputStream().copyTo(to.getOutputStream(), 4096) } catch (_: Exception) { }
                    runCatching { to.shutdownOutput() }
                }, "pair-relay").apply { isDaemon = true; start() }
                Thread({
                    try {
                        val s = relay.accept().apply { tcpNoDelay = true }
                        local.set(s)
                        pump(s, target); pump(target, s)
                    } catch (_: Exception) { }
                }, "pair-relay").apply { isDaemon = true; start() }
                val error = java.util.concurrent.atomic.AtomicReference<Exception?>()
                val t = Thread({
                    try { PhoneAdb.create(app).use { it.pair("127.0.0.1", relay.localPort, code) } } catch (e: Exception) { error.set(e) }
                }, "adb-pair").apply { isDaemon = true; start() }
                t.join(timeoutMs)
                val timedOut = t.isAlive
                runCatching { local.get()?.close() }
                runCatching { target.close() }
                if (timedOut) {
                    t.join(2_000)
                    Log.w(TAG, "⚠️ [pairWithin]: no pairing answer on $port in ${timeoutMs}ms, attempt ended=${!t.isAlive}")
                    throw java.net.SocketTimeoutException("no pairing answer on port $port")
                }
                error.get()?.let { throw it }
            }
        }
    }

    /** Pairs on [port]; null when it worked. 127.0.0.1 first, then the address Android announced. */
    private fun tryPair(port: Int, code: String, timeoutMs: Long = 15_000): Exception? {
        var error: Exception? = null
        for (host in listOfNotNull("127.0.0.1", pairingHost).distinct()) {
            try {
                Log.i(TAG, "🚀 [tryPair]: pairing on $host:$port")
                pairWithin(host, port, code, timeoutMs)
                return null
            } catch (e: Exception) {
                Log.e(TAG, "🛑 [tryPair]: $host:$port failed", e)
                error = e
                if (!isRefused(e)) break
            }
        }
        return error
    }

    private fun stopPairingDiscovery() {
        runCatching { pairingMdns?.stop() }
        pairingMdns = null
    }

    // ---- Helper connection ------------------------------------------------------

    private fun stateDir() = File(LinuxEnvironment.userHomeDir(app), ".codenest/phone")
    private fun helperFile() = File(stateDir(), "helper.json")

    private fun writeHelperInfo(port: Int, token: String) {
        val f = helperFile()
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, ".helper.json.tmp")
        tmp.writeText(JSONObject().put("port", port).put("token", token).put("protocol", ShellHelper.PROTOCOL).toString())
        runCatching { Os.chmod(tmp.absolutePath, 0b110_000_000) } // 0600
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    /** The helper's ADMIN key (ping/stop/rekey/exec) - app-private, never visible to the agents. */
    private fun adminFile() = File(app.filesDir, "phone/helper-admin.json")
    private fun adminInfo(): JSONObject? = runCatching { JSONObject(adminFile().readText()) }.getOrNull()

    private fun writeAdminInfo(port: Int, admin: String) {
        val f = adminFile()
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, ".helper-admin.json.tmp")
        tmp.writeText(JSONObject().put("port", port).put("token", admin).toString())
        runCatching { Os.chmod(tmp.absolutePath, 0b110_000_000) } // 0600
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun newToken() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** One request/one-line-answer call to the helper; null when it is not there. */
    private fun call(req: JSONObject, timeoutMs: Int, token: String? = null): JSONObject? {
        val info = adminInfo() ?: return null
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", info.getInt("port")), timeoutMs)
                s.soTimeout = timeoutMs
                req.put("token", token ?: info.getString("token"))
                s.getOutputStream().apply { write((req.toString() + "\n").toByteArray()); flush() }
                val line = BufferedReader(InputStreamReader(s.getInputStream())).readLine() ?: return null
                JSONObject(line).takeIf { it.optBoolean("ok") }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun ping(): JSONObject? = call(JSONObject().put("op", "ping"), 1500)

    /** Runs one command through the helper (no input); returns its exit code, -1 if unreachable. */
    private fun helperExec(argv: List<String>, info: JSONObject? = adminInfo()): Int {
        if (info == null) return -1
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", info.getInt("port")), 1500)
                s.soTimeout = 30_000
                val out = java.io.DataOutputStream(s.getOutputStream())
                val req = JSONObject().put("token", info.getString("token")).put("op", "exec")
                    .put("argv", org.json.JSONArray(argv))
                out.write((req.toString() + "\n").toByteArray())
                out.writeByte(1); out.writeInt(0); out.flush() // no input
                val input = java.io.DataInputStream(s.getInputStream())
                var code = -1
                while (true) {
                    val type = input.readUnsignedByte()
                    val data = ByteArray(input.readInt()).also { input.readFully(it) }
                    if (type == 3) { code = java.nio.ByteBuffer.wrap(data).int; break }
                }
                code
            }
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [helperExec]: ${argv.firstOrNull()} failed", e)
            -1
        }
    }

    /** Runs a command over the ADB connection; returns its output (with the exit code). */
    private fun shell(adb: PhoneAdb, cmd: String, timeoutMs: Long = 15_000): String {
        val stream = java.util.concurrent.atomic.AtomicReference<io.github.muntashirakon.adb.AdbStream?>()
        val openError = java.util.concurrent.atomic.AtomicReference<Exception?>()
        val out = java.io.ByteArrayOutputStream()
        // libadb sometimes ends the output with "Stream closed." instead of -1,
        // and sometimes misses the end entirely: read on a side thread with a
        // time limit so the setup can never hang on it.
        val reader = Thread({
            try {
                // Opening waits without a limit in libadb too, so it belongs on this thread.
                val opened = try { adb.openStream("shell:$cmd; echo __CN_RC=\$?") } catch (e: Exception) { openError.set(e); return@Thread }
                stream.set(opened)
                val input = opened.openInputStream()
                val b = ByteArray(8192)
                while (true) {
                    val n = input.read(b)
                    if (n < 0) break
                    synchronized(out) { out.write(b, 0, n) }
                    if (synchronized(out) { out.toString() }.contains("__CN_RC=")) break
                }
            } catch (_: java.io.IOException) { }
        }, "adb-shell-read").apply { isDaemon = true; start() }
        reader.join(timeoutMs)
        if (reader.isAlive) Log.w(TAG, "⚠️ [shell]: no end of output after ${timeoutMs}ms, going on")
        openError.get()?.let { throw it }
        val s = stream.get() ?: throw java.io.IOException("ADB did not open a shell in ${timeoutMs}ms")
        runCatching { s.close() }
        return synchronized(out) { out.toString() }.trim().takeLast(400)
    }

    // ---- Android settings ---------------------------------------------------------

    private fun devOptionsOn() =
        Settings.Global.getInt(app.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    private fun adbWifiOn() = Settings.Global.getInt(app.contentResolver, ADB_WIFI, 0) == 1

    private fun canWriteSecureSettings() =
        app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Closes the door: wireless debugging off (it is only needed to start the helper). */
    private fun closeWirelessDebugging() {
        if (!adbWifiOn()) { prefs().edit().putBoolean("opened_wifi", false).apply(); return }
        if (!canWriteSecureSettings()) {
            // No permission (refused on this phone): the helper, a shell, can still do it.
            val rc = helperExec(listOf("settings", "put", "global", ADB_WIFI, "0"))
            Log.i(TAG, "🔒 [closeWirelessDebugging]: through the helper exit=$rc, now on=${adbWifiOn()}")
            if (!adbWifiOn()) prefs().edit().putBoolean("opened_wifi", false).apply()
            return
        }
        Log.i(TAG, "🔒 [closeWirelessDebugging]: switching wireless debugging off")
        prefs().edit().putBoolean("opened_wifi", false).apply()
        runCatching { Settings.Global.putInt(app.contentResolver, ADB_WIFI, 0) }
            .onFailure { Log.e(TAG, "🛑 [closeWirelessDebugging]: failed", it) }
    }

    private fun wifiConnected(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun registerWifi() {
        if (wifiCallback != null) return
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "📶 [wifi]: Wi-Fi available")
                worker.execute { Thread.sleep(3000) }
                request("Wi-Fi connected", force = false)
            }
        }
        runCatching {
            cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), cb)
            wifiCallback = cb
            Log.i(TAG, "⚙️ [registerWifi]: waiting for Wi-Fi")
        }.onFailure { Log.e(TAG, "🛑 [registerWifi]: failed", it) }
    }

    private fun unregisterWifi() {
        val cb = wifiCallback ?: return
        wifiCallback = null
        runCatching { app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    // ---- Finding and opening wireless debugging, on any phone ----------------------

    private sealed class Conn {
        class Ok(val adb: PhoneAdb) : Conn()
        class NotPaired(val why: String) : Conn()
        class Failed(val why: String) : Conn()
    }

    /**
     * The port of wireless debugging. mDNS first (verified, since a phone can report a
     * stale port), then a scan of this phone's own local ports: on some phones and
     * networks mDNS never answers.
     */
    private fun findConnectPort(failed: Map<Int, Int> = emptyMap()): Int {
        Log.i(TAG, "⚙️ [findConnectPort]: looking for wireless debugging")
        val m = discover(AdbMdns.SERVICE_TYPE_TLS_CONNECT, if (failed.isEmpty()) 12_000 else 4_000)
        // The announced port gets a second chance before other ports are looked at.
        val alive = m > 0 && isAdbd(m)
        if (alive && (failed[m] ?: 0) < 2) return m
        if (m > 0) Log.w(TAG, "⚠️ [findConnectPort]: mDNS said $m, answers=$alive, failed ${failed[m] ?: 0} times")
        for (round in 1..3) {
            if (!adbWifiOn() || aborted()) return -1
            val p = scanForAdbd(failed)
            if (p > 0) return p
            Thread.sleep(3000)
        }
        return -1
    }

    private const val A_CNXN = 0x4e584e43
    private const val A_STLS = 0x534c5453

    /** True when ADB's daemon answers on this local port (it replies STLS to a hello). */
    private fun isAdbd(port: Int): Boolean {
      return try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 500)
            s.soTimeout = 1500
            val payload = "host::\u0000".toByteArray()
            val hdr = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(A_CNXN).putInt(0x01000001).putInt(256 * 1024).putInt(payload.size)
                .putInt(payload.sumOf { it.toInt() and 0xff }).putInt(A_CNXN.inv())
            s.getOutputStream().apply { write(hdr.array()); write(payload); flush() }
            val r = ByteArray(24)
            val end = System.currentTimeMillis() + 1500 // for the whole answer, not per byte
            var n = 0
            while (n < r.size) {
                s.soTimeout = (end - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                val k = s.getInputStream().read(r, n, r.size - n)
                if (k < 0) return false
                n += k
            }
            val cmd = java.nio.ByteBuffer.wrap(r).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            // Wireless debugging always asks for TLS. Anything else is another app (an echo
            // of our own hello looks like CNXN) or ADB over plain TCP: never talk to those.
            cmd == A_STLS
        }
      } catch (e: Exception) {
        false
      }
    }

    /**
     * The open ports of this phone itself, highest first.
     *
     * Never by connecting to every port: Android reports each connect() to its system
     * process, and tens of thousands of them fill that channel - discovery stops working
     * and apps, even the system UI, crash. Instead each port is reserved for a moment
     * (bind): "address in use" means someone has it, and only those few are connected to.
     */
    private fun openLocalPorts(): List<Int> {
        val t0 = System.currentTimeMillis()
        val skip = adminInfo()?.optInt("port") ?: -1
        val local = InetAddress.getByName("127.0.0.1")
        val found = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val next = AtomicInteger(65535)
        val threads = List(6) {
            Thread({
                while (true) {
                    val p = next.getAndDecrement()
                    if (p < 1024) break
                    if (p == skip) continue
                    try {
                        val fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
                        try { Os.bind(fd, local, p) } finally { runCatching { Os.close(fd) } }
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EADDRINUSE) found.add(p)
                    } catch (_: Exception) { }
                }
            }, "port-check").apply { isDaemon = true; start() }
        }
        threads.forEach { it.join(60_000) }
        val used = found.sortedDescending()
        // Also in use: the near end of ordinary connections. Only a listener accepts one.
        val open = used.filter { p ->
            try { Socket().use { it.connect(InetSocketAddress(local, p), 300) }; true } catch (_: Exception) { false }
        }
        Log.i(TAG, "📦 [openLocalPorts]: ${open.size} open (${used.size} in use) in ${System.currentTimeMillis() - t0}ms")
        return open
    }

    /** Those of [ports] that answer like wireless debugging; asked side by side, silent apps cost 1.5 s in all. */
    private fun adbdAmong(ports: List<Int>): List<Int> {
        val pool = Executors.newFixedThreadPool(16)
        try {
            return ports.map { p -> p to pool.submit(java.util.concurrent.Callable { isAdbd(p) }) }
                .filter { (_, f) -> runCatching { f.get(10, TimeUnit.SECONDS) }.getOrDefault(false) }
                .map { it.first }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Wireless debugging's port among this phone's own ports. -1 if none. */
    private fun scanForAdbd(failed: Map<Int, Int>): Int {
        // A port that failed before comes last, never out: it may have been a passing problem.
        val found = adbdAmong(openLocalPorts()).minByOrNull { failed[it] ?: 0 } ?: -1
        Log.i(TAG, "📦 [scanForAdbd]: adbd=$found")
        return found
    }

    /**
     * Connects, retrying: a phone can need a moment after pairing or after switching
     * wireless debugging on, and libadb reports
     * any refused TLS handshake as "pairing required". Only a refusal that lasts
     * through every try means the pairing is really gone.
     */
    private fun connectWithRetries(firstPort: Int): Conn {
        var port = firstPort
        var lastError = ""
        var lastWasPairing = false
        val tries = 6
        var refusals = 0
        val refusedPorts = mutableSetOf<Int>()
        val failedPorts = mutableMapOf<Int, Int>()
        for (attempt in 1..tries) {
            val adb = PhoneAdb.create(app)
            try {
                adb.connect("127.0.0.1", port)
                // Only a shell that really answers counts as connected.
                val hello = shell(adb, "echo codenest-hello", 6_000)
                if (!hello.contains("codenest-hello")) throw java.io.IOException("no shell on port $port")
                Log.i(TAG, "✅ [connect]: connected on port $port (try $attempt)")
                return Conn.Ok(adb)
            } catch (e: Exception) {
                runCatching { adb.close() }
                // Android closes the connection right after refusing the key, so libadb
                // reports the same refusal now as "pairing required", now as a broken connection.
                lastWasPairing = e is AdbPairingRequiredException || e is SSLException || e.cause is SSLException || port in refusedPorts
                if (lastWasPairing) { refusals++; refusedPorts.add(port) }
                lastError = "${e.javaClass.simpleName}: ${e.message ?: e.cause?.message ?: ""}".take(160)
                Log.w(TAG, "⚠️ [connect]: try $attempt/$tries on port $port failed ($lastError)", e)
            }
            if (attempt == tries || refusals >= 4 || !adbWifiOn() || aborted()) break
            Thread.sleep(2500)
            if (!lastWasPairing) failedPorts[port] = (failedPorts[port] ?: 0) + 1
            if (!lastWasPairing || !isAdbd(port)) {
                val p = findConnectPort(failedPorts)
                if (p > 0) port = p
            }
        }
        return if (lastWasPairing) Conn.NotPaired(lastError) else Conn.Failed(lastError.ifEmpty { "wireless debugging was switched off" })
    }

    /** Switches USB debugging on: by CodeNest itself, or through [adb] when it has no permission. */
    private fun enableUsbDebugging(adb: PhoneAdb?) {
        Log.i(TAG, "⚙️ [enableUsbDebugging]: keeps Android's ADB service (and the helper) alive")
        if (canWriteSecureSettings()) {
            runCatching { Settings.Global.putInt(app.contentResolver, Settings.Global.ADB_ENABLED, 1) }
                .onFailure { Log.e(TAG, "🛑 [enableUsbDebugging]: failed", it) }
        }
        if (!usbDebuggingOn() && adb != null) runCatching { shell(adb, "settings put global ${Settings.Global.ADB_ENABLED} 1") }
        Thread.sleep(2000)
        if (usbDebuggingOn()) prefs().edit().putBoolean("opened_usb", true).apply()
        Log.i(TAG, "📦 [enableUsbDebugging]: on=${usbDebuggingOn()}")
    }

    private fun usbDebuggingOn() = Settings.Global.getInt(app.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1

    /** mDNS lookup of this phone's own wireless-debugging service; -1 if none. */
    private fun discover(type: String, timeoutMs: Long): Int {
        val port = AtomicInteger(-1)
        val latch = CountDownLatch(1)
        val m = AdbMdns(app, type) { host, p ->
            if (host != null && p > 0) { port.set(p); latch.countDown() }
        }
        m.start()
        val end = System.currentTimeMillis() + timeoutMs
        try { while (!latch.await(250, TimeUnit.MILLISECONDS) && !aborted() && System.currentTimeMillis() < end) { } } finally { runCatching { m.stop() } }
        Log.i(TAG, "📦 [discover]: $type -> ${port.get()}")
        return port.get()
    }

    /** Re-checks the helper every minute (it dies only with a phone restart). */
    private fun startMonitor() {
        if (monitor != null) return
        Thread({ followScreen() }, "codenest-screen").apply { isDaemon = true; start() }
        monitor = Thread({
            while (true) {
                Thread.sleep(60_000)
                // A prepared cable script may have been started on the computer, paired or not.
                if (isEnabled(app) && state != State.PAIRING && (state != State.NEEDS_PAIRING || cableScript()?.exists() == true)) request("monitor", force = false)
            }
        }, "codenest-phone-monitor").apply { isDaemon = true; start() }
    }

    // ---- State, panel file, notifications ---------------------------------------

    private fun setState(s: State, message: String = "") {
        if (s != state || message != detail) Log.i(TAG, "📦 [State Update]: $state -> $s ${message.take(120)}")
        val prev = state
        if (s == State.READY && prev != State.READY) sendOptions()
        // On-screen result of every connection attempt (English, as asked).
        if (s == State.READY && prev != State.READY) {
            toast("✅ ADB connected")
        } else if (prev == State.STARTING && s != State.STARTING && s != State.READY && s != State.OFF) {
            toast("❌ ADB failed: " + (message.ifEmpty { s.text }))
        } else if (s == State.WAITING_WIFI && prev != State.WAITING_WIFI) {
            toast("⏳ ADB waiting for Wi-Fi (needed once after a phone restart)")
        }
        state = s
        detail = message
        writeState()
    }

    /** What the panel and the agents' adb read. */
    @Synchronized private fun writeState() {
        val s = state
        val message = detail
        runCatching {
            val f = File(stateDir(), "state.json")
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, ".state.json.tmp")
            tmp.writeText(JSONObject()
                .put("enabled", isEnabled(app))
                .put("paired", isPaired())
                .put("state", s.name)
                .put("screenMode", mode())
                .put("idleMinutes", idleMinutes())
                .put("bubble", AgentBubble.allowed(app))
                .put("message", s.text + if (message.isNotEmpty() && s != State.STARTING) " $message" else "")
                .put("updated", System.currentTimeMillis())
                .toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }.onFailure { Log.e(TAG, "🛑 [writeState]: cannot write state.json", it) }
    }

    private fun toast(text: String) {
        Log.i(TAG, "📢 [toast]: $text")
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    private fun createChannel() {
        val mgr = app.getSystemService(NotificationManager::class.java) ?: return
        mgr.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.phone_channel), NotificationManager.IMPORTANCE_HIGH))
    }

    /** 1: turn Wireless debugging on, 2: open the pairing window, 3: type the code. */
    private fun pairingStep() = when {
        !adbWifiOn() -> 1
        pairingPort <= 0 -> 2
        else -> 3
    }

    private fun notifyPairing(error: String? = null) {
        createChannel()
        val step = pairingStep()
        val input = RemoteInput.Builder(KEY_CODE).setLabel(app.getString(R.string.phone_pair_hint)).build()
        val codeIntent = PendingIntent.getBroadcast(app, 1,
            Intent(app, PairingReceiver::class.java).setAction(ACTION_PAIR_CODE),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancelIntent = PendingIntent.getBroadcast(app, 2,
            Intent(app, PairingReceiver::class.java).setAction(ACTION_PAIR_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = error ?: app.getString(when (step) { 1 -> R.string.phone_step1; 2 -> R.string.phone_step2; else -> R.string.phone_step3 })
        val n = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(app.getString(R.string.phone_pair_title) + " · " + app.getString(R.string.phone_step_of, step))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(false) // each new step pops up again
            .addAction(Notification.Action.Builder(null, app.getString(R.string.phone_pair_action), codeIntent).addRemoteInput(input).build())
            .addAction(Notification.Action.Builder(null, app.getString(R.string.phone_pair_cancel), cancelIntent).build())
            .build()
        runCatching { app.getSystemService(NotificationManager::class.java)?.notify(NOTIF_PAIR, n) }
            .onFailure { Log.e(TAG, "🛑 [notifyPairing]: failed", it) }
    }

    private fun notifyResult(ok: Boolean, text: String) {
        createChannel()
        val open = PendingIntent.getActivity(app, 3, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(app.getString(if (ok) R.string.phone_ready_title else R.string.phone_failed_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { app.getSystemService(NotificationManager::class.java)?.notify(NOTIF_RESULT, n) }
    }

    private fun cancelNotification(id: Int) {
        runCatching { app.getSystemService(NotificationManager::class.java)?.cancel(id) }
    }

    // ---- Rules for the agents ------------------------------------------------------

    private const val RULES_MARKER = "<!-- codenest-phone-control v6"
    private const val OLD_RULES_MARKER = "<!-- codenest-phone-control v" // any earlier version
    private const val OLD_RULES_LAST_LINE = "- CodeNest itself is the app `" // whatever the id that follows

    /** Adds the "Phone control" section to both agents' global rules, once; an older one is replaced where it stands. */
    private fun ensureAgentRules() = synchronized(SharedStorage.rulesLock) {
        if (!SharedStorage.hasAccess(app)) return
        val root = SharedStorage.phoneRoot()
        for (file in listOf("claude/CLAUDE.md", "antigravity/GEMINI.md")) {
            runCatching {
                val f = File(root, file)
                if (!f.parentFile!!.isDirectory) return@runCatching
                val text = if (f.isFile) f.readText() else ""
                if (RULES_MARKER in text) return@runCatching
                val old = text.indexOf(OLD_RULES_MARKER)
                if (old >= 0) {
                    val last = text.indexOf(OLD_RULES_LAST_LINE, old)
                    if (last < 0) { Log.i(TAG, "📝 [ensureAgentRules]: $file has an edited older section, left as it is"); return@runCatching }
                    val end = text.indexOf('\n', last).let { if (it < 0) text.length else it + 1 }
                    f.writeText(text.substring(0, old) + AGENT_RULES + text.substring(end))
                    Log.i(TAG, "📝 [ensureAgentRules]: updated the phone-control section of $file")
                    return@runCatching
                }
                val sep = if (text.isBlank() || text.endsWith("\n\n")) "" else if (text.endsWith("\n")) "\n" else "\n\n"
                f.writeText(text + sep + AGENT_RULES)
                Log.i(TAG, "📝 [ensureAgentRules]: added the phone-control section to $file")
            }.onFailure { Log.e(TAG, "🛑 [ensureAgentRules]: $file", it) }
        }
    }

    private val AGENT_RULES = """
        $RULES_MARKER: added once by the CodeNest app; edit freely, or delete this whole section to get a fresh copy when phone control is turned on again -->
        ## Phone control (ADB)

        When "Phone control" is on in the CodeNest panel, `adb` in this terminal controls this phone itself with ADB (shell) rights. There is no computer: `adb` talks to CodeNest's helper inside the phone.

        - Every phone task runs on a hidden screen of your own: the usual `adb shell am start` / `monkey` / `input` / `uiautomator dump` and `adb exec-out screencap -p > shot.png` work there, and `input text` takes any language. The user goes on using the phone and does not see it: write the result in your answer. They can look with the 👀 bubble or "Watch the agent" in the CodeNest panel.
        - STRICT: use the user's own screen only if their message names it, in any language: "on my screen", "على شاشتي", "على الشاشة الرئيسية". "Open", "open it for me", "show me", "افتح", "افتح لي", "أرني" do NOT name it, whatever the app (YouTube too): stay on the hidden screen, never guess that they want to see it. When it is named, for that task only: `adb -s owner-screen --user-said "THEIR EXACT WORDS" shell ...` (refused without their words).
        - The user can choose "always the hidden screen" or "always my screen" in the CodeNest panel. Go on using plain `adb`: it follows their choice by itself and tells you, and their choice comes before the rule above.
        - Messages: if the user gave the recipient and the text, just send. Ask first only when one of them is unclear.
        - Works: `adb shell <command>` (input tap/swipe/text/keyevent, screencap, am, pm, cmd, settings, dumpsys, wm, svc…), `adb exec-out screencap -p > shot.png`, `adb install [-r] app.apk`, `adb uninstall <package>`, `adb push`, `adb pull`, `adb logcat`, `adb reboot`, `adb bugreport`, `adb devices`.
        - Not available: forward/reverse, tcpip/connect/pair, root/remount, sideload, backup/restore. Use `adb shell` instead.
        - `adb devices` lists `codenest  device` when it is on. If `adb` says phone control is off, ask the user to turn it on in the CodeNest panel; do not try to set it up yourself.
        - Inside `adb shell` the paths are the phone's own (`/sdcard/...`, `/data/local/tmp`), not this Linux's. Move files with `adb push` / `adb pull`.
        - The rights are those of the shell user: no private data of other apps, no system files.
        - CodeNest itself is the app `${BuildConfig.APPLICATION_ID}`: never force-stop, uninstall or clear it (that ends this session).
    """.trimIndent() + "\n"
}
