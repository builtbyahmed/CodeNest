package com.codenest.ide.phone

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.UiAutomation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The agents' own screen. Runs inside the helper ([ShellHelper], shell identity), not in the
 * app: a virtual display that is never shown, so an agent opens apps, taps, types and takes
 * screenshots there while the owner goes on using the phone.
 *
 * The agents use the usual commands. Small scripts named input, screencap, am, monkey,
 * uiautomator, wm and screenrecord come first in their PATH and send the command to this
 * display; what a script cannot do itself it asks here, through files in [REQ] and [RES]
 * (folders only the shell identity can open). `adb -s owner-screen` gets [OWNER_BIN] instead: the real
 * commands, told to use the owner's screen.
 */
@SuppressLint("PrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal object HiddenScreen {
    private const val DIR = "/data/local/tmp/codenest"
    const val BIN = "$DIR/bin"
    const val OWNER_BIN = "$DIR/bin-owner"
    private const val REQ = "$DIR/req"
    private const val RES = "$DIR/res"
    /**
     * Closed this long after an agent last used it (the owner's choice): its apps close with it. A command
     * left running (a log being followed, for example) does not count as use, so it cannot hold the screen open.
     */
    @Volatile var idleMinutes = 5
    /** The owner's status bar and Stop strip, in pixels: this screen is as tall as what is left between them. */
    @Volatile var barsPx = 0
    /** One command cannot use the screen for longer than this: a forgotten loop must not keep it open for ever. */
    private const val COMMAND_MS = 30 * 60_000L
    private const val CHECK_MS = 15_000L
    private val closed get() = "the hidden screen is closed (it closes after $idleMinutes minutes without use). Open the app again with \"am start\"."
    /** An answer is read at once by the script that asked; its file goes after this. */
    private const val ANSWER_MS = 60_000L
    /** As sharp as the phone itself, for the owner who watches. */
    private const val MAX_WIDTH = 1080
    /** What the agents see: screenshots, taps and layouts all use this smaller size, cheap and never scaled down on the way to them. */
    private const val AGENT_WIDTH = 720
    private var width = 0
    private var agentWidth = 0
    private var agentHeight = 0
    private var agentDpi = 0
    /** For the scripts: the display, its real width, then the size and density the agents see. */
    private val geometry get() = "$id $width $agentWidth $agentHeight $agentDpi\n"

    private lateinit var log: (String) -> Unit
    private lateinit var handler: Handler
    private lateinit var ctx: Context
    private var observer: FileObserver? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private val frameLock = Any()
    private var frame: Image? = null
    @Volatile private var frameNo = 0
    @Volatile private var lastUse = 0L
    @Volatile private var lastCommand = 0L

    /** An agent starts a command that does not concern the owner's screen. */
    fun newCommand() {
        lastCommand = SystemClock.elapsedRealtime()
        lastUse = lastCommand
    }

    /** False once the owner stopped the agent or turned phone control off: a request still waiting then must not open the screen again. */
    @Volatile var allowed: () -> Boolean = { true }
    private fun check() { if (!allowed()) error("the owner has stopped the agent") }

    /** Android turns every display off with the phone's screen: while an agent works, it only dims. */
    private const val AWAKE_MS = 2 * 60_000L
    private val awake by lazy {
        @Suppress("DEPRECATION")
        power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "CodeNest:agent").apply { setReferenceCounted(false) }
    }
    private val power get() = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val id get() = display?.display?.displayId ?: -1

    /** Called on the helper's main thread, which owns the main looper. */
    fun start(logger: (String) -> Unit) {
        log = logger
        try {
            for (d in listOf(BIN, OWNER_BIN, REQ, RES)) {
                File(d).mkdirs()
                Os.chmod(d, 0b111_000_000)
            }
            for (d in listOf(REQ, RES)) File(d).listFiles()?.forEach { it.delete() } // left by an earlier run
            for ((name, text) in SCRIPTS) {
                val f = File(BIN, name)
                f.writeText("#!/system/bin/sh\n${COMMON.trim()}\n${text.trim()}\n")
                Os.chmod(f.path, 0b111_000_000)
            }
            for ((name, text) in OWNER_SCRIPTS) {
                val f = File(OWNER_BIN, name)
                f.writeText("#!/system/bin/sh\n${text.trim()}\n")
                Os.chmod(f.path, 0b111_000_000)
            }
            handler = Handler(HandlerThread("hidden-screen").apply { start() }.looper)
            ctx = shellContext()
            HiddenSound.start(ctx, logger) {
                val now = tasks()
                val here = id
                (if (here < 0) emptySet() else now.filter { it.second == here }.map { it.first }.toSet()) to
                    now.filter { it.second == Display.DEFAULT_DISPLAY && it.third }.map { it.first }.toSet()
            }
            @Suppress("DEPRECATION") // the File constructor needs API 29 and behaves the same
            observer = object : FileObserver(REQ, MOVED_TO) {
                override fun onEvent(event: Int, path: String?) {
                    if (path != null) handler.post { answer(path) }
                }
            }.also { it.startWatching() }
            log("✅ [screen]: ready")
        } catch (t: Throwable) {
            log("🛑 [screen]: not available on this phone: $t")
        }
    }

    private val idleCheck = object : Runnable {
        override fun run() {
            if (display == null) return // open() starts it again
            val now = SystemClock.elapsedRealtime()
            when {
                now - lastUse > idleMinutes * 60_000L -> close("not used for $idleMinutes minutes")
                now - lastCommand > COMMAND_MS -> close("one command used it for 30 minutes")
                else -> handler.postDelayed(this, CHECK_MS)
            }
        }
    }

    // ---- Requests from the scripts ------------------------------------------------

    /** [name] is verb.pid.random; the file holds the argument. Always answers: name, or name.err. */
    private fun answer(name: String) {
        val f = File(REQ, name)
        val arg = runCatching { f.readText() }.getOrDefault("")
        f.delete()
        val verb = name.substringBefore('.')
        try {
            check()
            val now = SystemClock.elapsedRealtime()
            if (now - lastCommand > COMMAND_MS) error("this command has used the hidden screen for 30 minutes. Start a new command to go on.")
            lastUse = now
            val out: ByteArray = when (verb) {
                "open" -> { open(); geometry.toByteArray() }
                "use" -> { opened(); geometry.toByteArray() }
                "front" -> {
                    val front = ownersApps()
                    if (arg.isNotEmpty() && arg !in front) HiddenSound.expect(arg)
                    front.joinToString("\n").toByteArray()
                }
                "shot" -> screenshot()
                "text" -> { opened(); type(arg); ByteArray(0) }
                "dump" -> { opened(); dump().toByteArray() }
                else -> error("unknown request $verb")
            }
            put(name, out)
        } catch (t: Throwable) {
            log("🛑 [screen]: $verb failed: $t")
            put("$name.err", "CodeNest hidden screen: ${t.message ?: t.javaClass.simpleName}\n".toByteArray())
        }
    }

    private fun put(name: String, data: ByteArray) {
        val tmp = File(RES, ".$name")
        tmp.writeBytes(data)
        val f = File(RES, name)
        tmp.renameTo(f)
        handler.postDelayed({ f.delete() }, ANSWER_MS)
    }

    // ---- The display ----------------------------------------------------------------

    /** For what makes sense only with an app there: a tap on a new, empty screen would be lost without a word. */
    private fun opened() {
        if (display == null) error(closed)
        open() // checks that the phone is awake, and keeps it so
    }

    private fun open() {
        if (!power.isInteractive)
            error("the phone's screen is off, so no app can run, on the hidden screen either. Do not wake it: tell the owner to turn the screen on (it may stay locked), then go on.")
        runCatching { awake.acquire(AWAKE_MS) }.onFailure { log("⚠️ [screen]: keep awake: $it") }
        if (display != null) return
        log("🚀 [screen]: opening")
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        (ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        val w0 = minOf(m.widthPixels, m.heightPixels)
        val h0 = maxOf(m.widthPixels, m.heightPixels)
        val w = minOf(MAX_WIDTH, w0)
        val h = (h0 - barsPx).coerceAtLeast(h0 / 2) * w / w0 / 2 * 2
        width = w
        agentWidth = minOf(AGENT_WIDTH, w)
        agentHeight = h * agentWidth / w
        agentDpi = m.densityDpi * agentWidth / w0
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ src ->
            runCatching {
                synchronized(frameLock) {
                    val next = src.acquireLatestImage() ?: return@synchronized
                    frame?.close()
                    frame = next
                    frameNo++
                }
            }
        }, handler)
        // DisplayManager's hidden flags, as scrcpy uses them: touch works, content closes with
        // the display, and it has its own focus, so the owner's screen keeps its own.
        var flags = 1 or 2 or 8 or (1 shl 6) or (1 shl 8) // public, presentation, own content, touch, destroy content
        if (Build.VERSION.SDK_INT >= 33) flags = flags or (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13) // trusted, own group, unlocked, no touch feedback
        if (Build.VERSION.SDK_INT >= 34) flags = flags or (1 shl 14) or (1 shl 15) or (1 shl 16) // own focus, the device's display group, never takes the focus (or the keyboard) from the owner
        val v = try {
            val dm = DisplayManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(ctx)
            dm.createVirtualDisplay("CodeNest", w, h, m.densityDpi * w / w0, r.surface, flags)
        } catch (e: Exception) {
            r.close()
            throw IllegalStateException("this phone does not allow a hidden screen (${e.message}). Tell the owner; use their screen (adb -s owner-screen) only if they agree.")
        }
        reader = r
        display = v
        lastUse = SystemClock.elapsedRealtime()
        handler.removeCallbacks(idleCheck)
        handler.postDelayed(idleCheck, CHECK_MS)
        noKeyboard(v.display.displayId)
        HiddenSound.follow()
        changed()
        log("✅ [screen]: display ${v.display.displayId}, ${w}x$h")
    }

    /** Without this, a text field on the hidden screen opens the keyboard on the owner's screen. */
    private fun noKeyboard(id: Int) {
        try {
            // The service itself: WindowManagerGlobal needs a full app process on Android 17.
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window")
            val wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)!!
            val type = Class.forName("android.view.IWindowManager")
            if (Build.VERSION.SDK_INT >= 31) {
                type.getMethod("setDisplayImePolicy", Int::class.java, Int::class.java).invoke(wm, id, 2) // DISPLAY_IME_POLICY_HIDE
            } else {
                type.getMethod("setShouldShowIme", Int::class.java, Boolean::class.java).invoke(wm, id, false)
            }
        } catch (t: Throwable) {
            log("⚠️ [screen]: keyboard policy: ${t.cause ?: t}")
        }
    }

    private val openLock = Object()
    private fun changed() = synchronized(openLock) { openLock.notifyAll() }

    /** Waits up to a minute until the screen is no longer as [known] (open or closed); returns how it is. */
    fun awaitOpen(known: Boolean?): Boolean = synchronized(openLock) {
        if (known == (display != null)) openLock.wait(60_000)
        display != null
    }

    /** Closes the hidden screen and the apps in it. */
    fun close(reason: String) {
        if (!::handler.isInitialized) return
        handler.post {
            runCatching { if (awake.isHeld) awake.release() }
            val v = display ?: return@post
            log("🛑 [screen]: closing ($reason)")
            display = null
            changed()
            runCatching { v.release() }
            synchronized(frameLock) { frame?.close(); frame = null; frameNo++ }
            runCatching { reader?.close() }
            reader = null
        }
    }

    // ---- Pictures -------------------------------------------------------------------

    private fun bitmap(): Bitmap? = synchronized(frameLock) {
        val i = frame ?: return null
        val p = i.planes[0]
        val wide = Bitmap.createBitmap(p.rowStride / p.pixelStride, i.height, Bitmap.Config.ARGB_8888)
        wide.copyPixelsFromBuffer(p.buffer.duplicate().apply { rewind() })
        if (wide.width == i.width) wide else Bitmap.createBitmap(wide, 0, 0, i.width, i.height)
    }

    private fun screenshot(): ByteArray {
        opened()
        if (tasks().none { it.second == id })
            error("no app is open on the hidden screen. Open one with \"am start\". (If one was open, the owner may have opened it on their own screen.)")
        val full = bitmap() ?: error("the app has not drawn anything yet, try again in a second")
        val b = if (full.width == agentWidth) full else Bitmap.createScaledBitmap(full, agentWidth, agentHeight, true)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    /** For "Watch the agent": a JPEG when the picture changed since [seen], null when it did not, empty when nothing is open. */
    fun watch(seen: Int): Pair<Int, ByteArray?> {
        val n = frameNo
        if (n == seen) return n to null
        val b = runCatching { bitmap() }.getOrNull() ?: return n to ByteArray(0)
        return n to ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    // ---- Which app is where -----------------------------------------------------------

    /** (package, display, visible) of the running tasks. */
    @Suppress("DEPRECATION")
    private fun tasks(): List<Triple<String, Int, Boolean>> {
        val info = Class.forName("android.app.TaskInfo")
        val displayId = info.getField("displayId")
        val visible = runCatching { info.getField("isVisible") }.getOrNull()
        return (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getRunningTasks(50).mapNotNull {
            val pkg = (it.topActivity ?: it.baseActivity)?.packageName ?: return@mapNotNull null
            Triple(pkg, displayId.getInt(it), visible?.getBoolean(it) ?: false)
        }
    }

    private fun ownersApps() = tasks().filter { it.second == Display.DEFAULT_DISPLAY && it.third }.map { it.first }.distinct()

    // ---- Reading the screen and typing any language -------------------------------------

    /** A short accessibility connection of our own: it leaves the owner's accessibility services running. */
    private fun <T> withUi(block: (List<AccessibilityNodeInfo>) -> T): T {
        val looper = HandlerThread("ui").apply { start() }
        val connection = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val ui = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, Class.forName("android.app.IUiAutomationConnection"))
            .apply { isAccessible = true }.newInstance(looper.looper, connection)
        UiAutomation::class.java.getDeclaredMethod("connect", Int::class.java).apply { isAccessible = true }
            .invoke(ui, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        try {
            ui.serviceInfo = ui.serviceInfo.apply {
                this.flags = this.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            var roots = emptyList<AccessibilityNodeInfo>()
            for (i in 0 until 30) {
                check()
                roots = if (Build.VERSION.SDK_INT >= 30) ui.windowsOnAllDisplays.get(id)?.mapNotNull { it.root }.orEmpty() else emptyList()
                if (roots.isNotEmpty()) break
                Thread.sleep(100)
            }
            if (roots.isEmpty()) error("no app is open on the hidden screen, or it cannot be read. Take a screenshot instead.")
            return block(roots)
        } finally {
            runCatching { UiAutomation::class.java.getDeclaredMethod("disconnect").apply { isAccessible = true }.invoke(ui) }
            looper.quitSafely()
        }
    }

    private fun find(n: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (test(n)) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> find(c, test)?.let { return it } }
        return null
    }

    /** `input text`: plain English goes in as key presses, anything else (Arabic, emoji) straight into the field. */
    private fun type(raw: String) {
        val text = raw.replace("%s", " ")
        if (text.all { it in ' '..'~' }) {
            val p = ProcessBuilder("/system/bin/input", "-d", id.toString(), "text", raw).redirectErrorStream(true)
                .apply { environment()[ShellHelper.MARK] = "1" }.start()
            val out = p.inputStream.bufferedReader().readText()
            if (p.waitFor() != 0) error(out.trim())
            return
        }
        withUi { roots ->
            val f = roots.firstNotNullOfOrNull { r -> find(r) { it.isFocused && it.isEditable } }
                ?: error("no text field is selected. Tap the field first, then type.")
            val before = if (f.isShowingHintText) "" else f.text?.toString().orEmpty()
            val at = f.textSelectionEnd.takeIf { it in 0..before.length } ?: before.length
            val from = f.textSelectionStart.takeIf { it in 0..at } ?: at
            val ok = f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, before.substring(0, from) + text + before.substring(at))
            })
            if (!ok) error("this field does not accept the text")
            f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from + text.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, from + text.length)
            })
        }
    }

    /** The same XML as `uiautomator dump`, of the hidden screen only. */
    private fun dump(): String = withUi { roots ->
        val sb = StringBuilder("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">")
        fun esc(s: CharSequence?) = buildString {
            for (c in s ?: "") when {
                c == '&' -> append("&amp;")
                c == '<' -> append("&lt;")
                c == '>' -> append("&gt;")
                c == '"' -> append("&quot;")
                c == '\n' -> append("&#10;")
                c < ' ' -> append(' ')
                else -> append(c)
            }
        }
        fun node(n: AccessibilityNodeInfo, index: Int, depth: Int) {
            if (!n.isVisibleToUser || depth > 80) return
            val b = Rect().also { n.getBoundsInScreen(it) }
            fun s(v: Int) = v * agentWidth / width
            sb.append("<node index=\"$index\" text=\"${esc(n.text)}\" resource-id=\"${esc(n.viewIdResourceName)}\" class=\"${esc(n.className)}\"")
                .append(" package=\"${esc(n.packageName)}\" content-desc=\"${esc(n.contentDescription)}\" checkable=\"${n.isCheckable}\"")
                .append(" checked=\"${n.isChecked}\" clickable=\"${n.isClickable}\" enabled=\"${n.isEnabled}\" focusable=\"${n.isFocusable}\"")
                .append(" focused=\"${n.isFocused}\" scrollable=\"${n.isScrollable}\" long-clickable=\"${n.isLongClickable}\"")
                .append(" password=\"${n.isPassword}\" selected=\"${n.isSelected}\" bounds=\"[${s(b.left)},${s(b.top)}][${s(b.right)},${s(b.bottom)}]\">")
            for (i in 0 until n.childCount) n.getChild(i)?.let { node(it, i, depth + 1) }
            sb.append("</node>")
        }
        roots.forEachIndexed { i, r -> node(r, i, 0) }
        sb.append("</hierarchy>").toString()
    }

    // ---- A Context for a process that is not an app -----------------------------------------

    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = "com.android.shell"
        override fun getOpPackageName() = "com.android.shell"
        override fun getApplicationContext(): Context = this
        @android.annotation.TargetApi(31)
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build()
    }

    private fun shellContext(): Context {
        val type = Class.forName("android.app.ActivityThread")
        val thread = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        type.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        type.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
        if (Build.VERSION.SDK_INT >= 31) runCatching { // Samsung reads the configuration from it
            val c = Class.forName("android.app.ConfigurationController")
                .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal")).apply { isAccessible = true }.newInstance(thread)
            type.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(thread, c)
        }.onFailure { log("⚠️ [screen]: configuration: $it") }
        return ShellContext(type.getDeclaredMethod("getSystemContext").invoke(thread) as Context)
    }

    // ---- The scripts (in $$ strings a single $ is the shell's own) ------------------------------

    /**
     * ask VERB [ARGUMENT]: the answer's file is in R. need: the display's number is in N, and in
     * RW SW SH SD its real width, and the width, height and density the agents see.
     */
    private val COMMON = $$"""
ask() {
  A=$1.$$.$RANDOM; printf %s "$2" > $$REQ/.$A && mv $$REQ/.$A $$REQ/$A; R=$$RES/$A; i=0
  while [ ! -e $R ] && [ ! -e $R.err ]; do
    sleep 0.05; i=$((i+1)); [ $i -gt 300 ] && { echo "CodeNest hidden screen: no answer" >&2; exit 1; }
  done
  [ -e $R.err ] && { cat $R.err >&2; exit 1; }
}
need() { ask open; read N RW SW SH SD < $R; }
"""

    private val SCRIPTS = mapOf(
        "input" to $$"""
case "$1" in touchnavigation|touchscreen|joystick|stylus|touchpad|gamepad|dpad|mouse|keyboard|trackball|rotaryencoder) S=$1; shift;; esac
if [ "$1" = -d ] || [ -z "$1" ]; then exec /system/bin/input $S "$@"; fi
ask use; read N RW SW SH SD < $R
# From the size the agents see to the real one; what is not a number stays as it is.
px() { V=${1%%.*}; case "$V" in ''|-|*[!0-9-]*) V=$1;; *) V=$((V * RW / SW));; esac; }
case "$1" in
  tap|swipe|draganddrop|scroll)
    C=$1; shift; set -A Q --; i=0; max=2; case $C in swipe|draganddrop) max=4;; esac
    for a; do if [ $i -lt $max ]; then px "$a"; Q+=("$V"); else Q+=("$a"); fi; i=$((i+1)); done
    exec /system/bin/input $S -d $N $C "${Q[@]}";;
  motionevent) if [ $# -ge 4 ]; then px "$3"; X=$V; px "$4"; exec /system/bin/input $S -d $N motionevent "$2" "$X" "$V"; fi;;
  text) shift; ask text "$*"; exit 0;;
  keyevent) for k; do case "$k" in
    3|HOME|KEYCODE_HOME|187|APP_SWITCH|KEYCODE_APP_SWITCH) echo "The hidden screen has no home or recent apps. Open an app with: am start, or monkey -p PACKAGE 1" >&2; exit 1;;
    26|POWER|KEYCODE_POWER|223|SLEEP|KEYCODE_SLEEP|224|WAKEUP|KEYCODE_WAKEUP) echo "Not needed: the hidden screen is always on and unlocked." >&2; exit 0;; esac; done;;
esac
exec /system/bin/input $S -d $N "$@"
""",
        "screencap" to $$"""
O=; while [ $# -gt 0 ]; do case "$1" in -d) exec /system/bin/screencap -p -d "$2" $3;; -*) ;; *) O=$1;; esac; shift; done
ask shot
if [ -n "$O" ]; then cat $R > "$O"; else cat $R; fi
""",
        "am" to $$"""
case "$1" in start|start-activity) V=$1; shift;; *) exec /system/bin/am "$@";; esac
set -A Q --; skip=
for a; do
  if [ -n "$skip" ]; then skip=; continue; fi
  case "$a" in
    --display) exec /system/bin/am $V "$@";;
    -W|-S|-D|-N|--streaming|--track-allocation) ;;
    -R|-P|--start-profiler|--sampling|--user|--windowingMode|--activityType|--task) skip=1;;
    *) Q+=("$a");;
  esac
done
P=$(cmd package resolve-activity --brief "${Q[@]}" 2>/dev/null | tail -1); P=${P%%/*}
ask front "$P"
if [ -n "$P" ] && grep -qxF "$P" $R; then
  echo "Not opened: the owner is using $P on their own screen now, and an app can be on one screen only. Wait and try again, or ask the owner." >&2; exit 1
fi
need
exec /system/bin/am $V --display $N "$@"
""",
        "monkey" to $$"""
P=; while [ $# -gt 0 ]; do [ "$1" = -p ] && P=$2; shift; done
[ -n "$P" ] || { echo "monkey: give a package: monkey -p PACKAGE 1" >&2; exit 1; }
C=$(cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "$P" 2>/dev/null | tail -1)
case "$C" in
  */*) exec $$BIN/am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$C";;
  *) echo "monkey: no app to open in $P" >&2; exit 1;;
esac
""",
        "uiautomator" to $$"""
[ "$1" = dump ] || exec /system/bin/uiautomator "$@"
O=/sdcard/window_dump.xml; shift; for a; do case "$a" in -*) ;; *) O=$a;; esac; done
ask dump
case "$O" in
  /dev/tty|/dev/stdout|/proc/self/fd/1) cat $R; echo;;
  *) cat $R > "$O" && echo "UI hierchary dumped to: $O";;
esac
""",
        "wm" to $$"""
case "$1" in
  size|density) for a; do [ "$a" = -d ] && exec /system/bin/wm "$@"; done
    [ $# -gt 1 ] && { echo "The hidden screen keeps its $1." >&2; exit 1; }
    need; if [ "$1" = size ]; then echo "Physical size: ${SW}x$SH"; else echo "Physical density: $SD"; fi;;
  *) exec /system/bin/wm "$@";;
esac
""",
        "screenrecord" to """
echo "screenrecord cannot record the hidden screen. Take screenshots instead (screencap -p)." >&2; exit 1
""",
    )

    /** For `adb -s owner-screen`: an app the agent has open must come to the owner, not stay hidden. */
    private val OWNER_SCRIPTS = mapOf(
        "am" to $$"""
case "$1" in start|start-activity) V=$1; shift;; *) exec /system/bin/am "$@";; esac
for a; do [ "$a" = --display ] && exec /system/bin/am $V "$@"; done
exec /system/bin/am $V --display 0 "$@"
""",
        "input" to $$"""
case "$1" in touchnavigation|touchscreen|joystick|stylus|touchpad|gamepad|dpad|mouse|keyboard|trackball|rotaryencoder) S=$1; shift;; esac
if [ "$1" = -d ] || [ -z "$1" ]; then exec /system/bin/input $S "$@"; fi
exec /system/bin/input $S -d 0 "$@"
""",
    )
}
