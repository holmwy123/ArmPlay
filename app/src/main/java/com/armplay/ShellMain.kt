package com.armplay

/**
 * Runs with the wireless-debugging helper's permissions (started through it as
 * `CLASSPATH=<ArmPlay> app_process /system/bin com.armplay.ShellMain ...`), the way Shizuku apps reach things normal apps
 * can't. Used for per-app volume: Android lets each playing sound be turned down on its own (it's how Xiaomi's
 * "adjust media sound in multiple apps" works), just not by ordinary apps.
 *
 *   list              -> one line per playing sound: "<app uid>"
 *   set <uid> <0..1>  -> that app's sounds at this volume
 *   rmtask <package>  -> takes the app off the recent-apps screen (closing a game fully, like swiping it away)
 */
object ShellMain {
    @JvmStatic fun main(args: Array<String>) {
        if (args.getOrNull(0) == "rmtask") { removeTasks(args.getOrNull(1) ?: ""); System.exit(0) }
        try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "audio") as android.os.IBinder
            val svc = Class.forName("android.media.IAudioService\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
            val list = svc.javaClass.getMethod("getActivePlaybackConfigurations").invoke(svc) as List<*>
            when (args.getOrNull(0)) {
                "list" -> for (c in list) if (c != null) println(uid(c))
                "set" -> {
                    val want = args[1].toInt(); val v = args[2].toFloat().coerceIn(0f, 1f)
                    var n = 0
                    for (c in list) if (c != null && uid(c) == want) { if (setVolume(c, v)) n++ }
                    println("ok $n")
                }
                else -> println("usage: list | set <uid> <volume>")
            }
        } catch (e: Throwable) { println("err $e") }
        System.exit(0)
    }
    /** every recent-apps card of this app, removed (as swiping it away does) */
    private fun removeTasks(pkg: String) {
        try {
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            val slice = atm.javaClass.getMethod("getRecentTasks", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(atm, 50, 0, 0)
            val list = slice.javaClass.getMethod("getList").invoke(slice) as List<*>
            var n = 0
            for (t in list) {
                if (t == null) continue
                val intent = try { t.javaClass.getField("baseIntent").get(t) as? android.content.Intent } catch (_: Throwable) { null }
                val comp = intent?.component?.packageName
                    ?: try { (t.javaClass.getField("realActivity").get(t) as? android.content.ComponentName)?.packageName } catch (_: Throwable) { null }
                if (comp != pkg) continue
                val id = t.javaClass.getField("taskId").getInt(t)
                atm.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType).invoke(atm, id); n++
            }
            println("ok $n")
        } catch (e: Throwable) { println("err $e") }
    }
    private fun uid(c: Any): Int = c.javaClass.getMethod("getClientUid").invoke(c) as Int
    private fun setVolume(c: Any, v: Float): Boolean = try {
        val proxy = c.javaClass.getMethod("getPlayerProxy").invoke(c)
        if (proxy == null) false else { proxy.javaClass.getMethod("setVolume", Float::class.javaPrimitiveType).invoke(proxy, v); true }
    } catch (_: Throwable) { false }
}
