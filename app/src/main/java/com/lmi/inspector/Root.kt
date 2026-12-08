package com.lmi.inspector

import java.io.ByteArrayOutputStream

/** Read-only root helpers. Nothing here writes to any process. */
object Root {
    @Volatile var enabled = false

    private fun sh(cmd: String, timeoutSec: Long = 5): ByteArray? {
        return try {
            val p = ProcessBuilder("su", "-c", cmd).start()
            p.outputStream.close()
            Thread { try { p.errorStream.copyTo(java.io.OutputStream.nullOutputStream()) } catch (_: Exception) {} }.also { it.isDaemon = true }.start()
            val bos = ByteArrayOutputStream()
            val t = Thread { try { p.inputStream.copyTo(bos) } catch (_: Exception) {} }
            t.isDaemon = true; t.start(); t.join(timeoutSec * 1000)
            if (t.isAlive) { p.destroyForcibly(); null } else bos.toByteArray()
        } catch (e: Exception) { null }
    }

    fun toggle() {
        if (enabled) { enabled = false; LogBus.log(Lv.INFO, "root mode OFF"); return }
        Thread {
            val o = sh("id", 20)?.let { String(it) } ?: ""
            if (o.contains("uid=0")) { enabled = true; LogBus.log(Lv.INFO, "root mode ON (read-only): ${o.trim()}") }
            else LogBus.log(Lv.ERROR, "su failed or denied. Allow root for this app in Magisk/KernelSU")
        }.start()
    }

    fun pidof(pkg: String): Int? {
        if (!Regex("[A-Za-z0-9._]+").matches(pkg)) return null
        val o = sh("pidof -s $pkg", 5)?.let { String(it).trim() } ?: return null
        return o.split(" ", "\n").firstOrNull()?.toIntOrNull()
    }

    /** "self"/blank -> 0, number -> pid, package name -> pid (root mode only), else -1 */
    fun pidOrSelf(s: String): Int {
        val t = s.trim()
        if (t.isEmpty() || t.equals("self", true)) return 0
        t.toIntOrNull()?.let { return it }
        if (t.contains('.') && enabled) return pidof(t) ?: -1
        return -1
    }

    fun maps(pid: Int): List<String> =
        sh("cat /proc/$pid/maps", 8)?.let { String(it).lines().filter { l -> l.isNotBlank() } } ?: emptyList()

    fun read(pid: Int, addr: Long, len: Int): ByteArray? {
        if (pid <= 0 || len <= 0 || len > 65536 || addr < 0) return null
        val start = addr - addr % 4096
        val off = (addr - start).toInt()
        val pages = (off + len + 4095) / 4096
        val out = sh("dd if=/proc/$pid/mem bs=4096 skip=${start / 4096} count=$pages 2>/dev/null", 5) ?: return null
        if (out.size <= off) return null
        return out.copyOfRange(off, minOf(out.size, off + len))
    }
}

object Mem {
    /** Own-process/normal read first, then root fallback (read-only). */
    fun read(pid: Int, addr: Long, len: Int): ByteArray? {
        val b = Native.nRead(pid, addr, len)
        if (b != null) return b
        return if (pid > 0 && Root.enabled) Root.read(pid, addr, len) else null
    }
}
