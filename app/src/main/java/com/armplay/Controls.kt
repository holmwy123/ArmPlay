package com.armplay

import android.content.Context
import android.view.KeyEvent
import org.json.JSONObject
import java.io.File

/**
 * Controls for ArmPlay's own emulators: which of your controller's buttons does which of the game's.
 *
 * A layout maps a controller button (Android's key code: BUTTON_A is the bottom button) to what goes to the emulator, written as the
 * RetroPad button it is (also an Android key code, the way LibretroDroid reads them: BUTTON_B is the RetroPad's bottom button, BUTTON_A its
 * right one, BUTTON_Y its left, BUTTON_X its top). Each core then turns RetroPad buttons into its console's (Mupen64Plus: RetroPad B is the
 * N64's A, Y its B, L2 its Z, R2 holds "C buttons").
 *
 * Which layout a game uses, first match wins:
 *   1. your own for that game (changed in its Controls)
 *   2. its preset (every Mario Kart: Mario Kart controls) unless you picked the system's
 *   3. your own for that system (Settings > Emulators)
 *   4. nothing: the usual button-for-button layout
 * Presets only ever match the games they're for (by name), so no other game changes.
 *
 * Kept as small files (controls/<name>.json) rather than in Prefs: the game runs in its own process and reads them again when you come
 * back to it, so a change made in the launcher while the game is paused applies straight away.
 */
object Controls {
    private const val A = KeyEvent.KEYCODE_BUTTON_A; private const val B = KeyEvent.KEYCODE_BUTTON_B
    private const val X = KeyEvent.KEYCODE_BUTTON_X; private const val Y = KeyEvent.KEYCODE_BUTTON_Y
    private const val L1 = KeyEvent.KEYCODE_BUTTON_L1; private const val R1 = KeyEvent.KEYCODE_BUTTON_R1
    private const val L2 = KeyEvent.KEYCODE_BUTTON_L2; private const val R2 = KeyEvent.KEYCODE_BUTTON_R2
    private const val L3 = KeyEvent.KEYCODE_BUTTON_THUMBL; private const val R3 = KeyEvent.KEYCODE_BUTTON_THUMBR
    private const val ST = KeyEvent.KEYCODE_BUTTON_START; private const val SE = KeyEvent.KEYCODE_BUTTON_SELECT
    const val NONE = 0          // (a controller button that does nothing in this game)

    /** your controller's buttons, in the order the editor shows them */
    val PHYS = listOf(A, B, X, Y, L1, R1, L2, R2, L3, R3, ST, SE)
    fun physName(k: Int) = when (k) { A -> "A"; B -> "B"; X -> "X"; Y -> "Y"; L1 -> "LB"; R1 -> "RB"; L2 -> "LT"; R2 -> "RT"; L3 -> "L3"; R3 -> "R3"; ST -> "Start"; SE -> "Select"; else -> "?" }
    /** button for button, by position (ArmPlay's usual: the controller's bottom button is the RetroPad's bottom button) */
    fun standard(k: Int) = when (k) { A -> B; B -> A; X -> Y; Y -> X; else -> k }

    /** a game button: what's sent, and its name on that console */
    class Target(val key: Int, val label: String)
    /** the systems the editor knows the buttons of (any other built-in system shows RetroPad names) */
    fun targets(sys: String): List<Target> = when (sys) {
        "n64" -> listOf(Target(B, "A"), Target(Y, "B"), Target(L2, "Z"), Target(L1, "L"), Target(R1, "R"), Target(R2, "C buttons (hold, with A B X Y)"), Target(ST, "Start"))
        "snes" -> listOf(Target(B, "B"), Target(A, "A"), Target(Y, "Y"), Target(X, "X"), Target(L1, "L"), Target(R1, "R"), Target(ST, "Start"), Target(SE, "Select"))
        "gba" -> listOf(Target(A, "A"), Target(B, "B"), Target(L1, "L"), Target(R1, "R"), Target(ST, "Start"), Target(SE, "Select"))
        "nes", "gb", "gbc" -> listOf(Target(A, "A"), Target(B, "B"), Target(ST, "Start"), Target(SE, "Select"))
        "ds" -> listOf(Target(A, "A"), Target(B, "B"), Target(X, "X"), Target(Y, "Y"), Target(L1, "L"), Target(R1, "R"), Target(ST, "Start"), Target(SE, "Select"))
        "3ds" -> listOf(Target(A, "A"), Target(B, "B"), Target(X, "X"), Target(Y, "Y"), Target(L1, "L"), Target(R1, "R"), Target(L2, "ZL"), Target(R2, "ZR"), Target(ST, "Start"), Target(SE, "Select"))
        else -> listOf(Target(B, "B (bottom)"), Target(A, "A (right)"), Target(Y, "Y (left)"), Target(X, "X (top)"), Target(L1, "L"), Target(R1, "R"), Target(L2, "L2"), Target(R2, "R2"), Target(L3, "L3"), Target(R3, "R3"), Target(ST, "Start"), Target(SE, "Select"))
    }

