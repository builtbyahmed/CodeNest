package com.codenest.ide

import android.content.Context
import android.system.Os
import android.util.Log
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * Owns the embedded Debian userland: where it lives, how it is unpacked from the
 * APK on first run, and how code-server is launched inside it through proot.
 *
 * proot itself must live in the app's nativeLibraryDir (the only app-owned
 * location Android allows to be executed). The guest binaries live under
 * [rootfsDir] in app-private storage; proot loads them with its own loader, so
 * the "no exec from data dir" restriction does not apply to them.
 */
object LinuxEnvironment {

    private const val TAG = "CodeNest/Env"
    private const val INSTALL_VERSION = 5
    private const val ASSET_ROOTFS = "rootfs.img" // gzip bytes; neutral name so AAPT leaves it raw

    fun rootfsDir(ctx: Context) = File(ctx.filesDir, "linux")
    private fun installMarker(ctx: Context) = File(ctx.filesDir, "rootfs.installed.v$INSTALL_VERSION")
    private fun prootTmp(ctx: Context) = File(ctx.filesDir, "proot-tmp")
    private fun nativeDir(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir)

    // Persistent user workspace, kept OUTSIDE the rootfs tree so it survives a
    // future rootfs re-extraction (version bump) and app updates. Bound into the
    // guest at /root/projects, which is where the editor opens.
    fun homeDir(ctx: Context) = File(ctx.filesDir, "home")
    private const val GUEST_WORKSPACE = "/root/projects"

    /**
     * The folder the editor opens: the CodeNest folder in the phone's storage
     * when the app may use it (see [SharedStorage]), otherwise the private one.
     */
    private fun workspace(ctx: Context): String =
        if (SharedStorage.hasAccess(ctx) && SharedStorage.phoneRoot().isDirectory) SharedStorage.GUEST_ROOT
        else GUEST_WORKSPACE

    /**
     * code-server reopens the last folder (coder.json "query.folder"), so it
     * would keep showing the old private /root/projects after the move to the
     * CodeNest folder. Point it at [target] only when it is still the old
     * default; any other folder the user opened is left alone.
     */
    private fun ensureLastOpenedFolder(ctx: Context, target: String) {
        if (target == GUEST_WORKSPACE) return
        val f = File(home(ctx), ".local/share/code-server/coder.json")
        if (!f.isFile) return
        runCatching {
            val json = JSONObject(f.readText())
            val query = json.optJSONObject("query") ?: return
            val current = query.optString("folder")
            if (current != GUEST_WORKSPACE && current != "$GUEST_WORKSPACE/") return
            query.put("folder", target)
            f.writeText(json.toString(2))
            Log.i(TAG, "📦 [ensureLastOpenedFolder]: $current -> $target")
        }.onFailure { Log.e(TAG, "🛑 [ensureLastOpenedFolder]: failed", it) }
    }

    // Persistent guest home (/root), also OUTSIDE the rootfs tree: Claude Code
    // login (~/.claude, ~/.claude.json), editor settings and extensions
    // (~/.local/share/code-server), shell history, git config... A rootfs update
    // (INSTALL_VERSION bump) wipes and re-extracts `linux/`, but never this.
    fun userHomeDir(ctx: Context) = File(ctx.filesDir, "userhome")
    private const val GUEST_HOME = "/root"

    fun isInstalled(ctx: Context): Boolean = installMarker(ctx).exists()

    /**
     * Makes sure the persistent guest home exists. Installs made before it
     * existed (rootfs v5 and older) kept /root inside `linux/`; move it out once,
     * with a same-filesystem rename, so nothing the user already has is lost.
     */
    fun ensureUserHome(ctx: Context) {
        val userHome = userHomeDir(ctx)
        val marker = File(userHome, HOME_MARKER)
        if (marker.isFile) return
        val legacy = File(rootfsDir(ctx), "root")
        val legacyHasData = legacy.list()?.any { it != "projects" } == true
        if (userHome.isDirectory && legacyHasData) {
            // A home created before the migration ran (0.2.0 pre-release bug:
            // settings were written first). The user's real data is still in the
            // legacy /root, so set the premature home aside and migrate properly.
            val aside = File(ctx.filesDir, "userhome.unmigrated-${System.currentTimeMillis()}")
            Log.w(TAG, "⚠️ [ensureUserHome]: unmarked home + legacy data found; moving premature home to ${aside.name}")
            if (!userHome.renameTo(aside)) Log.e(TAG, "🛑 [ensureUserHome]: could not move premature home aside")
        }
        if (!userHome.isDirectory && legacy.isDirectory && legacyHasData) {
            Log.i(TAG, "⚙️ [ensureUserHome]: migrating legacy ${legacy.path} -> ${userHome.path}")
            if (legacy.renameTo(userHome)) {
                legacy.mkdirs() // keep the mount point inside the rootfs
                Log.i(TAG, "✅ [ensureUserHome]: legacy /root migrated")
            } else {
                Log.e(TAG, "🛑 [ensureUserHome]: rename failed; starting from the rootfs defaults")
            }
        }
        if (userHome.mkdirs()) Log.i(TAG, "📦 [ensureUserHome]: created ${userHome.path}")
        if (!legacy.isDirectory) legacy.mkdirs()
        seedUserHome(ctx)
        marker.writeText("migrated/created ${System.currentTimeMillis()}\n")
        Log.i(TAG, "✅ [ensureUserHome]: persistent home ready")
    }

    // Written once the persistent home is final; its absence means "not migrated yet".
    private const val HOME_MARKER = ".codenest-home"

    /** The persistent home, migrated first. Every writer into /root must go through this. */
    private fun home(ctx: Context): File {
        ensureUserHome(ctx)
        return userHomeDir(ctx)
    }

