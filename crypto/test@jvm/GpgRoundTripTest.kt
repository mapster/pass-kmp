package no.rosbach.pass.crypto

import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.PublicKeyring
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** gpg decrypts what [PassEncryptor] writes. Runs gpg in a temporary `GNUPGHOME`, never the user's own. */
@Tag("gpg")
class GpgRoundTripTest {
    private val plaintext =
        Plaintext("pässwörd-123\nlogin: alice\nurl: https://example.com\n".encodeToByteArray())
    private lateinit var gnupgHome: Path

    @BeforeEach
    fun createGnupgHome() {
        gnupgHome = createTempDirectory("gpg")
        assumeTrue(gpgWorks(), "gpg is not available")
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterEach
    fun deleteGnupgHome() {
        // gpg started an agent for this GNUPGHOME. It is ours, so stop it instead of leaving it behind.
        if (gpgWorks()) {
            for (cleanup in listOf(listOf("--kill", "gpg-agent"), listOf("--remove-socketdir"))) {
                val result = run("gpgconf", *cleanup.toTypedArray())
                assertEquals(0, result.exitCode, "gpgconf ${cleanup.first()} failed:\n${result.stderr}")
            }
        }
        gnupgHome.deleteRecursively()
    }

    @Test
    fun `gpg decrypts an encrypted entry`() {
        val key = TestKeys.rsa()
        importSecretKey(key)

        val message = encryptor(key).encrypt(plaintext, listOf(key.recipient), allowExpired = false)

        assertContentEquals(plaintext.bytes, gpgDecrypt(message.throwIfError()))
    }

    @Test
    fun `gpg decrypts an entry encrypted to an expired subkey`() {
        val key = TestKeys.rsa(keyCreated = Clock.System.now() - 100.days, encryptionExpiresAfter = 10.days)
        importSecretKey(key)
        val encryptor = encryptor(key)
        val recipients = listOf(key.recipient)
        val refused = assertIs<Outcome.Err<*>>(encryptor.encrypt(plaintext, recipients, allowExpired = false))
        assertIs<RecipientExpired>(refused.error)

        val message = encryptor.encrypt(plaintext, recipients, allowExpired = true).throwIfError()

        assertContentEquals(plaintext.bytes, gpgDecrypt(message))
    }

    private fun encryptor(key: TestKey) =
        PassEncryptor(PublicKeyring.of(key.publicRing), setOf(key.primaryFingerprint))

    private fun importSecretKey(key: TestKey) {
        val file = gnupgHome.resolve("secret-key.asc").apply { writeBytes(key.secretArmored()) }
        val status = gpg("--status-fd", "1", "--import", file.toString()).decodeToString()
        assertTrue("IMPORT_OK" in status, "gpg did not import the key:\n$status")
    }

    private fun gpgDecrypt(message: Ciphertext): ByteArray {
        val file = gnupgHome.resolve("entry.gpg").apply { writeBytes(message.bytes) }
        return gpg("--decrypt", file.toString())
    }

    private fun gpg(vararg args: String): ByteArray {
        val result = run("gpg", "--batch", "--pinentry-mode", "loopback", *args)
        assertEquals(0, result.exitCode, "gpg ${args.first()} failed:\n${result.stderr}")
        return result.stdout
    }

    private fun gpgWorks(): Boolean =
        try {
            run("gpg", "--version").exitCode == 0
        } catch (_: IOException) {
            false
        }

    private class ProcessResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    private fun run(vararg command: String): ProcessResult {
        // stderr goes to a file, so that neither stream can fill up and block the process.
        val stderr = gnupgHome.resolve("stderr.txt")
        val process = ProcessBuilder(*command)
            .redirectError(stderr.toFile())
            .apply { environment()["GNUPGHOME"] = gnupgHome.toString() }
            .start()
        process.outputStream.close()
        val stdout = process.inputStream.use { it.readBytes() }
        return ProcessResult(process.waitFor(), stdout, stderr.readText())
    }
}
