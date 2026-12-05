package com.armplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * ArmPlay's own wireless-debugging helper (what Shizuku does, built in): ArmPlay pairs with the phone's Wireless debugging
 * once, then talks to it like a computer running adb would. That lets it do things apps normally can't: read the FPS,
 * switch airplane mode, close a game, keep the Home button helper switched on, and open ArmPlay from any game.
 *
 * Wireless debugging only works on Wi-Fi. After a restart Android switches it off; ArmPlay switches it back on by itself
 * (it gives itself that permission the first time it connects) as soon as you're on Wi-Fi. On mobile data the features
 * that need it are simply off.
 */
object Adb {
    enum class State { NOT_SET_UP, NO_WIFI, CONNECTING, CONNECTED, FAILED }
    @Volatile var state = State.NOT_SET_UP; private set
    var onChange: (() -> Unit)? = null

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "adb") }
    private val io = Executors.newCachedThreadPool { r -> Thread(r, "adb-io") }
    @Volatile private var mgr: Manager? = null

    fun init(ctx: Context) { if (!::app.isInitialized) { app = ctx.applicationContext; watchWifi() } }
    // after a restart the phone usually isn't on Wi-Fi yet when ArmPlay's Home button helper starts, so that first try finds no Wi-Fi.
    // So: whenever Wi-Fi comes up, try again (a few times: right after a restart Wireless debugging can take a while to answer)
    private fun watchWifi() {
        try {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val req = android.net.NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: android.net.Network) { if (paired && !ready()) retrySoon(0) }
            })
        } catch (_: Exception) { }
    }
    private var tries = 0
    private val retry = Runnable { if (paired && !ready()) ensure() }
    /** one more go a little later (one waiting at a time; up to 6 after Wi-Fi comes up, further apart each time) */
    private fun retrySoon(n: Int) {
        if (n == 0) tries = 0
        if (tries >= 6 || ready() || !paired) return
        main.removeCallbacks(retry); main.postDelayed(retry, if (tries == 0) 3000L else 8000L * tries); tries++
    }
    val paired get() = Prefs.p.getBoolean("adbPaired", false)
    fun ready() = state == State.CONNECTED && mgr?.isConnected == true
    fun canWriteSecure() = ::app.isInitialized &&
        app.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    private fun setState(s: State) { if (state != s) { state = s; main.post { onChange?.invoke() } } }

    fun label(): String = when (state) {
        State.NOT_SET_UP -> "Set up"
        State.NO_WIFI -> "Needs Wi-Fi"
        State.CONNECTING -> "Connecting…"
        State.CONNECTED -> "Connected"
        State.FAILED -> if (paired) "Not connected" else "Set up"
    }

    private fun onWifi(): Boolean = try {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
            cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    } catch (_: Exception) { false }

    /** connects if it can (paired, on Wi-Fi); quiet and quick when it's already connected */
    fun ensure(done: ((Boolean) -> Unit)? = null) {
        if (!::app.isInitialized) { done?.invoke(false); return }
        pool.execute {
            val ok = connectNow()
            if (done != null) main.post { done(ok) }
        }
    }
    private fun connectNow(): Boolean {
        if (!paired) { setState(State.NOT_SET_UP); return false }
        if (mgr?.isConnected == true) { setState(State.CONNECTED); return true }
        if (!onWifi()) { setState(State.NO_WIFI); return false }
        setState(State.CONNECTING)
        val m = manager() ?: run { setState(State.FAILED); return false }
        // after a restart Wireless debugging is off: switch it back on (ArmPlay may, once it has connected one time)
        if (canWriteSecure()) try {
            if (Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0) == 0) {
                Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1); Thread.sleep(2500)
            }
        } catch (_: Exception) {}
        val ok = try { m.connectTls(app, 8000) || m.isConnected } catch (_: Exception) { false }
        if (!ok) { setState(State.FAILED); retrySoon(1); return false }
        setState(State.CONNECTED)
        afterConnect()
        return true
    }
    /** first connection: let ArmPlay switch Wireless debugging on after restarts, and keep the Home button helper on */
    private fun afterConnect() {
        val p = app.packageName
        if (!canWriteSecure()) exec("pm grant $p android.permission.WRITE_SECURE_SETTINGS")
        exec("appops set $p WRITE_SETTINGS allow")
        keepHelperOn(app)
    }

    /** the phone (or a cleaner app) switched the Home button helper off: switch it back on */
    fun keepHelperOn(ctx: Context) {
        if (!Prefs.p.getBoolean("homeWanted", false) || !canWriteSecure()) return
        try {
            val cr = ctx.contentResolver
            val me = ctx.packageName + "/" + HomeButtonService::class.java.name
            val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
            if (cur.contains("HomeButtonService")) return
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, if (cur.isEmpty()) me else "$cur:$me")
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        } catch (_: Exception) {}
    }

    /** runs a shell command (as adb would) and returns what it printed; null if not connected. Never on the main thread. */
    fun exec(cmd: String, timeoutMs: Long = 4000): String? {
        val m = mgr ?: return null
        if (!m.isConnected) { if (state == State.CONNECTED) setState(State.FAILED); return null }
        return try {
            io.submit<String> { m.openStream("shell:$cmd").use { st -> st.openInputStream().use { String(it.readBytes()) } } }
                .get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) { null }
    }
    /** a shell command left running with its pipes open (the party's virtual controllers use `hid -`); null if not connected */
    fun stream(cmd: String): io.github.muntashirakon.adb.AdbStream? {
        val m = mgr ?: return null
        if (!m.isConnected) return null
        return try { m.openStream("shell:$cmd") } catch (_: Exception) { null }
    }
    /** the same, off the main thread, with the answer back on it */
    fun run(cmd: String, done: ((String?) -> Unit)? = null) {
        io.execute { val r = exec(cmd); if (done != null) main.post { done(r) } }
    }

    /** closes an app completely: stops it and takes it off the recent-apps screen (like swiping it away). Off the main thread. */
    fun closeApp(ctx: Context, pkg: String, done: (() -> Unit)? = null) {
        if (pkg == PlayActivity.PKG) { PlayActivity.close(ctx); if (done != null) main.postDelayed(done, 700); return }          // a game ArmPlay plays itself
        io.execute {
            exec("am force-stop $pkg")
            exec("CLASSPATH=${ctx.applicationInfo.sourceDir} app_process /system/bin ${ShellMain::class.java.name} rmtask $pkg", 6000)
            if (done != null) main.post(done)
        }
    }

    fun forget() {
        try { mgr?.disconnect() } catch (_: Exception) {}
        mgr = null
        Prefs.p.edit().putBoolean("adbPaired", false).apply()
        File(app.filesDir, "adb").deleteRecursively()
        setState(State.NOT_SET_UP)
    }

    // ---------------------------------------------------------------- pairing (once)
    private var pairMdns: AdbMdns? = null
    @Volatile private var pairHost: String? = null
    @Volatile private var pairPort = -1

    /** 1. look for the phone's pairing screen, 2. a notification takes the 6-digit code (so the code stays on screen) */
    fun startPairing(ctx: Context) {
        init(ctx)
        pairPort = -1
        try { pairMdns?.stop() } catch (_: Exception) {}
        pairMdns = AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port ->
            if (host != null && port > 0) { pairHost = host.hostAddress; pairPort = port }
        }.also { it.start() }
        PairNote.show(app, "Tap “Pair device with pairing code”, then type the code here", ask = true)
        main.postDelayed({ try { pairMdns?.stop() } catch (_: Exception) {} }, 10 * 60_000L)
    }

    /** the code typed into the notification */
    fun pair(code: String) {
        pool.execute {
            var waited = 0
            while (pairPort <= 0 && waited < 10_000) { Thread.sleep(250); waited += 250 }
            if (pairPort <= 0) {
                PairNote.show(app, "Couldn’t find the pairing screen. Open “Pair device with pairing code”, then type the new code", ask = true)
                return@execute
            }
            val m = manager()
            val ok = try { m != null && m.pair(pairHost ?: "127.0.0.1", pairPort, code.trim()) } catch (_: Exception) { false }
            if (!ok) { PairNote.show(app, "That code didn’t work. Type the code that’s showing now", ask = true); return@execute }
            Prefs.p.edit().putBoolean("adbPaired", true).apply()
            try { pairMdns?.stop() } catch (_: Exception) {}
            PairNote.show(app, "Paired. Connecting…", ask = false)
            if (connectNow()) {
                PairNote.show(app, "ArmPlay is connected. You can close Wireless debugging", ask = false)
                main.postDelayed({ PairNote.cancel(app) }, 6000)
            } else PairNote.show(app, "Paired, but couldn’t connect yet. Make sure Wireless debugging is on", ask = false)
        }
    }

    // ---------------------------------------------------------------- ArmPlay's own key (made once, kept in its private files)
    private class Manager(private val key: PrivateKey, private val cert: Certificate) : AbsAdbConnectionManager() {
        init { setApi(Build.VERSION.SDK_INT) }
        override fun getPrivateKey(): PrivateKey = key
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "ArmPlay"
    }
    @Synchronized private fun manager(): Manager? {
        mgr?.let { return it }
        return try {
            val d = File(app.filesDir, "adb").apply { mkdirs() }
            val kf = File(d, "key.pk8"); val cf = File(d, "cert.der")
            val key: PrivateKey; val cert: Certificate
            if (kf.exists() && cf.exists()) {
                key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
                cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(cf.readBytes()))
            } else {
                val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                key = kp.private
                cert = selfSigned(kp.public.encoded, key)
                kf.writeBytes(key.encoded); cf.writeBytes(cert.encoded)
            }
            Manager(key, cert).also { mgr = it }
        } catch (_: Exception) { null }
    }

    /** a minimal self-signed certificate ("CN=ArmPlay", 10 years), written out by hand so no extra library is needed */
    fun selfSigned(spki: ByteArray, key: PrivateKey): Certificate {
        fun len(n: Int): ByteArray = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        }
        fun tlv(tag: Int, body: ByteArray) = byteArrayOf(tag.toByte()) + len(body.size) + body
        fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
        fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
        fun oid(dotted: String): ByteArray {
            val p = dotted.split('.').map { it.toLong() }
            val out = ByteArrayOutputStream(); out.write((p[0] * 40 + p[1]).toInt())
            for (x0 in p.drop(2)) {
                var x = x0; val bytes = ArrayList<Int>(); bytes.add((x and 0x7f).toInt()); x = x shr 7
                while (x > 0) { bytes.add(((x and 0x7f) or 0x80).toInt()); x = x shr 7 }
                for (b in bytes.reversed()) out.write(b)
            }
            return tlv(0x06, out.toByteArray())
        }
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        fun utc(t: Long) = tlv(0x17, fmt.format(Date(t)).toByteArray())
        val alg = seq(oid("1.2.840.113549.1.1.11"), byteArrayOf(0x05, 0x00))                 // sha256WithRSAEncryption
        val name = seq(tlv(0x31, seq(oid("2.5.4.3"), tlv(0x0C, "ArmPlay".toByteArray()))))
        val now = System.currentTimeMillis()
        val tbs = seq(tlv(0xA0, int(BigInteger.valueOf(2))), int(BigInteger.valueOf(now)), alg, name,
            seq(utc(now - 86_400_000L), utc(now + 3650L * 86_400_000L)), name, spki)
        val sig = Signature.getInstance("SHA256withRSA").apply { initSign(key); update(tbs) }.sign()
        val der = seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sig))
        return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der))
    }
}

