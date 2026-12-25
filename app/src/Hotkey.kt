package no.rosbach.pass.app

/**
 * Such as `ctrl+alt+p`, which is what [toString] gives and [parse] takes. At least one of [ctrl], [alt] and [meta], and
 * a [key] out of [KEYS]. On macOS, [alt] is ⌥ and [meta] is ⌘. On Windows, [meta] is the Windows key.
 */
data class Hotkey(
    val ctrl: Boolean,
    val alt: Boolean,
    val shift: Boolean,
    val meta: Boolean,
    val key: String,
) {
    init {
        require(ctrl || alt || meta) { "A hotkey needs ctrl, alt or meta" }
        require(key in KEYS) { "Not a key for a hotkey" }
    }

    override fun toString(): String = listOfNotNull(
        CTRL.takeIf { ctrl }, ALT.takeIf { alt }, SHIFT.takeIf { shift }, META.takeIf { meta }, key,
    ).joinToString("+")

    companion object {
        private const val CTRL = "ctrl"
        private const val ALT = "alt"
        private const val SHIFT = "shift"
        private const val META = "meta"

        /** A letter, a digit, `f1` to `f12`, or `space`. */
        val KEYS: Set<String> =
            (('a'..'z') + ('0'..'9')).map { "$it" }.toSet() + (1..12).map { "f$it" } + "space"

        /** Null for what isn't one. The key is last, and the case and the order of the others don't matter. */
        fun parse(text: String): Hotkey? {
            val parts = text.split('+').map { it.trim().lowercase() }
            val modifiers = parts.dropLast(1)
            val key = parts.last()
            val isKnown = modifiers.all { it == CTRL || it == ALT || it == SHIFT || it == META }
            if (!isKnown || modifiers.toSet().size != modifiers.size || key !in KEYS) return null
            if (modifiers.all { it == SHIFT }) return null
            return Hotkey(CTRL in modifiers, ALT in modifiers, SHIFT in modifiers, META in modifiers, key)
        }
    }
}

/** The one that opens the popup, where [default] is the one of the system. Null when the user wants none. */
fun Settings.hotkey(default: Hotkey): Hotkey? = popupHotkey.let { if (it == null) default else Hotkey.parse(it) }

/**
 * For the settings, on a system where the app can have a hotkey. [wanted] is the one that the system was asked for
 * last, or null for none, and [answer] is what came of that.
 */
data class HotkeyStatus(val default: Hotkey, val wanted: Hotkey?, val answer: HotkeyAnswer)

enum class HotkeyAnswer {
    /** It is as it was asked for. */
    DONE,

    /** The system hasn't got to it yet. A hotkey from before does nothing in the app, but others may not get it. */
    WAITING,

    /** There is no hotkey, maybe because another program has it. */
    REFUSED,
}
