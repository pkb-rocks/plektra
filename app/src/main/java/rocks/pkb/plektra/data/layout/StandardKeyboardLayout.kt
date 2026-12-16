package rocks.pkb.plektra.data.layout

/**
 * Additional printable positions on standard PC keyboards, indexed by Linux KEY_* scan code.
 * The letter rows come from the selected Plektra layout. ISO's extra key (86) is distinct
 * from the key next to Enter (43), even if Android maps both to KEYCODE_BACKSLASH.
 */
internal class StandardKeyboardLayout private constructor(
    private val keys: Map<Int, Levels>,
    private val letterAltGr: Map<Int, String> = emptyMap(),
    private val option: Map<Int, OptionLevels> = emptyMap()
) {
    val usesOption: Boolean get() = option.isNotEmpty()

    private data class OptionLevels(val normal: String, val shift: String, val dead: String = "")

    private data class Levels(
        val normal: String, val shift: String, val altGr: String? = null,
        val shiftAltGr: String? = null, val dead: String = ""
    )

    fun resolve(scan: Int, shift: Boolean, caps: Boolean, altGr: Boolean): String? {
        if (altGr && usesOption) {
            val levels = option[scan] ?: return null
            return if (shift) levels.shift else levels.normal
        }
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
        text.length == 1 && (keys[scan]?.dead?.contains(text[0]) == true ||
            option[scan]?.dead?.contains(text[0]) == true)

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
        const val GERMAN_MAC = "german_mac_qwertz"

        // German ISO positions. Option levels follow com.apple.keylayout.German.
        // Keep the same physical ^ and < positions as the PC layout on USB and Bluetooth.
        private val germanMac = StandardKeyboardLayout(german.keys, option = mapOf(
            41 to OptionLevels("„", "“"),
            2 to OptionLevels("¡", "¬"), 3 to OptionLevels("“", "”"), 4 to OptionLevels("¶", "#"),
            5 to OptionLevels("¢", "£"), 6 to OptionLevels("[", "ﬁ"), 7 to OptionLevels("]", "^", "^"),
            8 to OptionLevels("|", "\\"), 9 to OptionLevels("{", "˜"), 10 to OptionLevels("}", "·"),
            11 to OptionLevels("≠", "¯"), 12 to OptionLevels("¿", "˙"), 13 to OptionLevels("'", "˚"),
            16 to OptionLevels("«", "»"), 17 to OptionLevels("∑", "„"), 18 to OptionLevels("€", "‰"),
            19 to OptionLevels("®", "¸"), 20 to OptionLevels("†", "˝"), 21 to OptionLevels("Ω", "ˇ"),
            22 to OptionLevels("¨", "Á", "¨"), 23 to OptionLevels("⁄", "Û"), 24 to OptionLevels("ø", "Ø"),
            25 to OptionLevels("π", "∏"), 26 to OptionLevels("•", "°"), 27 to OptionLevels("±", "\uf8ff"),
            30 to OptionLevels("å", "Å"), 31 to OptionLevels("‚", "Í"), 32 to OptionLevels("∂", "™"),
            33 to OptionLevels("ƒ", "Ï"), 34 to OptionLevels("©", "Ì"), 35 to OptionLevels("ª", "Ó"),
            36 to OptionLevels("º", "ı"), 37 to OptionLevels("∆", "ˆ"), 38 to OptionLevels("@", "ﬂ"),
            39 to OptionLevels("œ", "Œ"), 40 to OptionLevels("æ", "Æ"), 43 to OptionLevels("‘", "’"),
            86 to OptionLevels("≤", "≥"),
            44 to OptionLevels("¥", "‡"), 45 to OptionLevels("≈", "Ù"), 46 to OptionLevels("ç", "Ç"),
            47 to OptionLevels("√", "◊"), 48 to OptionLevels("∫", "‹"), 49 to OptionLevels("~", "›", "~"),
            50 to OptionLevels("µ", "˘"), 51 to OptionLevels("∞", "˛"), 52 to OptionLevels("…", "÷"),
            53 to OptionLevels("–", "\u2014"), 57 to OptionLevels("\u00a0", "\u00a0")
        ))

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

        fun isQwertz(name: String): Boolean = when (forLayout(name)) {
            german, germanMac -> true
            else -> false
        }

        fun forLayout(name: String): StandardKeyboardLayout? = when (name) {
            GERMAN_MAC -> germanMac
            "qwertz", "german_multitap_qwertz" -> german
            "norwegian_multitap_qwerty" -> norwegian
            "qwerty" -> us
            else -> null
        }
    }
}
