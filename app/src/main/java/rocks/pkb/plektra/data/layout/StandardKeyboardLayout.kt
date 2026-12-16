package rocks.pkb.plektra.data.layout

/**
 * Additional printable positions on standard PC keyboards, indexed by Linux KEY_* scan code.
 * The letter rows come from the selected Plektra layout. ISO's extra key (86) is distinct
 * from the key next to Enter (43), even if Android maps both to KEYCODE_BACKSLASH.
 */
internal class StandardKeyboardLayout private constructor(
    private val keys: Map<Int, Levels>,
    private val letterAltGr: Map<Int, String> = emptyMap()
) {
    private data class Levels(
        val normal: String, val shift: String, val altGr: String? = null,
        val shiftAltGr: String? = null, val dead: String = ""
    )

    fun resolve(scan: Int, shift: Boolean, caps: Boolean, altGr: Boolean): String? {
        val key = keys[scan] ?: return if (altGr) letterAltGr[scan] else null
        val upper = shift xor (caps && key.normal.singleOrNull()?.isLetter() == true && key.shift == key.normal.uppercase())
        return when {
            altGr && shift -> key.shiftAltGr ?: key.altGr.orEmpty()
            altGr -> key.altGr.orEmpty()
            upper -> key.shift
            else -> key.normal
        }
    }

    fun isDead(scan: Int, text: String): Boolean =
        text.length == 1 && keys[scan]?.dead?.contains(text[0]) == true

    companion object {
        private val german = StandardKeyboardLayout(mapOf(
            41 to Levels("^", "°", dead = "^"),
            2 to Levels("1", "!"), 3 to Levels("2", "\"", "²"), 4 to Levels("3", "§", "³"),
            5 to Levels("4", "$"), 6 to Levels("5", "%"), 7 to Levels("6", "&"),
            8 to Levels("7", "/", "{"), 9 to Levels("8", "(", "["),
            10 to Levels("9", ")", "]"), 11 to Levels("0", "=", "}"),
            12 to Levels("ß", "?", "\\", "ẞ"), 13 to Levels("´", "`", dead = "´`"),
            26 to Levels("ü", "Ü"), 27 to Levels("+", "*", "~"),
            39 to Levels("ö", "Ö"), 40 to Levels("ä", "Ä"), 43 to Levels("#", "'"),
            86 to Levels("<", ">", "|"),
            51 to Levels(",", ";"), 52 to Levels(".", ":"), 53 to Levels("-", "_")
        ), letterAltGr = mapOf(16 to "@", 18 to "€", 50 to "µ"))
        private val norwegian = StandardKeyboardLayout(mapOf(
            41 to Levels("|", "§"),
            2 to Levels("1", "!"), 3 to Levels("2", "\"", "@"), 4 to Levels("3", "#", "£"),
            5 to Levels("4", "¤", "$"), 6 to Levels("5", "%", "€"), 7 to Levels("6", "&"),
            8 to Levels("7", "/", "{"), 9 to Levels("8", "(", "["),
            10 to Levels("9", ")", "]"), 11 to Levels("0", "=", "}"),
            12 to Levels("+", "?"), 13 to Levels("\\", "`", "´", dead = "`´"),
            26 to Levels("å", "Å"), 27 to Levels("¨", "^", "~", dead = "¨^~"),
            39 to Levels("ø", "Ø"), 40 to Levels("æ", "Æ"), 43 to Levels("'", "*"),
            86 to Levels("<", ">"),
            51 to Levels(",", ";"), 52 to Levels(".", ":"), 53 to Levels("-", "_")
        ), letterAltGr = mapOf(18 to "€", 50 to "µ"))
        private val us = StandardKeyboardLayout(mapOf(
            41 to Levels("`", "~"),
            2 to Levels("1", "!"), 3 to Levels("2", "@"), 4 to Levels("3", "#"),
            5 to Levels("4", "$"), 6 to Levels("5", "%"), 7 to Levels("6", "^"),
            8 to Levels("7", "&"), 9 to Levels("8", "*"),
            10 to Levels("9", "("), 11 to Levels("0", ")"),
            12 to Levels("-", "_"), 13 to Levels("=", "+"),
            26 to Levels("[", "{"), 27 to Levels("]", "}"),
            39 to Levels(";", ":"), 40 to Levels("'", "\""), 43 to Levels("\\", "|"),
            86 to Levels("<", ">"),
            51 to Levels(",", "<"), 52 to Levels(".", ">"), 53 to Levels("/", "?")
        ))

        fun forLayout(name: String): StandardKeyboardLayout? = when (name) {
            "qwertz", "german_multitap_qwertz" -> german
            "norwegian_multitap_qwerty" -> norwegian
            "qwerty" -> us
            else -> null
        }
    }
}
