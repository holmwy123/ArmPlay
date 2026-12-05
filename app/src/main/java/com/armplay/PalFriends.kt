package com.armplay

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** X25519 (RFC 7748): two phones turn each other's 32-byte public keys into the same secret. Checked against the RFC's test vectors. */
object X25519 {
    private val P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val A24 = BigInteger.valueOf(121665)
    val BASE = ByteArray(32).also { it[0] = 9 }
    private fun dec(b: ByteArray) = BigInteger(1, b.reversedArray())
    private fun enc(n: BigInteger): ByteArray {
        val be = n.toByteArray(); val out = ByteArray(32)
        for (i in 0 until minOf(32, be.size)) out[i] = be[be.size - 1 - i]
        return out
    }
    fun mult(k: ByteArray, u: ByteArray): ByteArray {
        val kc = k.copyOf(); kc[0] = (kc[0].toInt() and 248).toByte(); kc[31] = ((kc[31].toInt() and 127) or 64).toByte()
        val kk = dec(kc)
        val uc = u.copyOf(); uc[31] = (uc[31].toInt() and 127).toByte()
        val x1 = dec(uc).mod(P)
        var x2 = BigInteger.ONE; var z2 = BigInteger.ZERO; var x3 = x1; var z3 = BigInteger.ONE; var swap = false
        for (t in 254 downTo 0) {
            val kt = kk.testBit(t)
            if (swap != kt) { val a = x2; x2 = x3; x3 = a; val b = z2; z2 = z3; z3 = b }
            swap = kt
            val a = x2.add(z2).mod(P); val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P); val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P); val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P); val cb = c.multiply(b).mod(P)
            val s = da.add(cb).mod(P); x3 = s.multiply(s).mod(P)
            val df = da.subtract(cb).mod(P); z3 = x1.multiply(df.multiply(df).mod(P)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P)).mod(P)
        }
        if (swap) { val a = x2; x2 = x3; x3 = a; val b = z2; z2 = z3; z3 = b }
        return enc(x2.multiply(z2.modPow(P.subtract(BigInteger.valueOf(2)), P)).mod(P))
    }
}

/**
 * PalPass friends. You show a QR code (a link: armplay://pal?k=<your public key>&n=<your name>) and your friend scans it with any
 * camera app, which opens ArmPlay; then you scan theirs. Each phone ends up with the other's public key and works out the same
 * secret from it. When two friends are near each other they prove they hold that secret (a challenge over Bluetooth), so a friend
 * can't be faked by copying a name, and "nearby" shows on Home. The secret itself never goes over the air.
 */
object PalFriends {
    class Friend(val pub: ByteArray, var name: String, val added: Long) {
        val kid: String = kidOf(pub)
        val key: ByteArray? by lazy { shared(pub) }
    }

    private val p get() = Prefs.p
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun unb64(s: String): ByteArray? = try { Base64.decode(s, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) } catch (_: Exception) { null }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun hexOf(b: ByteArray) = hex(b)
    fun kidOf(pub: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(pub).copyOf(8))
    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    // ---------- my key pair (made once, kept only on this phone, left out of backups) ----------
    private fun priv(): ByteArray {
        p.getString("ppPriv", null)?.let { s -> unb64(s)?.takeIf { it.size == 32 }?.let { return it } }
        val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
        p.edit().putString("ppPriv", b64(k)).commit()
        return k
    }
    val pub: ByteArray by lazy { X25519.mult(priv(), X25519.BASE) }
    val myKid: String get() = kidOf(pub)

    fun link(): String = "armplay://pal?k=${b64(pub)}&n=${Uri.encode(PalPass.name.ifEmpty { "Player" })}"

    fun qr(text: String, px: Int): Bitmap? = try {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
        val w = m.width; val h = m.height
        val px0 = IntArray(w * h) { if (m.get(it % w, it / w)) Color.BLACK else Color.WHITE }
        val small = Bitmap.createBitmap(px0, w, h, Bitmap.Config.ARGB_8888)
        Bitmap.createScaledBitmap(small, px, px, false)          // no smoothing: crisp squares
    } catch (_: Throwable) { null }

    // ---------- the friends ----------
    @Volatile private var cache: List<Friend>? = null
    fun friends(): List<Friend> = cache ?: try {
        val a = JSONArray(p.getString("ppFriends", "[]"))
        (0 until a.length()).mapNotNull { i -> val o = a.getJSONObject(i)
            unb64(o.getString("k"))?.takeIf { it.size == 32 }?.let { Friend(it, o.optString("n", "Friend"), o.optLong("a")) } }
    } catch (_: Exception) { emptyList() }.also { cache = it }
    private fun save(l: List<Friend>) {
        val a = JSONArray(); for (f in l) a.put(JSONObject().put("k", b64(f.pub)).put("n", f.name).put("a", f.added))
        p.edit().putString("ppFriends", a.toString()).commit(); cache = l; tokCache = null
    }
    fun has(kid: String) = friends().any { it.kid == kid }

