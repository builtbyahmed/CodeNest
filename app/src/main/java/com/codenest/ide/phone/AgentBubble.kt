package com.codenest.ide.phone

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import com.codenest.ide.R
import kotlin.math.abs

/**
 * The round 👀 button over the owner's apps while the agents' hidden screen is open: a tap opens
 * [WatchActivity], which shows the same button as ✕, in the same place. It can be dragged.
 * Needs Android's "Appear on top" permission; without it only the panel's button is there.
 */
@SuppressLint("StaticFieldLeak") // the application context only
object AgentBubble {
    private const val TAG = "CodeNest/Bubble"
    private val ui = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var open = false
    private var watching = false

    /** Top left corner on the screen; -1 until it was placed for the first time. */
    private var x = -1
    private var y = -1

    fun allowed(ctx: Context) = Settings.canDrawOverlays(ctx)

    /** The hidden screen opened or closed. */
    fun screen(ctx: Context, isOpen: Boolean) = ui.post {
        if (open != isOpen) Log.i(TAG, "📦 [State Update]: hidden screen open=$isOpen")
        open = isOpen
        update(ctx.applicationContext)
    }

    /** The watch page has a button of its own while it is on the screen. */
    fun watching(ctx: Context, on: Boolean) {
        watching = on
        update(ctx.applicationContext)
    }

    /** The permission may have been given or taken back. */
    fun refresh(ctx: Context) = ui.post { update(ctx.applicationContext) }

    private fun update(app: Context) {
        val wanted = open && !watching && allowed(app)
        if (wanted == (view != null)) return
        val wm = app.getSystemService(WindowManager::class.java)
        if (!wanted) {
            view?.let { runCatching { wm.removeView(it) } }
            view = null
            Log.i(TAG, "📦 [update]: bubble hidden")
            return
        }
        val size = size(app)
        val p = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= 30) p.fitInsetsTypes = 0
        p.title = "CodeNest bubble"
        val v = button(app, "👀", R.string.watch_title, { nx, ny ->
            p.x = nx; p.y = ny
            view?.let { runCatching { wm.updateViewLayout(it, p) } }
        }) {
            Log.i(TAG, "👆 [Trigger]: bubble tapped, opening the agent's screen")
            runCatching { app.startActivity(Intent(app, WatchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { Log.e(TAG, "🛑 [update]: cannot open the watch page", it) }
        }
        p.x = x; p.y = y
        try {
            wm.addView(v, p)
            view = v
            Log.i(TAG, "✅ [update]: bubble shown at $x,$y")
        } catch (e: Exception) {
            Log.e(TAG, "🛑 [update]: cannot show the bubble", e)
        }
    }

    fun size(ctx: Context) = (56 * ctx.resources.displayMetrics.density).toInt()

    private fun screenSize(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= 30) return wm.maximumWindowMetrics.bounds.let { it.width() to it.height() }
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        return m.widthPixels to m.heightPixels
    }

    /** The button itself, for the overlay and for the watch page. [place] gets every new position. */
    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    fun button(ctx: Context, sign: String, description: Int, place: (Int, Int) -> Unit, tap: () -> Unit): View {
        val size = size(ctx)
        val density = ctx.resources.displayMetrics.density
        val margin = (6 * density).toInt()
        val (w0, h0) = screenSize(ctx)
        if (x < 0) { x = w0 - size - margin; y = h0 / 3 }
        x = x.coerceIn(0, (w0 - size).coerceAtLeast(0))
        y = y.coerceIn(0, (h0 - size).coerceAtLeast(0))
        val v = TextView(ctx).apply {
            text = sign
            textSize = 24f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(Color.WHITE)
            contentDescription = ctx.getString(description)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ctx.getColor(R.color.cn_bg_dark))
                setStroke((2 * density).toInt(), ctx.getColor(R.color.cn_accent))
            }
            setOnClickListener { tap() }
        }
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downX = 0f; var downY = 0f; var fromX = 0; var fromY = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; fromX = x; fromY = y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && abs(dx) < slop && abs(dy) < slop) return@setOnTouchListener true
                    moved = true
                    val (w, h) = screenSize(ctx)
                    x = (fromX + dx.toInt()).coerceIn(0, w - size)
                    y = (fromY + dy.toInt()).coerceIn(0, h - size)
                    place(x, y)
                }
                MotionEvent.ACTION_UP -> if (moved) { // rests at the nearer side
                    val (w, _) = screenSize(ctx)
                    x = if (x + size / 2 < w / 2) margin else w - size - margin
                    place(x, y)
                } else v.performClick()
            }
            true
        }
        place(x, y)
        return v
    }
}
