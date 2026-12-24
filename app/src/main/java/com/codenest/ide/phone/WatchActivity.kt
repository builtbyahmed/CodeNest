package com.codenest.ide.phone

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.codenest.ide.R
import java.io.DataInputStream
import java.net.Socket
import kotlin.math.abs

/**
 * "Watch the agent": the agents' hidden screen ([HiddenScreen]) at full size, as an ordinary phone
 * screen: the phone's status bar above it, and "Stop agent" where the navigation buttons are.
 * Only a picture: touching it does nothing. ✕ goes back to where the owner was.
 */
class WatchActivity : Activity() {
    private val logTag = "CodeNest/Watch"
    private lateinit var topBar: View
    private lateinit var page: View
    private lateinit var picture: ImageView
    private lateinit var note: TextView
    @Volatile private var socket: Socket? = null
    /** Changes whenever the page opens or closes, so an older follower ends by itself. */
    @Volatile private var round = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(logTag, "⚙️ [onCreate]: watch the agent")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        topBar = View(this)
        picture = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = getString(R.string.watch_title) }
        note = TextView(this).apply {
            setText(R.string.watch_nothing)
            textSize = 16f
            gravity = Gravity.CENTER
            val side = (32 * resources.displayMetrics.density).toInt()
            setPadding(side, 0, side, 0)
            setTextColor(getColor(R.color.cn_text_dim))
        }
        val stop = TextView(this).apply {
            setText(R.string.watch_stop)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(200, 40, 40))
            setOnClickListener { stopAgent(it) }
        }
        val frame = FrameLayout(this).apply { addView(picture); addView(note, FrameLayout.LayoutParams(-1, -1)) }
        page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.cn_bg_dark))
            addView(topBar, LinearLayout.LayoutParams(-1, statusBar(context)))
            addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(stop, LinearLayout.LayoutParams(-1, strip(context)))
        }
        val root = FrameLayout(this).apply { addView(page) }
        val size = AgentBubble.size(this)
        lateinit var bubble: View
        var bx = 0f; var by = 0f
        bubble = AgentBubble.button(this, "✕", R.string.watch_close, { x, y ->
            bx = x.toFloat(); by = y.toFloat()
            if (root.childCount > 1) { bubble.x = bx; bubble.y = by }
        }) {
            Log.i(logTag, "👆 [Trigger]: close, back to where the owner was")
            finishAndRemoveTask()
        }
        root.addView(bubble, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.LEFT))
        bubble.x = bx; bubble.y = by
        setContentView(root)
        fullScreen()
    }

    /** Behind the status bar, and without the navigation buttons: "Stop agent" takes their place. */
    private fun fullScreen() {
        if (Build.VERSION.SDK_INT < 30) return // phone control needs Android 11
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.navigationBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) fullScreen()
    }

    private fun stopAgent(button: View) {
        Log.i(logTag, "👆 [Trigger]: Stop agent")
        button.isEnabled = false
        PhoneControl.stopAgent(this) { ok, on ->
            runOnUiThread {
                Log.i(logTag, "📦 [Stop]: confirmed=$ok, phone control on=$on")
                button.isEnabled = true
                if (!ok) return@runOnUiThread // PhoneControl says what to do; Stop can be pressed again
                Toast.makeText(applicationContext, if (on) R.string.watch_stopped_on else R.string.watch_stopped, Toast.LENGTH_LONG).show()
                finishAndRemoveTask()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AgentBubble.watching(this, true)
        val mine = ++round
        Thread({ follow(mine) }, "watch").start()
    }

    override fun onStop() {
        super.onStop()
        AgentBubble.watching(this, false)
        round++
        val s = socket
        Thread { runCatching { s?.close() } }.start()
    }

    private fun follow(mine: Int) {
        while (mine == round) {
            try {
                PhoneControl.openWatch(this).use { s ->
                    if (mine != round) return
                    socket = s
                    Log.i(logTag, "✅ [follow]: connected")
                    val input = DataInputStream(s.getInputStream().buffered())
                    while (mine == round) {
                        val n = input.readInt()
                        if (n < 0) continue // still here, nothing new
                        if (n > 8 * 1024 * 1024) throw IllegalStateException("bad picture")
                        val data = ByteArray(n).also { input.readFully(it) }
                        show(if (n == 0) null else BitmapFactory.decodeByteArray(data, 0, n), R.string.watch_nothing)
                    }
                }
            } catch (e: Exception) {
                if (mine != round) return
                Log.e(logTag, "🛑 [follow]: ${e.message}")
                show(null, R.string.watch_off)
                Thread.sleep(2000)
            }
        }
    }

    private fun show(b: Bitmap?, text: Int) = runOnUiThread {
        if (isDestroyed) return@runOnUiThread
        picture.setImageBitmap(b)
        note.setText(text)
        note.visibility = if (b == null) View.VISIBLE else View.GONE
        if (b != null && picture.width > 0 && picture.height > 0) {
            // The same shape but for a rounded pixel or two: no thin lines at the edges then.
            val off = abs(b.height * picture.width / b.width - picture.height)
            picture.scaleType = if (off <= picture.height / 40) ImageView.ScaleType.FIT_XY else ImageView.ScaleType.FIT_CENTER
        }
        // The status bar takes the colour of the app below it, as on any phone screen.
        val color = b?.getPixel(b.width / 2, 1) ?: getColor(R.color.cn_bg_dark)
        page.setBackgroundColor(color)
        if (Build.VERSION.SDK_INT >= 30) {
            val dark = if (Color.luminance(color) > 0.5f) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0
            window.insetsController?.setSystemBarsAppearance(dark, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS)
        }
    }

    companion object {
        @SuppressLint("DiscouragedApi", "InternalInsetResource")
        private fun bar(ctx: Context, name: String): Int {
            val id = ctx.resources.getIdentifier(name, "dimen", "android")
            return if (id > 0) ctx.resources.getDimensionPixelSize(id) else 0
        }

        private fun statusBar(ctx: Context) = bar(ctx, "status_bar_height")
        /** Where the navigation buttons are; phones that use gestures have only a thin line there. */
        private fun strip(ctx: Context) = maxOf(bar(ctx, "navigation_bar_height"), (48 * ctx.resources.displayMetrics.density).toInt())

        /** What the hidden screen leaves free, so that it fills this page exactly. */
        fun barsPx(ctx: Context) = statusBar(ctx) + strip(ctx)
    }
}
