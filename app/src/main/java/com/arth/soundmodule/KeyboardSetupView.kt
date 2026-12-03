package com.arth.soundmodule

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min

/**
 * Keyboard setup & test page: connection status, a live test keyboard, velocity meter,
 * range test, pedal/bend/mod indicators, automatic troubleshooting tips and diagnostics.
 */
class KeyboardSetupView(ctx: Context, private val host: Host) : LinearLayout(ctx) {

    interface Host {
        fun setupStatus(): String
        fun setupConnected(): Boolean
        fun setupUsbDirect(): Boolean
        fun setupSetUsbDirect(on: Boolean)
        fun setupBluetooth()
        fun setupReconnect()
        fun setupBluetoothConnected(): Boolean
        fun setupDevicesSeen(): Int
        fun setupVelocityMode(): Int
        fun setupSetVelocityMode(mode: Int)
        fun setupKeyboardSize(): Int
        fun setupSetKeyboardSize(size: Int)
        fun setupDiagnostics(): String
        fun setupClose()
    }

    private val main = Handler(Looper.getMainLooper())
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun dpi(v: Float) = dp(v).toInt()
    private val cyan = Color.rgb(41, 182, 246)
    private val green = Color.rgb(105, 240, 174)
    private val red = Color.rgb(255, 110, 110)
    private val gold = Color.rgb(255, 214, 0)
    private val cardBg = Color.rgb(28, 26, 52)

    // ---- live state (main thread only)
    private val down = BooleanArray(128)
    private var lowest = -1
    private var highest = -1
    private var noteCount = 0
    private var lastVel = 0
    private var minVel = 128
    private var maxVel = 0
    private var velSum = 0
    private var sustain = false
    private var bend = 8192
    private var mod = 0
    private val monitor = ArrayDeque<String>()

