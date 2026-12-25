package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Plaintext
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * The decrypted content of a `pass` entry: the password on the first line, then free-form lines, some of which are
 * `key: value` fields.
 *
 * [parse] is total and byte-exact: [toBytes] reproduces the parsed bytes exactly, including CRLF line endings, a
 * missing trailing newline and invalid UTF-8. An edit gives a copy, in which every line that it isn't about is still
 * the same bytes, in the same order. The password is held only in arrays, and never passes through a `String`.
 *
 * ## String exposure
 *
 * A `String` can't be zeroed; it stays in memory until it is garbage collected, and possibly after. Everything in an
 * entry except the password is exposed this way, and later lines can hold secrets too, such as `otpauth://` URIs:
 * - [lines] holds every line after the password as a `String` for as long as the entry is reachable.
 * - [field], [login], [url] and [otherLines] return more `String`s, and [withLogin], [withUrl], [withOtherLines] and
 *   [new] take and build them.
 *
 * Wiped: the password and its raw bytes, by [clear], and the temporary buffers used to decode and encode it.
 *
 * Not wiped, even by [clear]: the `String`s above, the raw bytes of the later lines that the entry keeps, and the
 * buffers used to decode them. Copies, made by [copy] and every edit, have password arrays of their own, to be cleared
 * separately, but share those lines. The [Plaintext]s passed to [parse] and returned by [toBytes] belong to the
 * caller, who closes them.
 *
 * So keep entries and the `String`s taken from them only as long as needed, and never log them.
 *
 * @property password the live password array; [clear] zeroes it. See [isPasswordExact].
 * @property lines the lines after the password, decoded as UTF-8 with malformed input replaced. Their raw bytes are
 *   kept internally so unedited lines are written back unchanged.
 */
