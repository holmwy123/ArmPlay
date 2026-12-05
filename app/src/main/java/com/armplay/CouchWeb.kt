package com.armplay

import android.content.Context
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/**
 * A very small web server for people who don't have ArmPlay (iPhones, laptops): it serves the play page and a WebSocket
 * that carries the screen and sound one way and the controller the other. Two copies run: plain http (port 8080, the page
 * that opens from the QR code) and https (port 8443, with a certificate that ships inside ArmPlay: browsers only give
 * pages video decoding and physical gamepads when they are "secure", so the page sends people there, once, past a warning).
 */
class MiniWeb(private val port: Int, private val ctx: Context, private val secure: Boolean, private val owner: Owner) {
    interface Owner {
        fun token(): String
        fun wsOpen(c: WsClient): Boolean            // false = party is full
        fun wsMessage(c: WsClient, text: String?, data: ByteArray?)
        fun wsClose(c: WsClient)
        /** an ArmPlay guest checking in (POST /party): its game list and challenges in, the party's news out */
        fun party(key: String, body: String): String = "{}"
    }

    /** one browser connected */
    class WsClient(val sock: Socket) {
        private val q = LinkedBlockingQueue<ByteArray>(14)
        @Volatile var open = true
        @Volatile var needKey = true
        var slot = -1
        var device = "Browser"          // what the party list calls it (from its browser's user agent): iPhone, iPad, Android, Computer
        val name = sock.inetAddress?.hostAddress ?: "web"
        fun sendFrame(op: Int, p: ByteArray, off: Int = 0, len: Int = p.size - off): Boolean {
            val h = when { len < 126 -> 2; len < 65536 -> 4; else -> 10 }
            val f = ByteArray(h + len)
            f[0] = (0x80 or op).toByte()
            when (h) {
                2 -> f[1] = len.toByte()
                4 -> { f[1] = 126; f[2] = (len shr 8).toByte(); f[3] = len.toByte() }
                else -> { f[1] = 127; for (i in 0 until 8) f[2 + i] = (len.toLong() shr (56 - 8 * i)).toByte() }
            }
            System.arraycopy(p, off, f, h, len)
            return q.offer(f)
        }
        fun text(s: String) { sendFrame(1, s.toByteArray()) }
        /** a video frame: dropped (and a new key frame wanted) if this browser is behind */
        fun video(pkt: ByteArray, key: Boolean) {
            if (needKey && !key) return
            if (sendFrame(2, pkt)) { if (key) needKey = false } else { q.clear(); needKey = true }
        }
        fun audio(pkt: ByteArray) { if (q.size < 8) sendFrame(2, pkt) }
        fun pump() { try { val o = sock.getOutputStream(); while (open) { val f = q.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue; o.write(f); o.flush() } } catch (_: Exception) {} ; open = false }
        fun close() { open = false; try { sock.close() } catch (_: Exception) {} }
    }

