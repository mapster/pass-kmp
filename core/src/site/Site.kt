package no.rosbach.pass.core.site

import java.security.MessageDigest
import java.text.Normalizer

/**
 * [text] in the one form that hosts are compared in, or null when it is no host. **All comparing of hosts is `==` on
 * what this gives**, for what a browser says, for the names of entries, and for what is remembered.
 *
 * That form is in lower case, without a trailing dot, and has `xn--` labels for letters beyond ASCII, as browsers have.
 * Giving it to this again changes nothing.
 *
 * Only a bare host is one: with a port, a user, a scheme, a path or a percent sign it isn't. This never guesses which
 * part was meant, and never decodes anything, as another program could do that differently. Also no host are:
 *
 * - an IPv4 address in another notation than `192.0.2.1`, such as `127.1` or `0x7f.0.0.1`, and any IPv6 address;
 * - a name with letters that stand for others, such as full-width ones. Case is the exception;
 * - a name with what Unicode has for formatting, such as a zero-width joiner or a soft hyphen. Other marks that can't
 *   be seen, such as a variation selector, make it another host;
 * - an `xn--` label that isn't what its letters give, such as one that has only ASCII in it.
 *
 * So nothing is found for a few hosts that do exist, but never something for the wrong one. A letter that only looks
 * like another one is a letter of its own, and gives another host.
 */
fun normalizedHost(text: String): String? {
    // Nothing gets shorter by much, and a page can say anything.
    if (text.length > 2 * MAX_HOST) return null
    val labels = text.removeSuffix(".").split('.').map { normalizedLabel(it) ?: return null }
    val host = labels.joinToString(".")
    return when {
        host.length > MAX_HOST -> null
        // Browsers take every host that ends with a number for an address.
        NUMBER.matches(labels.last()) && !isIpAddress(host) -> null
        else -> host
    }
}

/** Whether [host], which is normalized, is an IPv4 address. */
fun isIpAddress(host: String): Boolean = IPV4.matches(host)

private fun normalizedLabel(label: String): String? {
    val ascii = when {
        label.any { it.code >= ASCII_END } -> encodedLabel(label) ?: return null
        else -> label.map { if (it in 'A'..'Z') it + ('a' - 'A') else it }.joinToString("")
    }
    if (ascii.length !in 1..MAX_LABEL || !ascii.all(::isHostCharacter)) return null
    if (!ascii.startsWith(PUNYCODE_PREFIX)) return ascii
    val letters = Punycode.decode(ascii.removePrefix(PUNYCODE_PREFIX)) ?: return null
    return ascii.takeIf { encodedLabel(letters) == it }
}

/** The `xn--` label for [label], or null when it has no letter beyond ASCII, or one that can't be used. */
private fun encodedLabel(label: String): String? {
    val lowered = StringBuilder()
    for (codePoint in label.codePoints()) {
        // Not with `lowercase()`, for which a letter can depend on those around it.
        val lower = Character.toLowerCase(codePoint)
        if (codePoint >= ASCII_END && (lower < ASCII_END || !isUsable(codePoint))) return null
        lowered.appendCodePoint(lower)
    }
    val composed = Normalizer.normalize(lowered, Normalizer.Form.NFC)
    if (Normalizer.normalize(composed, Normalizer.Form.NFKC) != composed) return null
    if (composed.all { it.code < ASCII_END } || composed.startsWith(PUNYCODE_PREFIX)) return null
    if (!composed.all { it.code >= ASCII_END || isHostCharacter(it) }) return null
    return PUNYCODE_PREFIX + Punycode.encode(composed)
}

private fun isUsable(codePoint: Int): Boolean = when (Character.getType(codePoint).toByte()) {
    Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
    Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
    -> false
    else -> codePoint != IDEOGRAPHIC_FULL_STOP && codePoint != CAPITAL_SHARP_S
}

/** An underscore isn't allowed in the name of a computer, but there are sites with one. */
private fun isHostCharacter(char: Char): Boolean = char in 'a'..'z' || char in '0'..'9' || char == '-' || char == '_'

private const val MAX_HOST = 253
private const val MAX_LABEL = 63
private const val ASCII_END = 0x80
private const val PUNYCODE_PREFIX = "xn--"

/** Browsers take it for a dot. */
private const val IDEOGRAPHIC_FULL_STOP = 0x3002

/** Some browsers take it for `ss`, and others for the small one. */
private const val CAPITAL_SHARP_S = 0x1E9E

private val NUMBER = Regex("[0-9]+|0x[0-9a-f]*")
private val IPV4 = Regex("(?:(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(?:\\.(?!$)|$)){4}")

/**
 * What asks for a password. [certificate] is the SHA-256 of the app's signing certificate, as 64 small hex digits, or
 * [UNKNOWN]. Take it from [of], which says how it is chosen.
 */
data class AppId(val packageName: String, val certificate: String) {
    init {
        require(certificate == UNKNOWN || CERTIFICATE.matches(certificate)) { "Not the SHA-256 of a certificate" }
    }

    companion object {
        /** The [certificate] when it can't be read. It is never trusted, and nothing is remembered for it. */
        const val UNKNOWN: String = ""

        private val CERTIFICATE = Regex("[0-9a-f]{64}")

        /**
         * For the app that is signed with [signers], which are encoded certificates: on Android those of
         * `SigningInfo.getApkContentsSigners()`, **never** those of `getSigningCertificateHistory()`.
         *
         * - Usually there is one, and it is that.
         * - After the app has changed its key, it is the new one. Whoever has got hold of the old key can't pass for
         *   the app then. What was remembered for the old one is asked about once more, and a browser is only trusted
         *   again when the list has its new certificate.
         * - With several at once, all of them must sign every update, so it is a hash of all their hashes, in an order
         *   that doesn't depend on the app. It isn't that of any certificate, so such an app is never a trusted
         *   browser.
         */
        fun of(packageName: String, signers: List<ByteArray>): AppId {
            val hashes = signers.map(::sha256).sorted()
            val certificate = when (hashes.size) {
                0 -> UNKNOWN
                1 -> hashes.single()
                else -> sha256(hashes.joinToString(",").encodeToByteArray())
            }
            return AppId(packageName, certificate)
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }
}

/**
 * What a password is for. A host in it must be what [normalizedHost] gave. `isSecure` is whether the page is encrypted,
 * and null when that isn't known.
 */
sealed interface FillTarget {
    /** A site in [browser], which must be one that is trusted to say which site it shows. */
    data class Website(val host: String, val isSecure: Boolean?, val browser: AppId) : FillTarget {
        init {
            requireNormalized(host)
        }
    }

    data class App(val id: AppId) : FillTarget

    /** An app that isn't a known browser says that it shows [host]. */
    data class Claimed(val id: AppId, val host: String, val isSecure: Boolean?) : FillTarget {
        init {
            requireNormalized(host)
        }
    }
}

private fun requireNormalized(host: String) =
    require(normalizedHost(host) == host) { "The host must be what normalizedHost() gave" }
