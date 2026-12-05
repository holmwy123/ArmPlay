package com.armplay

import java.io.File

/**
 * The built-in emulators' own settings, organised: the few people actually change, under Picture / Speed / Controls / Sound with plain
 * names and a line saying what each does; every other one under Expert, as the emulator names it.
 *
 * What there is to change comes from the emulator itself (its settings and their choices), saved the first time a game of that system
 * runs (catalog_<core>.txt), so Settings > Emulators can show them without a game open.
 *
 * Values: ArmPlay's defaults, then yours for every game of that system (coreopts_<core>.txt, as before), then yours for one game
 * (opts/game_<core>_<game>.txt). The game's own win.
 */
object EmuOpts {
    val CATS = listOf("Picture", "Speed", "Controls", "Sound")
    const val EXPERT = "Expert"

    /** a setting picked out: its section, a plain name, a line about it, nicer names for its choices, and whether it needs a restart */
    class Def(val key: String, val cat: String, val name: String, val desc: String, val labels: Map<String, String> = emptyMap(), val restart: Boolean = false)

    private val N64 = listOf(
        Def("mupen64plus-43screensize", "Picture", "Sharpness", "How detailed the 3D looks: higher is sharper, and slower", restart = true),
        Def("mupen64plus-MultiSampling", "Picture", "Smoothing", "Softens jagged edges (slower)", mapOf("0" to "Off", "2" to "2×", "4" to "4×", "8" to "8×", "16" to "16×"), restart = true),
        Def("mupen64plus-FXAA", "Picture", "Light smoothing", "A quick edge smoothing that costs little", mapOf("0" to "Off", "1" to "On")),
        Def("mupen64plus-aspect", "Picture", "Wide picture", "Some games can show more at the sides", mapOf("4:3" to "Off (4:3)", "16:9" to "Stretched", "16:9 adjusted" to "Wide (where the game allows)"), restart = true),
        Def("mupen64plus-BilinearMode", "Picture", "Texture filter", "Smooth, or the N64's own 3-point look", mapOf("standard" to "Smooth", "3point" to "N64 (3-point)")),
        Def("mupen64plus-txFilterMode", "Picture", "Texture smoothing", "An extra smoothing or sharpening pass on textures"),
        Def("mupen64plus-txEnhancementMode", "Picture", "Texture upscaling", "Sharper textures, made bigger (slower)"),
        Def("mupen64plus-DitheringPattern", "Picture", "Dithering", "The N64's fine grainy shading", mapOf("True" to "On", "False" to "Off")),
        Def("mupen64plus-FrameDuping", "Speed", "Smooth slowdowns", "When a game slows, show the last picture again instead of stuttering", mapOf("True" to "On", "False" to "Off")),
        Def("mupen64plus-ThreadedRenderer", "Speed", "Threaded drawing", "Draws on another processor core: faster on most phones", mapOf("True" to "On", "False" to "Off"), restart = true),
        Def("mupen64plus-cpucore", "Speed", "CPU mode", "Dynarec is the fastest; the others are for games that misbehave", mapOf("dynamic_recompiler" to "Dynarec (fast)", "cached_interpreter" to "Cached interpreter", "pure_interpreter" to "Interpreter (slowest)"), restart = true),
        Def("mupen64plus-CountPerOpDenomPot", "Speed", "CPU overclock", "Can remove slowdown in some games (0 is the real N64)"),
        Def("mupen64plus-virefresh", "Speed", "Picture rate overclock", "Can smooth games that run below full speed"),
        Def("mupen64plus-EnableShadersStorage", "Speed", "Remember shaders", "Fewer hitches the next time you play", mapOf("True" to "On", "False" to "Off")),
        Def("mupen64plus-astick-deadzone", "Controls", "Stick dead zone", "How far the stick moves before it counts (percent)"),
        Def("mupen64plus-astick-sensitivity", "Controls", "Stick sensitivity", "How far the N64 stick goes for yours (percent)"),
        Def("mupen64plus-pak1", "Controls", "Controller Pak (player 1)", "What's plugged into the controller: memory, rumble or nothing", mapOf("none" to "Nothing", "memory" to "Memory Pak", "rumble" to "Rumble Pak", "transfer" to "Transfer Pak")),
    )
    private fun curated(core: String): List<Def> = if (core.startsWith("mupen64plus")) N64 else emptyList()
    fun def(core: String, key: String): Def? = curated(core).firstOrNull { it.key == key }

