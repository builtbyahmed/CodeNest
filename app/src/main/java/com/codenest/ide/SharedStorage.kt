package com.codenest.ide

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * The CodeNest folder in the phone's normal storage, visible in the Files app,
 * on a PC over USB, and kept when the app is uninstalled:
 *
 *   CodeNest/
 *     claude/       projects, skills, agents, commands, conversations, CLAUDE.md
 *     antigravity/  projects, skills, workflows, brain, conversations, GEMINI.md
 *
 * Each agent keeps reading its usual paths (~/.claude/skills, ~/.gemini/...):
 * proot binds those paths to the folders here, so the agents need no changes.
 *
 * Phone storage cannot hold symlinks, executable files or hard links, which
 * dependency folders need (node_modules, .venv...). Those are bound per project
 * to app-private storage ("root") under [shadowDir]; the agents and the
 * terminal see one folder, and every one of them can be recreated from the
 * project's own lock file. Logins and the agents' binaries/databases never
 * leave app-private storage.
 *
 * Without the storage permission none of this is applied and the app behaves
 * as before (everything in app-private storage).
 */
object SharedStorage {

    private const val TAG = "CodeNest/Storage"

    /** Where the phone's storage appears inside Linux. */
    const val GUEST_SDCARD = "/sdcard"
    /** The CodeNest folder inside Linux; also the editor's workspace. */
    const val GUEST_ROOT = "$GUEST_SDCARD/CodeNest"

    val AGENTS = listOf("claude", "antigravity")

    /**
     * Project groups. New projects go to CodeNest/projects/<name>, shared by both
     * agents (group "projects"); projects made before that live in
     * CodeNest/<agent>/projects/<name> (group = the agent) and keep working.
     * In root/shadow storage a project is <group>/<name>.
     */
    const val SHARED_GROUP = "projects"
    val GROUPS = listOf(SHARED_GROUP) + AGENTS

    /** The folder of a group's projects, relative to CodeNest. */
    fun groupFolder(group: String) = if (group == SHARED_GROUP) SHARED_GROUP else "$group/projects"

    /**
     * Dependency/build folders that phone storage cannot hold. Kept short on
     * purpose: every entry is one proot bind per project, checked on each path
     * lookup.
     */
    val HEAVY_DIRS = listOf("node_modules", ".venv", "venv", "target", ".gradle", ".next", ".nuxt")

    /** A folder (or file) of the CodeNest tree and the agent path it replaces. */
    data class Link(val phone: String, val guest: String, val isFile: Boolean = false)

    /** What each agent reads, mapped into CodeNest. Secrets are deliberately absent. */
    val LINKS = listOf(
        // Claude Code: global skills/agents/commands, conversation logs, global memory.
        Link("claude/skills", "/root/.claude/skills"),
        Link("claude/agents", "/root/.claude/agents"),
        Link("claude/commands", "/root/.claude/commands"),
        Link("claude/conversations", "/root/.claude/projects"),
        Link("claude/CLAUDE.md", "/root/.claude/CLAUDE.md", isFile = true),
        // Antigravity (agy): global skills, workflows, memory ("brain"), conversations, rules.
        Link("antigravity/skills", "/root/.gemini/config/skills"),
        Link("antigravity/workflows", "/root/.gemini/config/global_workflows"),
        Link("antigravity/brain", "/root/.gemini/antigravity/brain"),
        Link("antigravity/conversations", "/root/.gemini/antigravity/conversations"),
        Link("antigravity/GEMINI.md", "/root/.gemini/GEMINI.md", isFile = true)
    )

    fun hasAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    /** /storage/emulated/0 - the phone's main storage. */
    fun phoneStorage(): File = Environment.getExternalStorageDirectory()

    /** /storage/emulated/0/CodeNest */
    fun phoneRoot(): File = File(phoneStorage(), "CodeNest")

    /**
     * App-private ("root") CodeNest data, inside the guest home so that the
     * `codenest` command sees it at /root/.codenest:
     *   shadow/<agent>/<project>/<heavy>  heavy folders of phone projects
     *   root/<agent>/<project>            projects kept entirely in root
     *   requests/restart                  "restart the editor" from the guest
     */
    fun privateDir(userHome: File) = File(userHome, ".codenest")
    fun shadowDir(userHome: File) = File(privateDir(userHome), "shadow")
    fun rootProjectsDir(userHome: File) = File(privateDir(userHome), "root")
    fun restartRequest(userHome: File) = File(privateDir(userHome), "requests/restart")

    /** Name of the note left in the phone folder of a project kept in root. */
    const val IN_ROOT_NOTE = "CodeNest-in-root.md"

