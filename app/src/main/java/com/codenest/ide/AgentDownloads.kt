package com.codenest.ide

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Gets the agents' editor extensions from Open VSX (the store code-server itself uses). CodeNest
 * downloads the files itself instead of leaving it to `code-server --install-extension <id>`: far
 * faster outside proot, continued after a lost connection, and with a progress that can be shown.
 *
 * The progress goes to [listener] (the notification) and to ~/.codenest/agents.json, which the
 * CodeNest extension shows in the agents area in place of an agent that is still on its way.
 */
object AgentDownloads {
    private const val TAG = "CodeNest/Agents"
    private const val GIVE_UP_MS = 60 * 60_000L
    private const val CONNECTIONS = 12
    private const val PIECE = 2L shl 20
    const val GUEST_DIR = "/root/.codenest/downloads"

    /** The agents shown in the agents area: their name there, by extension id. */
    val NAMES = linkedMapOf("google.google-antigravity" to "Antigravity", "anthropic.claude-code" to "Claude Code")

    enum class Step { WAITING, DOWNLOADING, OFFLINE, INSTALLING, READY, FAILED }
    class Progress(val id: String, val step: Step, val done: Long = 0, val total: Long = 0, val speed: Long = 0) {
        val name get() = NAMES[id] ?: id
        val percent get() = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
    }

    class Release(val version: String, val url: String, val sha256Url: String?, val iconUrl: String?)

    @Volatile var listener: ((Progress) -> Unit)? = null
    private val now = LinkedHashMap<String, Progress>()

    private fun dir(ctx: Context) = File(LinuxEnvironment.userHomeDir(ctx), ".codenest/downloads")
    private fun icon(ctx: Context, id: String) = File(LinuxEnvironment.userHomeDir(ctx), ".codenest/agents/$id.png")

    /** The newest release of an extension. Those with a build for each platform have one of our own; the others only a common one. */
    fun newest(id: String): Release {
        val path = id.replace('.', '/')
        val json = JSONObject(try { Updates.fetch("https://open-vsx.org/api/$path/linux-arm64") }
            catch (e: FileNotFoundException) { Updates.fetch("https://open-vsx.org/api/$path") })
        val files = json.getJSONObject("files")
        fun url(name: String) = files.optString(name).takeIf { it.startsWith("https://") }
        return Release(json.getString("version"), url("download") ?: throw IllegalStateException("no download for $id"), url("sha256"), url("icon"))
    }

