package com.armplay

/**
 * The real size of each console's game case, in millimetres: width x height x spine thickness, plus how its spine looks: the colour of
 * the band across the top, the colour of the plastic around the label, and the label's own colour when every game has the same
 * (null = taken from the game's cover). Close, not exact: change a number here and the shelf follows.
 */
class CaseSize(val w: Float, val h: Float, val d: Float, val band: Int, val rim: Int, val body: Int?, val plastic: Boolean = true)

object Cases {
    private fun c(w: Float, h: Float, d: Float, band: Long, rim: Long, body: Long? = null, plastic: Boolean = true) =
        CaseSize(w, h, d, band.toInt(), rim.toInt(), body?.toInt(), plastic)
    private val DVD = c(135f, 190f, 14f, 0xFF5A6572, 0xFF26282D)
    // sizes (outer shell, mm) and the plastic showing round the paper insert, from the case specification:
    //   DVD keep case 135 x 190 x 14 (PS2, GameCube, Wii, Wii U, Xbox, 360, PC), 3 mm rim top and bottom
    //   Blu-ray keep case 135 x 172 x 14 (PS3 with its tall clear 14 mm header bar; PS4 / PS5 6 mm lips; Xbox One / Series 12.5 deep)
    //   Switch 105 x 170 x 11, 5 mm rim; DS / 3DS 136 x 124 x 14, 4.5 mm rim; Vita 104 x 135 x 12 and PSP 105 x 176 x 14, 5 mm rim
    //   CD jewel case 142 x 125 x 10 (PS1, Dreamcast): a 120 x 120 booklet beside the ribbed hinge; Saturn / Sega CD US longbox 142 x 215 x 14
    //   cardboard: NES 126 x 178 x 24, SNES / N64 178 x 126 x 24 (wider than tall), Game Boy family 125 x 125 x 24; Genesis clamshell 132 x 184 x 24, 5 mm black lips
    private val table = mapOf(
        "switch" to c(105f, 170f, 11f, 0xFFD7261F, 0xFFC9CBCF, 0xFFD7261F),           // clear plastic, solid red label
        "3ds" to c(136f, 124f, 14f, 0xFF1D8FD0, 0xFFEDEEF0, 0xFFF1F2F4),              // white, wider than it is tall
        "ds" to c(136f, 124f, 14f, 0xFF2F6DB5, 0xFF202226, 0xFF1A1C20),               // dark grey / black
        "wii" to c(135f, 190f, 14f, 0xFFE3E4E2, 0xFFE3E4E2, 0xFFF2F2F0),              // white, all white
        "wiiu" to c(135f, 190f, 14f, 0xFF009AC7, 0xFF009AC7, 0xFFFFFFFF),             // translucent blue plastic, white label
        "gc" to c(135f, 190f, 14f, 0xFF6A4DB5, 0xFF23252A, 0xFF16141E),               // black
        "ps2" to c(135f, 190f, 14f, 0xFF1D3F9F, 0xFF14213D, 0xFF111317),              // black
        "xbox" to c(135f, 190f, 14f, 0xFF107C10, 0xFF1E7A2E),                         // green
        "x360" to c(135f, 190f, 14f, 0xFF107C10, 0xFF1E7A2E),
        "steam" to c(135f, 190f, 14f, 0xFF1B2838, 0xFF26282D),
        "pc" to c(135f, 190f, 14f, 0xFF3A7BD5, 0xFF26282D),
        "ps3" to c(135f, 172f, 14f, 0xFF111111, 0xFFDDE1E6),                          // Blu-ray: clear / smoked, tall header bar at the top
        "ps4" to c(135f, 172f, 14f, 0xFF1F4FB8, 0xFF2D6BD6),                          // Blu-ray, translucent blue lips
        "ps5" to c(135f, 172f, 14f, 0xFFF2F2F2, 0xFF2D6BD6),
        "xone" to c(135f, 172f, 12.5f, 0xFF107C10, 0xFF1E7A2E),                       // Blu-ray, translucent green
        "xsx" to c(135f, 172f, 12.5f, 0xFF107C10, 0xFF1E7A2E),
        "vita" to c(104f, 135f, 12f, 0xFF0F5FC9, 0xFF3A78C9),                         // translucent blue
        "psp" to c(105f, 176f, 14f, 0xFF15171B, 0xFFC9CED6),                          // clear
        "psx" to c(142f, 125f, 10f, 0xFF9AA0A6, 0xFFD5D8DC, 0xFF14161A),              // CD jewel case: clear, black spine
        "dc" to c(142f, 125f, 10f, 0xFFE8742A, 0xFFD5D8DC, 0xFF14161A),
        "saturn" to c(142f, 215f, 14f, 0xFF2B2B2B, 0xFFD5D8DC, 0xFF14161A),           // US longbox
        "segacd" to c(142f, 215f, 14f, 0xFF2B2B2B, 0xFFD5D8DC, 0xFF14161A),
        "genesis" to c(132f, 184f, 24f, 0xFF111111, 0xFF111111, 0xFF111111),          // black plastic clamshell
        "nes" to c(126f, 178f, 24f, 0xFFC8102E, 0xFF8A8A88, null, false),             // cardboard, full-bleed print
        "n64" to c(178f, 126f, 24f, 0xFFB22222, 0xFF8A8A88, null, false),           // lying on its side like the SNES (US and European boxes; only Japan's stood up)
        "snes" to c(178f, 126f, 24f, 0xFF6E55A4, 0xFF8A8A88, null, false),
        "gba" to c(125f, 125f, 24f, 0xFF5B3FA6, 0xFF8A8A88, null, false),
        "gbc" to c(125f, 125f, 24f, 0xFF4FA83D, 0xFF8A8A88, null, false),
        "gb" to c(125f, 125f, 24f, 0xFF8FA6A0, 0xFF8A8A88, null, false),
        "android" to c(105f, 170f, 11f, 0xFF3DDC84, 0xFF2FB872),          // green plastic, in the Android green (a shade deeper, so it reads as plastic)
    )
    fun of(system: String): CaseSize = table[system] ?: DVD
    /** the case's plastic around the printed front, in mm: left, top, right, bottom (nothing on the left of a keep case: the paper wraps round the spine;
        a jewel case's booklet sits beside its hinge). The spine uses the same top and bottom, so the two always line up. Cardboard boxes have none. */
    fun frame(system: String): FloatArray = when {
        !of(system).plastic -> floatArrayOf(0f, 0f, 0f, 0f)
        system == "ps3" -> floatArrayOf(0f, 14f, 3f, 3f)                            // the tall clear header bar across the top
        system == "ps4" || system == "ps5" || system == "xone" || system == "xsx" -> floatArrayOf(0f, 6f, 3f, 6f)
        system == "switch" || system == "android" || system == "vita" || system == "psp" -> floatArrayOf(0f, 5f, 3f, 5f)
        system == "ds" || system == "3ds" -> floatArrayOf(0f, 4.5f, 3f, 4.5f)
        system == "psx" || system == "dc" -> floatArrayOf(19f, 2.5f, 3f, 2.5f)      // the 120 x 120 booklet, beside the hinge
        system == "genesis" -> floatArrayOf(0f, 5f, 3f, 5f)
        else -> floatArrayOf(0f, 3f, 3f, 3f)                                          // DVD-size cases
    }
}