    /** the link from someone's code: their public key and name, or null if it isn't a good PalPass code */
    fun parse(u: Uri): Pair<ByteArray, String>? {
        if (u.scheme != "armplay" || u.host != "pal") return null
        val k = unb64(u.getQueryParameter("k") ?: return null)?.takeIf { it.size == 32 } ?: return null
        if (k.contentEquals(pub)) return null
        val n = PalPass.clean(u.getQueryParameter("n") ?: "", 20).takeIf { PalPass.ok(it) }?.ifEmpty { null } ?: "Player"
        return k to n
    }
    /** false if the key can't make a secret with ours (all zeros: a bad key) */
    fun add(k: ByteArray, name: String): Boolean {
        if (shared(k) == null) return false
        save(friends().filter { it.kid != kidOf(k) } + Friend(k, name, System.currentTimeMillis()))
        PalPass.onChange?.invoke(); return true
    }
    fun remove(kid: String) { save(friends().filter { it.kid != kid }); nearby.remove(kid); PalPass.onChange?.invoke() }

    /** the secret two friends share: X25519 of my private key and their public key, run through HMAC with a label */
    fun shared(theirPub: ByteArray): ByteArray? {
        val s = X25519.mult(priv(), theirPub)
        return if (s.all { it == 0.toByte() }) null else hmac(s, "PalPass friend v1".toByteArray())
    }

    // ---------- proving it is you, and being near ----------
    /** challenge = 16 random bytes + the asker's key id (8 bytes) */
    fun makeChallenge(): ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) } + (myKid.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    /** someone connected and asked: if they are my friend, answer with an HMAC only we two can make; otherwise nothing */
    fun answer(ch: ByteArray): ByteArray {
        if (ch.size != 24) return ByteArray(0)
        val asker = hex(ch.copyOfRange(16, 24))
        val key = friends().firstOrNull { it.kid == asker }?.key ?: return ByteArray(0)
        return hmac(key, ch.copyOfRange(0, 16) + "R".toByteArray()).copyOf(16)
    }
    fun verify(ch: ByteArray, resp: ByteArray, kid: String): Boolean {
        val key = friends().firstOrNull { it.kid == kid }?.key ?: return false
        return MessageDigest.isEqual(hmac(key, ch.copyOfRange(0, 16) + "R".toByteArray()).copyOf(16), resp)
    }

    /** the friends-of-friends list: sealed with AES-GCM under the secret two friends share, so only that friend can read it */
    fun seal(kid: String, plain: ByteArray): ByteArray {
        val key = friends().firstOrNull { it.kid == kid }?.key ?: return ByteArray(0)
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hmac(key, "relay".toByteArray()), "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(kid.toByteArray())
        return iv + c.doFinal(plain)
    }
    /** null if it isn't from that friend (or was changed on the way) */
    fun open(kid: String, data: ByteArray): ByteArray? {
        if (data.size < 29 || data.size > 4096) return null
        val key = friends().firstOrNull { it.kid == kid }?.key ?: return null
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, SecretKeySpec(hmac(key, "relay".toByteArray()), "AES"), GCMParameterSpec(128, data.copyOfRange(0, 12)))
            c.updateAAD(myKid.toByteArray()); c.doFinal(data, 12, data.size - 12)
        } catch (_: Exception) { null }
    }

    // ---------- friends find each other without any fixed id ----------
    // Every 15 minutes each friend gets a new advert token made from the secret you share (a 4-byte tag, first byte 2). Your friend works out the
    // same tokens and spots you; anyone else just sees random-looking bytes that never repeat.
    private fun tokenFor(f: Friend, bucket: Long): ByteArray? {
        val k = f.key ?: return null
        val t = hmac(k, "tok".toByteArray() + java.nio.ByteBuffer.allocate(8).putLong(bucket).array()).copyOf(4)
        return byteArrayOf(2) + t
    }
    fun myTokens(bucket: Long): List<ByteArray> = friends().mapNotNull { tokenFor(it, bucket) }
    @Volatile private var tokCache: Pair<Long, Map<String, Friend>>? = null
    fun matchToken(tok: ByteArray): Friend? {
        val b = System.currentTimeMillis() / PalPass.TOKEN_MS
        var c = tokCache
        if (c == null || c.first != b) {
            val m = HashMap<String, Friend>()
            for (f in friends()) for (d in -1L..1L) tokenFor(f, b + d)?.let { m[hex(it)] = f }
            c = b to m; tokCache = c
        }
        return c.second[hex(tok)]
    }
    fun seen(kid: String) = proven(null, kid)

    const val HERE_MS = 120_000L
    val nearby = ConcurrentHashMap<String, Long>()                       // friend key id -> when last heard
    private val tokens = ConcurrentHashMap<String, Pair<String, Long>>() // advert token -> friend key id (their token stays the same for 15 minutes)
    fun proven(token: String?, kid: String) {
        val now = System.currentTimeMillis()
        val was = (nearby[kid] ?: 0) > now - HERE_MS
        nearby[kid] = now
        if (token != null) { tokens[token] = kid to now; tokens.entries.removeAll { now - it.value.second > 40 * 60_000L } }
        if (!was) PalPass.onChange?.invoke()
    }
    /** an advert with a token that already proved itself: still here */
    fun heard(token: String) { tokens[token]?.let { nearby[it.first] = System.currentTimeMillis() } }
    fun nearbyNow(): List<Friend> { val t = System.currentTimeMillis() - HERE_MS; return friends().filter { (nearby[it.kid] ?: 0) > t } }
}
