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
 * [parse] is total and byte-exact: unless edited through [withPassword] or [withField], [toBytes] reproduces the parsed
 * bytes exactly, including CRLF line endings, a missing trailing newline and invalid UTF-8 in later lines. The
 * password is held only as a [CharArray] and never passes through a `String`.
 *
 * ## String exposure
 *
 * A `String` can't be zeroed; it stays in memory until it is garbage collected, and possibly after. Everything in an
 * entry except the password is exposed this way, and later lines can hold secrets too, such as `otpauth://` URIs:
 * - [lines] holds every line after the password as a `String` for as long as the entry is reachable.
 * - [field], [login] and [url] return more `String`s, and [withField] and [new] take and build them.
 *
 * Wiped: the password, by [clear], and the temporary buffers used to decode and encode it.
 *
 * Not wiped, even by [clear]: the `String`s above, the raw bytes of the later lines that the entry keeps, and the
 * buffers used to decode them. Copies made by [withPassword] and [withField] have their own password array, to be
 * cleared separately, but share those lines. The [Plaintext]s passed to [parse] and returned by [toBytes] belong to the
 * caller, who closes them.
 *
 * So keep entries and the `String`s taken from them only as long as needed, and never log them.
 *
 * @property lines the lines after the password, decoded as UTF-8 with malformed input replaced. Their raw bytes are
 *   kept internally so unedited lines are written back unchanged.
 */
class Entry private constructor(
    password: CharArray,
    val lines: List<String>,
    private val eol: String,
    private val trailingEol: Boolean,
    private val raw: List<RawLine>,
) {
    /** The live password array; [clear] zeroes it. */
    val password: CharArray = password

    /**
     * One line after the password: [content] without its line break, and [terminator], the line break that followed
     * it (`"\n"` or `"\r\n"`). The last line's terminator is written only when the entry has a trailing line break.
     */
    private class RawLine(val content: ByteArray, val terminator: String)

    /**
     * The trimmed value of the first `key: value` line whose key matches [key] case-insensitively, or `null`. The value
     * is a `String`, which can't be wiped; see "String exposure" above.
     */
    fun field(key: String): String? {
        val wanted = key.trim()
        for (line in lines) {
            val (k, v) = splitField(line) ?: continue
            if (k.equals(wanted, ignoreCase = true)) return v
        }
        return null
    }

    /** The first of the `login`, `username`, `user` and `email` fields that is present. */
    val login: String?
        get() = LOGIN_KEYS.firstNotNullOfOrNull { field(it) }

    val url: String?
        get() = field("url")

    /** A copy of this entry with [newPassword] (copied) as the password; all other lines are kept byte-exact. */
    fun withPassword(newPassword: CharArray): Entry {
        require(newPassword.none { it == '\n' || it == '\r' }) { "password must not contain line breaks" }
        return Entry(newPassword.copyOf(), lines, eol, trailingEol, raw)
    }

    /**
     * A copy of this entry where the first line whose field key matches [key] is replaced by `key: value`, keeping
     * its line break. If no line matches, `key: value` is appended. All other lines are kept byte-exact.
     */
    fun withField(key: String, value: String): Entry {
        require(key.isNotBlank() && ':' !in key && key.none { it == '\n' || it == '\r' }) { "invalid field key" }
        require(value.none { it == '\n' || it == '\r' }) { "field value must not contain line breaks" }
        val text = "${key.trim()}: $value"
        val content = text.encodeToByteArray()
        val wanted = key.trim()
        val index = lines.indexOfFirst { line -> splitField(line)?.first?.equals(wanted, ignoreCase = true) == true }
        return if (index >= 0) {
            Entry(
                password.copyOf(),
                lines.toMutableList().also { it[index] = text },
                eol,
                trailingEol,
                raw.toMutableList().also { it[index] = RawLine(content, raw[index].terminator) },
            )
        } else {
            Entry(password.copyOf(), lines + text, eol, trailingEol, raw + RawLine(content, eol))
        }
    }

    /** The entry's bytes, ready to encrypt. The caller owns the result and closes it when done. */
    fun toBytes(): Plaintext {
        val passwordBytes = encodePassword(password)
        try {
            val eolBytes = eol.encodeToByteArray()
            val size = passwordBytes.size +
                (if (raw.isNotEmpty() || trailingEol) eolBytes.size else 0) +
                raw.withIndex().sumOf { (i, line) ->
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
            for ((i, line) in raw.withIndex()) {
                put(line.content)
                if (i < raw.lastIndex || trailingEol) put(line.terminator.encodeToByteArray())
            }
            check(pos == size)
            return Plaintext(out)
        } finally {
            passwordBytes.fill(0)
        }
    }

    /** Zeroes the password array. The other lines can't be wiped; see "String exposure" above. */
    fun clear() {
        password.fill('\u0000')
    }

    companion object {
        private val LOGIN_KEYS = listOf("login", "username", "user", "email")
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
                return Entry(decodePassword(bytes, 0, bytes.size), emptyList(), "\n", false, emptyList())
            }
            val eol = if (firstLf > 0 && bytes[firstLf - 1] == CR) "\r\n" else "\n"
            val password = decodePassword(bytes, 0, firstLf - (eol.length - 1))
            val trailingEol = bytes.last() == LF
            val raw = mutableListOf<RawLine>()
            var start = firstLf + 1
            while (start < bytes.size) {
                var lf = start
                while (lf < bytes.size && bytes[lf] != LF) lf++
                if (lf == bytes.size) {
                    // Last line, no trailing line break: keep everything (even a final CR) as content.
                    raw += RawLine(bytes.copyOfRange(start, lf), eol)
                } else {
                    val crlf = lf > start && bytes[lf - 1] == CR
                    val end = if (crlf) lf - 1 else lf
                    raw += RawLine(bytes.copyOfRange(start, end), if (crlf) "\r\n" else "\n")
                }
                start = lf + 1
            }
            return Entry(password, raw.map { decodeLine(it.content) }, eol, trailingEol, raw)
        }

        /** A new entry with `login:` and `url:` lines for the non-null arguments, LF line breaks and a trailing LF. */
        fun new(password: CharArray, login: String?, url: String?): Entry {
            require(password.none { it == '\n' || it == '\r' }) { "password must not contain line breaks" }
            val lines = listOfNotNull(login?.let { "login: $it" }, url?.let { "url: $it" })
            require(lines.none { line -> line.any { it == '\n' || it == '\r' } }) { "fields must not contain line breaks" }
            val raw = lines.map { RawLine(it.encodeToByteArray(), "\n") }
            return Entry(password.copyOf(), lines, "\n", true, raw)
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

        private fun decodeLine(content: ByteArray): String =
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(content))
                .toString()

        /** Decodes UTF-8 straight into a right-sized [CharArray], zeroing the intermediate buffer. */
        private fun decodePassword(bytes: ByteArray, offset: Int, length: Int): CharArray {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
            val buffer = CharArray((length * decoder.maxCharsPerByte().toDouble()).toInt() + 1)
            try {
                val out = CharBuffer.wrap(buffer)
                val result = decoder.decode(ByteBuffer.wrap(bytes, offset, length), out, true)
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
