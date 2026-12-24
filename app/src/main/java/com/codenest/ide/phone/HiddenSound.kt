package com.codenest.ide.phone

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.VolumeShaper
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

/**
 * Keeps the hidden screen silent. Android has one loudspeaker for every display, so a video on the
 * agent's screen would be heard by the owner. While nobody watches, the sound of the apps there goes
 * to a loop inside Android that nothing listens to. The apps play on and notice nothing.
 *
 * It is an audio policy that belongs to this process: if the helper ends for any reason, Android
 * removes it, so an app can never stay silent for ever. The policy counts for players made after it;
 * one that already exists (a video that goes on when "Watch the agent" closes) is faded to nothing,
 * the way Android itself fades players, and gets its sound back afterwards.
 */
@SuppressLint("PrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal object HiddenSound {
    private const val TICK_MS = 500L
    /** An app that was just asked to open is silent from before its first sound. */
    private const val EXPECTED_MS = 10_000L
    private const val FIRST_APP_UID = 10_000
    /** Android keeps 1 to 15 for itself and uses the first few. */
    private const val SHAPER = 12

    private lateinit var ctx: Context
    private lateinit var log: (String) -> Unit
    /** The packages on the hidden screen, and those the owner sees on their own. */
    private lateinit var apps: () -> Pair<Set<String>, Set<String>>
    private var handler: Handler? = null
    private val audio get() = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val uids = HashMap<String, Int>()
    private val expected = HashMap<Int, Long>()
    private var muted = emptySet<Int>()
    private var policy: Any? = null
    /** Android uses the silent loop only while something is at its other end; what arrives there is dropped. */
    private var sink: AudioRecord? = null
    /** Players that existed before the policy: identifier to app. */
    private val faded = HashMap<Int, Int>()
    private var watchers = 0
    /** This Android does not let the shell identity set a policy: [fade] has to do. */
    private var noPolicy = false

    fun start(context: Context, logger: (String) -> Unit, where: () -> Pair<Set<String>, Set<String>>) {
        ctx = context
        log = logger
        apps = where
        handler = Handler(HandlerThread("hidden-sound").apply { start() }.looper)
        // A player is known here when the app makes it, before its first sound.
        runCatching {
            audio.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
                    if (muted.isNotEmpty() || faded.isNotEmpty()) runCatching { fade() }.onFailure { log("⚠️ [sound]: $it") }
                }
            }, handler)
        }.onFailure { log("⚠️ [sound]: playback changes: $it") }
    }

    /** The hidden screen opened: follow which apps are on it, until it is closed and silent. */
    fun follow() { handler?.let { it.removeCallbacks(tick); it.post(tick) } }

    /** [pkg] is about to open on the hidden screen. Returns when its sound is off. */
    fun expect(pkg: String) {
        val h = handler ?: return
        val done = java.util.concurrent.CountDownLatch(1)
        h.post {
            runCatching { uid(pkg)?.let { expected[it] = SystemClock.elapsedRealtime() + EXPECTED_MS } }
            h.removeCallbacks(tick)
            tick.run()
            done.countDown()
        }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** The owner opened (true) or closed "Watch the agent": only then the hidden screen is heard. */
    fun watching(on: Boolean) {
        handler?.post {
            watchers = (watchers + if (on) 1 else -1).coerceAtLeast(0)
            log("📦 [sound]: watched by $watchers")
            handler?.removeCallbacks(tick)
            tick.run()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val open = try { update() } catch (t: Throwable) { log("⚠️ [sound]: $t"); true }
            if (open || muted.isNotEmpty() || expected.isNotEmpty() || faded.isNotEmpty()) handler?.postDelayed(this, TICK_MS)
        }
    }

    /** Returns whether an app is on the hidden screen. */
    private fun update(): Boolean {
        val (there, owners) = apps()
        val now = SystemClock.elapsedRealtime()
        expected.values.removeAll { it < now }
        val hidden = there.mapNotNull { uid(it) }.toSet()
        val seen = owners.mapNotNull { uid(it) }.toSet()
        val left = muted - hidden - expected.keys
        // An app that left the hidden screen but still plays (music in the background) stays silent until
        // it stops, or until the owner opens it.
        val playing = if (left.isEmpty()) emptySet() else left intersect playing()
        val want = (if (watchers > 0) emptySet() else hidden + expected.keys) + playing - seen
        if (want != muted) {
            // Silence is at once, the policy takes a moment. The other way round the policy goes first.
            if ((want - muted).isNotEmpty()) { muted = muted + want; fade() }
            route(want)
        }
        fade()
        return hidden.isNotEmpty()
    }

    private val player by lazy { Class.forName("android.media.AudioPlaybackConfiguration") }
    private val owner by lazy { player.getMethod("getClientUid") }
    private val number by lazy { player.getMethod("getPlayerInterfaceId") }

    private fun playing(): Set<Int> {
        val active = player.getMethod("isActive")
        return audio.activePlaybackConfigurations.filter { active.invoke(it) == true }.map { owner.invoke(it) as Int }.toSet()
    }

    private fun fade() {
        if (muted.isEmpty() && faded.isEmpty()) return
        val there = audio.activePlaybackConfigurations.associateBy { number.invoke(it) as Int } // the shell identity gets paused ones too
        faded.keys.retainAll(there.keys)
        for ((n, p) in there) {
            val uid = owner.invoke(p) as Int
            val silent = uid in muted
            if (silent == (n in faded)) continue
            // Noted first: a player that refuses is not asked again every time.
            if (silent) faded[n] = uid else faded.remove(n)
            runCatching { shape(p, silent) }
                .onSuccess { log("📦 [sound]: player $n of $uid ${if (silent) "silent" else "heard again"}") }
                .onFailure { log("⚠️ [sound]: player $n: ${it.cause ?: it}") }
        }
    }

    /** A volume curve on top of the app's own volume: down to nothing, or taken away again. */
    private fun shape(config: Any, silent: Boolean) {
        val curve = VolumeShaper.Configuration.Builder()
        VolumeShaper.Configuration.Builder::class.java.getMethod("setId", Int::class.java).invoke(curve, SHAPER)
        curve.setCurve(floatArrayOf(0f, 1f), floatArrayOf(1f, 0f)).setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_LINEAR).setDuration(20)
        val operations = Class.forName("android.media.VolumeShaper\$Operation\$Builder")
        val operation = if (silent) operations.getConstructor(VolumeShaper.Operation::class.java).newInstance(VolumeShaper.Operation.PLAY)
            .also { operations.getMethod("createIfNeeded").invoke(it) }
        else operations.getConstructor().newInstance().also { operations.getMethod("terminate").invoke(it) }
        val proxy = player.getMethod("getPlayerProxy").invoke(config)!!
        proxy.javaClass.getMethod("applyVolumeShaper", VolumeShaper.Configuration::class.java, VolumeShaper.Operation::class.java)
            .invoke(proxy, curve.build(), operations.getMethod("build").invoke(operation))
    }

    private fun uid(pkg: String): Int? = uids[pkg] ?: runCatching { ctx.packageManager.getPackageUid(pkg, 0) }.getOrNull()
        ?.takeIf { it % 100_000 >= FIRST_APP_UID }?.also { uids[pkg] = it }

    /** The new policy comes before the old one goes, so nothing is heard in between. */
    private fun route(want: Set<Int>) {
        val old = policy
        val oldSink = sink
        sink = null
        try {
            policy = if (want.isEmpty() || noPolicy) null else register(want)
            log("📦 [sound]: silent apps: ${want.ifEmpty { "none" }}")
        } catch (t: Throwable) {
            noPolicy = true
            policy = null
            log("⚠️ [sound]: no audio policy on this phone, only fading: ${t.cause ?: t}")
        }
        muted = want
        oldSink?.let { runCatching { it.stop() }; runCatching { it.release() } }
        if (old != null) runCatching {
            AudioManager::class.java.getMethod("unregisterAudioPolicy", old.javaClass).invoke(audio, old)
        }.onFailure { log("🛑 [sound]: unregister: ${it.cause ?: it}") }
    }

    private fun register(uids: Set<Int>): Any {
        val base = "android.media.audiopolicy"
        val rules = Class.forName("$base.AudioMixingRule\$Builder")
        val rule = rules.getConstructor().newInstance()
        // MIX_ROLE_PLAYERS, where the phone's Android has roles
        runCatching { rules.getMethod("setTargetMixRole", Int::class.java).invoke(rule, 0) }
        val add = rules.getMethod("addMixRule", Int::class.java, Any::class.java)
        for (u in uids) add.invoke(rule, 4, u) // RULE_MATCH_UID
        val ruleType = Class.forName("$base.AudioMixingRule")
        val mixes = Class.forName("$base.AudioMix\$Builder")
        val mix = mixes.getConstructor(ruleType).newInstance(rules.getMethod("build").invoke(rule))
        mixes.getMethod("setFormat", AudioFormat::class.java).invoke(mix, AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
        mixes.getMethod("setRouteFlags", Int::class.java).invoke(mix, 2) // ROUTE_FLAG_LOOP_BACK: not on the loudspeaker
        val policies = Class.forName("$base.AudioPolicy\$Builder")
        val builder = policies.getConstructor(Context::class.java).newInstance(ctx)
        val silent = mixes.getMethod("build").invoke(mix)
        policies.getMethod("addMix", Class.forName("$base.AudioMix")).invoke(builder, silent)
        val p = policies.getMethod("build").invoke(builder)!!
        val status = AudioManager::class.java.getMethod("registerAudioPolicy", p.javaClass).invoke(audio, p) as Int
        if (status != 0) error("Android refused the audio policy ($status)")
        // Without it [fade] still silences the apps, a moment later.
        runCatching {
            sink = (p.javaClass.getMethod("createAudioRecordSink", Class.forName("$base.AudioMix")).invoke(p, silent) as AudioRecord)
                .apply { startRecording() }
        }.onFailure { log("⚠️ [sound]: silent loop: ${it.cause ?: it}") }
        return p
    }
}