    /**
     * Environment for CodeNest's proot (native/proot/codenest.c): with it, the
     * heavy folders of new projects and projects moved to root are linked at
     * once, without restarting the editor.
     */
    fun prootEnv(ctx: Context, userHome: File): Map<String, String> {
        if (!hasAccess(ctx) || !phoneRoot().isDirectory) return emptyMap()
        shadowDir(userHome).mkdirs()
        rootProjectsDir(userHome).mkdirs()
        return mapOf(
            "CODENEST_GUEST_ROOT" to GUEST_ROOT,
            "CODENEST_PHONE_ROOT" to phoneRoot().absolutePath,
            "CODENEST_SHADOW" to shadowDir(userHome).absolutePath,
            "CODENEST_ROOT_PROJECTS" to rootProjectsDir(userHome).absolutePath,
            "CODENEST_HEAVY" to HEAVY_DIRS.joinToString(":"),
            // Heavy folders of any other folder of the phone's storage (proot's codenest.c).
            "CODENEST_STORAGE_GUEST" to GUEST_SDCARD,
            "CODENEST_STORAGE_HOST" to phoneStorage().absolutePath
        )
    }

    private fun migratedMarker(ctx: Context) = File(ctx.filesDir, "codenest-folder.migrated.v1")

    /**
     * Creates the CodeNest tree and, once, copies what the agents already have
     * in app-private storage into it (skills, conversations...). Never deletes
     * or overwrites: the private originals stay where they were (hidden behind
     * the binds), and a file already in CodeNest always wins.
     */
    fun prepare(ctx: Context, userHome: File, oldWorkspace: File): Boolean {
        Log.i(TAG, "⚙️ [prepare]: access=${hasAccess(ctx)}")
        if (!hasAccess(ctx)) return false
        return try {
            val root = phoneRoot()
            File(root, groupFolder(SHARED_GROUP)).mkdirs()
            for (link in LINKS) {
                val phone = File(root, link.phone)
                if (link.isFile) {
                    phone.parentFile?.mkdirs()
                    if (!phone.exists()) phone.createNewFile()
                } else {
                    phone.mkdirs()
                }
            }
            if (!migratedMarker(ctx).exists()) {
                migrate(userHome, oldWorkspace, root)
                migratedMarker(ctx).writeText("ok ${System.currentTimeMillis()}\n")
            }
            moveOldShadow(ctx, userHome)
            ensureAgentRules(root)
            for ((agent, project) in rootProjects(userHome)) writeInRootNote(root, agent, project.name)
            if (!root.isDirectory) throw IllegalStateException("could not create ${root.path}")
            Log.i(TAG, "✅ [prepare]: ${root.path} ready")
            true
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [prepare]: CodeNest folder unavailable; staying in app storage", e)
            false
        }
    }

    /** Phase-1 builds kept the heavy folders in files/shadow; move them once. */
    private fun moveOldShadow(ctx: Context, userHome: File) {
        val old = File(ctx.filesDir, "shadow")
        if (!old.isDirectory) return
        val new = shadowDir(userHome)
        new.parentFile?.mkdirs()
        if (!new.exists() && old.renameTo(new)) {
            Log.i(TAG, "📦 [moveOldShadow]: ${old.path} -> ${new.path}")
        } else if (old.walk().all { it.isDirectory }) {
            // Only empty folders (the phase-1 mount points): nothing to keep.
            old.walkBottomUp().forEach { it.delete() }
            Log.i(TAG, "🧹 [moveOldShadow]: removed the old empty ${old.path}")
        } else {
            Log.w(TAG, "⚠️ [moveOldShadow]: ${old.path} kept (not empty, ${new.path} exists)")
        }
    }

    private fun migrate(userHome: File, oldWorkspace: File, root: File) {
        Log.i(TAG, "⚙️ [migrate]: copying existing agent data into ${root.path}")
        for (link in LINKS) {
            val private = File(userHome, link.guest.removePrefix("/root/"))
            val phone = File(root, link.phone)
            val n = if (link.isFile) copyFileIfEmpty(private, phone) else copyTree(private, phone)
            if (n > 0) Log.i(TAG, "📦 [migrate]: ${link.guest} -> ${link.phone} ($n files)")
        }
        // The old private workspace (/root/projects): editor settings, any project.
        val n = copyTree(oldWorkspace, root)
        if (n > 0) Log.i(TAG, "📦 [migrate]: old workspace -> CodeNest ($n files)")
        Log.i(TAG, "✅ [migrate]: done")
    }