class Entry private constructor(
    val password: CharArray,
    val lines: List<String>,
    private val eol: String,
    private val trailingEol: Boolean,
    private val raw: List<RawLine>,
    /** The password line's bytes, when [password] doesn't encode to them. This entry's own, for [clear] to wipe. */
    private val rawPassword: ByteArray?,
) {
    /**
     * One line after the password: [content] without its line break, and [terminator], the line break that followed
     * it (`"\n"` or `"\r\n"`). The last line's terminator is written only when the entry has a trailing line break.
     */
    private class RawLine(val content: ByteArray, val terminator: String)

    /**
     * Whether the password line is UTF-8. When not, [password] isn't exact, but the line is kept until [withPassword].
     */
    val isPasswordExact: Boolean get() = rawPassword == null

    /** Whether the line of [lines] at [index] is UTF-8. When not, an edit of it loses the bytes that aren't text. */
    fun isLineExact(index: Int): Boolean = lines[index].encodeToByteArray().contentEquals(raw[index].content)

    /**
     * The trimmed value of the first `key: value` line whose key matches [key] case-insensitively, or `null`. The value
     * is a `String`, which can't be wiped; see "String exposure" above.
     */
    fun field(key: String): String? = indexOfField(key)?.let { splitField(lines[it])?.second }

    private fun indexOfField(key: String): Int? {
        val wanted = key.trim()
        return lines.indexOfFirst { splitField(it)?.first.equals(wanted, ignoreCase = true) }.takeIf { it >= 0 }
    }

    /** The first of the `login`, `username`, `user` and `email` fields that is present. */
    val login: String?
        get() = LOGIN_KEYS.firstNotNullOfOrNull { field(it) }

    val url: String?
        get() = field("url")

    private val loginIndex: Int? get() = LOGIN_KEYS.firstNotNullOfOrNull { indexOfField(it) }

    private val urlIndex: Int? get() = indexOfField("url")

    /** The indices in [lines] of [otherLines]. */
    private fun otherIndices(): List<Int> {
        val special = setOf(loginIndex, urlIndex)
        return lines.indices.filter { it !in special }
    }

    /** The lines but for the password and those that [login] and [url] come from, in order. */
    val otherLines: List<String> get() = otherIndices().map { lines[it] }

    /** A copy of this entry with [newPassword] (copied) as the password; all other lines are kept byte-exact. */
    fun withPassword(newPassword: CharArray): Entry {
        require(newPassword.none { it == '\n' || it == '\r' }) { "password must not contain line breaks" }
        return Entry(newPassword.copyOf(), lines, eol, trailingEol, raw, rawPassword = null)
    }

    /**
     * A copy where the value on the line that [login] comes from is [value], trimmed, and nothing else on it is
     * changed. Null or blank removes the line, and then [login] may come from another one. Without such a line, a new
     * `login: …` comes last. [value] can't have a line feed.
     */
    fun withLogin(value: String?): Entry = withValue(loginIndex, "login", value)

    /** As [withLogin], for [url]. A new line is `url: …`. */
    fun withUrl(value: String?): Entry = withValue(urlIndex, "url", value)

    private fun withValue(index: Int?, newKey: String, value: String?): Entry {
        require(value == null || '\n' !in value) { "a value must not contain line feeds" }
        val trimmed = value?.trim().orEmpty()
        return when {
            trimmed.isEmpty() -> if (index == null) copy() else withLines(raw.filterIndexed { i, _ -> i != index })
            index == null -> withLines(raw + newLine("$newKey: $trimmed"))
            // The bytes may not be UTF-8, and then the decoded value isn't the same as they are.
            trimmed == splitField(lines[index])?.second -> copy()
            else -> {
                val content = replaceValue(lines[index], trimmed).encodeToByteArray()
                withLines(raw.toMutableList().also { it[index] = RawLine(content, it[index].terminator) })
            }
        }
    }

    /**
     * A copy with [lines] as the [otherLines]. As many as possible of the lines that are there already are kept, byte
     * for byte. The lines of [login] and [url] come right after the nearest line before them that was kept, or first
     * when there is none. No line can have a line feed. A new line that looks like a login or URL may be read as one.
     */
    fun withOtherLines(lines: List<String>): Entry {
        require(lines.none { '\n' in it }) { "a line must not contain line feeds" }
        val others = otherIndices()
        val kept = keptLines(others.map { this.lines[it] }, lines).map { if (it < 0) null else others[it] }

        // By the index of the kept line that they come after, or -1.
        val special = listOfNotNull(loginIndex, urlIndex).sorted()
            .groupBy { index -> kept.filterNotNull().lastOrNull { it < index } ?: -1 }
        val edited = mutableListOf<RawLine>()
        special[-1]?.mapTo(edited) { raw[it] }
        for ([i, line] in lines.withIndex()) {
            val old = kept[i]
            edited += if (old == null) newLine(line) else raw[old]
            special[old]?.mapTo(edited) { raw[it] }
        }
        return withLines(edited)
    }

    /** A copy with password arrays of its own, so that either can be cleared without the other. */
    fun copy(): Entry = withLines(raw)

    private fun withLines(edited: List<RawLine>): Entry = Entry(
        password.copyOf(),
        edited.map { decodeLine(it.content) },
        eol,
        // Without a line break after it, an empty last line wouldn't be one.
        trailingEol || edited.lastOrNull()?.content?.isEmpty() == true,
        edited,
        rawPassword?.copyOf(),
    )

    private fun newLine(text: String): RawLine = text.encodeToByteArray().let { RawLine(it, terminatorOf(it, eol)) }

    /** The entry's bytes, ready to encrypt. The caller owns the result and closes it when done. */
    fun toBytes(): Plaintext {
        val passwordBytes = rawPassword?.copyOf() ?: encodePassword(password)
        try {
            val eolBytes = eol.encodeToByteArray()
            val size = passwordBytes.size +
                (if (raw.isNotEmpty() || trailingEol) eolBytes.size else 0) +
                raw.withIndex().sumOf { [i, line] ->
                    line.content.size + if (i < raw.lastIndex || trailingEol) line.terminator.length else 0
                }
            val out = ByteArray(size)
            var pos = 0
            fun put(bytes: ByteArray) {
                bytes.copyInto(out, pos)
                pos += bytes.size
            }
            put(passwordBytes)
            if (raw.isNotEmpty() || trailingEol) put(eolBytes)
            for ([i, line] in raw.withIndex()) {
                put(line.content)
                if (i < raw.lastIndex || trailingEol) put(line.terminator.encodeToByteArray())
            }
            check(pos == size)
            return Plaintext(out)
        } finally {
            passwordBytes.fill(0)
        }
    }

    /**
     * Zeroes the password, and its raw bytes if they are kept. The other lines can't be wiped; see "String exposure"
     * above.
     */
    fun clear() {
        password.fill('\u0000')
        rawPassword?.fill(0)
    }

    companion object {
        private val LOGIN_KEYS = listOf("login", "username", "user", "email")
        private const val MAX_COMPARED_LINES = 2000
        private const val LF: Byte = '\n'.code.toByte()
        private const val CR: Byte = '\r'.code.toByte()

        /**
         * Parses decrypted entry bytes. Never fails: malformed UTF-8 is replaced in the decoded views but the raw
         * bytes are kept. The caller still owns [plaintext] and may close it afterwards.
         */
        fun parse(plaintext: Plaintext): Entry {
            val bytes = plaintext.bytes
            // Split on LF; each segment is a line's content plus, if a CR precedes the LF, that CR.
            val firstLf = bytes.indexOf(LF)
            if (firstLf < 0) {
                return withPasswordLine(bytes, emptyList(), terminatorOf(bytes, "\n"), false)
            }
            val eol = if (firstLf > 0 && bytes[firstLf - 1] == CR) "\r\n" else "\n"
            val passwordLine = bytes.copyOf(firstLf - (eol.length - 1))
            val trailingEol = bytes.last() == LF
            val raw = mutableListOf<RawLine>()
            var start = firstLf + 1
            while (start < bytes.size) {
                var lf = start
                while (lf < bytes.size && bytes[lf] != LF) lf++
                if (lf == bytes.size) {
                    // Last line, no trailing line break: keep everything (even a final CR) as content.
                    val content = bytes.copyOfRange(start, lf)
                    raw += RawLine(content, terminatorOf(content, eol))
                } else {
                    val crlf = lf > start && bytes[lf - 1] == CR
                    val end = if (crlf) lf - 1 else lf
                    raw += RawLine(bytes.copyOfRange(start, end), if (crlf) "\r\n" else "\n")
                }
                start = lf + 1
            }
            try {
                return withPasswordLine(passwordLine, raw, eol, trailingEol)
            } finally {
                passwordLine.fill(0)
            }
        }

        /** An entry with the password that [line] has, which is copied when it's needed. */
        private fun withPasswordLine(line: ByteArray, raw: List<RawLine>, eol: String, trailingEol: Boolean): Entry {
            val password = decodePassword(line)
            val encoded = encodePassword(password)
            val isExact = encoded.contentEquals(line)
            encoded.fill(0)
            val lines = raw.map { decodeLine(it.content) }
            return Entry(password, lines, eol, trailingEol, raw, if (isExact) null else line.copyOf())
        }

        /** [eol], or CRLF for a line that ends with a CR, which would be read as a part of the line break otherwise. */
        private fun terminatorOf(content: ByteArray, eol: String): String =
            if (content.lastOrNull() == CR) "\r\n" else eol

        /** A new entry with `login:` and `url:` lines for the non-null arguments, LF line breaks and a trailing LF. */
        fun new(password: CharArray, login: String?, url: String?): Entry {
            require(password.none { it == '\n' || it == '\r' }) { "password must not contain line breaks" }
            val lines = listOfNotNull(login?.let { "login: $it" }, url?.let { "url: $it" })
            require(lines.none { line -> line.any { it == '\n' || it == '\r' } }) { "fields must not contain line breaks" }
            val raw = lines.map { RawLine(it.encodeToByteArray(), "\n") }
            return Entry(password.copyOf(), lines, "\n", true, raw, rawPassword = null)
        }

        /** Splits a `key: value` line into its trimmed key and value, or `null` if the line isn't a field. */
        private fun splitField(line: String): Pair<String, String>? {
            val colon = line.indexOf(':')
            if (colon < 0) return null
            val key = line.substring(0, colon).trim()
            val rest = line.substring(colon + 1)
            // URIs such as `otpauth://totp/...` or a bare `https://...` line are not fields.
            if (key.isEmpty() || rest.startsWith("//")) return null
            return key to rest.trim()
        }

        /**
         * The field [line] with another [value]. What is before and after the value is only the key, a colon and white
         * space, which are UTF-8 even when the value isn't.
         */
        private fun replaceValue(line: String, value: String): String {
            val afterColon = line.indexOf(':') + 1
            val rest = line.substring(afterColon)
            val before = line.substring(0, afterColon) + rest.takeWhile { it.isWhitespace() }
            val after = if (rest.isBlank()) "" else rest.takeLastWhile { it.isWhitespace() }
            // `url://…` would be a URI and not a field.
            val space = if (before.endsWith(':') && value.startsWith("//")) " " else ""
            return before + space + value + after
        }

        /**
         * For each of [new], the index in [old] of the line that it is, or -1. Together they are the longest common
         * subsequence, which takes time and memory for each pair of lines. So with very many lines, only those at the
         * start and the end are found.
         */
        private fun keptLines(old: List<String>, new: List<String>): IntArray {
            val kept = IntArray(new.size) { -1 }
            val shortest = minOf(old.size, new.size)
            var start = 0
            while (start < shortest && old[start] == new[start]) kept[start] = start++
            var end = 0
            while (end < shortest - start && old[old.lastIndex - end] == new[new.lastIndex - end]) {
                kept[new.lastIndex - end] = old.lastIndex - end
                end++
            }
            if (maxOf(old.size, new.size) > MAX_COMPARED_LINES) return kept

            val oldEnd = old.size - end
            val newEnd = new.size - end
            // How many lines the rest of both have in common, from each pair of indices.
            val common = Array(oldEnd - start + 1) { IntArray(newEnd - start + 1) }
            for (i in oldEnd - 1 downTo start) for (j in newEnd - 1 downTo start) {
                val x = i - start
                val y = j - start
                common[x][y] =
                    if (old[i] == new[j]) common[x + 1][y + 1] + 1 else maxOf(common[x + 1][y], common[x][y + 1])
            }
            var i = start
            var j = start
            while (i < oldEnd && j < newEnd) {
                when {
                    old[i] == new[j] -> kept[j++] = i++
                    common[i - start + 1][j - start] >= common[i - start][j - start + 1] -> i++
                    else -> j++
                }
            }
            return kept
        }

        private fun decodeLine(content: ByteArray): String =
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(content))
                .toString()

        /** Decodes [bytes] as UTF-8 to a right-sized [CharArray], zeroing the temporary buffer. */
        private fun decodePassword(bytes: ByteArray): CharArray {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
            val buffer = CharArray((bytes.size * decoder.maxCharsPerByte().toDouble()).toInt() + 1)
            try {
                val out = CharBuffer.wrap(buffer)
                val result = decoder.decode(ByteBuffer.wrap(bytes), out, true)
                check(!result.isOverflow)
                check(!decoder.flush(out).isOverflow)
                return buffer.copyOf(out.position())
            } finally {
                buffer.fill('\u0000')
            }
        }

        /** Encodes the password as UTF-8 without going through a `String`, zeroing the intermediate buffer. */
        private fun encodePassword(password: CharArray): ByteArray {
            val encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
            val buffer = ByteArray((password.size * encoder.maxBytesPerChar().toDouble()).toInt() + 1)
            try {
                val out = ByteBuffer.wrap(buffer)
                val result = encoder.encode(CharBuffer.wrap(password), out, true)
                check(!result.isOverflow)
                check(!encoder.flush(out).isOverflow)
                return buffer.copyOf(out.position())
            } finally {
                buffer.fill(0)
            }
        }
    }
}
