package com.lmi.inspector

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object U {
    fun hex(s: String): Long? = s.trim().lowercase().removePrefix("0x").toLongOrNull(16)
    fun pid(s: String): Int = Root.pidOrSelf(s)
    private fun maps(pid: Int): List<String> = try {
        File("/proc/${if (pid <= 0) "self" else pid.toString()}/maps").readLines()
    } catch (e: Exception) { emptyList() }
    fun moduleBase(pid: Int, name: String): Long? = (maps(pid).ifEmpty { if (pid > 0 && Root.enabled) Root.maps(pid) else emptyList() })
        .filter { it.endsWith("/$name") || it.endsWith(" $name") }
        .mapNotNull { it.substringBefore('-').toLongOrNull(16) }.minOrNull()
    /** "7f12345678", "0x7f..", or "libfoo.so+0x1a40" */
    fun addr(s: String, pid: Int): Long? {
        val t = s.trim()
        if (t.contains('+')) {
            val m = t.substringBefore('+').trim()
            val o = hex(t.substringAfter('+')) ?: return null
            val b = moduleBase(pid, m) ?: return null
            return b + o
        }
        return hex(t)
    }
}

enum class Lv { INFO, WARNING, ERROR, SCAN, CHANGE }
data class Ev(val ts: Long, val lv: Lv, val msg: String)

object LogBus {
    private val events = ArrayList<Ev>()
    @Volatile var listener: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    fun log(lv: Lv, msg: String) {
        synchronized(events) { events.add(Ev(System.currentTimeMillis(), lv, msg)); if (events.size > 5000) events.removeAt(0) }
        main.post { listener?.invoke() }
    }
    fun ts(t: Long): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(t))
    fun count(): Int = synchronized(events) { events.size }
    fun clear() { synchronized(events) { events.clear() } ; main.post { listener?.invoke() } }
    fun snapshot(lv: Lv?, q: String, limit: Int = 500): List<Ev> = synchronized(events) {
        events.filter { (lv == null || it.lv == lv) && (q.isBlank() || it.msg.contains(q, true)) }.takeLast(limit)
    }
    fun export(ctx: Context): File {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val f = File(dir, "lmi_log_${System.currentTimeMillis()}.txt")
        val all = synchronized(events) { events.toList() }
        f.writeText(all.joinToString("\n") { "${ts(it.ts)} ${it.lv.name.padEnd(7)} ${it.msg}" })
        return f
    }
}