    /** Copies regular files and folders, skipping symlinks/specials and anything already there. */
    private fun copyTree(src: File, dst: File): Int {
        if (!src.isDirectory) return 0
        var copied = 0
        val base = src.toPath()
        Files.walk(base).use { paths ->
            paths.forEach { p ->
                val rel = base.relativize(p).toString()
                if (rel.isEmpty()) return@forEach
                val target = File(dst, rel)
                runCatching {
                    when {
                        Files.isSymbolicLink(p) -> Log.w(TAG, "⚠️ [copyTree]: symlink skipped (phone storage cannot hold it): $rel")
                        Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) -> target.mkdirs()
                        Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && !target.exists() -> {
                            target.parentFile?.mkdirs()
                            p.toFile().copyTo(target)
                            copied++
                        }
                        else -> Unit
                    }
                }.onFailure { Log.w(TAG, "⚠️ [copyTree]: $rel: $it") }
            }
        }
        return copied
    }

    private fun copyFileIfEmpty(src: File, dst: File): Int {
        if (!src.isFile || src.length() == 0L || (dst.exists() && dst.length() > 0L)) return 0
        dst.parentFile?.mkdirs()
        src.copyTo(dst, overwrite = true)
        return 1
    }

    /**
     * proot `-b host:guest` arguments for the CodeNest tree, in parent-first
     * order. Empty without access (then the app keeps its private layout).
     */
    fun bindArgs(ctx: Context, userHome: File): List<String> {
        if (!hasAccess(ctx) || !phoneRoot().isDirectory) return emptyList()
        val root = phoneRoot()
        val args = mutableListOf("-b", "${phoneStorage().absolutePath}:$GUEST_SDCARD")
        for (link in LINKS) {
            val phone = File(root, link.phone)
            if (!phone.exists()) continue
            // The guest mount point must exist in the private home.
            val mountPoint = File(userHome, link.guest.removePrefix("/root/"))
            if (link.isFile) {
                mountPoint.parentFile?.mkdirs()
                if (!mountPoint.exists()) mountPoint.createNewFile()
            } else {
                mountPoint.mkdirs()
            }
            args += listOf("-b", "${phone.absolutePath}:${link.guest}")
        }
        args += projectBindArgs(userHome)
        Log.i(TAG, "⚙️ [bindArgs]: ${args.size / 2} binds")
        return args
    }

    /** Projects in the phone's storage, as (group, folder): CodeNest/projects/<name>, CodeNest/<agent>/projects/<name>. */
    fun projects(): List<Pair<String, File>> = GROUPS.flatMap { agent ->
        File(phoneRoot(), groupFolder(agent)).listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name }
            ?.map { agent to it }
            .orEmpty()
    }

    /** Projects kept entirely in root: .codenest/root/<group>/<name>. */
    fun rootProjects(userHome: File): List<Pair<String, File>> = GROUPS.flatMap { agent ->
        File(rootProjectsDir(userHome), agent).listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name }
            ?.map { agent to it }
            .orEmpty()
    }

    /**
     * Static binds for what already exists: projects kept in root, and heavy
     * folders that already have content. CodeNest's proot adds the rest on the
     * fly (native/proot/codenest.c); these binds keep existing projects working
     * even with a stock proot.
     */
    private fun projectBindArgs(userHome: File): List<String> {
        val args = mutableListOf<String>()
        val inRoot = rootProjects(userHome)
        for ((agent, project) in inRoot) {
            if (':' in project.name) continue // proot splits "-b host:guest" on ':'
            args += listOf("-b", "${project.absolutePath}:$GUEST_ROOT/${groupFolder(agent)}/${project.name}")
        }
        val rootNames = inRoot.map { (a, p) -> "$a/${p.name}" }.toSet()
        for ((agent, project) in projects()) {
            if (':' in project.name || "$agent/${project.name}" in rootNames) continue
            for (name in HEAVY_DIRS) {
                val shadow = File(shadowDir(userHome), "$agent/${project.name}/$name")
                if (shadow.list()?.isNotEmpty() != true) continue
                File(project, name).mkdirs() // listed in the phone folder too
                args += listOf("-b", "${shadow.absolutePath}:$GUEST_ROOT/${groupFolder(agent)}/${project.name}/$name")
            }
        }
        Log.i(TAG, "⚙️ [projectBindArgs]: ${inRoot.size} root project(s), ${args.size / 2} bind(s)")
        return args
    }

    /** The note left in the phone folder of a project kept in root. */
    private fun writeInRootNote(root: File, agent: String, name: String) {
        val dir = File(root, "${groupFolder(agent)}/$name").apply { mkdirs() }
        val note = File(dir, IN_ROOT_NOTE)
        if (note.isFile) return
        note.writeText(
            """
            # $name is kept in root

            This project is stored in CodeNest's private storage ("root"), not here,
            because it needs full Linux behaviour (symlinks, executable files,
            case-sensitive names) or speed. Inside CodeNest (editor, terminal,
            Claude, Antigravity) it is still at:

                $GUEST_ROOT/${groupFolder(agent)}/$name

            - Copy the code here or to a PC:  codenest export "$name"
            - Bring the project back here:    codenest move phone "$name"
            - It is deleted with the app unless Android is told to keep the
              app's data when uninstalling. Back it up first: codenest backup "$name"
            """.trimIndent() + "\n"
        )
        Log.i(TAG, "📝 [writeInRootNote]: $agent/$name")
    }

    // ---- Rules for the agents ------------------------------------------------

    private const val RULES_MARKER = "<!-- codenest-environment v4"
    private val OLD_RULES_MARKERS = listOf("<!-- codenest-environment v3", "<!-- codenest-environment v2", "<!-- codenest-environment v1")
    private const val OLD_RULES_LAST_LINE = "- Never copy login files"

    /** Held while CLAUDE.md / GEMINI.md are read and written: PhoneControl adds its section at the same start. */
    val rulesLock = Any()

    /**
     * Adds a "CodeNest environment" section to CLAUDE.md and GEMINI.md, once:
     * if the marker is already there (even edited), nothing is touched. The v1
     * section is replaced by v2 when its last line is still where it was.
     */
    private fun ensureAgentRules(root: File) = synchronized(rulesLock) {
        for ((agent, file) in listOf("claude" to "claude/CLAUDE.md", "antigravity" to "antigravity/GEMINI.md")) {
            val f = File(root, file)
            var text = if (f.isFile) f.readText() else ""
            if (RULES_MARKER in text) continue
            val old = OLD_RULES_MARKERS.map { text.indexOf(it) }.firstOrNull { it >= 0 } ?: -1
            if (old >= 0) {
                val last = text.indexOf(OLD_RULES_LAST_LINE, old)
                if (last < 0) {
                    Log.i(TAG, "📝 [ensureAgentRules]: $file has an edited older section, left as it is")
                    continue
                }
                val end = text.indexOf('\n', last).let { if (it < 0) text.length else it + 1 }
                f.writeText(text.substring(0, old) + rules(agent) + text.substring(end))
                Log.i(TAG, "📝 [ensureAgentRules]: updated the CodeNest section of $file to v4")
                continue
            }
            val sep = if (text.isBlank()) "" else if (text.endsWith("\n\n")) "" else if (text.endsWith("\n")) "\n" else "\n\n"
            f.writeText(text + sep + rules(agent))
            Log.i(TAG, "📝 [ensureAgentRules]: added the CodeNest section to $file")
        }
    }

    private fun rules(agent: String) = """
        $RULES_MARKER: added once by the CodeNest app; edit freely, or delete this whole section to get a fresh copy at the next start -->
        ## CodeNest environment (Android phone)

        You run in Linux (proot) inside the CodeNest app on an Android phone.

        - Projects live in `$GUEST_ROOT/projects/<name>`: the phone's own storage, visible in its Files app, and shared by Claude and Antigravity (both may work on the same project). Older projects may be in `$GUEST_ROOT/<agent>/projects/<name>`. Create new ones with `codenest new "<name>"` (add `--root` to keep the whole project in app storage); names may use any letters, spaces and symbols except `/ \ : * ? " < > |`.
        - Phone storage has no symlinks, no executable bit and no hard links, and file names are case-insensitive. Run scripts as `bash x.sh` or `python3 x.py`, not `./x.sh`, and never create two names that differ only by case.
        - Dependency and build folders (${HEAVY_DIRS.joinToString(", ") { "`$it`" }}) are stored in app storage automatically. Use them normally (`npm install`, `python3 -m venv .venv`) and never copy or move them by hand.
        - Git: on phone storage, `git commit` marks every staged file that starts with `#!` executable in git (mode 100755) automatically, so scripts run as `./x.sh` for others after a push. For an executable file without `#!`, run `git add --chmod=+x <file>`. The repository's own `.git/hooks` still run.
        - A project that needs full Linux behaviour (symlinks, `./script`, case-sensitive names) can be kept in app storage at the same path: `codenest move root`.
        - Each project has `CodeNest-links.md`, describing these folders and how to recreate them. Keep `package-lock.json` / `requirements.txt` up to date; `codenest notes` writes `requirements.txt` from a venv when it is missing.
        - Any other folder of the phone's storage (`$GUEST_SDCARD/...`) can be opened and edited too. There as well, `node_modules`/`.next`/`.nuxt` (next to a `package.json`), `.venv`/`venv`, `target` (Cargo or Maven) and `.gradle` are stored in app storage automatically. Moving to root, backups, exports and `CodeNest-links.md` are for CodeNest projects only.
        - `codenest help` lists all commands (status, notes, backup, restore, export, move, relink).
        - Never copy login files (`~/.claude.json`, `~/.claude/.credentials.json`, `~/.gemini/*token*`) into `/sdcard`.
    """.trimIndent() + "\n"
}