    // ---- views
    private val tvStatus = TextView(ctx)
    private val tvUsb = TextView(ctx)
    private val tips = LinearLayout(ctx).apply { orientation = VERTICAL }
    private val keys = MiniKeyboard(ctx)
    private val meter = VelocityMeter(ctx)
    private val tvVel = TextView(ctx)
    private val tvIndicators = TextView(ctx)
    private val tvRange = TextView(ctx)
    private val rangeActions = LinearLayout(ctx).apply { orientation = HORIZONTAL }
    private val tvMonitor = TextView(ctx)

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(10, 10, 18))
        isClickable = true
        setPadding(dpi(16f), dpi(8f), dpi(16f), 0)

        val header = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(title("Keyboard setup & test", 22f), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(chip("↺ Reset test", false) { resetTest() })
        header.addView(chip("Done", true) { host.setupClose() })
        addView(header)

        val columns = LinearLayout(ctx).apply { orientation = HORIZONTAL }
        val left = LinearLayout(ctx).apply { orientation = VERTICAL }
        val right = LinearLayout(ctx).apply { orientation = VERTICAL }
        columns.addView(left, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dpi(12f) })
        columns.addView(right, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.3f))
        addView(ScrollView(ctx).apply { addView(columns); isVerticalScrollBarEnabled = false }, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- left: connection + troubleshooting + advanced
        left.addView(card {
            addView(label("CONNECTION"))
            tvStatus.apply { textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, dpi(4f), 0, dpi(4f)) }
            addView(tvStatus)
            tvUsb.apply { textSize = 13f; setTextColor(Color.rgb(190, 190, 210)) }
            addView(tvUsb)
            addView(LinearLayout(ctx).apply {
                orientation = HORIZONTAL
                setPadding(0, dpi(8f), 0, 0)
                addView(chip("Bluetooth…", false) { host.setupBluetooth() })
                addView(chip("Reconnect USB", false) { host.setupReconnect(); resetTest() })
                addView(chip("USB direct on/off", false) { host.setupSetUsbDirect(!host.setupUsbDirect()); refresh() })
            })
        })
        left.addView(card {
            addView(label("TROUBLESHOOTING"))
            addView(tips)
        })
        left.addView(card {
            addView(label("ADVANCED"))
            tvMonitor.apply { typeface = Typeface.MONOSPACE; textSize = 11f; setTextColor(Color.rgb(170, 170, 190)) }
            addView(tvMonitor)
            addView(LinearLayout(ctx).apply {
                orientation = HORIZONTAL
                setPadding(0, dpi(8f), 0, 0)
                addView(chip("Copy diagnostics", false) { copyDiagnostics() })
            })
        })

        // ---- right: live test
        right.addView(card {
            addView(label("LIVE TEST  ·  press any keys"))
            addView(keys, LayoutParams(LayoutParams.MATCH_PARENT, dpi(90f)).apply { topMargin = dpi(6f) })
            tvIndicators.apply { textSize = 14f; setTextColor(Color.rgb(200, 200, 215)); setPadding(0, dpi(8f), 0, 0) }
            addView(tvIndicators)
        })
        right.addView(card {
            addView(label("VELOCITY  ·  how hard each key is hit (0–127)"))
            addView(meter, LayoutParams(LayoutParams.MATCH_PARENT, dpi(26f)).apply { topMargin = dpi(6f) })
            tvVel.apply { textSize = 14f; setTextColor(Color.rgb(200, 200, 215)); setPadding(0, dpi(6f), 0, 0) }
            addView(tvVel)
        })
        right.addView(card {
            addView(label("RANGE TEST  ·  press your lowest and highest key"))
            tvRange.apply { textSize = 14f; setTextColor(Color.rgb(200, 200, 215)); setPadding(0, dpi(4f), 0, 0) }
            addView(tvRange)
            addView(rangeActions)
        })
        refresh()
    }

    // ================================================================ input from MainActivity (main thread)

    fun onMidi(status: Int, d1: Int, d2: Int) {
        when (status and 0xF0) {
            0x90 -> if (d2 > 0) {
                down[d1] = true
                noteCount++
                lastVel = d2
                minVel = min(minVel, d2); maxVel = max(maxVel, d2); velSum += d2
                lowest = if (lowest < 0) d1 else min(lowest, d1)
                highest = max(highest, d1)
            } else down[d1] = false
            0x80 -> down[d1] = false
            0xB0 -> when (d1) { 64 -> sustain = d2 >= 64; 1 -> mod = d2 }
            0xE0 -> bend = d1 or (d2 shl 7)
        }
        refresh()
    }

    fun onRaw(text: String) {
        monitor.addLast(text)
        while (monitor.size > 8) monitor.removeFirst()
        tvMonitor.text = monitor.joinToString("\n")
    }

    /** Called when shown and periodically while visible. */
    fun refresh() {
        val connected = host.setupConnected()
        tvStatus.text = (if (connected) "✓ " else "✗ ") + host.setupStatus()
        tvStatus.setTextColor(if (connected) green else red)
        tvUsb.text = "USB direct: " + (if (host.setupUsbDirect()) "on" else "off") +
            "   ·   Velocity mode: " + velocityNames[host.setupVelocityMode()] +
            "   ·   My keyboard: ${host.setupKeyboardSize()} keys"
        keys.invalidate()
        meter.invalidate()

        tvVel.text = if (noteCount == 0) "Play a few keys softly, then hard."
            else "Last $lastVel   ·   softest $minVel   ·   hardest $maxVel   ·   average ${velSum / noteCount}"
        tvIndicators.text = "Notes received: $noteCount     " +
            "Sustain pedal: " + (if (sustain) "DOWN ⬇" else "up") +
            "     Pitch bend: " + (if (bend == 8192) "center" else "${((bend - 8192) * 100 / 8192)}%") +
            "     Mod wheel: $mod"

        // range
        rangeActions.removeAllViews()
        if (lowest < 0) {
            tvRange.text = "Waiting for notes…"
        } else {
            val span = highest - lowest + 1
            val guess = listOf(25, 32, 37, 49, 61, 76, 88).minByOrNull { kotlin.math.abs(it - span) } ?: 61
            val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
            fun n(k: Int) = names[k % 12] + (k / 12 - 1)
            val expectedLow = when (guess) { 49, 61 -> 36; 76 -> 28; 88 -> 21; else -> lowest }
            val shift = (lowest - expectedLow) / 12
            val sb = StringBuilder("Lowest ${n(lowest)}  ·  Highest ${n(highest)}  ·  $span keys apart")
            if (span >= 24) {
                sb.append("\nLooks like a $guess-key keyboard")
                if (guess in listOf(49, 61, 76, 88) && shift != 0 && lowest % 12 == expectedLow % 12)
                    sb.append(" — but shifted ${if (shift > 0) "up" else "down"} ${kotlin.math.abs(shift)} octave(s). Press your keyboard's octave button to reset it.")
                if (guess in listOf(49, 61, 76, 88) && guess != host.setupKeyboardSize())
                    rangeActions.addView(chip("Use $guess keys", true) { host.setupSetKeyboardSize(guess); refresh() })
            }
            tvRange.text = sb.toString()
        }
        buildTips(connected)
    }

    private val velocityNames = listOf("Fixed", "Light touch", "Normal", "Heavy touch")

    private fun buildTips(connected: Boolean) {
        tips.removeAllViews()
        val usb = host.setupUsbDirect()
        when {
            host.setupDevicesSeen() == 0 && !connected -> {
                tip("No keyboard found.", red)
                tip("• Turn the keyboard on first, then plug it in with the OTG adapter.")
                tip("• Use a data cable (some cables only charge).")
                tip("• Or tap Bluetooth… if your keyboard has Bluetooth MIDI.")
            }
            connected && noteCount == 0 -> {
                tip("Connected. Press a few keys to test.", gold)
                tip("• Nothing happens? Tap Reconnect USB, or unplug and plug in again.")
                if (!usb) tip("• Some keyboards (like the GMB BX1) only work with USB direct on.") { host.setupSetUsbDirect(true); refresh() }
            }
            !connected && host.setupDevicesSeen() > 0 -> {
                tip("A device is plugged in but not connected yet.", gold)
                tip("• If Android asked to allow access, tap OK.")
                tip("• Tap Reconnect USB.")
            }
            else -> tip("✓ Your keyboard is working.", green)
        }
        if (noteCount >= 5 && maxVel < 60 && host.setupVelocityMode() >= 2) {
            tip("Your keys arrive very soft (max $maxVel). Notes may sound quiet.", gold)
            tip("• Switch velocity to Light touch") { host.setupSetVelocityMode(1); refresh() }
        }
        if (host.setupBluetoothConnected()) tip("• Bluetooth adds a small delay. A USB cable is faster if your keyboard supports it.")
    }

    private fun tip(text: String, color: Int = Color.rgb(200, 200, 215), action: (() -> Unit)? = null) {
        tips.addView(TextView(context).apply {
            this.text = if (action != null) "$text  →" else text
            textSize = 14f
            setTextColor(if (action != null) cyan else color)
            setPadding(0, dpi(3f), 0, dpi(3f))
            if (action != null) setOnClickListener { action() }
        })
    }

    private fun resetTest() {
        down.fill(false); lowest = -1; highest = -1; noteCount = 0
        lastVel = 0; minVel = 128; maxVel = 0; velSum = 0
        sustain = false; bend = 8192; mod = 0
        monitor.clear(); tvMonitor.text = ""
        refresh()
    }

    private fun copyDiagnostics() {
        val text = host.setupDiagnostics() + "\nTest: notes=$noteCount vel min/max=$minVel/$maxVel range=$lowest..$highest\n" +
            "Recent MIDI:\n" + monitor.joinToString("\n")
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Keyboard diagnostics", text))
        Toast.makeText(context, "Diagnostics copied", Toast.LENGTH_SHORT).show()
    }

    // ================================================================ small UI helpers

    private fun title(t: String, size: Float) = TextView(context).apply {
        text = t; setTextColor(Color.WHITE); textSize = size; typeface = Typeface.DEFAULT_BOLD
    }

    private fun label(t: String) = TextView(context).apply {
        text = t; setTextColor(cyan); textSize = 12f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.08f
    }

    private fun card(build: LinearLayout.() -> Unit) = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(dpi(14f), dpi(10f), dpi(14f), dpi(12f))
        background = GradientDrawable().apply { cornerRadius = dp(14f); setColor(cardBg) }
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(10f) }
        build()
    }

    private fun chip(text: String, filled: Boolean, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (filled) Color.rgb(10, 10, 18) else Color.rgb(210, 210, 225))
        setPadding(dpi(12f), dpi(7f), dpi(12f), dpi(7f))
        background = GradientDrawable().apply {
            cornerRadius = dp(18f)
            if (filled) setColor(cyan) else { setColor(Color.rgb(40, 37, 70)); setStroke(dpi(1f), Color.rgb(80, 76, 120)) }
        }
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = dpi(8f) }
        setOnClickListener { onClick() }
    }

    // ================================================================ custom views

    /** 88-key overview that lights up pressed keys and marks the range found so far. */
    private inner class MiniKeyboard(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        private fun black(k: Int) = when (k % 12) { 1, 3, 6, 8, 10 -> true; else -> false }

        override fun onDraw(c: Canvas) {
            val lo = 21; val hi = 108
            val whites = (lo..hi).count { !black(it) }
            val ww = width.toFloat() / whites
            val h = height.toFloat()
            val xOf = FloatArray(128)
            var wi = 0
            for (k in lo..hi) { xOf[k] = if (black(k)) wi * ww - ww * 0.3f else wi * ww; if (!black(k)) wi++ }
            for (k in lo..hi) if (!black(k)) {
                p.color = when {
                    down[k] -> green
                    lowest >= 0 && k in lowest..highest -> Color.rgb(200, 230, 255)
                    else -> Color.WHITE
                }
                r.set(xOf[k] + 0.5f, 0f, xOf[k] + ww - 0.5f, h); c.drawRect(r, p)
            }
            for (k in lo..hi) if (black(k)) {
                p.color = if (down[k]) green else Color.rgb(25, 25, 30)
                r.set(xOf[k], 0f, xOf[k] + ww * 0.6f, h * 0.6f); c.drawRect(r, p)
            }
            // range markers
            p.color = gold
            if (lowest >= 0) {
                c.drawRect(xOf[lowest], h - dp(5f), xOf[lowest] + ww, h, p)
                c.drawRect(xOf[highest], h - dp(5f), xOf[highest] + ww, h, p)
            }
            // middle C dot
            p.color = cyan
            c.drawCircle(xOf[60] + ww / 2, h - dp(12f), dp(3f), p)
        }
    }

    private inner class VelocityMeter(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            p.color = Color.rgb(45, 42, 75); r.set(0f, 0f, w, h); c.drawRoundRect(r, h / 2, h / 2, p)
            if (noteCount > 0) {
                p.color = Color.argb(90, 41, 182, 246)
                r.set(w * minVel / 127f, 0f, w * maxVel / 127f, h); c.drawRoundRect(r, h / 2, h / 2, p)
                p.color = when { lastVel < 40 -> red; lastVel < 90 -> gold; else -> green }
                r.set(0f, h * 0.2f, w * lastVel / 127f, h * 0.8f); c.drawRoundRect(r, h / 2, h / 2, p)
            }
            p.color = Color.argb(120, 255, 255, 255)
            for (m in listOf(40, 90)) c.drawRect(w * m / 127f, 0f, w * m / 127f + 2f, h, p)
        }
    }
}
