package no.rosbach.pass.git.ssh

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.io.TempDir
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class KnownHostsTest {
    @TempDir
    lateinit var directory: Path

    private val file get() = directory.resolve("app/known_hosts")

    private val rsaKey = SshPublicKey.rsa(BigInteger.valueOf(3233), BigInteger.valueOf(17))
    private val otherRsaKey = SshPublicKey.rsa(BigInteger.valueOf(3127), BigInteger.valueOf(17))
    private val ed25519Key = SshPublicKey("AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")

    private fun unknown(key: SshPublicKey, host: String = "example.com", port: Int = 22) =
        UnknownHostKey(host, port, key.base64, key.fingerprint)

    private fun writeFile(text: String) {
        Files.createDirectories(file.parent)
        file.writeText(text)
    }

    private fun assertIoFailure(result: Outcome<*, GitIoFailure>, message: String? = null) {
        assertIs<Outcome.Err<*>>(result, message)
    }

    @Test
    fun `GitHub's keys are trusted without a file`() {
        val fingerprints = setOf(
            "SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU",
            "SHA256:p2QAMXNIC1TJYWeIOttrVc98/R1BUFWu3/LiyKgUfQM",
            "SHA256:uNiVztksCsDhcc0u9e8BujQXVUpKZIDTMczCvj3tD2s",
        )
        val hosts = KnownHosts(file)

        assertEquals(fingerprints, gitHubKeys.map { it.fingerprint }.toSet())
        for ([host, port] in listOf("github.com" to 22, "ssh.github.com" to 443)) {
            for (key in gitHubKeys) assertEquals(HostKeyStatus.TRUSTED.ok(), hosts.check(host, port, key), host)
            assertEquals(HostKeyStatus.CHANGED.ok(), hosts.check(host, port, rsaKey), host)
            assertEquals(
                setOf("ssh-ed25519", "ecdsa-sha2-nistp256", "ssh-rsa").ok(),
                hosts.keyTypes(host, port),
            )
        }
        assertEquals(HostKeyStatus.UNKNOWN.ok(), hosts.check("github.com", 443, gitHubKeys.first()))
        assertTrue(file.notExists(), "checking writes nothing")
    }

    @Test
    fun `a trusted key is TRUSTED after reopening the file`() {
        assertEquals(HostKeyStatus.UNKNOWN.ok(), KnownHosts(file).check("example.com", 22, rsaKey))
        assertEquals(emptySet<String>().ok(), KnownHosts(file).keyTypes("example.com", 22))

        KnownHosts(file).trust(unknown(rsaKey)).throwIfError()
        KnownHosts(file).trust(unknown(ed25519Key, port = 2222)).throwIfError()

        val reopened = KnownHosts(file)
        assertEquals(HostKeyStatus.TRUSTED.ok(), reopened.check("example.com", 22, rsaKey))
        assertEquals(HostKeyStatus.TRUSTED.ok(), reopened.check("Example.com", 22, rsaKey))
        assertEquals(HostKeyStatus.TRUSTED.ok(), reopened.check("example.com", 2222, ed25519Key))
        assertEquals(setOf("ssh-rsa").ok(), reopened.keyTypes("example.com", 22))
        assertEquals(
            "example.com ssh-rsa ${rsaKey.base64}\n[example.com]:2222 ssh-ed25519 ${ed25519Key.base64}\n",
            file.readText(),
        )
    }

    @Test
    fun `the same host on another port is UNKNOWN`() {
        KnownHosts(file).trust(unknown(rsaKey)).throwIfError()

        assertEquals(HostKeyStatus.UNKNOWN.ok(), KnownHosts(file).check("example.com", 2222, rsaKey))
        assertEquals(HostKeyStatus.UNKNOWN.ok(), KnownHosts(file).check("other.example.com", 22, rsaKey))
    }

    @Test
    fun `another key for a known host is CHANGED`() {
        val hosts = KnownHosts(file)
        hosts.trust(unknown(rsaKey)).throwIfError()

        assertEquals(HostKeyStatus.CHANGED.ok(), hosts.check("example.com", 22, otherRsaKey))
        assertEquals(HostKeyStatus.CHANGED.ok(), hosts.check("example.com", 22, ed25519Key), "another type")
    }

    @Test
    fun `trust can't replace or add to the key of a known host`() {
        val hosts = KnownHosts(file)
        hosts.trust(unknown(rsaKey)).throwIfError()
        val before = file.readText()

        assertIoFailure(hosts.trust(unknown(otherRsaKey)))
        assertIoFailure(hosts.trust(unknown(ed25519Key)))
        assertIoFailure(hosts.trust(unknown(rsaKey, host = "github.com")))
        assertEquals(Unit.ok(), hosts.trust(unknown(rsaKey)), "trusting it again is harmless")
        assertEquals(before, file.readText())
    }

    @Test
    fun `existing lines are kept as they are`() {
        val existing = "# a comment\r\n\n  a.example.com,b.example.com\tssh-rsa  ${rsaKey.base64} me @ home"
        writeFile(existing)
        val hosts = KnownHosts(file)

        hosts.trust(unknown(ed25519Key)).throwIfError()

        assertEquals("$existing\nexample.com ssh-ed25519 ${ed25519Key.base64}\n", file.readText())
        assertEquals(HostKeyStatus.TRUSTED.ok(), hosts.check("b.example.com", 22, rsaKey))
        assertEquals(listOf("known_hosts"), file.parent.listDirectoryEntries().map { it.name }, "no temp file is left")
    }

    @Test
    fun `the file is only readable by its owner`() {
        if ("posix" !in directory.fileSystem.supportedFileAttributeViews()) return
        KnownHosts(file).trust(unknown(rsaKey)).throwIfError()

        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun `an unreadable or malformed file is an error, not UNKNOWN`() {
        val malformed = listOf(
            "example.com",
            "example.com ssh-rsa",
            "example.com ssh-rsa not-base64",
            "example.com ssh-ed25519 ${rsaKey.base64}",
            // Valid for OpenSSH, but skipping lines that aren't understood could hide a changed or revoked key.
            "|1|c2FsdA==|aGFzaA== ssh-rsa ${rsaKey.base64}",
            "*.example.com ssh-rsa ${rsaKey.base64}",
            "!example.com ssh-rsa ${rsaKey.base64}",
            "@revoked example.com ssh-rsa ${rsaKey.base64}",
        )
        for (line in malformed) {
            writeFile("other.example.com ssh-rsa ${rsaKey.base64}\n$line\n")
            val hosts = KnownHosts(file)

            val result = hosts.check("example.com", 22, ed25519Key)
            assertEquals(GitIoFailure("known hosts", "line 2 can't be read").err(), result, line)
            assertIoFailure(hosts.keyTypes("example.com", 22), line)
            assertIoFailure(hosts.trust(unknown(ed25519Key)), line)
            assertTrue(file.readText().endsWith("$line\n"), "a malformed file is not written to")
        }

        file.writeBytes(byteArrayOf(0x23, 0xFF.toByte()))
        assertIoFailure(KnownHosts(file).check("example.com", 22, rsaKey), "not UTF-8")
        assertIoFailure(KnownHosts(directory.resolve("dir").createDirectory()).check("example.com", 22, rsaKey))
    }

    @Test
    fun `a value that wasn't made from a host key is a programmer error`() {
        val hosts = KnownHosts(file)
        val good = unknown(rsaKey)
        val bad = listOf(
            good.copy(fingerprint = ed25519Key.fingerprint),
            good.copy(key = "not a key"),
            good.copy(host = "example.com ssh-rsa AAAA\nother.example.com"),
            good.copy(host = "a.example.com,b.example.com"),
            good.copy(host = "*"),
        )
        for (key in bad) assertFailsWith<IllegalArgumentException>("$key") { hosts.trust(key) }
        assertFalse(Files.exists(file))
    }
}