    companion object {
        /** this phone's own certificate for the https page, made the first time and kept private to ArmPlay (nothing shared between installs) */
        // iPhones (Safari) won't open an https page whose certificate breaks Apple's rules, even after the warning: it must name the address
        // it's opened at (here: this phone's IP on the Wi-Fi), say it's for a web server, and last at most 825 days. So the certificate names
        // this phone's current addresses, and is made again when they change (a new Wi-Fi) or it nears its end
        @Synchronized fun ownCert(ctx: Context): Pair<java.security.PrivateKey, java.security.cert.Certificate> {
            val d = java.io.File(ctx.filesDir, "couch").apply { mkdirs() }
            val kf = java.io.File(d, "key2.pk8"); val cf = java.io.File(d, "cert2.der"); val af = java.io.File(d, "cert2.ips")
            val ips = localIps()
            val ipText = ips.joinToString(",") { it.joinToString(".") { b -> (b.toInt() and 255).toString() } }
            if (kf.exists() && cf.exists() && af.exists() && af.readText() == ipText) try {
                val k = java.security.KeyFactory.getInstance("RSA").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(kf.readBytes()))
                val c = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(cf.readBytes().inputStream()) as java.security.cert.X509Certificate
                if (c.notAfter.time - System.currentTimeMillis() > 7 * 86_400_000L) return k to c
            } catch (_: Exception) {}
            val kp = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val c = tlsCert(kp.public.encoded, kp.private, ips)
            kf.writeBytes(kp.private.encoded); cf.writeBytes(c.encoded); af.writeText(ipText)
            return kp.private to c
        }
        /** this phone's IPv4 addresses on its networks (Wi-Fi, hotspot) */
        private fun localIps(): List<ByteArray> = try {
            java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<java.net.Inet4Address>().map { it.address }.sortedBy { it.joinToString() }
        } catch (_: Exception) { emptyList() }
        /** a self-signed certificate for a web server, as Apple requires: v3, the addresses in subjectAltName, serverAuth, 397 days */
        private fun tlsCert(spki: ByteArray, key: java.security.PrivateKey, ips: List<ByteArray>): java.security.cert.Certificate {
            fun len(n: Int): ByteArray = when {
                n < 0x80 -> byteArrayOf(n.toByte())
                n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
                else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
            }
            fun tlv(tag: Int, body: ByteArray) = byteArrayOf(tag.toByte()) + len(body.size) + body
            fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
            fun oid(dotted: String): ByteArray {
                val p = dotted.split('.').map { it.toLong() }
                val out = java.io.ByteArrayOutputStream(); out.write((p[0] * 40 + p[1]).toInt())
                for (x0 in p.drop(2)) {
                    var x = x0; val bytes = ArrayList<Int>(); bytes.add((x and 0x7f).toInt()); x = x shr 7
                    while (x > 0) { bytes.add(((x and 0x7f) or 0x80).toInt()); x = x shr 7 }
                    for (b in bytes.reversed()) out.write(b)
                }
                return tlv(0x06, out.toByteArray())
            }
            val fmt = java.text.SimpleDateFormat("yyMMddHHmmss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            fun utc(t: Long) = tlv(0x17, fmt.format(java.util.Date(t)).toByteArray())
            val alg = seq(oid("1.2.840.113549.1.1.11"), byteArrayOf(0x05, 0x00))
            val name = seq(tlv(0x31, seq(oid("2.5.4.3"), tlv(0x0C, "ArmPlay party".toByteArray()))))
            val now = System.currentTimeMillis()
            val names = ips.fold(ByteArray(0)) { a, ip -> a + tlv(0x87, ip) } + tlv(0x82, "localhost".toByteArray())          // [7] iPAddress, [2] dNSName
            val san = seq(oid("2.5.29.17"), tlv(0x04, tlv(0x30, names)))
            val eku = seq(oid("2.5.29.37"), tlv(0x04, seq(oid("1.3.6.1.5.5.7.3.1"))))
            val bc = seq(oid("2.5.29.19"), tlv(0x04, seq()))
            val exts = tlv(0xA3, seq(san, eku, bc))
            val serial = java.math.BigInteger(64, java.security.SecureRandom()).abs().add(java.math.BigInteger.ONE)
            val tbs = seq(tlv(0xA0, tlv(0x02, java.math.BigInteger.valueOf(2).toByteArray())), tlv(0x02, serial.toByteArray()), alg, name,
                seq(utc(now - 86_400_000L), utc(now + 397L * 86_400_000L)), name, spki, exts)
            val sig = java.security.Signature.getInstance("SHA256withRSA").apply { initSign(key); update(tbs) }.sign()
            val der = seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sig))
            return java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(java.io.ByteArrayInputStream(der))
        }
    }

    private var ss: ServerSocket? = null
    @Volatile private var alive = false
    @Volatile private var logged = 0

    fun start() {
        alive = true
        ss = if (secure) {
            val (key, cert) = ownCert(ctx)
            val pw = "party".toCharArray()
            val ks = KeyStore.getInstance("PKCS12"); ks.load(null, null); ks.setKeyEntry("couch", key, pw, arrayOf(cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); kmf.init(ks, pw)
            val sc = SSLContext.getInstance("TLS"); sc.init(kmf.keyManagers, null, null)
            sc.serverSocketFactory.createServerSocket(port)
        } else ServerSocket(port)
        ss!!.reuseAddress = true
        thread(name = "couch-web-$port") {
            while (alive) {
                val s = try { ss!!.accept() } catch (_: Exception) { break }
                if (secure && logged < 8) { logged++; try { CrashLog.note(ctx, "Host: secure page: a browser connected from ${s.inetAddress?.hostAddress}") } catch (_: Throwable) { } }
                thread(name = "couch-conn") {
                    try { serve(s) } catch (e: Exception) {
                        // (a browser that refuses the certificate drops the connection here: what it said is kept, to see why)
                        if (secure && logged < 16) { logged++; try { CrashLog.note(ctx, "Host: secure page: ${e.javaClass.simpleName}: ${e.message}") } catch (_: Throwable) { } }
                    } finally { try { s.close() } catch (_: Exception) {} }
                }
            }
        }
    }
    fun stop() { alive = false; try { ss?.close() } catch (_: Exception) {} }

    private fun line(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = i.read(); if (c < 0) return null
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 4000) return null
            sb.append(c.toChar())
        }
    }

    private fun serve(s: Socket) {
        s.soTimeout = 15000
        val inp = BufferedInputStream(s.getInputStream()); val out = s.getOutputStream()
        val req = line(inp) ?: return
        val parts = req.split(" "); if (parts.size < 2) return
        val h = HashMap<String, String>()
        while (true) { val l = line(inp) ?: return; if (l.isEmpty()) break; val i = l.indexOf(':'); if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
        val path = parts[1].substringBefore('?'); val query = parts[1].substringAfter('?', "")
        fun q(k: String) = query.split('&').firstOrNull { it.startsWith("$k=") }?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        if (h["upgrade"]?.lowercase() == "websocket" && path == "/ws") {
            if (q("t") != owner.token()) { reply(out, 403, "text/plain", "no".toByteArray()); return }
            val key = h["sec-websocket-key"] ?: return
            val acc = android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()), android.util.Base64.NO_WRAP)
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $acc\r\n\r\n").toByteArray()); out.flush()
            s.soTimeout = 0
            ws(s, inp, h["user-agent"] ?: "")
            return
        }
        if (parts[0] == "POST" && path == "/party") {
            if (q("t") != owner.token()) { reply(out, 403, "text/plain", "no".toByteArray()); return }
            val n = (h["content-length"]?.toIntOrNull() ?: 0); if (n <= 0 || n > 200_000) { reply(out, 413, "text/plain", "no".toByteArray()); return }
            val b = ByteArray(n); readFully(inp, b, n)
            reply(out, 200, "application/json", owner.party(s.inetAddress?.hostAddress ?: "", String(b)).toByteArray())
            return
        }
        when (path) {
            "/", "/join", "/play" -> {
                // (which browsers ask for the page, and whether their link is still good: why one shows nothing can be seen here)
                if (logged < 24) { logged++; try { CrashLog.note(ctx, "Host: ${if (secure) "secure " else ""}page asked for by ${s.inetAddress?.hostAddress} (${if (q("session") == owner.token() || q("t") == owner.token()) "this party" else "an old party link"}; ${(h["user-agent"] ?: "").let { ua -> when { "iPhone" in ua -> "iPhone"; "Android" in ua -> "Android"; else -> ua.take(30) } }}${if ((h["user-agent"] ?: "").contains("Safari")) "" else ", home-screen app"})") } catch (_: Throwable) { } }
                // an old party's link (a Home Screen app added at an earlier party): the page still comes, and asks for this party's code
                reply(out, 200, "text/html; charset=utf-8", ctx.assets.open("couch.html").use { it.readBytes() })
            }
            "/check" -> reply(out, if (q("t") == owner.token()) 200 else 403, "text/plain", "".toByteArray())          // (is this link this party's?)
            else -> reply(out, 404, "text/plain", "not found".toByteArray())
        }
    }

    private fun reply(o: java.io.OutputStream, code: Int, type: String, body: ByteArray) {
        o.write("HTTP/1.1 $code OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        o.write(body); o.flush()
    }

    private fun ws(s: Socket, inp: InputStream, ua: String) {
        val c = WsClient(s)
        c.device = when { "iPhone" in ua -> "iPhone"; "iPad" in ua -> "iPad"; "Android" in ua -> "Android"; "Windows" in ua || "Macintosh" in ua || "X11" in ua || "CrOS" in ua -> "Computer"; else -> "Browser" }
        if (!owner.wsOpen(c)) { c.sendFrame(8, byteArrayOf(0x03, 0xE8.toByte())); c.pump(); return }
        thread(name = "couch-ws-out") { c.pump(); try { s.close() } catch (_: Exception) {} }
        try {
            while (c.open) {
                val b0 = inp.read(); val b1 = inp.read(); if (b0 < 0 || b1 < 0) break
                val op = b0 and 15; var len = (b1 and 127).toLong()
                if (len == 126L) len = ((inp.read() shl 8) or inp.read()).toLong()
                else if (len == 127L) { len = 0; for (i in 0 until 8) len = (len shl 8) or inp.read().toLong() }
                if (len > 65536) break
                val mask = ByteArray(4); val masked = (b1 and 128) != 0
                if (masked) readFully(inp, mask, 4)
                val data = ByteArray(len.toInt()); readFully(inp, data, data.size)
                if (masked) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                when (op) {
                    1 -> owner.wsMessage(c, String(data), null)
                    2 -> owner.wsMessage(c, null, data)
                    8 -> break
                    9 -> c.sendFrame(10, data)
                }
            }
        } catch (_: Exception) {}
        c.close(); owner.wsClose(c)
    }
    private fun readFully(i: InputStream, b: ByteArray, n: Int) { var o = 0; while (o < n) { val r = i.read(b, o, n - o); if (r < 0) throw java.io.EOFException(); o += r } }
}
