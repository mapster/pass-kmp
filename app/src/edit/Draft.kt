package no.rosbach.pass.app.edit

import no.rosbach.pass.core.Entry

/**
 * What the user is typing, but for the password. It outlives the window.
 *
 * ## String exposure
 *
 * All of it can be secret, and none of it can be wiped. So it isn't for logs, and [toString] leaves it out.
 */
data class Draft(val name: String, val login: String, val url: String, val otherLines: String) {
    override fun toString(): String = "Draft"

    /**
     * What [change] makes of this. Text that is pasted into a field for one line can have several, which an entry can't
     * have there: line breaks become spaces.
     */
    internal fun changed(change: (Draft) -> Draft): Draft {
        val new = change(this)
        return new.copy(login = new.login.onOneLine(login), url = new.url.onOneLine(url))
    }

    /** What was there [before] stays as it is. */
    private fun String.onOneLine(before: String): String = if (this == before) this else replace(LINE_BREAKS, " ")

    /**
     * A copy of [entry] with what differs between this and [before], which was made from it, and with [newPassword]
     * unless that is null. The other lines are the same bytes as they were. The caller clears both entries.
     */
    internal fun applyTo(entry: Entry, before: Draft, newPassword: CharArray?): Entry {
        var edited = if (newPassword == null) entry.copy() else entry.withPassword(newPassword)
        // Each edit is a copy, with a password of its own.
        fun edit(change: (Entry) -> Entry) {
            val old = edited
            try {
                edited = change(old)
            } finally {
                old.clear()
            }
        }
        if (login != before.login) edit { it.withLogin(login) }
        if (url != before.url) edit { it.withUrl(url) }
        if (otherLines != before.otherLines) {
            val lines = newLines(before)
            // Without its line, the login comes from the next line that can be one. That was one of the others when the
            // user edited those, so it goes if they removed it, and it isn't to be added again if they didn't.
            if (login != before.login && login.isBlank()) {
                while (edited.lineWithout { it.withLogin(null) }?.let { !lines.remove(it) } == true) {
                    edit { it.withLogin(null) }
                }
            }
            if (url != before.url && url.isBlank()) {
                while (edited.lineWithout { it.withUrl(null) }?.let { !lines.remove(it) } == true) {
                    edit { it.withUrl(null) }
                }
            }
            edit { it.withOtherLines(lines) }
        }
        return edited
    }

    /** The line that [remove] would remove from this, or null when there is none. */
    private fun Entry.lineWithout(remove: (Entry) -> Entry): String? {
        val rest = remove(this)
        rest.clear()
        if (rest.lines.size == lines.size) return null
        return lines.filterIndexed { i, line -> line != rest.lines.getOrNull(i) }.first()
    }

    /** [otherLines], one by one. The CR of a line break that was pasted isn't a part of its line. */
    private fun newLines(before: Draft): MutableList<String> {
        val old = before.otherLines.toLines().toSet()
        return otherLines.toLines().mapTo(mutableListOf()) { if (it in old) it else it.trimEnd('\r') }
    }

    private fun String.toLines(): List<String> = if (isEmpty()) emptyList() else split('\n')

    /** A new entry with this and [password], which is copied. The caller clears it. */
    internal fun toNewEntry(password: CharArray): Entry {
        val entry = Entry.new(password, login = null, url = null)
        try {
            return applyTo(entry, Draft(name, "", "", ""), newPassword = null)
        } finally {
            entry.clear()
        }
    }

    internal companion object {
        private val LINE_BREAKS = Regex("[\r\n]+")

        fun of(name: String, entry: Entry): Draft =
            Draft(name, entry.login.orEmpty(), entry.url.orEmpty(), entry.otherLines.joinToString("\n"))
    }
}

/**
 * Why this can't be a password, or null. A line break would end it. No site takes another control character either, so
 * that is a slip. Half a character, of those that are two `Char`s, would be saved as another one.
 */
internal fun CharArray.passwordProblem(): String? = when {
    any { it.isISOControl() } -> "The password has a line break or another control character in it."
    indices.any { isHalf(it) } -> "The password has a character that isn't valid text."
    else -> null
}

private fun CharArray.isHalf(index: Int): Boolean = when {
    this[index].isHighSurrogate() -> getOrNull(index + 1)?.isLowSurrogate() != true
    this[index].isLowSurrogate() -> getOrNull(index - 1)?.isHighSurrogate() != true
    else -> false
}
