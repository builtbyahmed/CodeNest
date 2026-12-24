package com.codenest.ide.phone

import com.codenest.ide.BuildConfig
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * CodeNest's phone-control helper. It does NOT run inside the app: CodeNest
 * starts it once through ADB as `app_process` (Shizuku's technique), so it runs
 * with the ADB "shell" identity and keeps running after wireless debugging is
 * switched off again - on mobile data or with no network at all - until the
 * phone restarts.
 *
 * Security:
 *  - it listens on 127.0.0.1 only, so nothing outside the phone can reach it;
 *  - every connection must start with a random token; anything else is
 *    dropped silently, with no prompt on the screen. Two tokens:
 *    the ADMIN token stays in CodeNest's private storage (ping, stop, rekey,
 *    exec); the AGENT token is handed to the agents' `adb` while phone
 *    control is on, and "rekey" replaces or withdraws it - so "Turn off"
 *    only puts the helper to sleep and "Turn on" works offline;
 *  - it exits when CodeNest says "stop" or when CodeNest is uninstalled.
 *
 * Wire protocol, one connection per command:
 *   client -> one header line, JSON {"token", "op": "ping"|"exec"|"stop"|"rekey"|"options"|"watch"|"screen", "argv": [...], "cwd"?, "main"?, "newToken"?}
 *   ping / stop / rekey / options -> one JSON line back, then the connection closes
 *   exec -> frames both ways: [type: 1 byte][length: 4 bytes big-endian][payload]
 *           client: 0 stdin data, 1 stdin closed, 2 kill
 *           helper: 1 stdout, 2 stderr, 3 exit code (4 bytes), 4 error text
 *           "main": true works on the owner's screen; otherwise on the hidden one ([HiddenScreen])
 *   options (admin) -> the owner's settings: "mode" (auto, hidden, owner), "idle" (minutes), "bars" (pixels)
 *   watch (admin) -> pictures of the hidden screen: [length: 4 bytes][JPEG]; 0 = nothing open, -1 = still here
 *   screen (admin) -> 4 bytes at once and at every change: 1 = the hidden screen is open, 0 = closed, -1 = still here
 */
object ShellHelper {
    const val PROTOCOL = 10
    const val NICE_NAME = "codenest-phone"
    const val MAIN_CLASS = "com.codenest.ide.phone.ShellHelper"
    private const val PACKAGE = BuildConfig.APPLICATION_ID
    private const val MAX_HEADER = 256 * 1024

    private lateinit var adminToken: ByteArray
    @Volatile private var agentToken: ByteArray? = null
    private var appVersion = "?"

    private fun log(msg: String) {
        val t = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        System.err.println("$t $msg")
        System.err.flush()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val port = System.getenv("CODENEST_PORT")?.toIntOrNull()
        val tok = System.getenv("CODENEST_ADMIN_TOKEN")
        appVersion = System.getenv("CODENEST_VERSION") ?: "?"
        if (port == null || tok.isNullOrEmpty()) {
            log("🛑 [main]: CODENEST_PORT / CODENEST_ADMIN_TOKEN missing")
            exitProcess(2)
        }
        adminToken = tok.toByteArray(Charsets.UTF_8)
        agentToken = System.getenv("CODENEST_TOKEN")?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
        val server = try {
            ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            log("🛑 [main]: cannot listen on 127.0.0.1:$port: $e")
            exitProcess(3)
        }
        log("🚀 [main]: listening on 127.0.0.1:$port uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()} app=$appVersion protocol=$PROTOCOL")
        endAll() // left behind by an earlier helper
        startUninstallWatch()
        // The hidden screen uses Android's own classes, which expect a main looper.
        android.os.Looper.prepareMainLooper()
        HiddenScreen.allowed = { agentToken != null && !halted }
        HiddenScreen.start(::log)
        Thread({
            while (true) {
                val s = try { server.accept() } catch (e: Exception) {
                    log("⚠️ [main]: accept failed: $e"); continue
                }
                Thread({ serve(s) }, "client").apply { isDaemon = true }.start()
            }
        }, "accept").start()
        while (true) {
            // A failure in the hidden screen must never end phone control itself.
            try { android.os.Looper.loop() } catch (t: Throwable) { log("🛑 [main]: $t") }
        }
    }