    /** a section for any setting not picked out (emulators without a list of their own: sorted by what their name says) */
    fun guess(key: String, label: String): String {
        val t = (key + " " + label).lowercase()
        fun has(vararg w: String) = w.any { it in t }
        return when {
            has("audio", "sound", "volume", "sample rate", "interpolation", "reverb") -> "Sound"
            has("input", "gamepad", "joypad", "analog", "stick", "button", "rumble", "turbo", "mouse", "touch", "controller", "deadzone") -> "Controls"
            has("frameskip", "frame skip", "overclock", "speed", "cpu", "thread", "jit", "dynarec", "recompiler", "run-ahead", "runahead", "latency") -> "Speed"
            has("resolution", "scale", "upscal", "filter", "aspect", "render", "video", "color", "colour", "palette", "overscan", "crop", "shader", "layout", "screen", "blend", "smooth", "texture", "msaa", "anti-alias") -> "Picture"
            else -> EXPERT
        }
    }

    /** one setting as the emulator describes it: "Label; first|second|third" (the first choice is its default) */
    class Opt(val key: String, val label: String, val choices: List<String>)
    fun parse(key: String, description: String): Opt? {
        val i = description.indexOf(';'); if (i < 0) return null
        val ch = description.substring(i + 1).split('|').map { it.trim() }.filter { it.isNotEmpty() }
        return if (ch.size < 2) null else Opt(key, description.substring(0, i).trim(), ch)
    }

    /** where each setting goes, in order: the picked-out ones first (in their list's order), then the rest */
    fun section(core: String, o: Opt): String = def(core, o.key)?.cat ?: if (curated(core).isNotEmpty()) EXPERT else guess(o.key, o.label)
    fun sorted(core: String, opts: List<Opt>): List<Opt> {
        val order = curated(core).map { it.key }
        return opts.sortedWith(compareBy<Opt> { order.indexOf(it.key).let { i -> if (i < 0) Int.MAX_VALUE else i } })
    }
    fun name(core: String, o: Opt) = def(core, o.key)?.name ?: o.label
    fun desc(core: String, o: Opt) = def(core, o.key)?.desc
    fun show(core: String, o: Opt, v: String) = def(core, o.key)?.labels?.get(v) ?: v
    fun restart(core: String, o: Opt) = def(core, o.key)?.restart == true

    // ---------- files ----------
    fun catalogFile(dir: File, core: String) = File(File(dir, "opts").also { it.mkdirs() }, "catalog_$core.txt")
    /** what the emulator offers, written while a game of it runs ("key<TAB>description" lines) */
    fun saveCatalog(dir: File, core: String, list: List<Pair<String, String>>) = try {
        val f = catalogFile(dir, core); val t = list.joinToString("\n") { "${it.first}\t${it.second.replace('\n', ' ')}" }
        if (!f.exists() || f.readText() != t) f.writeText(t); Unit
    } catch (_: Exception) { }
    fun catalog(dir: File, core: String): List<Opt> = try {
        catalogFile(dir, core).takeIf { it.exists() }?.readLines()?.mapNotNull { l -> l.indexOf('\t').takeIf { it > 0 }?.let { parse(l.substring(0, it), l.substring(it + 1)) } } ?: emptyList()
    } catch (_: Exception) { emptyList() }

    fun systemFile(dir: File, core: String) = File(dir, "coreopts_$core.txt")
    fun gameFile(dir: File, core: String, game: String) = File(File(dir, "opts").also { it.mkdirs() }, "game_${core}_" + game.replace(Regex("[^A-Za-z0-9]"), "_") + ".txt")
    fun read(f: File): Map<String, String> = try {
        if (!f.exists()) emptyMap() else f.readLines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap()
    } catch (_: Exception) { emptyMap() }
    /** v null: the setting goes back to what comes before (ArmPlay's default, or every game's for a game) */
    fun write(f: File, k: String, v: String?) {
        val m = read(f).toMutableMap(); if (v == null) m.remove(k) else m[k] = v
        try { if (m.isEmpty()) f.delete() else f.writeText(m.entries.joinToString("\n") { "${it.key}=${it.value}" }) } catch (_: Exception) { }
    }
}
