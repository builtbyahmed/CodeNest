package com.codenest.ide

import android.content.Context
import android.util.Log
import java.io.File
import java.security.SecureRandom

/**
 * The random password that protects the local code-server.
 *
 * code-server listens on 127.0.0.1, which every app on the phone can reach. With
 * this secret, only CodeNest can get in: it is generated once, kept in the app's
 * private storage (other apps cannot read it; Android enforces this), and fed to
 * the editor automatically, so the user never types or sees it.
 *
 * Kept outside the rootfs so it survives app updates and rootfs re-extraction,
 * which keeps the WebView's login cookie valid across them.
 */
object ServerSecret {

    private const val TAG = "CodeNest/Secret"
    private const val FILE_NAME = "server.secret"
    private const val LENGTH = 40
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    @Volatile private var cached: String? = null

    fun get(ctx: Context): String {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val file = File(ctx.filesDir, FILE_NAME)
            val existing = runCatching { file.readText().trim() }.getOrNull()
            val secret = if (existing != null && existing.length >= LENGTH) {
                Log.i(TAG, "🔐 [get]: using stored secret")
                existing
            } else {
                Log.i(TAG, "⚙️ [get]: generating a new secret")
                val rng = SecureRandom()
                val fresh = String(CharArray(LENGTH) { ALPHABET[rng.nextInt(ALPHABET.length)] })
                file.writeText(fresh)
                ownerOnly(file)
                Log.i(TAG, "✅ [get]: secret stored (owner-only)")
                fresh
            }
            cached = secret
            return secret
        }
    }

    /** Belt and braces: filesDir is already private, but drop group/other bits too. */
    fun ownerOnly(file: File) {
        file.setReadable(false, false); file.setReadable(true, true)
        file.setWritable(false, false); file.setWritable(true, true)
    }
}
