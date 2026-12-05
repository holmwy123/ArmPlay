package com.armplay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Talking to RetroArch while a game runs: its "network commands" (UDP 55355 on this phone) answer what's playing and let us
 * read the game's memory, the same memory RetroAchievements watches. This is what race places, lap times and scores for
 * challenges are read from. RetroArch has it off by default, so ArmPlay turns it on in RetroArch's settings file (through the helper).
 */
object RetroLink {
    const val PORT = 55355

    /** switch RetroArch's network commands on (once; RetroArch reads it when it starts) */
    fun enable(pkg: String) {
        if (!Adb.ready()) return
        val f = "/storage/emulated/0/Android/data/$pkg/files/retroarch.cfg"
        Adb.run("f='$f'; if [ -f \"\$f\" ]; then if grep -q '^network_cmd_enable' \"\$f\"; then sed -i 's/^network_cmd_enable.*/network_cmd_enable = \"true\"/' \"\$f\"; " +
            "else echo 'network_cmd_enable = \"true\"' >> \"\$f\"; fi; grep -q '^network_cmd_port' \"\$f\" || echo 'network_cmd_port = \"$PORT\"' >> \"\$f\"; fi")
    }

    /** one command, its answer (null when RetroArch isn't running a game, or the link is off). Never on the main thread */
    fun ask(cmd: String, timeoutMs: Int = 400): String? = try {
        DatagramSocket().use { s ->
            s.soTimeout = timeoutMs
            val b = cmd.toByteArray(); s.send(DatagramPacket(b, b.size, InetAddress.getLoopbackAddress(), PORT))
            val r = ByteArray(4096); val p = DatagramPacket(r, r.size); s.receive(p)
            String(r, 0, p.length).trim()
        }
    } catch (_: Exception) { null }

    class Status(val playing: Boolean, val system: String, val game: String, val crc: String)
    /** "GET_STATUS PLAYING snes,Super Mario Kart (USA),crc32=cd80db86" */
    fun status(): Status? {
        val r = ask("GET_STATUS") ?: return null
        val t = r.removePrefix("GET_STATUS").trim(); val state = t.substringBefore(' ')
        if (state != "PLAYING" && state != "PAUSED") return Status(false, "", "", "")
        val rest = t.substringAfter(' ', ""); val sys = rest.substringBefore(',')
        val game = rest.substringAfter(',', "").substringBeforeLast(",crc32=", rest.substringAfter(',', ""))
        return Status(true, sys, game, rest.substringAfter("crc32=", ""))
    }
    /** n bytes of the game's memory at addr (the same addresses RetroAchievements uses); null if it can't be read */
    fun read(addr: Long, n: Int): ByteArray? {
        val r = ask("READ_CORE_MEMORY ${java.lang.Long.toHexString(addr)} $n") ?: return null
        val parts = r.split(' ').drop(2)
        if (parts.isEmpty() || parts[0] == "-1") return null
        return try { parts.take(n).map { it.toInt(16).toByte() }.toByteArray() } catch (_: Exception) { null }
    }
}
