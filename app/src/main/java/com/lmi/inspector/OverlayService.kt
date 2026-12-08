package com.lmi.inspector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.widget.*

class OverlayService : Service() {
    private val G = 0xFF00FF9C.toInt()
    private val BG = 0xF00B0F14.toInt()
    private lateinit var wm: WindowManager
    private lateinit var icon: TextView
    private lateinit var panel: LinearLayout
    private lateinit var iconLp: LP
    private lateinit var panelLp: LP
    private lateinit var status: TextView
    private lateinit var content: FrameLayout
    private val tabs = LinkedHashMap<String, View>()
    private var cur = ""
    private val ui = Handler(Looper.getMainLooper())

    // monitor state
    private var monThread: HandlerThread? = null
    private var monH: Handler? = null
    @Volatile private var monRun = false
    @Volatile private var monPause = false
    @Volatile private var monErr = false
    private var monPrev: ByteArray? = null
    private var monPid = 0
    private var monAddr = 0L
    private var monLen = 32
    @Volatile private var monInterval = 500L

    // terminal state
    private var tLv: Lv? = null
    private lateinit var tQ: EditText
    private lateinit var tOut: Out

    // hex state
    private var hexPrev: ByteArray? = null
    private var hexPrevAddr = -1L

    private class Out(val sv: ScrollView, val tv: TextView)

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int = START_NOT_STICKY

    override fun onCreate() {
        super.onCreate()
        foreground()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        buildIcon(); buildPanel()
        wm.addView(icon, iconLp)
        LogBus.listener = { refreshStatus(); if (cur == "TERM") refreshTerm() }
        LogBus.log(Lv.INFO, "Live Memory Inspector started (${Build.SUPPORTED_ABIS[0]})")
    }

