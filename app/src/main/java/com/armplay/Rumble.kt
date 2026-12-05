package com.armplay

import android.content.Context
import android.os.VibrationEffect
import android.os.VibratorManager
import android.view.InputDevice

/**
 * One place for every buzz, used by the ArmPlay screen and by mouse mode.
 * Phone motor by default; the controller's own motors when "Use controller rumble" is on and it has them.
 * Strength: Settings > Rumble strength (Light / Medium / Strong / Max).
 */
object Rumble {
    enum class Fx { DETENT, TICK, CLICK, HEAVY }
    val LEVELS = arrayOf("Light", "Medium", "Strong", "Max")

    fun play(ctx: Context, fx: Fx, padId: Int = -1, fromPad: Boolean = false) {
        if (!Prefs.vibration) return
        val lvl = Prefs.rumbleLevel.coerceIn(0, 3)
        val amp = intArrayOf(70, 140, 205, 255)[lvl]
        val mul = floatArrayOf(0.8f, 1f, 1.35f, 1.8f)[lvl]
        val base = when (fx) { Fx.DETENT -> 9; Fx.TICK -> 14; Fx.CLICK -> 26; Fx.HEAVY -> 70 }
        val ms = (base * mul).toLong().coerceAtLeast(6)
        val a = when (fx) { Fx.DETENT -> amp * 3 / 4; Fx.TICK -> amp * 4 / 5; else -> amp }.coerceIn(1, 255)
        try {
            if (Prefs.padRumble && fromPad && padId >= 0) {
                @Suppress("DEPRECATION") val pv = InputDevice.getDevice(padId)?.vibrator
                if (pv != null && pv.hasVibrator()) {
                    pv.vibrate(VibrationEffect.createOneShot(ms + 6, if (pv.hasAmplitudeControl()) a else VibrationEffect.DEFAULT_AMPLITUDE))
                    return
                }
            }
            val v = (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator ?: return
            if (!v.hasVibrator()) return
            // the phone's own crisp "tick" / "click", made stronger or softer. Strong = the original tick.
            val prim = when (fx) {
                Fx.DETENT, Fx.TICK -> VibrationEffect.Composition.PRIMITIVE_TICK
                Fx.CLICK -> VibrationEffect.Composition.PRIMITIVE_CLICK
                Fx.HEAVY -> if (android.os.Build.VERSION.SDK_INT >= 31 && v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD))
                    VibrationEffect.Composition.PRIMITIVE_THUD else VibrationEffect.Composition.PRIMITIVE_CLICK
            }
            if (v.areAllPrimitivesSupported(prim)) {
                val scale = floatArrayOf(0.45f, 0.72f, 1f, 1f)[lvl] * (if (fx == Fx.DETENT) 0.85f else 1f)
                val c = VibrationEffect.startComposition().addPrimitive(prim, scale)
                if (lvl == 3) c.addPrimitive(prim, 1f, 12)          // Max: a double tick, as strong as it gets
                v.vibrate(c.compose())
            } else {
                // older motors: the built-in tick/click (fixed strength); Max uses the next one up
                val eff = when (fx) {
                    Fx.DETENT, Fx.TICK -> if (lvl == 3) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_TICK
                    Fx.CLICK -> if (lvl >= 2) VibrationEffect.EFFECT_HEAVY_CLICK else VibrationEffect.EFFECT_CLICK
                    Fx.HEAVY -> VibrationEffect.EFFECT_HEAVY_CLICK
                }
                if (lvl == 0 && v.hasAmplitudeControl()) v.vibrate(VibrationEffect.createOneShot(ms, a)) else v.vibrate(VibrationEffect.createPredefined(eff))
            }
        } catch (_: Exception) {}
    }
}
