package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.git.ssh.SshSigner
import java.net.URLDecoder

/** Provides the keys to log in to a remote with. */
interface GitCredentialProvider {
    /**
     * The signers for [remote], offered to the server in order. Asked once for each connection. An error ends the
     * attempt before anything is sent.
     */
    fun sshSigners(remote: RemoteUrl): Outcome<List<SshSigner>, GitIoFailure>
}

/**
 * A git remote over SSH. [host] is a lowercase name or an IPv4 address. [path] is what the server is asked for: absolute,
 * or relative to the user's home directory.
 */
data class RemoteUrl(val user: String, val host: String, val port: Int, val path: String) {
    /**
     * This remote as [parse] reads it: an `ssh://` URL, or the short form for the paths that a URL can't express, which
     * are those relative to the home directory. Only for a remote that [parse] could have returned.
     */
    internal fun toUrl(): String {
        // In a URL, `/~` means `~`.
        val urlPath = when {
            path.startsWith("~") -> "/$path"
            path.startsWith("/") && !path.startsWith("/~") -> path
            else -> null
        }
        val url = if (urlPath == null) "$user@$host:$path"
        else "$SSH_SCHEME://${percentEncoded(user)}@$host:$port${percentEncoded(urlPath)}"
        require(parse(url) == ok()) { "Not a remote that has a URL" }
        return url
    }

    companion object {
        private const val DEFAULT_USER = "git"
        private const val DEFAULT_PORT = 22
        private const val SSH_SCHEME = "ssh"

        /** Neither may start with `-`, which an SSH client could take for an option. Nor may a path, for the server. */
        private val HOST = Regex("[A-Za-z0-9._][A-Za-z0-9._-]*")
        private val USER = Regex("[^-:/@\\s\\p{Cntrl}][^:/@\\s\\p{Cntrl}]*")

        /**
         * Parses `ssh://[user@]host[:port]/path` and the short form `[user@]host:path`, as git does. The user defaults
         * to `git`. Other protocols, local paths, IPv6 addresses and URLs with a password are [UnsupportedRemote]. So
         * is the short form with an `@` in the path but no user, as that may be a password.
         */
        fun parse(url: String): Outcome<RemoteUrl, UnsupportedRemote> {
            // The reasons are fixed texts, so that they can't repeat a password.
            val trimmed = url.trim()
            return when {
                trimmed.isEmpty() -> UnsupportedRemote("The URL is empty.").err()
                "://" in trimmed -> parseSshUrl(trimmed)
                else -> parseShortForm(trimmed)
            }
        }

        private fun parseSshUrl(url: String): Outcome<RemoteUrl, UnsupportedRemote> {
            if (!url.substringBefore("://").equals(SSH_SCHEME, ignoreCase = true)) {
                return UnsupportedRemote("Only SSH remotes are supported.").err()
            }
            val rest = url.substringAfter("://")
            val authority = rest.substringBefore('/')
            val encodedUser = authority.substringBeforeLast('@', missingDelimiterValue = DEFAULT_USER)
            val hostAndPort = authority.substringAfterLast('@')
            val user = percentDecoded(encodedUser).ifError { return it.err() }
            val path = percentDecoded(rest.removePrefix(authority)).ifError { return it.err() }

            val port = hostAndPort.substringAfter(':', missingDelimiterValue = "$DEFAULT_PORT").toIntOrNull()
            if (port == null || port !in 1..0xFFFF) return UnsupportedRemote("The port is not valid.").err()
            // Git also asks the server for `~user/x` when given `/~user/x`.
            val serverPath = if (path.startsWith("/~")) path.drop(1) else path
            return remote(user, hostAndPort.substringBefore(':'), port, serverPath)
        }

        private fun parseShortForm(url: String): Outcome<RemoteUrl, UnsupportedRemote> {
            val beforeColon = url.substringBefore(':', missingDelimiterValue = "")
            // `C:\store` and `C:/store` are Windows paths. Git reads them the same way there.
            val isDrive = beforeColon.length == 1 && beforeColon[0].isLetter()
            if (beforeColon.isEmpty() || '/' in beforeColon || isDrive) {
                return UnsupportedRemote("This is not an SSH remote, such as git@example.com:store.git.").err()
            }
            // Read literally, `user:password@host:path` is the path `password@host:path` on the host `user`. Without a
            // user before the host, that can't be told from a path with an `@`, and it would send the password there.
            if ('@' !in beforeColon && '@' in url) {
                return UnsupportedRemote(
                    "The URL seems to contain a password, and only SSH keys are supported. If the @ belongs to the " +
                        "path, write the user name too, as in git@example.com:store.git.",
                ).err()
            }
            val user = beforeColon.substringBeforeLast('@', missingDelimiterValue = DEFAULT_USER)
            return remote(user, beforeColon.substringAfterLast('@'), DEFAULT_PORT, url.substringAfter(':'))
        }

        private fun remote(user: String, host: String, port: Int, path: String): Outcome<RemoteUrl, UnsupportedRemote> =
            when {
                ':' in user -> passwordRefused()
                !USER.matches(user) -> UnsupportedRemote("The user name is not valid.").err()
                !HOST.matches(host) -> UnsupportedRemote("The host name is not valid.").err()
                path.isEmpty() || path == "/" -> UnsupportedRemote("The URL has no path.").err()
                path.startsWith("-") || path.any(Char::isISOControl) ->
                    UnsupportedRemote("The path is not valid.").err()
                else -> RemoteUrl(user, host.lowercase(), port, path).ok()
            }

        private fun passwordRefused(): Outcome<Nothing, UnsupportedRemote> =
            UnsupportedRemote("The URL contains a password. Only SSH keys are supported.").err()

        private fun percentDecoded(text: String): Outcome<String, UnsupportedRemote> = try {
            // URLDecoder is for forms, where `+` is a space.
            URLDecoder.decode(text.replace("+", "%2B"), "UTF-8").ok()
        } catch (_: IllegalArgumentException) {
            UnsupportedRemote("The URL has an invalid percent encoding.").err()
        }

        private fun percentEncoded(text: String): String = buildString {
            for (byte in text.encodeToByteArray()) {
                val char = byte.toInt().toChar()
                if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "/._~-") append(char)
                else append('%').append(byte.toHexString(HexFormat.UpperCase))
            }
        }
    }
}