    /** The agents' commands in progress: "Turn off" ends them at once. */
    private val running = java.util.concurrent.ConcurrentHashMap.newKeySet<Process>()

    /** Raised by every "Turn off": a command that was just starting then must not go on. */
    @Volatile private var stops = 0

    // "Stop agent" ends the work and closes the hidden screen, but ADB stays connected. The agent's next
    // command is refused, so that it learns of the stop and ends its turn; a loop that goes on trying stays
    // refused. Once it has been quiet, the next command is a new task from the owner.
    @Volatile private var halted = false
    private var haltedAt = 0L
    private var toldAt = 0L
    private const val QUIET_MS = 15_000L
    /** Nothing was running and nothing came: the agent had already finished. */
    private const val HALT_MS = 2 * 60_000L
    private const val STOPPED = "The owner pressed \"Stop agent\". Stop this phone task now: run no more phone commands, and tell them that you stopped. " +
        "Phone control is still on. Only if the owner has written to you after that: wait 20 seconds, then run the command again."

    @Synchronized private fun halt() {
        halted = true
        haltedAt = android.os.SystemClock.elapsedRealtime()
        toldAt = if (running.isEmpty()) 0L else haltedAt // a command that is cut off says why
    }

    @Synchronized private fun refused(): Boolean {
        if (!halted) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (if (toldAt == 0L) now - haltedAt > HALT_MS else now - toldAt > QUIET_MS) {
            halted = false
            log("✅ [halt]: over, the agents can work again")
            return false
        }
        toldAt = now
        return true
    }

    /** Process groups of the agents' commands in progress. */
    private val groups = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private const val SETSID = "/system/bin/setsid"