/** the pairing notification: type the code from Wireless debugging into it without leaving the pairing screen */
object PairNote {
    private const val CH = "adb-pair"; private const val ID = 7701; const val KEY = "code"
    fun show(ctx: Context, text: String, ask: Boolean) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CH, "Wireless debugging pairing", NotificationManager.IMPORTANCE_HIGH))
        val b = Notification.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("ArmPlay: pair with Wireless debugging")
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(false).setAutoCancel(false).setOngoing(ask)
        if (ask) {
            val ri = RemoteInput.Builder(KEY).setLabel("Pairing code").build()
            val pi = PendingIntent.getBroadcast(ctx, 1, Intent(ctx, PairReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            b.addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_launcher_foreground), "Enter code", pi)
                .addRemoteInput(ri).build())
        }
        try { nm.notify(ID, b.build()) } catch (_: SecurityException) {}
    }
    fun cancel(ctx: Context) { ctx.getSystemService(NotificationManager::class.java)?.cancel(ID) }
}

class PairReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val code = RemoteInput.getResultsFromIntent(i)?.getCharSequence(PairNote.KEY)?.toString()?.filter { it.isDigit() } ?: return
        Prefs.init(c); Adb.init(c)
        PairNote.show(c, "Pairing…", ask = false)
        Adb.pair(code)
    }
}
