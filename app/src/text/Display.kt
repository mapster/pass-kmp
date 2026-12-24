package no.rosbach.pass.app.text

import no.rosbach.pass.core.crypto.Fingerprint

private const val REPLACEMENT = '\uFFFD'

/**
 * Replaces each character that can change how the text around it is shown, or that can't be seen, with U+FFFD. The
 * result has the same length, so that indices into this text still fit. For all text from the store or a server.
 *
 * These are control, format and line-breaking characters, halves of surrogate pairs, and the letters and marks that
 * Unicode wants to be invisible. Two kinds are also used in honest text:
 * - The zero-width joiner and non-joiner are replaced everywhere. A family emoji becomes its members with U+FFFD
 *   between them.
 * - The variation selectors for text and emoji are kept after a symbol, as in most emoji that have one.
 */
fun String.forDisplay(): String {
    val shown = CharArray(length)
    var previous = 0
    var i = 0
    while (i < length) {
        val codePoint = codePointAt(i)
        val end = i + Character.charCount(codePoint)
        if (isMisleading(codePoint, previous)) shown.fill(REPLACEMENT, i, end)
        else toCharArray(shown, i, i, end)
        previous = codePoint
        i = end
    }
    return shown.concatToString()
}

/** In groups of four, which are easier to compare. */
fun Fingerprint.forDisplay(): String = hex.chunked(4).joinToString(" ")

/** [hasHidden] is whether [text] has U+FFFD in the place of something. */
class ExactText(val text: String, val hasHidden: Boolean)

/**
 * As [String.forDisplay], for text that the user may want to type somewhere else, such as a password. So what looks
 * like nothing, or like a common space, is also replaced: spaces at the ends, and spaces of other kinds.
 */
fun String.forExactDisplay(): ExactText {
    val shown = forDisplay().toCharArray()
    val inner = indexOfFirst { it != ' ' }..indexOfLast { it != ' ' }
    for (i in shown.indices) {
        if (shown[i] == ' ' && i !in inner || shown[i] != ' ' && shown[i].isSpaceChar()) shown[i] = REPLACEMENT
    }
    val text = shown.concatToString()
    return ExactText(text, hasHidden = text != this)
}

private fun Char.isSpaceChar() = Character.isSpaceChar(this)

private fun isMisleading(codePoint: Int, previous: Int): Boolean = when (Character.getType(codePoint).toByte()) {
    Character.CONTROL,
    Character.FORMAT,
    Character.LINE_SEPARATOR,
    Character.PARAGRAPH_SEPARATOR,
    // Only one without its other half.
    Character.SURROGATE,
    -> true
    else -> when (codePoint) {
        0xFE0E, 0xFE0F -> Character.getType(previous).toByte() != Character.OTHER_SYMBOL
        else -> INVISIBLE.any { codePoint in it }
    }
}

/** What Unicode calls "default ignorable", without the format characters. Some of it isn't assigned yet. */
private val INVISIBLE = listOf(
    0x034F..0x034F, // combining grapheme joiner
    0x115F..0x1160, // Hangul fillers
    0x17B4..0x17B5, // Khmer inherent vowels
    0x180B..0x180F, // Mongolian selectors
    0x2065..0x2065,
    0x3164..0x3164, // Hangul filler
    0xFE00..0xFE0F, // variation selectors
    0xFFA0..0xFFA0, // halfwidth Hangul filler
    0xFFF0..0xFFF8,
    0xE0000..0xE0FFF, // tags and more variation selectors
)
