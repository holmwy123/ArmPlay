package com.armplay

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * The Cover Project (thecoverproject.net): fan-made, full printable sleeves (back, spine and front in one picture). No key or account.
 * There is no API, so this reads the site's own search page: it looks for the game by name, keeps only results for the right console,
 * and returns their cover IDs. The sleeve itself is then at download_cover.php?src=cdn&cover_id={id}.
 * Asked rarely: only for a game no other source has a spine for, and the answer is remembered.
 */
object CoverProject {
    /** words that show a result is for this console (lower case) */
    private val SYSTEMS = mapOf(
        "switch" to listOf("switch"), "wiiu" to listOf("wii u", "wiiu"), "wii" to listOf("wii"), "gc" to listOf("gamecube"),
        "psx" to listOf("playstation 1", "playstation one", "psx", "ps1", "playstation"), "ps2" to listOf("playstation 2", "ps2"), "ps3" to listOf("playstation 3", "ps3"),
        "psp" to listOf("psp"), "vita" to listOf("vita"), "ds" to listOf("nintendo ds", "nds"), "3ds" to listOf("3ds"),
        "n64" to listOf("nintendo 64", "n64"), "snes" to listOf("super nintendo", "snes"), "nes" to listOf("nintendo entertainment system", "nes"),
        "gba" to listOf("game boy advance", "gba"), "gbc" to listOf("game boy color", "gbc"), "gb" to listOf("game boy"),
        "steam" to listOf("pc"),
    )
    /** words that mean it's a different console, even though one of ours appears ("wii u" contains "wii") */
    private val NOT = mapOf(
        "wii" to listOf("wii u"), "ps2" to listOf("playstation 3", "ps3"), "psx" to listOf("playstation 2", "playstation 3", "ps2", "ps3", "psp", "vita"),
        "gb" to listOf("color", "advance"), "ds" to listOf("3ds"), "nes" to listOf("snes", "super nintendo"),
    )
    fun supports(g: Game) = g.system in SYSTEMS
    fun url(id: String) = "https://www.thecoverproject.net/download_cover.php?src=cdn&cover_id=$id"

    private fun get(url: String): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000; c.setRequestProperty("User-Agent", "ArmPlay/1.0")
        if (c.responseCode == 200) c.inputStream.use { String(it.readBytes()) } else null
    } catch (_: Exception) { null }
    private fun text(html: String) = html.replace(Regex("<[^>]+>"), " ").replace("&amp;", "&").replace(Regex("\\s+"), " ").trim()

    /** cover IDs for this game on its console, best first; null = couldn't ask (offline), empty = they have none */
    fun coverIds(g: Game, max: Int = 3): List<String>? {
        val keys = SYSTEMS[g.system] ?: return emptyList()
        val html = get("https://www.thecoverproject.net/view.php?searchstring=" + URLEncoder.encode(LaunchBox.nameOf(g), "UTF-8")) ?: return null
        val out = LinkedHashSet<String>()
        val link = Regex("""<a[^>]+href="([^"]*?(cover_id|game_id)=(\d+)[^"]*)"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (m in link.findAll(html)) {
            val name = text(m.groupValues[4]); if (name.isEmpty()) continue
            if (LaunchBox.fit(LaunchBox.nameOf(g), name) == null) continue          // the same title, or one with every word of yours in it
            // the console is named next to the result: look at the text around the link
            val ctx = text(html.substring(maxOf(0, m.range.first - 400), minOf(html.length, m.range.last + 400))).lowercase()
            if (keys.none { ctx.contains(it) } || NOT[g.system].orEmpty().any { ctx.contains(it) }) continue
            if (m.groupValues[2].equals("cover_id", true)) out.add(m.groupValues[3])
            else get("https://www.thecoverproject.net/view.php?game_id=" + m.groupValues[3])?.let { page ->          // a game's page: its covers
                Regex("""cover_id=(\d+)""").findAll(page).forEach { out.add(it.groupValues[1]) }
            }
            if (out.size >= max) break
        }
        return out.take(max)
    }
}