    /**
     * Copies default dotfiles from the rootfs /root into the persistent home,
     * never overwriting anything that already exists there (the user's version
     * always wins). Runs after every extraction so new defaults still arrive.
     */
    private fun seedUserHome(ctx: Context) {
        val src = File(rootfsDir(ctx), "root").toPath()
        val dst = userHomeDir(ctx).toPath()
        if (!Files.isDirectory(src)) return
        Log.i(TAG, "⚙️ [seedUserHome]: merging rootfs defaults into the persistent home")
        var copied = 0
        Files.walk(src).use { paths ->
            paths.forEach { p ->
                val rel = src.relativize(p)
                if (rel.toString().isEmpty() || rel.startsWith("projects")) return@forEach
                val target = dst.resolve(rel.toString())
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return@forEach
                runCatching {
                    when {
                        Files.isSymbolicLink(p) -> Files.createSymbolicLink(target, Files.readSymbolicLink(p))
                        Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) -> Files.createDirectories(target)
                        else -> Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
                    }
                    copied++
                }.onFailure { Log.w(TAG, "seed $rel: $it") }
            }
        }
        Log.i(TAG, "✅ [seedUserHome]: $copied new default entries")
    }

    /** Unpack the rootfs from assets. Reports coarse progress as a 0..100 int. */
    fun install(ctx: Context, onProgress: (Int) -> Unit) {
        val root = rootfsDir(ctx)
        // Rescue the user's /root out of the old rootfs BEFORE wiping it.
        ensureUserHome(ctx)
        Log.i(TAG, "⚙️ [install]: wiping any partial rootfs and extracting fresh")
        if (root.exists()) root.deleteRecursively()
        root.mkdirs()
        prootTmp(ctx).mkdirs()

        // Approximate progress against the (uncompressed) size we know is ~900MB.
        val approxTotalBytes = 900L * 1024 * 1024
        var written = 0L
        var lastPct = -1
        var count = 0

        ctx.assets.open(ASSET_ROOTFS).use { raw ->
            TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(raw, 1 shl 16))).use { tar ->
                var entry: TarArchiveEntry? = tar.nextEntry
                while (entry != null) {
                    val target = safeChild(root, entry.name)
                    when {
                        entry.isDirectory -> target.mkdirs()
                        entry.isSymbolicLink -> {
                            target.parentFile?.mkdirs()
                            if (target.exists() || isDanglingLink(target)) target.delete()
                            runCatching { Os.symlink(entry.linkName, target.absolutePath) }
                                .onFailure { Log.w(TAG, "symlink ${entry.name} -> ${entry.linkName}: $it") }
                        }
                        entry.isLink -> { // hard link
                            target.parentFile?.mkdirs()
                            if (target.exists()) target.delete()
                            val src = safeChild(root, entry.linkName)
                            val linked = runCatching { Os.link(src.absolutePath, target.absolutePath); true }
                                .getOrDefault(false)
                            if (!linked) runCatching { src.copyTo(target, overwrite = true) }
                            // Preserve the recorded mode (e.g. 0755) even on the copy fallback,
                            // so executables like the Claude Code binary stay runnable.
                            runCatching { Os.chmod(target.absolutePath, entry.mode and 0xFFF) }
                        }
                        entry.isFile -> {
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { out ->
                                written += tar.copyTo(out, 1 shl 16)
                            }
                            runCatching { Os.chmod(target.absolutePath, entry.mode and 0xFFF) }
                        }
                        else -> { /* char/block/fifo: skipped; proot binds the real /dev */ }
                    }
                    count++
                    val pct = ((written.toDouble() / approxTotalBytes) * 100).toInt().coerceIn(0, 99)
                    if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                    entry = tar.nextEntry
                }
            }
        }
        // Mount points / persistent workspace + home (new defaults merged in,
        // the user's own files untouched).
        File(root, "root/projects").mkdirs()
        homeDir(ctx).mkdirs()
        ensureUserHome(ctx)
        seedUserHome(ctx)
        // Node 22 + npm are in the rootfs (/opt/node, /usr/local/bin/{node,npm,npx}); the
        // agents are not: they are downloaded from their makers ([ServerService], AgentUpdater).

        onProgress(100)
        installMarker(ctx).writeText("ok $count entries")
        Log.i(TAG, "✅ [install]: extracted $count entries")
    }

    /**
     * How the editor turns "http://localhost:<port>" into a URL the WebView opens
     * (vscode.env.asExternalUri). code-server's default is its own /proxy/<port>/
     * path, which breaks web apps that load files from "/" — the Antigravity panel
     * requests /main.js and gets a 404 ("Couldn't load this view"). The WebView
     * runs on the same phone as the guest (proot shares the network), so the port
     * is reachable directly. This also lets Antigravity's Google sign-in return to
     * http://localhost:<port>/oauth-callback from Chrome.
     *
     * The editor itself (one line in workbench.js) runs `new URL(template)` before
     * the port is filled in, and ":{{port}}" is not a valid URL port, so that line
     * would stop the extension host from starting. [ensureDirectPortsPatch] rewrites
     * exactly that line; if it is not found the default proxy stays in use.
     */
    private const val PROXY_URI_TEMPLATE = "http://127.0.0.1:{{port}}/"
    private const val WORKBENCH_JS =
        "opt/code-server/lib/vscode/out/vs/code/browser/workbench/workbench.js"
    private const val PATCH_TAG = "/*codenest-direct-ports*/"
    private const val PATCH_OLD =
        "let p=new URL(this.productService.proxyEndpointTemplate,dt.location.href);" +
            "r={extensionHostEnv:{VSCODE_PROXY_URI:decodeURIComponent(p.toString())}}"
    private const val PATCH_NEW =
        "r={extensionHostEnv:{VSCODE_PROXY_URI:this.productService.proxyEndpointTemplate}}$PATCH_TAG"

    /**
     * Narrower minimum widths so that files and agents fit side by side on a phone
     * ("Both" in the status bar). The editor needs at least 220 pixels, the bottom
     * panel (terminal), in the same column, 300, and the right side bar (the
     * agents) 170; with the 48-pixel activity bar that is up to 518, far more than
     * a phone's 384 (CSS pixels), so the agents were pushed off the screen. These
     * become 140, 140 and 120 (308 in all). The minified names change between
     * code-server builds, so the lines are found by shape (original or already
     * patched value), and nothing is changed unless each is found exactly once.
     */
    private const val WIDTHS_TAG = "/*codenest-phone-widths-v5*/"
    private const val PHONE_SHARE = "(Math.min(innerWidth,innerHeight)<600?.96:.8)"
    private const val SHARE = """(?:\.8|\(Math\.min\(innerWidth,innerHeight\)<600\?\.96:\.8\))"""
    private const val ALL_TABS = """this\.partId==="workbench\.parts\.auxiliarybar"\?1e4:"""
    private val WIDTH_PATCHES = listOf(
        // editor: new Dimension(220, 70), the minimum size of an editor
        Regex("""(var [\w$]+=new [\w$]+\()(?:220|140),70\)""") to "140,70)",
        // right side bar (AuxiliaryBarPart)
        Regex("""(this\.commandService=[\w$]+;this\.minimumWidth=)(?:170|120);""") to "120;",
        // bottom panel (PanelPart)
        Regex("""(this\.commandService=[\w$]+;this\.minimumWidth=)(?:300|140);""") to "140;",
        // the text column of the Settings page: at least 500 px wide
        Regex("""(static\{this\.EDITOR_MIN_WIDTH=)(?:500|280)(?=\})""") to "280",
        // pop-up pages (Settings, Workspace Trust): 400 px wide at least, wider than a phone
        Regex("""(var [\w$]+=)(?:400|280)(?=,[\w$]+=300,[\w$]+=1400,[\w$]+=900,)""") to "280",
        // ...and 80% of the screen's width and height: nearly all of it on a phone
        // the agents area: every agent's name stays in its top row (panes.js makes them fit)
        Regex("""(this\.contentDimension\.width-[\w$]+-[\w$]+;[\w$]+=)(?:$ALL_TABS)?(?=Math\.max\([\w$]+\.MIN_COMPOSITE_BAR_WIDTH)""") to """this.partId==="workbench.parts.auxiliarybar"?1e4:""",
        Regex("""([\w$]+=[\w$]+\.width\*)$SHARE(?=,[\w$]+=[\w$]+\*$SHARE,[\w$]+=Math\.min\()""") to PHONE_SHARE,
        Regex("""([\w$]+=[\w$]+\.width\*$SHARE,[\w$]+=[\w$]+\*)$SHARE(?=,[\w$]+=Math\.min\()""") to PHONE_SHARE,
    )

    fun ensurePhoneWidthsPatch(ctx: Context): Boolean {
        val js = File(rootfsDir(ctx), WORKBENCH_JS)
        Log.i(TAG, "⚙️ [ensurePhoneWidthsPatch]: checking ${js.name}")
        return try {
            val text = js.readText(Charsets.UTF_8)
            if (text.contains(WIDTHS_TAG)) {
                Log.i(TAG, "✅ [ensurePhoneWidthsPatch]: already patched")
                return true
            }
            val counts = WIDTH_PATCHES.map { (re, _) -> re.findAll(text).count() }
            if (counts.any { it != 1 }) {
                Log.w(TAG, "⚠️ [ensurePhoneWidthsPatch]: lines found $counts (editor, side bar, panel, settings, pop-ups, agents), not patched")
                return false
            }
            var patched = text
            for ((re, value) in WIDTH_PATCHES) patched = patched.replace(re) { it.groupValues[1] + value }
            patched += "\n$WIDTHS_TAG\n"
            val tmp = File(js.parentFile, js.name + ".codenest-tmp")
            tmp.writeText(patched, Charsets.UTF_8)
            Files.move(tmp.toPath(), js.toPath(), StandardCopyOption.REPLACE_EXISTING)
            webviewCacheStale(ctx).writeText("patched")
            Log.i(TAG, "📦 [ensurePhoneWidthsPatch]: patched; WebView cache marked stale")
            true
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [ensurePhoneWidthsPatch]: failed", e)
            false
        }
    }

    /** Marker telling MainActivity to drop the WebView's copy of the old workbench.js. */
    fun webviewCacheStale(ctx: Context) = File(ctx.filesDir, "webview-cache.stale")

    /**
     * The app's own name instead of code-server's. code-server's `--app-name`
     * (passed at launch) covers the title bar and its own pages; the editor's
     * name (Welcome page, About, window title) is the product's name in
     * product.json, and the top-left menu's "Log out of code-server" is a fixed
     * string in workbench.js. Internal names (applicationName, data folders)
     * stay as they are, so settings and extensions keep their places.
     */
    const val APP_NAME = "CodeNest"
    private const val PRODUCT_JSON = "opt/code-server/lib/vscode/product.json"
    private const val BRANDING_TAG = "/*codenest-branding-v1*/"
    private val PRODUCT_NAMES = Regex("""("name(?:Short|Long)"\s*:\s*)"code-server"""")
    // localize(id, null, "code-server"): "Log out of {0}" and a warning message
    private val WORKBENCH_NAMES = Regex("""([\w$]+\(\d+,null,)"code-server"\)""")

    fun ensureBranding(ctx: Context) {
        Log.i(TAG, "⚙️ [ensureBranding]: checking product.json and workbench.js")
        try {
            val product = File(rootfsDir(ctx), PRODUCT_JSON)
            val json = product.readText(Charsets.UTF_8)
            val names = PRODUCT_NAMES.findAll(json).count()
            if (names > 0) {
                writeAtomically(product, json.replace(PRODUCT_NAMES) { it.groupValues[1] + "\"$APP_NAME\"" })
                Log.i(TAG, "📦 [ensureBranding]: product name set to $APP_NAME ($names fields)")
            } else {
                Log.i(TAG, "✅ [ensureBranding]: product name already set")
            }
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [ensureBranding]: product.json failed", e)
        }
        try {
            val js = File(rootfsDir(ctx), WORKBENCH_JS)
            val text = js.readText(Charsets.UTF_8)
            if (text.contains(BRANDING_TAG)) {
                Log.i(TAG, "✅ [ensureBranding]: workbench.js already patched")
                return
            }
            val found = WORKBENCH_NAMES.findAll(text).count()
            if (found !in 1..4) {
                Log.w(TAG, "⚠️ [ensureBranding]: $found names found in workbench.js, not patched")
                return
            }
            writeAtomically(js, text.replace(WORKBENCH_NAMES) { it.groupValues[1] + "\"$APP_NAME\")" } + "\n$BRANDING_TAG\n")
            webviewCacheStale(ctx).writeText("patched")
            Log.i(TAG, "📦 [ensureBranding]: $found names in workbench.js; WebView cache marked stale")
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [ensureBranding]: workbench.js failed", e)
        }
    }

    private fun writeAtomically(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".codenest-tmp")
        tmp.writeText(text, Charsets.UTF_8)
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /**
     * Makes the editor accept [PROXY_URI_TEMPLATE]. Returns true when the patch is
     * in place (already or just now), false when this code-server build does not
     * contain the expected line — then the caller keeps code-server's default.
     */
    fun ensureDirectPortsPatch(ctx: Context): Boolean {
        val js = File(rootfsDir(ctx), WORKBENCH_JS)
        Log.i(TAG, "⚙️ [ensureDirectPortsPatch]: checking ${js.name}")
        return try {
            val text = js.readText(Charsets.UTF_8)
            when {
                text.contains(PATCH_TAG) -> {
                    Log.i(TAG, "✅ [ensureDirectPortsPatch]: already patched")
                    true
                }
                text.contains(PATCH_OLD) -> {
                    // Write a new file and rename it over the old one, so a hard link
                    // that shares the old file's data is never modified.
                    val tmp = File(js.parentFile, js.name + ".codenest-tmp")
                    tmp.writeText(text.replaceFirst(PATCH_OLD, PATCH_NEW), Charsets.UTF_8)
                    Files.move(tmp.toPath(), js.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    webviewCacheStale(ctx).writeText("patched")
                    Log.i(TAG, "📦 [ensureDirectPortsPatch]: patched; WebView cache marked stale")
                    true
                }
                else -> {
                    Log.w(TAG, "⚠️ [ensureDirectPortsPatch]: line not found; keeping /proxy/<port>/")
                    false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [ensureDirectPortsPatch]: failed; keeping /proxy/<port>/", e)
            false
        }
    }

    /** ProcessBuilder that runs code-server inside the rootfs via proot. */
    fun buildProcess(ctx: Context): ProcessBuilder {
        writeServerConfig(ctx)
        ensureGitConfig(ctx)
        // The CodeNest folder in phone storage (created/migrated once; no-op without permission).
        SharedStorage.prepare(ctx, home(ctx), homeDir(ctx))
        val ws = workspace(ctx)
        ensureLastOpenedFolder(ctx, ws)
        installCodenestCli(ctx)
        installGitHooks(ctx)
        val direct = ensureDirectPortsPatch(ctx)
        ensurePhoneWidthsPatch(ctx)
        ensureBranding(ctx)
        Log.i(TAG, "⚙️ [buildProcess]: local ports open directly=$direct")
        return guestProcess(
            ctx,
            // Placed after `env -i`, so it is an environment variable for code-server.
            (if (direct) listOf("VSCODE_PROXY_URI=$PROXY_URI_TEMPLATE") else emptyList()) +
            listOf(
                "/opt/code-server/bin/code-server",
                // Auth comes from the config file (auth: password): the secret never
                // appears on a command line or in the environment of the terminals.
                "--config", GUEST_SERVER_CONFIG,
                "--bind-addr", "127.0.0.1:${ServerState.PORT}",
                "--disable-telemetry",
                "--disable-update-check",
                // The app's name in the title bar and code-server's own pages, and
                // no "Deploy code-server for your team" on the Welcome page.
                "--app-name", APP_NAME,
                "--disable-getting-started-override",
                ws
            ),
            File(ctx.filesDir, "server.log"),
            append = false
        )
    }

    // ---- First-run editor setup ----------------------------------------------

    /**
     * AI agents preinstalled into the editor on first start, from the extension
     * marketplace (Open VSX). Downloaded at runtime, so every user gets them from
     * the publishers directly and nothing proprietary ships in the APK.
     *  - Google Antigravity: Google's Gemini agent panel (the default assistant,
     *    replacing VS Code's built-in GitHub Copilot chat, which is hidden)
     *  - Claude Code: Anthropic's agent
     *  - Gemini CLI Companion: links the `gemini` terminal agent to the editor
     */
    val EDITOR_EXTENSIONS = listOf(
        "google.google-antigravity",
        "anthropic.claude-code",
        "google.gemini-cli-vscode-ide-companion"
    )
    private fun extensionsDir(ctx: Context) = File(home(ctx), ".local/share/code-server/extensions")
    private fun userSettings(ctx: Context) = File(home(ctx), ".local/share/code-server/User/settings.json")

    fun missingExtensions(ctx: Context): List<String> {
        val installed = extensionsDir(ctx).listFiles()?.filter { it.isDirectory }?.map { it.name.lowercase() }.orEmpty()
        return EDITOR_EXTENSIONS.filter { id -> installed.none { it.startsWith("${id.lowercase()}-") } }
    }

    /**
     * Installs whichever of these [ids] are missing, in one code-server run.
     * Needs internet once; on failure the editor still starts and the next start
     * retries only what is still missing.
     */
    fun ensureEditorExtensions(ctx: Context, ids: List<String> = EDITOR_EXTENSIONS): Boolean {
        val missing = missingExtensions(ctx).filter { it in ids }
        if (missing.isEmpty()) {
            Log.i(TAG, "✅ [ensureEditorExtensions]: all installed")
            return true
        }
        Log.i(TAG, "🚀 [ensureEditorExtensions]: installing $missing")
        val cmd = INSTALLER + missing.flatMap { listOf("--install-extension", it) }
        runGuest(ctx, cmd, "extension-install.log", DOWNLOAD_MINUTES)
        val still = missingExtensions(ctx).filter { it in ids }
        if (still.isEmpty()) Log.i(TAG, "✅ [ensureEditorExtensions]: installed $missing")
        else Log.w(TAG, "⚠️ [ensureEditorExtensions]: still missing $still (offline?) - will retry next start")
        return still.isEmpty()
    }

    // Gemini CLI (Apache-2.0) lives in the rootfs's global npm prefix (/opt/node);
    // a rootfs update wipes it, and the next start simply installs it again.
    private fun geminiCli(ctx: Context) = File(rootfsDir(ctx), "opt/node/bin/gemini")
    fun hasGeminiCli(ctx: Context): Boolean = Files.exists(geminiCli(ctx).toPath(), LinkOption.NOFOLLOW_LINKS)

    /** Installs Google's Gemini CLI (`gemini` in the terminal) if it is missing. */
    fun ensureGeminiCli(ctx: Context): Boolean {
        if (hasGeminiCli(ctx)) {
            Log.i(TAG, "✅ [ensureGeminiCli]: already installed")
            return true
        }
        Log.i(TAG, "🚀 [ensureGeminiCli]: npm install -g @google/gemini-cli")
        runGuest(ctx, listOf("/opt/node/bin/npm", "install", "-g", "@google/gemini-cli"), "gemini-install.log", DOWNLOAD_MINUTES)
        val ok = hasGeminiCli(ctx)
        if (ok) Log.i(TAG, "✅ [ensureGeminiCli]: installed")
        else Log.w(TAG, "⚠️ [ensureGeminiCli]: not installed (offline?) - will retry next start")
        return ok
    }

    // ---- Claude Code in the terminal, and newer versions of the agents ----------------

    private const val CLAUDE_PACKAGE = "@anthropic-ai/claude-code"
    private fun claudeBin(ctx: Context) = File(rootfsDir(ctx), "opt/node/bin/claude")
    fun hasClaudeCli(ctx: Context): Boolean = claudeCliVersion(ctx) != null && Files.exists(claudeBin(ctx).toPath(), LinkOption.NOFOLLOW_LINKS)

    /** The installed version of the `claude` command, null without it. */
    fun claudeCliVersion(ctx: Context): String? = runCatching {
        JSONObject(File(rootfsDir(ctx), "opt/node/lib/node_modules/$CLAUDE_PACKAGE/package.json").readText()).getString("version")
    }.getOrNull()

    /**
     * Installs the `claude` command from Anthropic's npm package ([version], or the newest) and
     * checks that it starts; if not, the version that was there before is put back.
     */
    fun installClaudeCli(ctx: Context, version: String = "latest"): Boolean {
        val before = claudeCliVersion(ctx)
        fun install(v: String): Boolean {
            Log.i(TAG, "🚀 [installClaudeCli]: npm install -g $CLAUDE_PACKAGE@$v")
            runGuest(ctx, listOf("/opt/node/bin/npm", "install", "-g", "$CLAUDE_PACKAGE@$v"), "claude-install.log", DOWNLOAD_MINUTES)
            return hasClaudeCli(ctx) && runGuest(ctx, listOf("/opt/node/bin/claude", "--version"), "claude-install.log", minutes = 2) == 0
        }
        if (install(version)) {
            // Login shells look in /usr/local/bin only.
            val link = File(rootfsDir(ctx), "usr/local/bin/claude")
            if (!Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS)) runCatching { Os.symlink("/opt/node/bin/claude", link.absolutePath) }
            Log.i(TAG, "✅ [installClaudeCli]: $before -> ${claudeCliVersion(ctx)}")
            return true
        }
        Log.e(TAG, "🛑 [installClaudeCli]: $version did not work (had $before); see claude-install.log")
        if (before != null && before != claudeCliVersion(ctx)) install(before)
        return false
    }

    /** Installed version of an editor extension, null without it. Folders are named publisher.name-1.2.3[-platform]. */
    fun extensionVersion(ctx: Context, id: String): String? = extensionsDir(ctx).listFiles().orEmpty()
        .filter { it.isDirectory }
        .mapNotNull { Regex("^" + Regex.escape(id.lowercase()) + "-(\\d+(?:\\.\\d+)+)").find(it.name.lowercase())?.groupValues?.get(1) }
        .maxWithOrNull { a, b -> compareVersions(a, b) }

    /** Installs an extension from its downloaded file, which is deleted afterwards. */
    fun installExtensionFile(ctx: Context, id: String, file: File): Boolean {
        Log.i(TAG, "🚀 [installExtensionFile]: ${file.name} (${file.length()} bytes)")
        if (id == EDITOR_EXTENSIONS.first()) AgentDownloads.putOnRight(file, ANTIGRAVITY_CONTAINER)
        val code = runGuest(ctx, INSTALLER + listOf("--install-extension", "${AgentDownloads.GUEST_DIR}/${file.name}", "--force"),
            "extension-install.log", minutes = 20) {
            // Written last: the extension is in the editor's list.
            runCatching { File(extensionsDir(ctx), "extensions.json").readText().lowercase().contains(file.name.removeSuffix(".vsix") + "\"") }.getOrDefault(false)
        }
        file.delete()
        return code == 0 && id !in missingExtensions(ctx)
    }

    /** Gets the newest version of an agent's editor extension; the old one stays when that fails. */
    fun updateExtension(ctx: Context, id: String) {
        Log.i(TAG, "🚀 [updateExtension]: $id ${extensionVersion(ctx, id)} -> newest")
        val file = AgentDownloads.download(ctx, id, show = false) { false }
        if (file != null && installExtensionFile(ctx, id, file)) return
        runGuest(ctx, INSTALLER + listOf("--install-extension", id, "--force"), "extension-install.log", DOWNLOAD_MINUTES)
    }

    /** "1.10.0" is newer than "1.9.2". A leading "v" and anything after the numbers do not count. */
    fun compareVersions(a: String, b: String): Int {
        fun parts(s: String) = s.trim().removePrefix("v").split('.', '-', '+').map { it.toIntOrNull() }.takeWhile { it != null }.map { it!! }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /** No agent has written to its conversations for [minutes]: reloading the editor cuts nothing off. */
    fun agentsIdle(ctx: Context, minutes: Long): Boolean {
        val shared = SharedStorage.phoneRoot()
        val dirs = listOf(File(shared, "claude/conversations"), File(shared, "antigravity/conversations"), File(shared, "antigravity/brain"),
            File(userHomeDir(ctx), ".claude/projects"), File(userHomeDir(ctx), ".gemini/antigravity"))
        val last = dirs.filter { it.isDirectory }.maxOfOrNull { d -> d.walkTopDown().maxDepth(4).maxOfOrNull { it.lastModified() } ?: 0L } ?: 0L
        val quiet = (System.currentTimeMillis() - last) / 60_000
        Log.i(TAG, "📦 [agentsIdle]: last conversation change $quiet min ago")
        return quiet >= minutes
    }

    // ---- CodeNest tools: the `codenest` command and the status bar extension ----

    private const val CLI_ASSET = "codenest/codenest.sh"
    private const val ADB_ASSET = "codenest/adb.js"
    private const val EXT_ASSET = "codenest/extension"
    private const val EXT_ID = "codenest.codenest"

    /** Installs /usr/local/bin/codenest and /usr/local/bin/adb from the APK (rewritten at every start). */
    fun installCodenestCli(ctx: Context) {
        installGuestTool(ctx, CLI_ASSET, "usr/local/bin/codenest")
        // Phone control: "adb" for the agents, talking to CodeNest's helper.
        installGuestTool(ctx, ADB_ASSET, "usr/local/bin/adb")
    }

    private fun installGuestTool(ctx: Context, asset: String, guestPath: String) {
        try {
            val target = File(rootfsDir(ctx), guestPath)
            target.parentFile?.mkdirs()
            val bytes = ctx.assets.open(asset).use { it.readBytes() }
            if (!target.isFile || !target.readBytes().contentEquals(bytes)) {
                val tmp = File(target.parentFile, ".${target.name}.tmp")
                tmp.writeBytes(bytes)
                Os.chmod(tmp.absolutePath, 0b111_101_101) // 0755
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                Log.i(TAG, "📦 [installGuestTool]: /$guestPath updated (${bytes.size} bytes)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [installGuestTool]: /$guestPath failed", e)
        }
    }

    private const val GIT_HOOK_ASSET = "codenest/git-hook.sh"
    private const val GUEST_GIT_HOOKS = "/usr/local/share/codenest/git-hooks"

    /**
     * Git hook names the dispatcher is installed under. With core.hooksPath set,
     * git no longer looks in .git/hooks, so every hook a repository may have is
     * listed and the dispatcher hands over to it. Left out on purpose:
     * reference-transaction and post-index-change (run on nearly every git
     * command: a script there would slow git down), push-to-checkout and
     * proc-receive (their mere presence changes what git does) and
     * fsmonitor-watchman (set through core.fsmonitor, not the hooks folder).
     */
    private val GIT_HOOK_NAMES = listOf(
        "applypatch-msg", "pre-applypatch", "post-applypatch",
        "pre-commit", "pre-merge-commit", "prepare-commit-msg", "commit-msg", "post-commit",
        "pre-rebase", "post-checkout", "post-merge", "pre-push", "post-rewrite",
        "pre-receive", "update", "post-receive", "post-update", "pre-auto-gc",
        "sendemail-validate",
        "p4-changelist", "p4-prepare-changelist", "p4-post-changelist", "p4-pre-submit",
    )

    /**
     * Installs the CodeNest git hook (assets/codenest/git-hook.sh) under every
     * name in [GIT_HOOK_NAMES], in the rootfs where files can be executable.
     * /etc/gitconfig points core.hooksPath at it (see [ensureGitConfig]).
     */
    fun installGitHooks(ctx: Context) {
        try {
            val dir = File(rootfsDir(ctx), GUEST_GIT_HOOKS.removePrefix("/")).apply { mkdirs() }
            val bytes = ctx.assets.open(GIT_HOOK_ASSET).use { it.readBytes() }
            var written = 0
            for (name in GIT_HOOK_NAMES) {
                val target = File(dir, name)
                if (target.isFile && target.canExecute() && target.readBytes().contentEquals(bytes)) continue
                val tmp = File(dir, ".$name.tmp")
                tmp.writeBytes(bytes)
                Os.chmod(tmp.absolutePath, 0b111_101_101) // 0755
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                written++
            }
            if (written > 0) Log.i(TAG, "📦 [installGitHooks]: $written hook(s) written to $GUEST_GIT_HOOKS")
            else Log.i(TAG, "✅ [installGitHooks]: up to date")
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [installGitHooks]: failed", e)
        }
    }

    private fun codenestExtVersion(ctx: Context): String =
        JSONObject(ctx.assets.open("$EXT_ASSET/package.json").bufferedReader().use { it.readText() }).getString("version")

    fun hasCodenestExtension(ctx: Context): Boolean {
        val v = codenestExtVersion(ctx)
        return extensionsDir(ctx).listFiles()?.any { it.isDirectory && it.name.equals("$EXT_ID-$v", ignoreCase = true) } == true
    }

    /**
     * Installs the CodeNest editor extension (status bar 📱/⚡ button and
     * project menu) when its version in the APK is not installed yet. The
     * .vsix is packed here from the APK's assets.
     */
    fun ensureCodenestExtension(ctx: Context) {
        if (hasCodenestExtension(ctx)) {
            Log.i(TAG, "✅ [ensureCodenestExtension]: up to date")
            return
        }
        try {
            val v = codenestExtVersion(ctx)
            val dir = File(home(ctx), ".codenest").apply { mkdirs() }
            val vsix = File(dir, "codenest-$v.vsix")
            java.util.zip.ZipOutputStream(FileOutputStream(vsix)).use { zip ->
                fun put(name: String, bytes: ByteArray) {
                    zip.putNextEntry(java.util.zip.ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
                put("[Content_Types].xml", """<?xml version="1.0" encoding="utf-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension=".json" ContentType="application/json"/><Default Extension=".js" ContentType="application/javascript"/><Default Extension=".vsixmanifest" ContentType="text/xml"/><Default Extension=".svg" ContentType="image/svg+xml"/></Types>""".toByteArray())
                put("extension.vsixmanifest", """<?xml version="1.0" encoding="utf-8"?>
<PackageManifest Version="2.0.0" xmlns="http://schemas.microsoft.com/developer/vsx-schema/2011" xmlns:d="http://schemas.microsoft.com/developer/vsx-schema-design/2011">
  <Metadata>
    <Identity Language="en-US" Id="codenest" Version="$v" Publisher="codenest" />
    <DisplayName>CodeNest</DisplayName>
    <Description xml:space="preserve">Where each CodeNest project lives, and the button to move it.</Description>
    <Properties><Property Id="Microsoft.VisualStudio.Code.Engine" Value="^1.60.0" /></Properties>
  </Metadata>
  <Installation><InstallationTarget Id="Microsoft.VisualStudio.Code"/></Installation>
  <Dependencies/>
  <Assets><Asset Type="Microsoft.VisualStudio.Code.Manifest" Path="extension/package.json" Addressable="true" /></Assets>
</PackageManifest>""".toByteArray())
                for (f in ctx.assets.list(EXT_ASSET).orEmpty()) {
                    put("extension/$f", ctx.assets.open("$EXT_ASSET/$f").use { it.readBytes() })
                }
            }
            Log.i(TAG, "🚀 [ensureCodenestExtension]: installing $EXT_ID $v")
            runGuest(ctx, INSTALLER + listOf("--install-extension", "$GUEST_HOME/.codenest/${vsix.name}", "--force"),
                "extension-install.log", minutes = 3)
            if (hasCodenestExtension(ctx)) Log.i(TAG, "✅ [ensureCodenestExtension]: installed $v")
            else Log.w(TAG, "⚠️ [ensureCodenestExtension]: not installed; see extension-install.log")
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [ensureCodenestExtension]: failed", e)
        }
    }

    /**
     * Gives the CodeNest extension's Antigravity buttons (left bar, next to
     * Claude's button above the tabs) Antigravity's own logo, copied from the
     * installed Antigravity extension at every start (an update of either one
     * replaces the files). Without Antigravity the generic icon of the APK stays.
     */
    fun linkAntigravityIcon(ctx: Context) {
        try {
            val exts = extensionsDir(ctx).listFiles().orEmpty()
            val logo = exts.filter { it.isDirectory && it.name.lowercase().startsWith(ANTIGRAVITY_EXT_PREFIX) }
                .map { File(it, "img/logo.svg") }.firstOrNull { it.isFile }
            val ours = exts.firstOrNull { it.isDirectory && it.name.equals("$EXT_ID-${codenestExtVersion(ctx)}", ignoreCase = true) }
            if (logo == null || ours == null) {
                Log.i(TAG, "⚠️ [linkAntigravityIcon]: logo=${logo != null} extension=${ours != null}, generic icon kept")
                return
            }
            val svg = logo.readText(Charsets.UTF_8)
            var written = 0
            for ((name, color) in listOf("antigravity.svg" to null, "antigravity-light.svg" to "#424242", "antigravity-dark.svg" to "#C5C5C5")) {
                // Activity bar icons are drawn as a mask (any colour works); the
                // button above the tabs is an image, where currentColor is black.
                val content = if (color == null) svg else svg.replace("currentColor", color)
                val f = File(ours, name)
                if (runCatching { f.readText(Charsets.UTF_8) }.getOrNull() == content) continue
                f.writeText(content, Charsets.UTF_8)
                written++
            }
            Log.i(TAG, if (written > 0) "📦 [linkAntigravityIcon]: $written icon(s) updated" else "✅ [linkAntigravityIcon]: up to date")
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [linkAntigravityIcon]: failed", e)
        }
    }

    /** Rewrites CodeNest-links.md in every project (+ requirements.txt from venvs). */
    fun refreshProjectNotes(ctx: Context) {
        if (!SharedStorage.hasAccess(ctx) || !SharedStorage.phoneRoot().isDirectory) return
        Log.i(TAG, "⚙️ [refreshProjectNotes]: codenest notes --all")
        runGuest(ctx, listOf("/bin/bash", "-c", "QUIET=1 /usr/local/bin/codenest notes --all"), "codenest-notes.log", minutes = 5)
    }

    /** The agents are big (Claude Code's extension alone is 186 MB): slow Wi-Fi needs this long. */
    private const val DOWNLOAD_MINUTES = 60L

    /**
     * code-server for `--install-extension`. VSCODE_CLI: without it, it first starts a login shell to
     * read its variables, and that shell sometimes hangs in proot, and the installer with it.
     */
    private val INSTALLER = listOf("VSCODE_CLI=1", "/opt/code-server/bin/code-server")

    /**
     * Runs a one-off command in the guest, logging to [logName], with a timeout. Its exit code, -1
     * without one. [done]: the work is finished although the command may still be there; it then gets
     * 20 seconds to end by itself and counts as successful.
     */
    private fun runGuest(ctx: Context, cmd: List<String>, logName: String, minutes: Long, done: (() -> Boolean)? = null): Int {
        try {
            val p = guestProcess(ctx, cmd, File(ctx.filesDir, logName), append = true).start()
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(minutes)
            var finished = false
            while (!finished && System.nanoTime() < end) {
                finished = p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
                if (finished || done == null || !done()) continue
                if (p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) { finished = true; continue }
                Log.w(TAG, "⚠️ [runGuest]: done, but still running: stopped")
                p.destroyForcibly()
                return 0
            }
            if (!finished) {
                Log.w(TAG, "⚠️ [runGuest]: ${cmd.first()} timed out after ${minutes}m")
                p.destroy()
            } else {
                Log.i(TAG, "📦 [runGuest]: ${cmd.first()} exited ${p.exitValue()}")
                return p.exitValue()
            }
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [runGuest]: ${cmd.first()} failed", e)
        }
        return -1
    }

    /**
     * Default editor settings for a fresh home, written only if the user has no
     * settings file yet (never overrides their choices): hides VS Code's built-in
     * GitHub Copilot chat, which asks for a GitHub sign-in and is easily mistaken
     * for Claude. Claude Code (extension + terminal `claude`) is unaffected.
     * And VS Code asks once per folder whether to trust it: without the question the folder is
     * opened in Restricted Mode, where the agents stay off and their area stays empty.
     */
    fun ensureDefaultSettings(ctx: Context) {
        val f = userSettings(ctx)
        if (f.exists()) return
        f.parentFile?.mkdirs()
        f.writeText(
            """
            {
              "chat.disableAIFeatures": true,
              "extensions.ignoreRecommendations": true,
              "security.workspace.trust.startupPrompt": "once",
              "workbench.secondarySideBar.defaultVisibility": "maximized",
              "workbench.startupEditor": "none",
              "telemetry.telemetryLevel": "off"
            }
            """.trimIndent() + "\n"
        )
        // A fresh install has no ~/.config/codenest yet: without mkdirs the
        // write threw and stopped the first start (0.4.0 on a new phone).
        val marker = layoutMarker(ctx)
        marker.parentFile?.mkdirs()
        marker.writeText("ok")
        Log.i(TAG, "📦 [ensureDefaultSettings]: default settings written")
    }

    // ---- Antigravity as the main agent, on the right ---------------------------

    private const val ANTIGRAVITY_EXT_PREFIX = "google.google-antigravity-"
    private const val ANTIGRAVITY_CONTAINER = "antigravity-sidebar"
    private fun layoutMarker(ctx: Context) = File(home(ctx), ".config/codenest/layout.v1")

    /**
     * Puts the Antigravity panel in the right-hand (secondary) side bar, where VS
     * Code's Copilot chat lives, like Antigravity IDE. The extension declares it
     * for the left activity bar; VS Code also accepts "secondarySidebar" in the
     * same manifest, so the manifest is edited. Runs on every start because an
     * extension update brings back the original manifest.
     */
    fun ensureAntigravityOnRight(ctx: Context) {
        Log.i(TAG, "⚙️ [ensureAntigravityOnRight]: checking the Antigravity manifest")
        val dirs = extensionsDir(ctx).listFiles()
            ?.filter { it.isDirectory && it.name.lowercase().startsWith(ANTIGRAVITY_EXT_PREFIX) }
            .orEmpty()
        var changed = false
        for (dir in dirs) {
            val manifest = File(dir, "package.json")
            try {
                val json = JSONObject(manifest.readText(Charsets.UTF_8))
                if (!AgentDownloads.moveToRight(json, ANTIGRAVITY_CONTAINER)) continue
                val tmp = File(dir, "package.json.codenest-tmp")
                tmp.writeText(json.toString(2), Charsets.UTF_8)
                Files.move(tmp.toPath(), manifest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                changed = true
                Log.i(TAG, "📦 [ensureAntigravityOnRight]: ${dir.name} moved to the right side bar")
            } catch (e: Exception) {
                Log.e(TAG, "🛑 [ensureAntigravityOnRight]: could not edit ${dir.name}", e)
            }
        }
        if (changed) {
            // The editor caches extension manifests; drop the user-extension cache
            // so it reads the edited one (it is rebuilt automatically).
            File(home(ctx), ".local/share/code-server/CachedProfilesData").walkTopDown()
                .filter { it.isFile && it.name.startsWith("extensions.user") }
                .forEach { Log.i(TAG, "📦 [ensureAntigravityOnRight]: cleared ${it.name}"); it.delete() }
        } else {
            Log.i(TAG, "✅ [ensureAntigravityOnRight]: nothing to change")
        }
    }

    /**
     * One-time update of an existing settings file (users of v0.2.0 and older):
     * show the right side bar (now Antigravity) maximized — a phone is too narrow
     * for it next to the editor; its header button switches back — and hide
     * Copilot chat. Only keys
     * the user never set are added, our old "hidden" default is switched, and it
     * runs once, so later choices by the user are kept.
     */
    fun ensureAgentLayoutSettings(ctx: Context) {
        val marker = layoutMarker(ctx)
        if (marker.exists()) return
        val f = userSettings(ctx)
        Log.i(TAG, "⚙️ [ensureAgentLayoutSettings]: updating ${f.name} once")
        try {
            if (f.exists()) {
                val json = JSONObject(f.readText(Charsets.UTF_8)) // tolerates // comments
                if (!json.has("chat.disableAIFeatures")) json.put("chat.disableAIFeatures", true)
                val vis = "workbench.secondarySideBar.defaultVisibility"
                if (!json.has(vis) || json.optString(vis) == "hidden") json.put(vis, "maximized")
                val tmp = File(f.parentFile, f.name + ".codenest-tmp")
                tmp.writeText(json.toString(4) + "\n", Charsets.UTF_8)
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
                Log.i(TAG, "📦 [ensureAgentLayoutSettings]: settings updated")
            }
            marker.parentFile?.mkdirs()
            marker.writeText("ok")
        } catch (e: Exception) {
            // Unparseable settings (e.g. trailing commas): leave the user's file alone.
            Log.e(TAG, "🛑 [ensureAgentLayoutSettings]: settings left unchanged", e)
            marker.parentFile?.mkdirs()
            marker.writeText("skipped")
        }
    }

    /** Runs [guestCmd] inside the rootfs through proot with the persistent binds. */
    private fun guestProcess(ctx: Context, guestCmd: List<String>, log: File, append: Boolean): ProcessBuilder {
        val nd = nativeDir(ctx)
        val proot = File(nd, "libproot.so").absolutePath
        val root = rootfsDir(ctx).absolutePath
        prootTmp(ctx).mkdirs()
        // Upgrades from older versions land here without re-extracting: migrate once.
        ensureUserHome(ctx)
        val userHome = userHomeDir(ctx).absolutePath
        File(userHome, "projects").mkdirs() // mount point for the workspace bind below
        val home = homeDir(ctx).apply { mkdirs() }.absolutePath
        // Phone storage + the CodeNest tree: nested inside the binds above, so after them.
        val shared = SharedStorage.bindArgs(ctx, userHomeDir(ctx))
        val workDir = workspace(ctx)
        Log.i(TAG, "🚀 [guestProcess]: ${guestCmd.take(3)} binds $userHome -> $GUEST_HOME, $home -> $GUEST_WORKSPACE, +${shared.size / 2} CodeNest; cwd=$workDir")

        val cmd = listOf(
            proot,
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r", root,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/dev/urandom:/dev/random",
            // Persistent home + workspace from host storage; both survive rootfs
            // re-extraction and app updates. Order matters: parent bind first.
            "-b", "$userHome:$GUEST_HOME",
            "-b", "$home:$GUEST_WORKSPACE"
        ) + shared + listOf(
            "-w", workDir,
            "/usr/bin/env", "-i",
            "HOME=/root",
            // /opt/node/bin: npm globals such as `gemini`, also in the editor's terminals.
            "PATH=/usr/local/sbin:/usr/local/bin:/opt/node/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "SHELL=/bin/bash"
        ) + guestCmd

        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(true)
        pb.redirectOutput(if (append) ProcessBuilder.Redirect.appendTo(log) else ProcessBuilder.Redirect.to(log))
        val env = pb.environment()
        env["PROOT_LOADER"] = File(nd, "libloader.so").absolutePath
        env["PROOT_LOADER_32"] = File(nd, "libloader32.so").absolutePath
        env["PROOT_TMP_DIR"] = prootTmp(ctx).absolutePath
        env["LD_LIBRARY_PATH"] = nd.absolutePath
        env["PROOT_NO_SECCOMP"] = "1"
        // CodeNest's proot links new projects' heavy folders and root projects on the fly.
        env.putAll(SharedStorage.prootEnv(ctx, userHomeDir(ctx)))
        env["HOME"] = ctx.filesDir.absolutePath
        env["PATH"] = "/system/bin:/system/xbin"
        return pb
    }

    /**
     * System-wide git settings (rootfs /etc/gitconfig, rewritten each start since a
     * rootfs update replaces it) so git works in the CodeNest folder on phone
     * storage, as tested on a device:
     *  - safe.directory=*: files there belong to the media user, not the guest's
     *    root, and git would refuse the repository ("dubious ownership").
     *  - core.createObject=rename: git normally hard-links new objects into place;
     *    phone storage has no hard links (proot turns them into symlinks), so
     *    every `git add` failed with "unable to write file .git/objects/...".
     *  - core.hooksPath: the CodeNest hook ([installGitHooks]). On phone storage
     *    it marks staged scripts (files starting with "#!") executable in git,
     *    which that storage cannot keep, so they run as ./script on Linux and
     *    macOS after a push; then it runs the repository's own hook.
     * A user's own ~/.gitconfig, or a repository's config, still overrides these.
     */
    private fun ensureGitConfig(ctx: Context) {
        val f = File(rootfsDir(ctx), "etc/gitconfig")
        val content = "# Managed by CodeNest - rewritten at every start.\n" +
            "[safe]\n\tdirectory = *\n[core]\n\tcreateObject = rename\n\thooksPath = $GUEST_GIT_HOOKS\n"
        try {
            if (runCatching { f.readText() }.getOrNull() != content) {
                f.parentFile?.mkdirs()
                f.delete() // may be a proot link2symlink entry; replace it with a plain file
                f.writeText(content)
                Log.i(TAG, "📦 [ensureGitConfig]: /etc/gitconfig written")
            }
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [ensureGitConfig]: could not write /etc/gitconfig", e)
        }
    }

    private const val GUEST_SERVER_CONFIG = "/root/.config/code-server/config.yaml"

    /**
     * (Re)writes code-server's config in the persistent home with password auth
     * and the app's private secret. Rewritten on every launch, so an older
     * `auth: none` config (or a user edit) can never leave the server open.
     */
    private fun writeServerConfig(ctx: Context) {
        val cfg = File(home(ctx), GUEST_SERVER_CONFIG.removePrefix("$GUEST_HOME/"))
        cfg.parentFile?.mkdirs()
        val content = buildString {
            append("# Managed by CodeNest - rewritten at every start.\n")
            append("bind-addr: 127.0.0.1:${ServerState.PORT}\n")
            append("auth: password\n")
            append("password: ${ServerSecret.get(ctx)}\n")
            append("cert: false\n")
        }
        if (!cfg.isFile || runCatching { cfg.readText() }.getOrNull() != content) {
            cfg.writeText(content)
            Log.i(TAG, "🔐 [writeServerConfig]: password auth config written")
        }
        ServerSecret.ownerOnly(cfg)
    }

    private fun safeChild(root: File, name: String): File {
        val child = File(root, name)
        val rootPath = root.canonicalPath + File.separator
        // Allow symlinks (whose canonical path may escape) but block ".." traversal in names.
        if (name.split('/').any { it == ".." }) {
            throw SecurityException("Illegal path in archive: $name")
        }
        return child
    }

    private fun isDanglingLink(f: File): Boolean =
        runCatching { Os.lstat(f.absolutePath); true }.getOrDefault(false)
}
