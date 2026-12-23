package com.codenest.ide

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.util.AttributeSet
import android.util.Log
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * The picture of the start screen: threads weave a nest under CodeNest's egg.
 * On the first start the nest grows with the real progress of the installation;
 * on later starts it weaves itself at once. Once it is complete, a light runs
 * along the threads for as long as the screen stays.
 */
class NestView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    private val tag = "CodeNest/Nest"

    private class Thread(path: Path, val color: Int) {
        val measure = PathMeasure(path, false)
        val length = measure.length
    }

    private val egg = Path().apply {
        moveTo(54f, 28f)
        cubicTo(66.5f, 28f, 74.5f, 45f, 74.5f, 57.5f)
        arcTo(33.5f, 37f, 74.5f, 78f, 0f, 180f, false)
        cubicTo(33.5f, 45f, 41.5f, 28f, 54f, 28f)
        close()
    }
    private val prompt = Path().apply {
        moveTo(43.5f, 49.5f); lineTo(52f, 57.5f); lineTo(43.5f, 65.5f)
        moveTo(57.5f, 66f); lineTo(65.5f, 66f)
    }

    /** Behind the egg first, then the ones in front of it; in the order they appear. */
    private val threads: List<Thread> = buildList {
        add(Thread(Path().apply { moveTo(74f, 350f); quadTo(180f, 300f, 290f, 346f) }, 0xFF24493D.toInt()))
        add(Thread(Path().apply { moveTo(84f, 360f); quadTo(190f, 312f, 284f, 356f) }, 0xFF2B3440.toInt()))
        // left end, right end, depth, colour
        val front = listOf(
            listOf(352, 346, 58) to 0xFF2C6E58, listOf(362, 354, 64) to 0xFF0DBB7F,
            listOf(344, 360, 50) to 0xFF3A4656, listOf(370, 364, 72) to 0xFF5FD9AE,
            listOf(356, 370, 62) to 0xFF0A8F62, listOf(380, 372, 78) to 0xFF3A4656,
            listOf(366, 350, 84) to 0xFF0DBB7F, listOf(388, 382, 86) to 0xFF2C6E58,
            listOf(350, 366, 72) to 0xFF5FD9AE, listOf(378, 360, 94) to 0xFF0A8F62,
            listOf(394, 390, 92) to 0xFF0DBB7F,
        )
        front.forEachIndexed { i, (shape, color) ->
            val (left, right, depth) = shape.map { it.toFloat() }
            val x = 72 + (left - 344) * .62f + (i % 3) * 4
            val end = 288 - (right - 344) * .62f - (i % 2) * 5
            add(Thread(Path().apply {
                moveTo(x, left)
                cubicTo(x + 34, left + depth, end - 34, right + depth, end, right)
            }, color.toInt()))
        }
    }

    private val threadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 7f
    }
    private val eggPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val promptPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        strokeWidth = 5.2f; color = 0xFF0DBB7F.toInt()
    }
    private val part = Path()

    private var target = 1f
    private var shown = 0f
    private var lastFrame = 0L
    private var clock = 0f
    private var completeAt = -1f

    /** 0..1 while installing; 1 for "no progress to show", the nest weaves itself. */
    fun setProgress(value: Float) {
        val v = value.coerceIn(0f, 1f)
        if (v == target) return
        if (v < target) shown = min(shown, v) // an installation starts after all
        target = v
        invalidate()
    }

    /** Weaves the nest from the beginning (the start screen is shown again). */
    fun restart() {
        Log.i(tag, "⚙️ [restart]: weaving the nest")
        shown = 0f; clock = 0f; completeAt = -1f; lastFrame = 0L; target = 1f
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        // 250 dp, less on a phone held sideways so that the texts fit under it.
        val wanted = (250 * resources.displayMetrics.density).toInt()
        val height = MeasureSpec.getSize(heightSpec)
        val size = if (height > 0) min(wanted, (resources.displayMetrics.heightPixels * .46f).toInt()) else wanted
        setMeasuredDimension(min(size, MeasureSpec.getSize(widthSpec)), size)
    }

    override fun onDraw(canvas: Canvas) {
        val animate = ValueAnimator.areAnimatorsEnabled()
        val now = System.nanoTime()
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceAtMost(.05f)
        lastFrame = now
        clock += dt
        // Follows the real progress smoothly; never faster than a whole nest in 1.5 s.
        shown = if (animate) min(target, shown + dt / 1.5f) else target
        if (shown >= 1f && completeAt < 0) completeAt = clock

        val s = min(width, height) / SIDE
        canvas.save()
        canvas.translate((width - SIDE * s) / 2 - LEFT * s, (height - SIDE * s) / 2 - TOP * s)
        canvas.scale(s, s)
        threads.take(BACK).forEachIndexed { i, t -> drawThread(canvas, t, i) }
        drawEgg(canvas, if (animate) 1.6f * sin(clock * 1.9f) else 0f)
        threads.forEachIndexed { i, t -> if (i >= BACK) drawThread(canvas, t, i) }
        canvas.restore()
        if (animate && isShown) postInvalidateOnAnimation() else lastFrame = 0L
    }

    private fun drawThread(canvas: Canvas, t: Thread, index: Int) {
        val q = (shown * threads.size - index).coerceIn(0f, 1f)
        if (q <= 0f) return
        part.rewind()
        t.measure.getSegment(0f, t.length * q, part, true)
        threadPaint.color = t.color
        canvas.drawPath(part, threadPaint)
        if (completeAt < 0 || index < BACK) return
        // The light: one pass along each thread, one after the other.
        val at = ((clock - completeAt) / 2.4f - index * .09f)
        if (at <= 0f) return
        val head = (at % 1f) * 1.5f
        val from = (head - .3f).coerceIn(0f, 1f)
        val to = head.coerceIn(0f, 1f)
        if (to <= from) return
        part.rewind()
        t.measure.getSegment(t.length * from, t.length * to, part, true)
        threadPaint.color = 0x66FFFFFF
        canvas.drawPath(part, threadPaint)
    }

    private fun drawEgg(canvas: Canvas, tilt: Float) {
        canvas.save()
        canvas.translate(180f, 302f)
        canvas.scale(2.9f, 2.9f)
        canvas.rotate(tilt, 0f, 22f)
        canvas.translate(-54f, -53f)
        canvas.drawPath(egg, eggPaint)
        canvas.drawPath(prompt, promptPaint)
        canvas.restore()
    }

    private companion object {
        const val BACK = 2
        // The square of the drawing that the view shows.
        const val LEFT = 60f
        const val TOP = 224f
        const val SIDE = 240f
    }
}