    /** a built-in layout for some games, with names for what the game's buttons do in them */
    class Preset(val name: String, val map: Map<Int, Int>, val labels: Map<Int, String>)
    /** every Mario Kart: steer with the D-pad or left stick, the far-right button gas, the bottom one brake, LT (and LB) item, RT (and RB) hop and drift, like today's Mario Kart */
    private fun marioKart(sys: String): Preset? {
        // the game's own button for gas, brake, item, hop (as RetroPad buttons this system's core reads)
        val (gas, brake, item, hop) = when (sys) {
            "n64" -> listOf(B, Y, L2, R1)          // N64 A, B, Z, R
            "snes" -> listOf(B, Y, A, R1)          // SNES B, Y, A, R
            "gba", "ds", "3ds" -> listOf(A, B, L1, R1)          // A, B, L, R
            else -> return null
        }
        val m = PHYS.associateWith { standard(it) }.toMutableMap()
        m[B] = gas; m[A] = brake          // (the far-right button is gas, like A on a Nintendo controller; the bottom one brakes)
        m[L1] = item; m[L2] = item; m[R1] = hop; m[R2] = hop
        if (sys == "snes") m[X] = X          // (SNES X: look behind)
        val lab = mapOf(gas to "Gas", brake to "Brake", item to "Item", hop to "Hop / drift")
        return Preset("Mario Kart controls", m, lab)
    }
    fun preset(sys: String, name: String): Preset? = if (PalPass.norm(name).contains("mariokart")) marioKart(sys) else null

    // ---------- stored layouts ----------
    private fun dir(ctx: Context) = File(ctx.filesDir, "controls").also { it.mkdirs() }
    private fun gameFile(ctx: Context, key: String) = File(dir(ctx), "game_" + key.replace(Regex("[^A-Za-z0-9]"), "_") + ".json")
    private fun sysFile(ctx: Context, sys: String) = File(dir(ctx), "sys_" + sys.replace(Regex("[^A-Za-z0-9]"), "_") + ".json")
    private fun read(f: File): JSONObject? = try { if (f.exists()) JSONObject(f.readText()) else null } catch (_: Exception) { null }
    private fun readMap(o: JSONObject?): Map<Int, Int>? = o?.optJSONObject("map")?.let { m -> m.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { it to m.getInt(k) } }.toMap() }
    private fun write(f: File, o: JSONObject) = try { f.writeText(o.toString()) } catch (_: Exception) { }

    /** what a game's Controls shows: 0 its preset, 1 the system's, 2 your own for it */
    fun mode(ctx: Context, sys: String, key: String, name: String): Int {
        val o = read(gameFile(ctx, key))
        return when { o?.has("map") == true -> 2; o?.optBoolean("std") == true || preset(sys, name) == null -> 1; else -> 0 }
    }
    fun useSystem(ctx: Context, key: String) = write(gameFile(ctx, key), JSONObject().put("std", true))
    fun usePreset(ctx: Context, key: String) { try { gameFile(ctx, key).delete() } catch (_: Exception) { } }
    fun resetSystem(ctx: Context, sys: String) { try { sysFile(ctx, sys).delete() } catch (_: Exception) { } }
    fun systemCustom(ctx: Context, sys: String) = sysFile(ctx, sys).exists()

    /** the layout in use: null for the usual button-for-button (the game then uses its own rules, like Run & jump buttons) */
    fun layout(ctx: Context, sys: String, key: String, name: String): Map<Int, Int>? {
        val g = read(gameFile(ctx, key))
        readMap(g)?.let { return it }
        if (g?.optBoolean("std") != true) preset(sys, name)?.let { return it.map }
        return readMap(read(sysFile(ctx, sys)))
    }
    /** the system's own layout (Settings > Emulators), or null */
    fun systemLayout(ctx: Context, sys: String) = readMap(read(sysFile(ctx, sys)))

    /** your controller button [phys] now does [target]: the button that did it before swaps to what [phys] did, so nothing is lost.
     *  Saved for the game (key not null) or the whole system */
    fun assign(ctx: Context, sys: String, key: String?, name: String, phys: Int, target: Int) {
        val cur = (if (key != null) layout(ctx, sys, key, name) else systemLayout(ctx, sys))?.toMutableMap() ?: mutableMapOf()
        for (p in PHYS) if (p !in cur) cur[p] = standard(p)
        val old = cur[phys] ?: standard(phys)
        if (old == target) return
        for (p in PHYS) if (p != phys && cur[p] == target) cur[p] = old
        cur[phys] = target
        val m = JSONObject(); for ((p, t) in cur) m.put(p.toString(), t)
        write(if (key != null) gameFile(ctx, key) else sysFile(ctx, sys), JSONObject().put("map", m))
    }
    /** the controller buttons that do [target] in this layout ("A / LT"), or "Nothing" */
    fun whoDoes(lay: Map<Int, Int>?, target: Int): String {
        val ps = PHYS.filter { (lay?.get(it) ?: standard(it)) == target }
        return if (ps.isEmpty()) "Nothing" else ps.joinToString(" / ") { physName(it) }
    }
    /** a nicer name for a game button in a game with a preset: "Gas (A)" */
    fun label(sys: String, name: String, t: Target): String = preset(sys, name)?.labels?.get(t.key)?.let { "$it (${t.label})" } ?: t.label
}
