package com.armplay

import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * The party beyond the picture. Guests running ArmPlay check in with the host every few seconds (POST /party):
 * they send their game list (fingerprints, for the Game Night shelf) and their challenges; the host answers with
 * everyone's challenges and the Minecraft world it has open, if any, so guests can jump straight into it.
 */
object Party {
    class Member(val id: String, val name: String, val lib: Set<Int>, @Volatile var seen: Long, val roms: Set<Int> = emptySet())          // roms: RomId of every ROM file they have
    /** ArmPlay guests, by their address (the same key the party uses) */
    val members = ConcurrentHashMap<String, Member>()

    /** a Minecraft (Bedrock) world open to the network */
    class Mc(val world: String, val host: String, val version: String, val players: Int, val max: Int, val port: Int) {
        fun json(): JSONObject = JSONObject().put("w", world).put("h", host).put("v", version).put("n", players).put("m", max).put("p", port)
        fun same(o: Mc?) = o != null && o.world == world && o.port == port && o.players == players && o.version == version
        companion object {
            fun of(o: JSONObject?): Mc? = o?.let { Mc(PalPass.clean(it.optString("w"), 60), PalPass.clean(it.optString("h"), 40), PalPass.clean(it.optString("v"), 20),
                it.optInt("n"), it.optInt("m"), it.optInt("p", 19132).coerceIn(1, 65535)) }?.takeIf { it.world.isNotEmpty() }
        }
    }
    /** the world the host has open (host side: found by asking Minecraft on this phone) */
    @Volatile var mc: Mc? = null
    @Volatile var onChange: (() -> Unit)? = null

    private val MAGIC = intArrayOf(0x00, 0xff, 0xff, 0x00, 0xfe, 0xfe, 0xfe, 0xfe, 0xfd, 0xfd, 0xfd, 0xfd, 0x12, 0x34, 0x56, 0x78).map { it.toByte() }.toByteArray()
    /** asks Minecraft on this phone whether a world is open: the same "anyone there?" ping Minecraft's own LAN list sends (no ADB needed) */
    fun probeMinecraft(): Mc? = try {
        DatagramSocket().use { s ->
            s.soTimeout = 700
            val b = java.nio.ByteBuffer.allocate(33); b.put(0x01); b.putLong(System.currentTimeMillis()); b.put(MAGIC); b.putLong(0x41726d506c6179L)
            val out = b.array()
            s.send(DatagramPacket(out, out.size, InetAddress.getLoopbackAddress(), 19132))
            val r = ByteArray(1500); val pk = DatagramPacket(r, r.size); s.receive(pk)
            if (pk.length < 35 || r[0] != 0x1C.toByte()) null else {
                val n = ((r[33].toInt() and 255) shl 8) or (r[34].toInt() and 255)
                // "MCPE;<host / motd>;<protocol>;<version>;<players>;<max>;<server id>;<world>;<mode>;...;<IPv4 port>;<IPv6 port>;"
                val f = String(r, 35, minOf(n, pk.length - 35), Charsets.UTF_8).split(';')
                if (f.size < 6 || f[0] != "MCPE") null
                else Mc(PalPass.clean(f.getOrNull(7)?.ifEmpty { null } ?: f[1], 60), PalPass.clean(f[1], 40), PalPass.clean(f[3], 20),
                    f[4].toIntOrNull() ?: 0, f[5].toIntOrNull() ?: 0, f.getOrNull(10)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 19132)
            }
        }
    } catch (_: Exception) { null }

    /** the link that opens Minecraft and joins the host's world */
    fun mcLink(hostIp: String, m: Mc) = "minecraft://connect/?serverUrl=$hostIp&serverPort=${m.port}"

    // ---------------- host ----------------
    fun hostReply(key: String, body: String): String {
        val o = try { JSONObject(body) } catch (_: Exception) { return "{}" }
        val id = o.optString("id").takeIf { Regex("[0-9a-f]{16}").matches(it) } ?: return "{}"
        val name = PalPass.clean(o.optString("n"), 20).takeIf { PalPass.ok(it) }?.ifEmpty { null } ?: "Player"
        val lib = HashSet<Int>(); o.optJSONArray("lib")?.let { a -> for (i in 0 until minOf(a.length(), 6000)) lib.add(a.optInt(i)) }
        val roms = HashSet<Int>(); o.optJSONArray("rom")?.let { a -> for (i in 0 until minOf(a.length(), 20000)) roms.add(a.optInt(i)) }
        val had = members.containsKey(key)
        if (id != PalPass.myId) members[key] = Member(id, name, lib, System.currentTimeMillis(), roms)          // (not this phone being its own controller in TV mode)
        Challenges.merge(o.optJSONArray("ch"))          // the party is trusted: everyone's challenges are shared through the host
        if (!had) onChange?.invoke()
        return JSONObject().put("mc", mc?.json() ?: JSONObject.NULL).put("ch", Challenges.toJson())
            .put("host", JSONObject().put("id", PalPass.myId).put("n", PalPass.name.ifEmpty { "Host" }))
            .put("m", JSONArray(members.values.map { JSONObject().put("id", it.id).put("n", it.name) })).toString()
    }
    fun leave(key: String) { if (members.remove(key) != null) onChange?.invoke() }
    fun clear() { members.clear(); mc = null; onChange?.invoke() }

    /** Game Night: games on the host that every ArmPlay guest has too (by the same console and name) */
    fun everyoneHas(g: Game): Boolean {
        val m = members.values; if (m.isEmpty()) return false
        val fp = PalPass.fingerprint(g.system, g.name)
        return m.all { fp in it.lib }
    }

    /** Link: everyone here has this very ROM (by its contents, whatever the file is called) */
    fun everyoneHasRom(g: Game): Boolean {
        val m = members.values; if (m.isEmpty()) return false
        val id = RomId.cached(g.path); if (id == 0) return false
        return m.all { id in it.roms }
    }

    // ---------------- guest ----------------
    /** check in with the host (on the party's Wi-Fi when there is one); its answer, or null */
    fun guestSync(host: String, token: String, net: android.net.Network?): JSONObject? = try {
        val url = URL("http://$host:${Couch.HTTP_PORT}/party?t=$token")
        val c = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 4000; c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        val body = JSONObject().put("id", PalPass.myId).put("n", PalPass.name.ifEmpty { android.os.Build.MODEL })
            .put("lib", JSONArray(PalPass.myFingerprints())).put("rom", JSONArray(try { RomId.mine(App.ctx) } catch (_: Throwable) { emptySet<Int>() }))
            .put("ch", Challenges.toJson()).toString().toByteArray()
        c.setFixedLengthStreamingMode(body.size); c.outputStream.use { it.write(body) }
        val r = if (c.responseCode == 200) c.inputStream.use { String(it.readBytes()) } else null
        c.disconnect()
        r?.let { JSONObject(it) }?.also { Challenges.merge(it.optJSONArray("ch")) }
    } catch (_: Exception) { null }
}