    @Synchronized fun report(ctx: Context, p: Progress) {
        if (now[p.id]?.step != p.step) Log.i(TAG, "📦 [State Update]: ${p.name} ${now[p.id]?.step} -> ${p.step} (${p.done} of ${p.total} bytes)")
        now[p.id] = p
        runCatching {
            val f = File(LinuxEnvironment.userHomeDir(ctx), ".codenest/agents.json")
            f.parentFile?.mkdirs()
            val all = JSONObject()
            for ((id, s) in now) all.put(id, JSONObject().put("step", s.step.name.lowercase())
                .put("done", s.done).put("total", s.total).put("percent", s.percent).put("speed", s.speed))
            val tmp = File(f.parentFile, ".agents.json.tmp")
            tmp.writeText(all.toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }.onFailure { Log.e(TAG, "🛑 [report]: cannot write agents.json", it) }
        listener?.invoke(p)
    }

    /** The agents' logos for the agents area (a few KB each, once). */
    fun fetchIcon(ctx: Context, id: String, release: Release) {
        val f = icon(ctx, id)
        if (f.isFile || release.iconUrl == null) return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, ".${f.name}.tmp")
            open(release.iconUrl).run { try { inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } } } finally { disconnect() } }
            tmp.renameTo(f)
            Log.i(TAG, "✅ [fetchIcon]: $id ${f.length()} bytes")
        }.onFailure { Log.e(TAG, "🛑 [fetchIcon]: $id", it) }
    }

    /**
     * Downloads an extension and returns its file, checked and ready to install. A lost connection
     * is waited for, up to an hour, and the download goes on where it stopped. Null when Open VSX
     * does not answer as expected: the caller then uses code-server's own download.
     */
    fun download(ctx: Context, id: String, show: Boolean, cancelled: () -> Boolean): File? {
        Log.i(TAG, "🚀 [download]: $id")
        val dir = dir(ctx).apply { mkdirs() }
        var release: Release? = null
        var lastBytes = System.currentTimeMillis()
        var had = 0L; var known = 0L // of the file, for the messages while there is no connection
        var checksumTries = 0
        while (!cancelled()) {
            try {
                val r = release ?: newest(id).also { release = it }
                if (show) fetchIcon(ctx, id, r)
                val part = File(dir, "$id-${r.version}.part")
                dir.listFiles()?.filter { it.name.startsWith("$id-") && !it.name.startsWith(part.name) }?.forEach { it.delete() } // of an older version
                fetchFile(r.url, part, cancelled) { done, total, speed ->
                    if (done > had) lastBytes = System.currentTimeMillis()
                    had = done; known = total
                    if (show) report(ctx, Progress(id, Step.DOWNLOADING, done, total, speed))
                }
                if (cancelled()) return null
                if (!checksumOk(part, r)) {
                    part.delete()
                    if (++checksumTries >= 3) return null
                    continue
                }
                val file = File(dir, "$id-${r.version}.vsix")
                if (!part.renameTo(file)) throw IllegalStateException("cannot rename ${part.name}")
                Log.i(TAG, "✅ [download]: $id ${r.version}, ${file.length()} bytes")
                return file
            } catch (e: IOException) {
                if (e is FileNotFoundException || System.currentTimeMillis() - lastBytes > GIVE_UP_MS) {
                    Log.e(TAG, "🛑 [download]: $id given up", e)
                    return null
                }
                Log.w(TAG, "⚠️ [download]: $id interrupted (${e.javaClass.simpleName}: ${e.message}), going on in 5 s")
                if (show) report(ctx, Progress(id, if (online(ctx)) Step.WAITING else Step.OFFLINE, had, known))
                Thread.sleep(5000)
            } catch (e: InterruptedException) {
                return null
            } catch (e: Exception) {
                Log.e(TAG, "🛑 [download]: $id failed", e)
                return null
            }
        }
        return null
    }

    private fun online(ctx: Context) = ctx.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null

    private fun open(url: String, from: Long = -1, to: Long = 0): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 15_000
        setRequestProperty("User-Agent", "CodeNest")
        setRequestProperty("Accept-Encoding", "identity") // the real length, for the progress
        if (from >= 0) setRequestProperty("Range", "bytes=$from-$to")
    }

    /**
     * Downloads (the rest of) [url] into [part], over [CONNECTIONS] connections: on a weak Wi-Fi
     * one connection to Open VSX's servers gets only a fraction of what the line can carry. The
     * file is fetched in pieces; those already here are listed in a file next to it, so that an
     * interrupted download goes on. Tells the progress twice a second. Returns the full size.
     */
    private fun fetchFile(url: String, part: File, cancelled: () -> Boolean, tell: (Long, Long, Long) -> Unit): Long {
        // The first byte: the full size, and the address behind Open VSX's redirect.
        val first = open(url, 0, 0)
        val (total, real) = try {
            val code = first.responseCode
            if (code == 404) throw FileNotFoundException(url)
            if (code == 200) throw IllegalStateException("${first.url.host} does not send pieces")
            if (code != 206) throw IOException("HTTP $code")
            first.getHeaderField("Content-Range").substringAfter('/').toLong() to first.url.toString()
        } finally {
            first.disconnect()
        }
        val list = File(part.path + "s")
        val count = ((total + PIECE - 1) / PIECE).toInt()
        fun size(i: Int) = minOf(PIECE, total - i * PIECE)
        val have = if (part.length() == total) runCatching { list.readLines().mapNotNull { it.toIntOrNull() }.filter { it < count }.toSet() }.getOrDefault(emptySet()) else emptySet()
        if (have.isEmpty()) list.delete()
        val todo = ConcurrentLinkedQueue((0 until count).filter { it !in have })
        val done = AtomicLong(have.sumOf { size(it) })
        val left = AtomicInteger(count - have.size)
        val lastBytes = AtomicLong(System.nanoTime())
        val failure = AtomicReference<IOException?>()
        Log.i(TAG, "🚀 [fetchFile]: ${URL(real).host}, ${done.get()} of $total bytes here, $CONNECTIONS connections")
        tell(done.get(), total, 0)
        RandomAccessFile(part, "rw").use { file ->
            file.setLength(total)
            val stop = AtomicBoolean(false)
            val workers = List(minOf(CONNECTIONS, count)) {
                Thread({
                    val buffer = ByteArray(1 shl 16)
                    while (!stop.get()) {
                        val i = todo.poll() ?: if (left.get() == 0) break else { Thread.sleep(200); continue }
                        var got = 0L
                        try {
                            val c = open(real, i * PIECE, i * PIECE + size(i) - 1)
                            if (c.responseCode != 206) { c.disconnect(); throw IOException("HTTP ${c.responseCode}") }
                            c.inputStream.use { input ->
                                while (got < size(i) && !stop.get()) {
                                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), size(i) - got).toInt())
                                    if (n < 0) throw IOException("connection closed")
                                    file.channel.write(ByteBuffer.wrap(buffer, 0, n), i * PIECE + got)
                                    got += n
                                    done.addAndGet(n.toLong())
                                    lastBytes.set(System.nanoTime())
                                }
                            }
                            if (got == size(i)) {
                                synchronized(list) { list.appendText("$i\n") }
                                left.decrementAndGet()
                            }
                        } catch (e: IOException) { // this piece again, by whichever connection is free
                            done.addAndGet(-got)
                            todo.add(i)
                            failure.set(e)
                            runCatching { Thread.sleep(1000) }
                        }
                    }
                }, "codenest-download-$it").apply { isDaemon = true; start() }
            }
            try {
                var told = System.nanoTime()
                var toldDone = done.get()
                var speed = 0.0
                while (left.get() > 0 && !cancelled()) {
                    Thread.sleep(500)
                    val t = System.nanoTime()
                    val d = done.get()
                    if (t - lastBytes.get() > 20_000_000_000L) throw failure.get() ?: IOException("no data for 20 s")
                    val s = maxOf(0.0, (d - toldDone) * 1e9 / (t - told))
                    speed = if (speed == 0.0) s else speed * 0.8 + s * 0.2
                    told = t; toldDone = d
                    tell(d, total, speed.toLong())
                }
            } finally {
                stop.set(true)
                workers.forEach { runCatching { it.join(3000) } }
            }
        }
        if (!cancelled()) list.delete()
        return total
    }

    private fun checksumOk(f: File, r: Release): Boolean {
        val wanted = r.sha256Url?.let { Regex("[0-9a-fA-F]{64}").find(Updates.fetch(it))?.value?.lowercase() }
        if (wanted == null) { Log.w(TAG, "⚠️ [checksumOk]: Open VSX gives none"); return true }
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(1 shl 17); while (true) { val n = s.read(b); if (n < 0) break; d.update(b, 0, n) } }
        val ok = d.digest().joinToString("") { "%02x".format(it) } == wanted
        if (ok) Log.i(TAG, "✅ [checksumOk]: ${f.name}") else Log.e(TAG, "🛑 [checksumOk]: ${f.name} is damaged")
        return ok
    }

    /**
     * Antigravity's package with its panel in the right side bar (see
     * [LinuxEnvironment.ensureAntigravityOnRight]) from the start, so that it appears in its place
     * in the open editor, without a reload. The file is left as it is when that does not work.
     */
    fun putOnRight(vsix: File, container: String) {
        val manifest = "extension/package.json"
        val tmp = File(vsix.path + ".tmp")
        try {
            ZipFile(vsix).use { zip ->
                val json = JSONObject(zip.getInputStream(zip.getEntry(manifest)).use { it.readBytes().toString(Charsets.UTF_8) })
                if (!moveToRight(json, container)) return
                // Hidden while its own program is still downloading (AgentWait in extension.js).
                val views = json.getJSONObject("contributes").optJSONObject("views")?.optJSONArray(container)
                for (i in 0 until (views?.length() ?: 0)) views!!.getJSONObject(i).run { if (!has("when")) put("when", "!codenest.antigravityOnItsWay") }
                ZipOutputStream(tmp.outputStream().buffered(1 shl 16)).use { out ->
                    for (e in zip.entries()) {
                        out.putNextEntry(ZipEntry(e.name))
                        if (e.name == manifest) out.write(json.toString(2).toByteArray()) else zip.getInputStream(e).use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
            }
            if (!tmp.renameTo(vsix)) throw IllegalStateException("cannot replace ${vsix.name}")
            Log.i(TAG, "✅ [putOnRight]: ${vsix.name}")
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [putOnRight]: ${vsix.name} left as it is", e)
            tmp.delete()
        }
    }

    /** Moves a view container of an extension manifest from the left bar to the right side bar. */
    fun moveToRight(manifest: JSONObject, container: String): Boolean {
        val containers = manifest.optJSONObject("contributes")?.optJSONObject("viewsContainers") ?: return false
        val left = containers.optJSONArray("activitybar") ?: return false
        val (move, keep) = (0 until left.length()).map { left.getJSONObject(it) }.partition { it.optString("id") == container }
        if (move.isEmpty()) return false
        val right = containers.optJSONArray("secondarySidebar") ?: JSONArray()
        move.forEach { right.put(it) }
        containers.put("secondarySidebar", right)
        if (keep.isEmpty()) containers.remove("activitybar") else containers.put("activitybar", JSONArray(keep))
        return true
    }
}
