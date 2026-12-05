package com.armplay

import kotlin.concurrent.thread

/**
 * A real (virtual) mouse made through the wireless-debugging helper, for mouse mode: Android itself draws the pointer and
 * handles the clicks, so it works in every app and game, not only where ArmPlay's see-through layer can tap.
 * The mouse lives in its own `hid` program, whose process id is saved so only this one is stopped afterwards
 * (the party's virtual controllers live in another one).
 */
object MouseHid {
    private const val PIDFILE = "/data/local/tmp/armplay-mouse.pid"
    // standard 3-button mouse with a wheel: report = [buttons, dx, dy, wheel]
    private val DESC = intArrayOf(5,1,9,2,161,1,9,1,161,0,5,9,25,1,41,3,21,0,37,1,149,3,117,1,129,2,149,1,117,5,129,3,5,1,9,48,9,49,9,56,21,129,37,127,117,8,149,3,129,6,192,192)
    private var st: io.github.muntashirakon.adb.AdbStream? = null
    private var out: java.io.OutputStream? = null
    private var readyAt = 0L
    @Volatile var status = "Not started"

    fun usable() = Prefs.mouseSystem && Adb.ready()
    val active get() = out != null

    @Synchronized fun start(): Boolean {
        if (out != null) return true
        val s = Adb.stream("sh -c 'echo \$\$ > $PIDFILE; exec hid -'") ?: run { status = "No link to the helper"; return false }
        st = s; out = s.openOutputStream()
        thread(name = "mouse-hid") {
            try { s.openInputStream().bufferedReader().forEachLine { status = "hid said: $it" } } catch (_: Exception) {}
            synchronized(this) { if (st === s) { out = null; st = null } }
        }
        send("{\"id\":1,\"command\":\"register\",\"name\":\"ArmPlay Mouse\",\"vid\":6353,\"pid\":19000,\"bus\":\"usb\",\"descriptor\":[${DESC.joinToString(",")}]}")
        readyAt = System.currentTimeMillis() + 500
        status = "Ready"
        return out != null
    }

    /** buttons: bit 0 left, bit 1 right, bit 2 middle; dx / dy / wheel -127..127 */
    @Synchronized fun report(buttons: Int, dx: Int, dy: Int, wheel: Int) {
        if (out == null || System.currentTimeMillis() < readyAt) return
        send("{\"id\":1,\"command\":\"report\",\"report\":[$buttons,${dx.coerceIn(-127, 127)},${dy.coerceIn(-127, 127)},${wheel.coerceIn(-127, 127)}]}")
    }

    @Synchronized fun stop() {
        try { out?.close() } catch (_: Exception) {}
        try { st?.close() } catch (_: Exception) {}
        out = null; st = null
        Thread { try { Adb.exec("kill \$(cat $PIDFILE) 2>/dev/null; rm -f $PIDFILE", 3000) } catch (_: Exception) {} }.start()
    }

    private fun send(s: String) {
        try { out?.let { it.write((s + "\n").toByteArray()); it.flush() } } catch (_: Exception) { out = null; st = null; status = "Lost the mouse link" }
    }
}