    override fun onDestroy() {
        stopMon(); LogBus.listener = null
        try { if (icon.isAttachedToWindow) wm.removeView(icon) } catch (_: Exception) {}
        try { if (panel.isAttachedToWindow) wm.removeView(panel) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun foreground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("lmi", "LMI overlay", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "lmi").setContentTitle("Live Memory Inspector running")
            .setSmallIcon(android.R.drawable.ic_menu_info_details).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(1, n)
    }

    // ---------- UI helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun tv(t: String, sz: Float = 11f, c: Int = G) = TextView(this).apply { text = t; textSize = sz; setTextColor(c); typeface = Typeface.MONOSPACE }
    private fun et(h: String, t: String = "") = EditText(this).apply {
        hint = h; setText(t); textSize = 11f; setTextColor(Color.WHITE); setHintTextColor(0xFF58706A.toInt())
        typeface = Typeface.MONOSPACE; setSingleLine(true); setPadding(dp(6), dp(4), dp(6), dp(4))
        background = GradientDrawable().apply { setStroke(dp(1), 0xFF2A3A33.toInt()); setColor(0xFF0F161C.toInt()) }
    }
    private fun btn(t: String, f: () -> Unit) = Button(this).apply {
        text = t; textSize = 10f; isAllCaps = false; setTextColor(G); setBackgroundColor(0xFF16212B.toInt())
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0; setPadding(dp(8), 0, dp(8), 0)
        layoutParams = LinearLayout.LayoutParams(-2, dp(32)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
        setOnClickListener { f() }
    }
    private fun <T : View> w(v: T, weight: Float): T { v.layoutParams = LinearLayout.LayoutParams(0, -2, weight); return v }
    private fun row(vararg v: View) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        addView(LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; v.forEach { addView(it) } })
    }
    private fun frow(vararg v: View) = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; v.forEach { addView(it) } }
    private fun col(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; layoutParams = FrameLayout.LayoutParams(-1, -1); v.forEach { addView(it) }
    }
    private fun out(): Out {
        val t = tv("", 10f, Color.WHITE).apply { setTextIsSelectable(true) }
        val h = HorizontalScrollView(this).apply { addView(t) }
        val s = ScrollView(this).apply { addView(h); layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        return Out(s, t)
    }
    private fun bg(f: () -> Unit) { Thread { try { f() } catch (e: Throwable) { LogBus.log(Lv.ERROR, "exception: $e") } }.start() }
    private fun pidName(p: Int) = if (p == 0) "self" else p.toString()

    private fun drag(v: View, onDelta: (Int, Int) -> Unit) {
        var sx = 0f; var sy = 0f
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY }
                MotionEvent.ACTION_MOVE -> { onDelta((e.rawX - sx).toInt(), (e.rawY - sy).toInt()); sx = e.rawX; sy = e.rawY }
            }
            true
        }
    }

    // ---------- window: icon + panel ----------
    private fun buildIcon() {
        icon = TextView(this).apply {
            text = "LMI"; setTextColor(Color.BLACK); textSize = 12f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(G) }
        }
        iconLp = LP(dp(52), dp(52), LP.TYPE_APPLICATION_OVERLAY, LP.FLAG_NOT_FOCUSABLE or LP.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.START; x = dp(8); y = dp(200) }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        icon.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = iconLp.x; oy = iconLp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - sx).toInt(); val dy = (e.rawY - sy).toInt()
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true
                    iconLp.x = ox + dx; iconLp.y = oy + dy; wm.updateViewLayout(icon, iconLp)
                }
                MotionEvent.ACTION_UP -> if (!moved) expand()
            }
            true
        }
    }
    private fun expand() {
        if (icon.isAttachedToWindow) wm.removeView(icon)
        if (!panel.isAttachedToWindow) wm.addView(panel, panelLp)
    }
    private fun collapse() {
        if (panel.isAttachedToWindow) wm.removeView(panel)
        if (!icon.isAttachedToWindow) wm.addView(icon, iconLp)
    }

    private fun buildPanel() {
        val dm = resources.displayMetrics
        panelLp = LP((dm.widthPixels * 0.94).toInt(), dp(440), LP.TYPE_APPLICATION_OVERLAY, LP.FLAG_NOT_TOUCH_MODAL or LP.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.START; x = (dm.widthPixels * 0.03).toInt(); y = dp(60); softInputMode = LP.SOFT_INPUT_ADJUST_PAN }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(6), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply { setColor(BG); setStroke(dp(1), G); cornerRadius = dp(8).toFloat() }
        }
        status = tv("", 10f).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        val header = frow(status, btn("root") { Root.toggle() }, btn("-") { collapse() }, btn("x") { stopSelf() }).apply { setPadding(0, 0, 0, dp(2)) }
        drag(status) { dx, dy -> panelLp.x += dx; panelLp.y += dy; wm.updateViewLayout(panel, panelLp) }
        panel.addView(header)

        content = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        tabs["ELF"] = elfTab(); tabs["OFFSET"] = offTab(); tabs["HEX"] = hexTab()
        tabs["DISASM"] = disTab(); tabs["MONITOR"] = monTab(); tabs["TERM"] = termTab()
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabs.keys.forEach { k -> bar.addView(btn(k) { show(k) }) }
        panel.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar) })
        panel.addView(content)

        val handle = tv("\u25E2 drag to resize", 10f).apply { gravity = Gravity.END; setPadding(0, dp(4), dp(4), 0) }
        drag(handle) { dx, dy ->
            panelLp.width = (panelLp.width + dx).coerceIn(dp(240), dm.widthPixels)
            panelLp.height = (panelLp.height + dy).coerceIn(dp(240), dm.heightPixels)
            wm.updateViewLayout(panel, panelLp)
        }
        panel.addView(handle, LinearLayout.LayoutParams(-1, -2))
        show("ELF"); refreshStatus()
    }
    private fun show(k: String) { cur = k; content.removeAllViews(); content.addView(tabs[k]); if (k == "TERM") refreshTerm() }

    private fun refreshStatus() {
        val s = SpannableStringBuilder()
        val (txt, col) = when { monRun && monPause -> "|| PAUSED" to 0xFFFFC107.toInt(); monRun -> "\u25CF MONITORING" to G; else -> "\u25CB IDLE" to 0xFF777777.toInt() }
        s.append(txt); s.setSpan(ForegroundColorSpan(col), 0, s.length, 0)
        s.append("  mon:${if (monRun) pidName(monPid) else "-"}  logs:${LogBus.count()}  root:${if (Root.enabled) "ON" else "off"}  [$cur]")
        status.text = s
    }

    // ---------- ELF tab ----------
    private fun libPath() = "${applicationInfo.nativeLibraryDir}/liblmi.so"
    private fun elfTab(): View {
        val p = et("ELF path", libPath()); val o = out()
        val go = btn("Analyze") {
            val path = p.text.toString().trim()
            bg {
                LogBus.log(Lv.SCAN, "ELF analyze $path")
                val r = Native.nElf(path)
                ui.post { o.tv.text = r }
                if (r.startsWith("ERROR")) LogBus.log(Lv.ERROR, r) else LogBus.log(Lv.INFO, "ELF analyzed OK (${r.length} chars)")
            }
        }
        return col(p, row(go), o.sv)
    }

    // ---------- Offset tab ----------
    private fun offTab(): View {
        val p = et("ELF path", libPath()); val v = et("hex value e.g. 0x1a40"); val o = out()
        var kind = 0; val names = listOf("FileOffset", "RVA", "VirtualAddr")
        val kb = btn(names[0]) {}
        kb.setOnClickListener { kind = (kind + 1) % 3; kb.text = names[kind] }
        val go = btn("Resolve") {
            val n = U.hex(v.text.toString())
            if (n == null) { o.tv.text = "ERROR: invalid hex value"; LogBus.log(Lv.ERROR, "offset parse failed: '${v.text}'") }
            else {
                val path = p.text.toString().trim(); val k = kind
                bg {
                    val r = Native.nResolve(path, k, n)
                    ui.post { o.tv.text = r }
                    LogBus.log(if (r.startsWith("OK")) Lv.INFO else Lv.WARNING, "resolve ${names[k]} 0x${n.toString(16)} -> ${r.lineSequence().first()}")
                }
            }
        }
        return col(p, frow(w(v, 1f), kb, go), o.sv)
    }

    // ---------- HEX tab ----------
    private fun renderHex(addr: Long, cur: ByteArray, prev: ByteArray?, bin: Boolean): SpannableStringBuilder {
        val sb = SpannableStringBuilder(); val per = if (bin) 4 else 8; var i = 0
        while (i < cur.size) {
            sb.append(String.format("%012x  ", addr + i)); val n = minOf(per, cur.size - i)
            for (j in 0 until n) {
                val v = cur[i + j].toInt() and 0xFF
                val s = if (bin) Integer.toBinaryString(v).padStart(8, '0') else String.format("%02x", v)
                val st = sb.length; sb.append(s).append(' ')
                if (prev != null && i + j < prev.size && prev[i + j] != cur[i + j]) {
                    sb.setSpan(BackgroundColorSpan(0xFFB00020.toInt()), st, st + s.length, 0)
                    sb.setSpan(ForegroundColorSpan(Color.WHITE), st, st + s.length, 0)
                }
            }
            sb.append(" ".repeat((per - n) * (if (bin) 9 else 3))).append("|")
            for (j in 0 until n) { val c = cur[i + j].toInt() and 0xFF; sb.append(if (c in 32..126) c.toChar() else '.') }
            sb.append("|\n"); i += per
        }
        return sb
    }
    private fun hexTab(): View {
        val pid = et("pid", "self"); val ad = et("addr | lib.so+0xOFF"); val ln = et("len", "64"); val o = out()
        var bin = false
        val bb = btn("hex") {}
        bb.setOnClickListener { bin = !bin; bb.text = if (bin) "bin" else "hex" }
        fun run(delta: Long) {
            val pd = U.pid(pid.text.toString()); val a0 = U.addr(ad.text.toString(), pd); val n = ln.text.toString().toIntOrNull() ?: 0
            if (pd < 0 || a0 == null || n !in 1..4096) { o.tv.text = "ERROR: bad pid/address/length (len 1..4096)"; LogBus.log(Lv.ERROR, "hex: bad input"); return }
            val a = a0 + delta * n; if (delta != 0L) ad.setText(a.toString(16))
            val b2 = bin
            bg {
                val b = Mem.read(pd, a, n)
                ui.post {
                    if (b == null) { o.tv.text = "ERROR: cannot read 0x${a.toString(16)} (unmapped / permission denied)" }
                    else {
                        val prev = if (hexPrevAddr == a) hexPrev else null
                        o.tv.text = renderHex(a, b, prev, b2); hexPrev = b; hexPrevAddr = a
                        val ch = if (prev == null) 0 else b.indices.count { it < prev.size && prev[it] != b[it] }
                        if (ch > 0) LogBus.log(Lv.CHANGE, "hex view 0x${a.toString(16)}: $ch byte(s) changed since last read")
                    }
                }
                if (b == null) LogBus.log(Lv.ERROR, "read failed pid=${pidName(pd)} @0x${a.toString(16)}") else LogBus.log(Lv.SCAN, "read ${b.size}B pid=${pidName(pd)} @0x${a.toString(16)}")
            }
        }
        val test = btn("Test buf") { pid.setText("self"); ad.setText(Native.nTestAddr().toString(16)); run(0) }
        return col(frow(w(pid, .6f), w(ad, 1.6f), w(ln, .6f)), row(bb, btn("Read") { run(0) }, btn("\u25C0 page") { run(-1) }, btn("page \u25B6") { run(1) }, test), o.sv)
    }

    // ---------- DISASM tab ----------
    private fun disTab(): View {
        val pid = et("pid", "self"); val ad = et("addr | lib+off | file off"); val cnt = et("n", "12")
        val file = et("optional ELF path (static mode: addr = file offset)"); val o = out()
        fun parse(): Long? { val pd = U.pid(pid.text.toString()); return if (file.text.isNullOrBlank()) U.addr(ad.text.toString(), pd) else U.hex(ad.text.toString()) }
        fun run() {
            val n = (cnt.text.toString().toIntOrNull() ?: 12).coerceIn(1, 200)
            val f = file.text.toString().trim(); val pd = U.pid(pid.text.toString()); val a = parse()
            if (a == null || pd < 0) { o.tv.text = "ERROR: bad address / pid"; LogBus.log(Lv.ERROR, "disasm: bad input"); return }
            bg {
                val r = if (f.isNotEmpty()) Native.nDisasmFile(f, a, n) else {
                    val b = Mem.read(pd, a, n * 4)
                    if (b == null) "ERROR: cannot read 0x${a.toString(16)}" else Native.nDisasm(b, a, n)
                }
                ui.post { o.tv.text = r }
                LogBus.log(if (r.startsWith("ERROR")) Lv.ERROR else Lv.SCAN, "disasm @0x${a.toString(16)} x$n -> ${r.lineSequence().first()}")
            }
        }
        fun step(d: Long) { val a = parse() ?: return; ad.setText((a + d).toString(16)); run() }
        val nn = { (cnt.text.toString().toIntOrNull() ?: 12).coerceIn(1, 200) * 4L }
        val fn = btn("Self fn") { pid.setText("self"); file.setText(""); ad.setText(Native.nCodeAddr().toString(16)); run() }
        return col(frow(w(pid, .6f), w(ad, 1.6f), w(cnt, .5f)), file,
            row(btn("Run") { run() }, btn("\u25C0\u25C0") { step(-nn()) }, btn("\u25C0") { step(-4) }, btn("\u25B6") { step(4) }, btn("\u25B6\u25B6") { step(nn()) }, fn), o.sv)
    }

    // ---------- MONITOR tab ----------
    private fun hs(b: ByteArray, s: Int, e: Int) = (s until e).joinToString(" ") { String.format("%02x", b[it].toInt() and 0xFF) }
    private fun stopMon() {
        monRun = false; monH?.removeCallbacksAndMessages(null); monThread?.quitSafely(); monThread = null; monH = null
        ui.post { refreshStatus() }
    }
    private fun monTab(): View {
        val pid = et("pid", "self"); val ad = et("addr | lib+off"); val ln = et("len", "32"); val iv = et("ms", "500")
        val o = out(); val hist = ArrayDeque<String>()
        val tick = object : Runnable {
            override fun run() {
                if (!monRun) return
                if (!monPause) {
                    val now = LogBus.ts(System.currentTimeMillis())
                    val b = Mem.read(monPid, monAddr, monLen)
                    if (b == null) {
                        if (!monErr) { monErr = true; LogBus.log(Lv.ERROR, "monitor: read failed @0x${monAddr.toString(16)}") }
                        ui.post { o.tv.text = "[$now] read failed" }
                    } else {
                        monErr = false; val prev = monPrev
                        if (prev != null && prev.size == b.size) {
                            var i = 0
                            while (i < b.size) {
                                if (b[i] != prev[i]) {
                                    var j = i; while (j < b.size && b[j] != prev[j]) j++
                                    val line = "[$now] +0x${i.toString(16)} len=${j - i}  ${hs(prev, i, j)} -> ${hs(b, i, j)}"
                                    hist.addFirst(line)
                                    LogBus.log(Lv.CHANGE, "0x${(monAddr + i).toString(16)} len=${j - i}: ${hs(prev, i, j)} -> ${hs(b, i, j)}")
                                    i = j
                                } else i++
                            }
                            while (hist.size > 40) hist.removeLast()
                        }
                        monPrev = b
                        val sb = SpannableStringBuilder("[$now] pid=${pidName(monPid)} every ${monInterval}ms\n")
                        sb.append(renderHex(monAddr, b, prev, false)).append("\n-- changes (prev -> current, newest first) --\n").append(hist.joinToString("\n"))
                        ui.post { o.tv.text = sb }
                    }
                }
                monH?.postDelayed(this, monInterval)
            }
        }
        fun start() {
            val pd = U.pid(pid.text.toString()); val a = U.addr(ad.text.toString(), pd)
            val n = ln.text.toString().toIntOrNull() ?: 0; val ms = iv.text.toString().toLongOrNull() ?: 500L
            if (pd < 0 || a == null || n !in 1..4096) { o.tv.text = "ERROR: bad pid/address/length"; LogBus.log(Lv.ERROR, "monitor: bad input"); return }
            stopMon(); hist.clear()
            monPid = pd; monAddr = a; monLen = n; monInterval = ms.coerceAtLeast(50); monPrev = null; monRun = true; monPause = false; monErr = false
            monThread = HandlerThread("lmi-mon").also { it.start() }; monH = Handler(monThread!!.looper)
            LogBus.log(Lv.SCAN, "monitor start pid=${pidName(pd)} @0x${a.toString(16)} len=$n every ${monInterval}ms")
            monH!!.post(tick)
        }
        val pause = btn("Pause") {}
        pause.setOnClickListener {
            if (!monRun) return@setOnClickListener
            monPause = !monPause; pause.text = if (monPause) "Resume" else "Pause"
            LogBus.log(Lv.INFO, if (monPause) "monitor paused" else "monitor resumed")
        }
        val test = btn("Test buf") { pid.setText("self"); ad.setText(Native.nTestAddr().toString(16)) }
        val stop = btn("Stop") { if (monRun) { stopMon(); LogBus.log(Lv.INFO, "monitor stopped") } }
        return col(frow(w(pid, .6f), w(ad, 1.6f), w(ln, .5f), w(iv, .6f)), row(btn("Start") { pause.text = "Pause"; start() }, pause, stop, test), o.sv)
    }

    // ---------- TERMINAL tab ----------
    private fun lvColor(l: Lv) = when (l) {
        Lv.INFO -> 0xFF9AD1FF.toInt(); Lv.WARNING -> 0xFFFFC107.toInt(); Lv.ERROR -> 0xFFFF5252.toInt()
        Lv.SCAN -> 0xFF00FF9C.toInt(); Lv.CHANGE -> 0xFFFF80AB.toInt()
    }
    private fun refreshTerm() {
        val sb = SpannableStringBuilder()
        for (e in LogBus.snapshot(tLv, tQ.text.toString())) {
            val st = sb.length; sb.append("${LogBus.ts(e.ts)} ${e.lv.name.padEnd(7)} ${e.msg}\n")
            sb.setSpan(ForegroundColorSpan(lvColor(e.lv)), st, sb.length, 0)
        }
        tOut.tv.text = sb; tOut.sv.post { tOut.sv.fullScroll(View.FOCUS_DOWN) }
    }
    private fun termTab(): View {
        tQ = et("search / filter text"); tOut = out()
        tQ.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { refreshTerm() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        fun f(name: String, l: Lv?) = btn(name) { tLv = l; refreshTerm() }
        val exp = btn("Export") {
            try { val file = LogBus.export(this); LogBus.log(Lv.INFO, "log exported: ${file.absolutePath}"); Toast.makeText(this, file.absolutePath, Toast.LENGTH_LONG).show() }
            catch (e: Exception) { LogBus.log(Lv.ERROR, "export failed: $e") }
        }
        return col(tQ, row(f("ALL", null), f("INFO", Lv.INFO), f("WARN", Lv.WARNING), f("ERROR", Lv.ERROR), f("SCAN", Lv.SCAN), f("CHANGE", Lv.CHANGE), exp, btn("Clear") { LogBus.clear() }), tOut.sv)
    }
}