    private fun pidOf(p: Process) = Regex("pid=(\\d+)").find(p.toString())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 1 }

    /** Ends a command with everything it started: killing only the shell leaves its children working. */
    private fun kill(p: Process) {
        pidOf(p)?.takeIf { it in groups }?.let { runCatching { android.system.Os.kill(-it, 9) } }
        p.destroyForcibly()
    }

    /** In the environment of everything the agents start, so also of what detached itself (setsid, nohup). */
    const val MARK = "CODENEST_AGENT_COMMAND"

    private fun marked(): List<Int> = File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }.filter { pid ->
        pid != android.os.Process.myPid() &&
            runCatching { String(File("/proc/$pid/environ").readBytes(), Charsets.ISO_8859_1).split('\u0000').contains("$MARK=1") }.getOrDefault(false)
    }

    /** Ends everything the agents started, and looks again until nothing is left. Returns how many would not end. */
    private fun endAll(): Int {
        running.forEach { kill(it) }
        var ended = 0
        for (i in 0 until 20) {
            val left = marked()
            if (left.isEmpty()) { log("🛑 [endAll]: nothing of the agents runs any more (ended $ended)"); return 0 }
            left.forEach { pid -> if (runCatching { android.system.Os.kill(pid, 9) }.isSuccess) ended++ }
            Thread.sleep(25)
        }
        return marked().size.also { log("⚠️ [endAll]: still running: $it") }
    }

    /** Where the agents work: "auto" (hidden unless they ask for the owner's), always "hidden", or always "owner". */
    @Volatile private var mode = "auto"

    private fun screenChanges(out: DataOutputStream) {
        var known: Boolean? = null
        while (true) {
            val open = HiddenScreen.awaitOpen(known)
            out.writeInt(if (open == known) -1 else if (open) 1 else 0) // -1 notices a closed connection
            out.flush()
            known = open
        }
    }

    private fun watch(out: DataOutputStream) {
        log("👀 [watch]: the owner is watching")
        HiddenSound.watching(true)
        try {
            var seen = -1
            var quiet = 0
            while (true) {
                val (n, jpeg) = HiddenScreen.watch(seen)
                seen = n
                if (jpeg != null) { out.writeInt(jpeg.size); out.write(jpeg); out.flush(); quiet = 0 }
                else if (++quiet >= 5) { out.writeInt(-1); out.flush(); quiet = 0 } // notices a closed window
                Thread.sleep(100)
            }
        } finally {
            HiddenSound.watching(false)
        }
    }

    /** Exits when CodeNest is no longer installed (checked every 5 minutes). */
    private fun startUninstallWatch() {
        Thread({
            var misses = 0
            while (true) {
                Thread.sleep(TimeUnit.MINUTES.toMillis(5))
                val installed = runCatching {
                    val p = ProcessBuilder("pm", "path", PACKAGE).redirectErrorStream(true).start()
                    val out = p.inputStream.bufferedReader().readText()
                    p.waitFor(30, TimeUnit.SECONDS)
                    out.contains("package:")
                }.getOrDefault(true)
                misses = if (installed) 0 else misses + 1
                if (misses >= 2) {
                    log("🛑 [watch]: $PACKAGE is not installed any more, exiting")
                    endAll()
                    exitProcess(0)
                }
            }
        }, "uninstall-watch").apply { isDaemon = true }.start()
    }

    private fun readHeader(input: InputStream): String? {
        val buf = java.io.ByteArrayOutputStream()
        while (buf.size() < MAX_HEADER) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) return buf.toString("UTF-8")
            buf.write(b)
        }
        return null
    }

    private fun serve(s: Socket) {
        s.use { sock ->
            try {
                sock.soTimeout = 10_000 // the header must come quickly
                val input = BufferedInputStream(sock.getInputStream())
                val header = readHeader(input) ?: return
                val req = runCatching { JSONObject(header) }.getOrNull() ?: return
                val round = stops
                val given = req.optString("token").toByteArray(Charsets.UTF_8)
                val admin = MessageDigest.isEqual(given, adminToken)
                val agent = agentToken?.let { MessageDigest.isEqual(given, it) } == true
                val op = req.optString("op")
                if (!(admin || (agent && (op == "ping" || op == "exec")))) {
                    // Wrong or missing token: drop it silently (and slowly).
                    log("⚠️ [serve]: rejected a connection without the right token")
                    Thread.sleep(300)
                    return
                }
                sock.soTimeout = 0
                val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 65536))
                when (op) {
                    "ping" -> reply(out, JSONObject().put("ok", true).put("protocol", PROTOCOL)
                        .put("app", appVersion).put("uid", android.os.Process.myUid()).put("pid", android.os.Process.myPid()))
                    "stop" -> {
                        log("🛑 [serve]: stop requested by CodeNest")
                        agentToken = null
                        stops++
                        endAll()
                        reply(out, JSONObject().put("ok", true))
                        exitProcess(0)
                    }
                    "rekey" -> {
                        agentToken = req.optString("newToken").takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
                        log(if (agentToken == null) "💤 [serve]: agent key withdrawn (phone control off)" else "🔑 [serve]: new agent key (phone control on)")
                        var left = 0
                        if (agentToken == null) {
                            stops++
                            HiddenScreen.close("phone control off")
                            left = endAll()
                        }
                        reply(out, JSONObject().put("ok", true).put("left", left))
                    }
                    "halt" -> {
                        log("🛑 [serve]: Stop agent (phone control stays on)")
                        halt()
                        stops++
                        HiddenScreen.close("Stop agent")
                        reply(out, JSONObject().put("ok", true).put("left", endAll()))
                    }
                    "exec" -> exec(req, DataInputStream(input), out, agent, round)
                    "options" -> {
                        mode = req.optString("mode", "auto")
                        HiddenScreen.idleMinutes = req.optInt("idle", 5).coerceIn(1, 60)
                        HiddenScreen.barsPx = req.optInt("bars", 0).coerceAtLeast(0)
                        log("📦 [options]: mode=$mode, closes after ${HiddenScreen.idleMinutes} min, bars=${HiddenScreen.barsPx}px")
                        reply(out, JSONObject().put("ok", true))
                    }
                    "watch" -> watch(out)
                    "screen" -> screenChanges(out)
                    else -> reply(out, JSONObject().put("ok", false).put("error", "unknown op"))
                }
            } catch (e: Exception) {
                log("⚠️ [serve]: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private const val OWNER_REFUSED = "refused: in the CodeNest settings the owner chose \"always the hidden screen\". Work there (plain adb), and tell them if their task needs their own screen."

    private fun reply(out: DataOutputStream, json: JSONObject) {
        out.write((json.toString() + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun exec(req: JSONObject, input: DataInputStream, out: DataOutputStream, agent: Boolean, round: Int) {
        val arr = req.optJSONArray("argv")
        val argv = (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }
        val lock = Any()
        fun send(type: Int, data: ByteArray, len: Int = data.size) = synchronized(lock) {
            out.writeByte(type); out.writeInt(len); out.write(data, 0, len); out.flush()
        }
        if (argv.isEmpty()) {
            send(4, "empty command".toByteArray()); send(3, intBytes(1)); return
        }
        if (agent && refused()) {
            log("🛑 [exec]: refused after Stop agent")
            send(4, STOPPED.toByteArray()); send(3, intBytes(1)); return
        }
        val asksOwner = req.optBoolean("main")
        if (agent && asksOwner && mode == "hidden") {
            send(4, OWNER_REFUSED.toByteArray()); send(3, intBytes(1)); return
        }
        val grouped = agent && File(SETSID).exists()
        val pb = ProcessBuilder(if (grouped) listOf(SETSID) + argv else argv)
        req.optString("cwd").takeIf { it.isNotEmpty() && File(it).isDirectory }?.let { pb.directory(File(it)) }
        if (agent) {
            val main = asksOwner || mode == "owner"
            if (!main) HiddenScreen.newCommand()
            val scripts = if (main) HiddenScreen.OWNER_BIN else HiddenScreen.BIN
            pb.environment().let { it["PATH"] = scripts + ":" + (it["PATH"] ?: "/system/bin"); it[MARK] = "1" }
        }
        val p = try { pb.start() } catch (e: Exception) {
            send(4, "cannot run ${argv[0]}: ${e.message}".toByteArray()); send(3, intBytes(127)); return
        }
        log("⚙️ [exec]: ${argv.joinToString(" ").take(200)}")
        val group = if (grouped) pidOf(p) else null
        if (agent) running.add(p)
        group?.let { groups.add(it) }
        if (agent && stops != round) kill(p) // turned off in this very moment
        fun pump(src: InputStream, type: Int) = Thread({
            val b = ByteArray(65536)
            try {
                while (true) {
                    val n = src.read(b)
                    if (n < 0) break
                    if (n > 0) send(type, b, n)
                }
            } catch (_: Exception) { }
        }, "pump$type").apply { isDaemon = true; start() }
        val o = pump(p.inputStream, 1)
        val e = pump(p.errorStream, 2)
        // Client -> process: stdin frames, stdin EOF, kill. The client going
        // away (socket closed) kills the process, like adb does.
        Thread({
            val stdin = p.outputStream
            try {
                while (true) {
                    val type = input.readUnsignedByte()
                    val len = input.readInt()
                    if (len < 0 || len > 16 * 1024 * 1024) throw IllegalStateException("bad frame")
                    val data = ByteArray(len).also { input.readFully(it) }
                    when (type) {
                        0 -> runCatching { stdin.write(data); stdin.flush() }
                        1 -> runCatching { stdin.close() }
                        2 -> { kill(p); break }
                    }
                }
            } catch (_: Exception) {
                if (p.isAlive) kill(p)
            }
        }, "stdin").apply { isDaemon = true; start() }
        val code = p.waitFor()
        running.remove(p)
        group?.let { groups.remove(it) }
        o.join(5000); e.join(5000)
        if (agent && stops != round && agentToken != null) runCatching { send(4, STOPPED.toByteArray()) }
        runCatching { send(3, intBytes(code)) }
    }

    private fun intBytes(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
}
