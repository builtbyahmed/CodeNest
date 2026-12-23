package com.codenest.ide

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import com.codenest.ide.phone.AgentBubble
import com.codenest.ide.phone.PhoneControl
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class MainActivity : Activity() {

    companion object {
        /** In the update notification's intents: "show", "get" or "skip". */
        const val EXTRA_UPDATE = "codenest.update"
        private const val SESSION_COOKIE = "code-server-session"
        private const val REQ_PICK_FOLDER = 21
        private const val REQ_NOTIF_PAIRING = 22
        private const val EXTERNAL_STORAGE_DOCS = "com.android.externalstorage.documents"
        private const val DOWNLOADS_DOCS = "com.android.providers.downloads.documents"
    }

    private val tag = "CodeNest/Main"
    private lateinit var webView: WebView
    private lateinit var overlay: LinearLayout
    private lateinit var status: TextView
    private lateinit var nest: NestView
    private lateinit var percent: TextView
    private val ui = Handler(Looper.getMainLooper())

    @Volatile private var ready = false
    @Volatile private var poolThread: Thread? = null
    // Phone-control setup waiting for notifications to be allowed.
    private var phonePairingPending = false
    private var notifAskedForPairing = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webview)
        overlay = findViewById(R.id.overlay)
        status = findViewById(R.id.status)
        nest = findViewById(R.id.nest)
        percent = findViewById(R.id.percent)
        keepClearOfSystemBars()

        maybeAskNotifications()
        storageAccessSeen = SharedStorage.hasAccess(this)
        // One system screen at a time: the battery prompt waits for the next start.
        if (!maybeAskStorage()) maybeAskBatteryExemption()
        configureWebView()

        // Fire up the always-on backend, then wait for it to answer on loopback.
        ServerService.start(this)
        startReadinessPolling()
        AppUpdate.cleanUp(this)
        updateIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        updateIntent(intent)
    }

    // ---- Updates (see AppUpdate) ------------------------------------------------

    /** The update notification, or one of its buttons, was tapped. */
    private fun updateIntent(intent: Intent?) {
        val action = intent?.getStringExtra(EXTRA_UPDATE) ?: return
        intent.removeExtra(EXTRA_UPDATE) // not again when the screen is rebuilt
        Log.i(tag, "👆 [updateIntent]: $action")
        getSystemService(android.app.NotificationManager::class.java)?.cancel(AppUpdate.NOTIF_ID)
        if (action != "show") { AppUpdate.command(this, action); return }
        val (version, text) = AppUpdate.available(this) ?: return
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_title, version))
            .setMessage(text)
            .setPositiveButton(R.string.update_get) { _, _ -> AppUpdate.command(this, "get") }
            .setNegativeButton(R.string.update_later, null)
            .setNeutralButton(R.string.update_skip) { _, _ -> AppUpdate.command(this, "skip") }
            .show()
    }

    override fun onStart() {
        super.onStart()
        ServerState.visible = true
        // Newer agents are waiting for a reload: now, unless one of them is in the middle of something.
        if (ready && ServerState.agentsUpdated) Thread({
            if (!LinuxEnvironment.agentsIdle(this, 15)) return@Thread
            ui.post {
                Log.i(tag, "🚀 [onStart]: reloading the editor for the updated agents")
                ServerState.agentsUpdated = false
                webView.reload()
            }
        }, "codenest-agents-idle").start()
    }

    override fun onStop() {
        super.onStop()
        ServerState.visible = false
    }

    /** "Appear on top" is needed for the 👀 bubble: asked when phone control is on, as chat apps do for theirs. */
    private fun maybeAskBubble() {
        if (PhoneControl.state != PhoneControl.State.READY || AgentBubble.allowed(this)) return
        val prefs = getSharedPreferences("codenest", MODE_PRIVATE)
        if (prefs.getBoolean("bubble_asked", false)) return
        prefs.edit().putBoolean("bubble_asked", true).apply()
        Log.i(tag, "👆 [maybeAskBubble]: explaining the bubble")
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.bubble_title)
            .setMessage(R.string.bubble_message)
            .setPositiveButton(R.string.bubble_allow) { _, _ -> openBubbleSettings() }
            .setNegativeButton(R.string.storage_later, null)
            .show()
    }

    private fun openBubbleSettings() {
        Log.i(tag, "🚀 [openBubbleSettings]: Android's \"Appear on top\" page")
        runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
            .onFailure { Log.e(tag, "🛑 [openBubbleSettings]: failed", it) }
    }

    /**
     * Android 15+ draws apps under the status and navigation bars (edge to
     * edge), which hid the editor's top bar and its status bar (CodeNest
     * button). Pad the content by the bars, and by the keyboard when it is up
     * (adjustResize no longer does that).
     */
    private fun keepClearOfSystemBars() {
        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            Log.d(tag, "📦 [insets]: padding ${v.paddingTop}/${v.paddingBottom}")
            insets
        }
        root.requestApplyInsets()
    }

    private fun configureWebView() {
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            allowContentAccess = true
            allowFileAccess = true
            setSupportZoom(false)
            builtInZoomControls = false
            textZoom = 100
        }
        // Remote WebView inspection only in debug builds: in a release it would let
        // anyone with USB access read the session (and the page's secret).
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(debuggable)
        Log.i(tag, "⚙️ [configureWebView]: remote debugging=$debuggable")
        webView.setBackgroundColor(0xFF1E1E2E.toInt())

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                // The editor (loopback) stays inside the app; everything else -
                // e.g. the Claude sign-in page - opens in the phone's browser,
                // where the user's accounts and password manager work.
                return openExternallyIfNeeded(req.url)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                // The editor reloads itself to open another folder: cover the
                // blank page with the loading screen until it is drawn again.
                if (ready && url != null && url.startsWith(ServerState.URL) && overlay.visibility != View.VISIBLE) {
                    Log.i(tag, "📦 [onPageStarted]: editor reloading, showing the loading screen")
                    overlay.animate().cancel()
                    overlay.alpha = 1f
                    status.text = getString(R.string.status_opening)
                    showOverlay()
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!ready || url == null || !url.startsWith(ServerState.URL)) return
                if (Uri.parse(url).path?.startsWith("/login") == true) {
                    // Session cookie missing/expired: fill in the app's private
                    // secret ourselves (only this WebView ever has it). Cap the
                    // attempts so a bad secret shows the page instead of looping.
                    if (autoLoginAttempts < 2) {
                        autoLoginAttempts++
                        Log.i(tag, "🔐 [autoLogin]: login page shown, filling secret (attempt $autoLoginAttempts)")
                        view.evaluateJavascript(loginScript()) { r -> Log.i(tag, "🔐 [autoLogin]: script -> $r") }
                        return
                    }
                    Log.e(tag, "🛑 [autoLogin]: still on the login page after $autoLoginAttempts attempts")
                } else {
                    autoLoginAttempts = 0
                }
                // Phone behaviour of the editor page: keyboard only on a tap into the text.
                for ((name, script) in pageScripts) {
                    view.evaluateJavascript(script) { r -> Log.i(tag, "📱 [pageScript]: $name -> $r") }
                }
                reveal()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                // The system reclaimed the WebView renderer (e.g. long screen-off).
                // Reload the editor instead of letting the app crash.
                Log.w(tag, "🛑 [renderGone]: reloading editor")
                if (ready) view.loadUrl(ServerState.URL)
                return true
            }
        }
        webView.settings.setSupportMultipleWindows(true)
        webView.settings.javaScriptCanOpenWindowsAutomatically = true
        webView.webChromeClient = object : WebChromeClient() {
            // window.open(...) from the editor (how VS Code opens external links):
            // catch the target URL with a throwaway WebView and route it out.
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
                Log.i(tag, "👆 [onCreateWindow]: editor asked to open a new window")
                val catcher = WebView(this@MainActivity)
                catcher.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                        if (!openExternallyIfNeeded(req.url)) view.loadUrl(req.url.toString())
                        v.destroy()
                        return true
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = catcher
                resultMsg.sendToTarget()
                return true
            }

            override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                Log.d("CodeNest/WebView", "${cm.messageLevel()} ${cm.message()} @${cm.lineNumber()}")
                return true
            }
        }
    }

    /** The start screen from its beginning (its nest weaves itself again). */
    private fun showOverlay() {
        percent.visibility = View.INVISIBLE
        nest.restart()
        overlay.visibility = View.VISIBLE
        nest.invalidate()
    }

    /** The start screen's text and nest; with the real percentage on the first start. */
    private fun showStartProgress() {
        val pct = ServerState.installProgress
        if (ServerState.phase == ServerState.Phase.INSTALLING && pct in 0..100) {
            status.text = getString(R.string.status_preparing)
            percent.text = getString(R.string.start_percent, pct)
            percent.visibility = View.VISIBLE
            nest.setProgress(pct / 100f)
        } else {
            status.text = ServerState.message.ifEmpty { getString(R.string.status_waiting) }
            percent.visibility = View.INVISIBLE
            nest.setProgress(1f)
        }
    }

    private fun startReadinessPolling() {
        if (poolThread != null) return
        poolThread = Thread({
            while (!ready) {
                val up = probe()
                ui.post { showStartProgress() }
                if (up) {
                    ensureSession()
                    ready = true
                    ui.post {
                        // The editor's own files changed on disk (see
                        // LinuxEnvironment.ensureDirectPortsPatch): drop cached copies once.
                        val stale = LinuxEnvironment.webviewCacheStale(this)
                        if (stale.exists()) {
                            Log.i(tag, "📦 [ready]: editor files updated, clearing WebView cache")
                            webView.clearCache(true)
                            stale.delete()
                        }
                        Log.i(tag, "✅ [ready]: loading editor")
                        webView.loadUrl(ServerState.URL)
                    }
                    break
                }
                Thread.sleep(500)
            }
        }, "codenest-readiness").also { it.start() }
    }

    /** Returns true as soon as code-server answers anything on the port. */
    private fun probe(): Boolean = try {
        val c = (URL(ServerState.URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 1200
            readTimeout = 1200
            instanceFollowRedirects = false
            requestMethod = "GET"
        }
        val code = c.responseCode
        c.disconnect()
        code > 0
    } catch (_: Exception) {
        false
    }

    /** Opens non-loopback URLs in the system browser. Returns true if it did. */
    private fun openExternallyIfNeeded(uri: Uri): Boolean {
        if (uri.scheme == "codenest") {
            handleAppCommand(uri)
            return true
        }
        val local = uri.host == "127.0.0.1" || uri.host == "localhost"
        if (local || uri.scheme == "about" || uri.scheme == "data" || uri.scheme == "blob") return false
        Log.i(tag, "🚀 [openExternal]: ${uri.scheme}://${uri.host} -> system browser")
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            Log.e(tag, "🛑 [openExternal]: no app can open $uri", e)
            true // never navigate the editor away to a foreign page
        }
    }

    // ---- Commands from the CodeNest extension (codenest://...) -------------------

    /**
     * The CodeNest extension runs inside Linux and cannot start Android screens
     * itself; it opens codenest://<command> links, which end up here.
     */
    private fun handleAppCommand(uri: Uri) {
        Log.i(tag, "👆 [appCommand]: ${uri.host}")
        when (uri.host) {
            "pick-folder" -> pickFolder()
            "update" -> AppUpdate.command(this, uri.pathSegments.firstOrNull() ?: "check")
            "adb" -> phoneCommand(uri.pathSegments.firstOrNull() ?: "on")
            else -> Log.w(tag, "⚠️ [appCommand]: unknown command ${uri.host}")
        }
    }

    // ---- Phone control (ADB), switched from the CodeNest panel ------------------

    /** codenest://adb/on (also Retry), off, forget, manual, watch, bubble, and the settings (mode-..., idle-...). */
    private fun phoneCommand(action: String) {
        Log.i(tag, "👆 [phoneCommand]: $action")
        if (action.startsWith("mode-") || action.startsWith("idle-")) { PhoneControl.setOption(this, action); return }
        if (action == "bubble") { openBubbleSettings(); return }
        if (action == "forget") {
            PhoneControl.forget(this)
            android.widget.Toast.makeText(this, R.string.phone_toast_forgot, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (action == "off") {
            PhoneControl.setEnabled(this, false) { ok ->
                if (ok) runOnUiThread { android.widget.Toast.makeText(applicationContext, R.string.phone_toast_off, android.widget.Toast.LENGTH_SHORT).show() }
            }
            return
        }
        if (action == "manual" || action == "watch") {
            val page = if (action == "watch") com.codenest.ide.phone.WatchActivity::class.java else com.codenest.ide.phone.ManualAdbActivity::class.java
            runCatching { startActivity(Intent(this, page)) }
                .onFailure { Log.e(tag, "🛑 [phoneCommand]: cannot open the $action page", it) }
            return
        }
        when (PhoneControl.need(this)) {
            PhoneControl.Need.UNSUPPORTED -> android.app.AlertDialog.Builder(this)
                .setTitle(R.string.phone_dlg_title)
                .setMessage(R.string.phone_dlg_unsupported)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            PhoneControl.Need.DEV_OPTIONS -> {
                PhoneControl.setEnabled(this, true) // the panel shows the same steps
                android.app.AlertDialog.Builder(this)
                    .setTitle(R.string.phone_dlg_title)
                    .setMessage(getString(R.string.phone_dlg_dev_msg, getString(PhoneControl.devOptionsPath())))
                    .setPositiveButton(R.string.phone_dlg_open_about) { _, _ ->
                        runCatching { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
                            .onFailure { Log.e(tag, "🛑 [phoneCommand]: cannot open About phone", it) }
                    }
                    .setNegativeButton(R.string.phone_dlg_cancel, null)
                    .show()
            }
            PhoneControl.Need.PAIRING -> android.app.AlertDialog.Builder(this)
                .setTitle(R.string.phone_dlg_title)
                .setMessage(R.string.phone_dlg_pair_msg)
                .setPositiveButton(R.string.phone_dlg_start) { _, _ ->
                    PhoneControl.allowUsbDebugging(this) // the dialog says so
                    startPhonePairing()
                }
                .setNegativeButton(R.string.phone_dlg_cancel, null)
                .show()
            PhoneControl.Need.USB_DEBUGGING -> android.app.AlertDialog.Builder(this)
                .setTitle(R.string.phone_dlg_title)
                .setMessage(R.string.phone_dlg_usb_msg)
                .setPositiveButton(R.string.phone_dlg_usb_ok) { _, _ ->
                    Log.i(tag, "👆 [phoneCommand]: USB debugging agreed")
                    PhoneControl.allowUsbDebugging(this)
                    PhoneControl.setEnabled(this, true)
                }
                .setNegativeButton(R.string.phone_dlg_cancel, null)
                .show()
            PhoneControl.Need.NOTHING -> {
                PhoneControl.setEnabled(this, true)
                android.widget.Toast.makeText(this, R.string.phone_toast_on, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** The pairing code is typed into a notification, so notifications must be allowed. */
    private fun notificationsAllowed(): Boolean {
        val granted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") == android.content.pm.PackageManager.PERMISSION_GRANTED
        return granted && getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled() != false
    }

    private fun startPhonePairing() {
        Log.i(tag, "⚙️ [startPhonePairing]: notifications allowed=${notificationsAllowed()}")
        if (!notificationsAllowed()) {
            phonePairingPending = true
            val perm = "android.permission.POST_NOTIFICATIONS"
            if (Build.VERSION.SDK_INT >= 33 && !notifAskedForPairing && shouldShowRequestPermissionRationale(perm)) {
                // Android can still show its own Allow/Don't allow question.
                notifAskedForPairing = true
                requestPermissions(arrayOf(perm), REQ_NOTIF_PAIRING)
                return
            }
            // Refused before ("don't ask again"): only the settings screen can turn them on.
            android.app.AlertDialog.Builder(this)
                .setTitle(R.string.phone_dlg_title)
                .setMessage(R.string.phone_notif_needed)
                .setPositiveButton(R.string.phone_open_notif_settings) { _, _ ->
                    Log.i(tag, "👆 [startPhonePairing]: opening CodeNest's notification settings")
                    runCatching {
                        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                    }.onFailure { Log.e(tag, "🛑 [startPhonePairing]: cannot open notification settings", it) }
                }
                .setNegativeButton(R.string.phone_dlg_cancel) { _, _ -> phonePairingPending = false }
                .show()
            return
        }
        phonePairingPending = false
        PhoneControl.startPairing(this)
        // Developer options, scrolled to Wireless debugging where the phone supports it.
        val dev = PhoneControl.settingsIntent(this)
        runCatching { startActivity(dev) }.onFailure { Log.e(tag, "🛑 [startPhonePairing]: cannot open Developer options", it) }
    }

    /** Opens Android's own folder picker (the Files screen), starting in CodeNest. */
    private fun pickFolder() {
        Log.i(tag, "⚙️ [pickFolder]: opening the system folder picker")
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            intent.putExtra(
                DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_DOCS, "primary:CodeNest")
            )
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_FOLDER)
        } catch (e: Exception) {
            Log.e(tag, "🛑 [pickFolder]: no folder picker on this phone", e)
            explain(getString(R.string.pick_none))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_FOLDER) return
        val tree = data?.data
        if (resultCode != RESULT_OK || tree == null) {
            Log.i(tag, "👆 [pickFolder]: cancelled")
            return
        }
        val path = guestPathOf(tree)
        Log.i(tag, "📦 [pickFolder]: ${tree.authority} -> $path")
        if (path == null) {
            explain(getString(R.string.pick_unsupported))
            return
        }
        openFolderInEditor(path)
    }

    /**
     * The Linux path of a folder picked in Android's picker: phone storage
     * (/storage/emulated/0 = /sdcard) or the "CodeNest" location (projects
     * kept in root). SD cards and cloud drives are not connected to Linux.
     */
    private fun guestPathOf(tree: Uri): String? {
        val id = try {
            DocumentsContract.getTreeDocumentId(tree)
        } catch (e: Exception) {
            Log.e(tag, "🛑 [guestPathOf]: not a folder link: $tree", e)
            return null
        }
        fun under(base: String, rel: String) = if (rel.isEmpty() || rel == ".") base else "$base/${rel.trim('/')}"
        return when (tree.authority) {
            EXTERNAL_STORAGE_DOCS -> {
                val volume = id.substringBefore(':')
                if (volume == "primary") under(SharedStorage.GUEST_SDCARD, id.substringAfter(':', "")) else null
            }
            DOWNLOADS_DOCS -> {
                val phone = SharedStorage.phoneStorage().absolutePath
                val raw = id.removePrefix("raw:")
                when {
                    id == "downloads" -> "${SharedStorage.GUEST_SDCARD}/Download"
                    id.startsWith("raw:") && (raw == phone || raw.startsWith("$phone/")) ->
                        SharedStorage.GUEST_SDCARD + raw.removePrefix(phone)
                    else -> null
                }
            }
            "$packageName.documents" -> {
                // <group>/<project>/... in root = /sdcard/CodeNest/<group folder>/<project>/...
                val parts = id.trim('/').split('/').filter { it.isNotEmpty() && it != "." }
                when {
                    parts.isEmpty() -> SharedStorage.GUEST_ROOT
                    parts[0] !in SharedStorage.GROUPS -> null
                    else -> under("${SharedStorage.GUEST_ROOT}/${SharedStorage.groupFolder(parts[0])}", parts.drop(1).joinToString("/"))
                }
            }
            else -> null
        }
    }

    /** Reopens the editor on @path (code-server's ?folder= address). */
    private fun openFolderInEditor(path: String) {
        if (!ready) {
            Log.w(tag, "⚠️ [openFolderInEditor]: editor not ready, ignoring $path")
            return
        }
        Log.i(tag, "🚀 [openFolderInEditor]: $path")
        webView.loadUrl(ServerState.URL + "?folder=" + URLEncoder.encode(path, "UTF-8"))
    }

    private fun explain(message: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.pick_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ---- Login to the password-protected server ---------------------------------

    @Volatile private var autoLoginAttempts = 0

    private fun hasSessionCookie(): Boolean =
        CookieManager.getInstance().getCookie(ServerState.URL)?.contains("$SESSION_COOKIE=") == true

    /**
     * Logs in natively before the editor is shown, so the login page never
     * appears: POST the secret, hand the session cookie to the WebView. Skipped
     * when a cookie is already stored (the usual case, zero delay). If anything
     * fails, the WebView's login-page autofill in onPageFinished takes over.
     */
    private fun ensureSession() {
        if (hasSessionCookie()) {
            Log.i(tag, "🔐 [ensureSession]: session cookie present")
            return
        }
        Log.i(tag, "🚀 [ensureSession]: logging in to the local server")
        try {
            val body = "password=" + URLEncoder.encode(ServerSecret.get(this), "UTF-8")
            val c = (URL(ServerState.URL + "login").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 8000
                instanceFollowRedirects = false
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val cookies = c.headerFields.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value }
            c.disconnect()
            val cm = CookieManager.getInstance()
            cookies.forEach { cm.setCookie(ServerState.URL, it) }
            cm.flush()
            if (hasSessionCookie()) Log.i(tag, "✅ [ensureSession]: logged in (HTTP $code)")
            else Log.w(tag, "⚠️ [ensureSession]: no session cookie (HTTP $code); page autofill will retry")
        } catch (e: Exception) {
            Log.e(tag, "🛑 [ensureSession]: native login failed; page autofill will retry", e)
        }
    }

    /** Fills code-server's login form with the secret and submits it. */
    private fun loginScript(): String {
        val secret = JSONObject.quote(ServerSecret.get(this))
        return """
            (function () {
              var i = document.querySelector('input[name="password"]');
              var f = i && i.form;
              if (!i || !f) return 'no-form';
              i.value = $secret;
              f.submit();
              return 'submitted';
            })();
        """.trimIndent()
    }

    /**
     * Scripts run in the editor page after each load (assets/codenest):
     * keyboard.js opens the phone keyboard on a tap into the text only;
     * panes.js keeps at most two panes side by side on a phone screen;
     * messages.js makes messages and pop-up pages fit that screen.
     */
    private val pageScripts: List<Pair<String, String>> by lazy {
        listOf("keyboard.js", "panes.js", "messages.js").map { name ->
            name to try {
                assets.open("codenest/$name").bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                Log.e(tag, "🛑 [pageScript]: could not read $name", e)
                "'$name missing'"
            }
        }
    }

    @Volatile private var revealToken = 0

    /**
     * Hides the loading screen once the editor is actually drawn (its status
     * bar exists), not when the bare HTML has loaded, so that no blank page
     * flashes in between. Gives up waiting after ~12 s.
     */
    private fun reveal() {
        if (overlay.visibility == View.GONE) return
        ServerState.phase = ServerState.Phase.READY
        webView.visibility = View.VISIBLE
        val token = ++revealToken
        val started = System.currentTimeMillis()
        fun check() {
            if (token != revealToken) return
            webView.evaluateJavascript("!!document.querySelector('.monaco-workbench .part.statusbar')") { drawn ->
                if (token != revealToken) return@evaluateJavascript
                val waited = System.currentTimeMillis() - started
                if (drawn == "true" || waited > 12_000) {
                    Log.i(tag, "✅ [reveal]: editor drawn=$drawn after ${waited} ms")
                    // A short pause lets the panels settle before the fade.
                    ui.postDelayed({
                        if (token != revealToken) return@postDelayed
                        webView.requestFocus() // the editor asks its "trust this folder?" question only when focused
                        overlay.animate().alpha(0f).setDuration(220).withEndAction {
                            overlay.visibility = View.GONE
                            overlay.alpha = 1f
                        }.start()
                    }, 350)
                } else {
                    ui.postDelayed({ check() }, 150)
                }
            }
        }
        check()
    }

    override fun onResume() {
        super.onResume()
        AgentBubble.refresh(this)
        PhoneControl.refreshState(this) // the panel shows whether the bubble is allowed
        maybeAskBubble()
        // Back from the notification settings with notifications on: go on with phone-control setup.
        if (phonePairingPending && notificationsAllowed()) {
            Log.i(tag, "📦 [onResume]: notifications now allowed, continuing phone-control setup")
            startPhonePairing()
        }
        // Back from the "All files access" screen with access granted: restart the
        // editor so the CodeNest folder (phone storage) is connected right away.
        val access = SharedStorage.hasAccess(this)
        if (access != storageAccessSeen) {
            Log.i(tag, "📦 [onResume]: storage access changed $storageAccessSeen -> $access")
            storageAccessSeen = access
            reconnectEditor("storage access changed to $access")
            return
        }
        // If the backend is up but the view is blank/stale, reconnect silently.
        if (ready && (webView.url == null || webView.url == "about:blank")) {
            webView.loadUrl(ServerState.URL)
        }
    }

    // ---- The CodeNest folder in phone storage (see SharedStorage) ----------------

    @Volatile private var storageAccessSeen = false

    /**
     * Explains, then opens Android's "All files access" screen (Android 11+) or
     * asks for storage permission (Android 10). Asked on the first two starts
     * only; without it the app keeps everything in its private storage.
     * Returns true if a prompt was shown.
     */
    private fun maybeAskStorage(): Boolean {
        if (SharedStorage.hasAccess(this)) return false
        val prefs = getSharedPreferences("codenest", MODE_PRIVATE)
        val asked = prefs.getInt("storage_asked", 0)
        if (asked >= 2) return false
        prefs.edit().putInt("storage_asked", asked + 1).apply()
        Log.i(tag, "👆 [maybeAskStorage]: explaining storage access (ask #${asked + 1})")
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.storage_title)
            .setMessage(R.string.storage_message)
            .setCancelable(false)
            .setPositiveButton(R.string.storage_allow) { _, _ ->
                Log.i(tag, "👆 [maybeAskStorage]: user chose allow")
                requestStorageAccess()
            }
            .setNegativeButton(R.string.storage_later) { _, _ ->
                Log.i(tag, "👆 [maybeAskStorage]: user chose later")
            }
            .show()
        return true
    }

    private fun requestStorageAccess() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                )
            } else {
                requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 8)
            }
        } catch (e: Exception) {
            Log.e(tag, "🛑 [requestStorageAccess]: per-app screen unavailable, opening the general one", e)
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 8) onResume() // Android 10: same handling as returning from settings
        // Granted: the setup continues; refused: startPhonePairing explains the settings way.
        if (requestCode == REQ_NOTIF_PAIRING) startPhonePairing()
    }

    override fun onDestroy() {
        Log.i(tag, "🛑 [onDestroy]: activity closed")
        // A newer activity may already have registered its own listener.
        super.onDestroy()
    }

    /** Restarts the backend and shows the loading screen until it answers again. */
    private fun reconnectEditor(reason: String, statusRes: Int = R.string.status_restarting) {
        Log.i(tag, "🚀 [reconnectEditor]: $reason")
        ready = false
        poolThread = null
        revealToken++ // a pending fade-out must not hide the restart screen
        overlay.animate().cancel()
        overlay.alpha = 1f
        showOverlay()
        status.text = getString(statusRes)
        if (!ServerService.restartEditor(reason)) Log.w(tag, "⚠️ [reconnectEditor]: backend not running yet")
        // Give the old server a moment to exit so the probe sees the new one.
        ui.postDelayed({ startReadinessPolling() }, 3000)
    }

    /**
     * Back leaves the app running in the background, like Home. It used to
     * close the app (and walk back through previously opened folders, each
     * one a full editor reload).
     */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        Log.i(tag, "👆 [onBackPressed]: moving the app to the background")
        moveTaskToBack(true)
    }

    private fun maybeAskNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            val perm = "android.permission.POST_NOTIFICATIONS"
            if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(perm), 7)
            }
        }
    }

    /** Ask once to be exempt from battery optimization so the backend is never killed. */
    @SuppressLint("BatteryLife")
    private fun maybeAskBatteryExemption() {
        val prefs = getSharedPreferences("codenest", MODE_PRIVATE)
        if (prefs.getBoolean("battery_asked", false)) return
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                Log.w(tag, "battery exemption prompt failed: $e")
            }
        }
        prefs.edit().putBoolean("battery_asked", true).apply()
    }
}
