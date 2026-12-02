package com.armplay

import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * "Where you play" (optional, off until you switch it on in Settings): when a session starts ArmPlay notes roughly where
 * you are, only to about a kilometre, and the name of the area (neighbourhood or town). It stays on your phone and only
 * shows up in your recaps. Settings can forget every place at any time.
 */
object Places {
    private val bg = Executors.newSingleThreadExecutor { r -> Thread(r, "places") }
    private val main = Handler(Looper.getMainLooper())

    fun allowed(ctx: Context) = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun on(ctx: Context) = Prefs.wherePlay && allowed(ctx)

    /** roughly where you are now: done(area name, lat, lon), or nothing if it can't tell */
    fun capture(ctx: Context, done: (String, Double, Double) -> Unit) {
        if (!on(ctx)) return
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return
        val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { try { lm.isProviderEnabled(it) } catch (_: Exception) { false } } ?: return
        fun got(loc: Location?) {
            val l = loc ?: (try { lm.getLastKnownLocation(provider) } catch (_: SecurityException) { null }) ?: return
            // about a kilometre: the exact spot is never kept
            val lat = (l.latitude * 100).roundToInt() / 100.0; val lon = (l.longitude * 100).roundToInt() / 100.0
            bg.execute {
                val name = try {
                    @Suppress("DEPRECATION")
                    Geocoder(ctx, Locale.getDefault()).getFromLocation(lat, lon, 1)?.firstOrNull()?.let { a ->
                        listOfNotNull(a.subLocality ?: a.locality, if (a.subLocality != null) a.locality else a.adminArea).distinct().joinToString(", ")
                    }
                } catch (_: Exception) { null } ?: "%.2f, %.2f".format(lat, lon)
                main.post { done(name, lat, lon) }
            }
        }
        try { lm.getCurrentLocation(provider, null, ctx.mainExecutor) { got(it) } }
        catch (_: SecurityException) {} catch (_: Exception) { got(null) }
    }

    /** Settings > "Forget my places" */
    fun forgetAll() {
        val e = Prefs.p.edit()
        for ((k, v) in Prefs.p.all) if (k.startsWith("sess:") && v is String) {
            try {
                val a = org.json.JSONArray(v)
                for (i in 0 until a.length()) { val o = a.getJSONObject(i); o.remove("pl"); o.remove("la"); o.remove("lo") }
                e.putString(k, a.toString())
            } catch (_: Exception) {}
        }
        e.apply()
    }
}
