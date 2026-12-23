package com.codenest.ide.phone

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.codenest.ide.R

/**
 * "Manual connection": the way out when the automatic setup fails on some phone. Nothing here
 * depends on notifications, mDNS or a port search: the user types what Android shows, or starts
 * the helper from a computer over the cable. Pairing and connecting use the same code as the
 * automatic way ([PhoneControl]).
 */
class ManualAdbActivity : Activity() {
    private val tag = "CodeNest/Manual"
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var checks: TextView
    /** The latest outcome, for "Copy the details". */
    private var last = ""
    private val buttons = mutableListOf<Button>()

    private val refresh = object : Runnable {
        override fun run() {
            Thread {
                val text = PhoneControl.checklist(this@ManualAdbActivity)
                ui.post { if (!isDestroyed) checks.text = text }
            }.start()
            ui.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(tag, "⚙️ [onCreate]: manual connection page")
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(col) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            }
            insets
        }
        col.setPadding(dp(20), dp(16), dp(20), dp(24))

        col.text(R.string.manual_title, 22f)
        col.text(R.string.manual_intro, 14f, dim = true)
        checks = col.text(null, 15f)

        col.text(R.string.manual_phone_title, 18f, top = 20)
        col.text(R.string.manual_phone_steps, 14f)
        col.button(R.string.manual_open_dev) { openDeveloperOptions() }
        val pairPort = col.input(R.string.manual_pair_port, 5)
        val code = col.input(R.string.manual_pair_code, 6)
        lateinit var pairResult: TextView
        col.button(R.string.manual_pair) {
            work(pairResult, R.string.manual_pairing) { done -> PhoneControl.manualPair(this, number(pairPort), code.text.toString().trim(), done) }
        }
        pairResult = col.result()
        col.text(R.string.manual_connect_steps, 14f, top = 12)
        val port = col.input(R.string.manual_connect_port, 5)
        lateinit var connectResult: TextView
        col.button(R.string.manual_connect) {
            work(connectResult, R.string.manual_connecting) { done -> PhoneControl.manualConnect(this, number(port), done) }
        }

        connectResult = col.result()

        col.text(R.string.manual_cable_title, 18f, top = 24)
        col.text(R.string.manual_cable_steps, 14f)
        lateinit var cableResult: TextView
        lateinit var command: TextView
        col.button(R.string.manual_cable_copy) {
            work(cableResult, R.string.manual_cable_preparing) { done ->
                PhoneControl.prepareCable(this) { ok, text ->
                    if (ok) ui.post { command.text = PhoneControl.CABLE_COMMAND; copy(PhoneControl.CABLE_COMMAND) }
                    done(ok, text)
                }
            }
        }
        cableResult = col.result()
        command = col.text(null, 14f).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textDirection = View.TEXT_DIRECTION_LTR
            setTextIsSelectable(true)
        }
        col.button(R.string.manual_copy_report, top = 24) { copy(PhoneControl.report(this) + "\n" + last) }
        setContentView(scroll)
    }

    override fun onStart() { super.onStart(); ui.post(refresh) }
    override fun onStop() { super.onStop(); ui.removeCallbacks(refresh) }

    /** Runs one step in the background; its outcome is shown in [result], under the button. */
    private fun work(result: TextView, busy: Int, step: ((Boolean, String) -> Unit) -> Unit) {
        Log.i(tag, "👆 [Trigger]: ${getString(busy)}")
        result.text = getString(busy)
        buttons.forEach { it.isEnabled = false }
        step { ok, text ->
            Log.i(tag, "📦 [step]: ok=$ok $text")
            ui.post {
                last = (if (ok) "✅ " else "❌ ") + text
                result.text = last
                buttons.forEach { it.isEnabled = true }
            }
        }
    }

    private fun openDeveloperOptions() {
        Log.i(tag, "👆 [Trigger]: open settings")
        // In split screen the settings open in the other half, next to this page.
        val i = PhoneControl.settingsIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        runCatching { startActivity(i) }.onFailure {
            Log.e(tag, "🛑 [openDeveloperOptions]: failed, opening Settings", it)
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CodeNest", text))
        android.widget.Toast.makeText(this, R.string.manual_copied, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun number(e: EditText) = e.text.toString().trim().toIntOrNull() ?: -1
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun LinearLayout.add(v: View, top: Int) =
        addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })

    private fun LinearLayout.text(id: Int?, size: Float, dim: Boolean = false, top: Int = 8) = TextView(context).also {
        if (id != null) it.setText(id)
        it.textSize = size
        it.setTextColor(getColor(if (dim) R.color.cn_text_dim else R.color.cn_text))
        add(it, top)
    }

    private fun LinearLayout.input(hint: Int, max: Int) = EditText(context).also {
        it.setHint(hint)
        it.inputType = InputType.TYPE_CLASS_NUMBER
        it.filters = arrayOf(android.text.InputFilter.LengthFilter(max))
        it.setTextColor(getColor(R.color.cn_text))
        it.setHintTextColor(getColor(R.color.cn_text_dim))
        add(it, 4)
    }

    private fun LinearLayout.result() = text(null, 15f, top = 2).apply { setTextIsSelectable(true) }

    private fun LinearLayout.button(label: Int, top: Int = 4, click: () -> Unit) = Button(context).also {
        it.setText(label)
        it.isAllCaps = false
        it.setOnClickListener { click() }
        buttons.add(it)
        add(it, top)
    }
}
