package no.rosbach.pass.crypto

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.cardsim.encryptUnprotected
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.sync.PlainFiles
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS

/** gpg decrypts what the app writes. Runs gpg in a temporary `GNUPGHOME`, never the user's own. */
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
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "The gpg that comes with Git for Windows doesn't take the paths of Windows",
    )
    fun `gpg decrypts an encrypted entry`() {
        val key = TestKeys.rsa()
        importSecretKey(key)

        val message = encryptor(key).encrypt(plaintext, listOf(key.recipient))

        assertContentEquals(plaintext.bytes, gpgDecrypt(message.throwIfError()))
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "The gpg that comes with Git for Windows doesn't take the paths of Windows",
    )
    fun `gpg decrypts an entry encrypted to an expired subkey`() {
        val key = TestKeys.rsa(keyCreated = Clock.System.now() - 100.days, encryptionExpiresAfter = 10.days)
        importSecretKey(key)
        val encryptor = encryptor(key)
        val recipients = listOf(key.recipient)
        val refused = assertIs<Outcome.Err<*>>(encryptor.encrypt(plaintext, recipients))
        val expired = assertIs<RecipientExpired>(refused.error)

        val message = encryptor.encrypt(plaintext, recipients, acceptedExpired = setOf(expired.keyId)).throwIfError()

        assertContentEquals(plaintext.bytes, gpgDecrypt(message))
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "The gpg that comes with Git for Windows doesn't take the paths of Windows",
    )
    fun `gpg reads an entry that was edited and one that was repaired`() = runBlocking {
        val key = TestKeys.rsa()
        importSecretKey(key)
        val store = PasswordStore(Files.createDirectory(gnupgHome.resolve("store")))
        store.root.resolve(".gpg-id").writeText("${key.recipient}\n")
        val pin = object : PinProvider {
            override suspend fun requestPin(request: PinRequest) = Pin("123456".toCharArray())
        }
        val card = CardSession(SimCardConnector(SoftwareOpenPgpCard(key)), pin)
        val crypto = PassCrypto(PublicKeyring.of(key.publicRing), setOf(key.primaryFingerprint), card)
        val service = PassService(store, crypto, PlainFiles(store))
        val [edited, repaired] = listOf("personal/example.com", "work/old").map { EntryName.parse(it).throwIfError() }
        // As gpg writes it, and with bytes that aren't text, which must stay as they are.
        val kept = "\nurl: https://example.com\r\n\n".encodeToByteArray() + byteArrayOf(-1, 0, -2)
        val before = "old\nlogin: alice".encodeToByteArray() + kept
        store.write(edited, Ciphertext(gpgEncrypt(key, before))).throwIfError()
        store.write(repaired, Ciphertext(listOf(key).encryptUnprotected(before))).throwIfError()

        val opened = service.open(edited).throwIfError()
        val changed = opened.entry.withPassword("nytt-pässwörd".toCharArray()).withLogin("bob")
        service.edit(edited, changed, opened.version).throwIfError()
        val unprotected = service.open(repaired, allowUnprotected = true).throwIfError()
        assertTrue(unprotected.lacksProtection)
        service.repair(repaired, unprotected.entry, unprotected.version).throwIfError()

        val expected = "nytt-pässwörd\nlogin: bob".encodeToByteArray() + kept
        assertContentEquals(expected, gpgDecrypt(store.read(edited).throwIfError()))
        assertContentEquals(before, gpgDecrypt(store.read(repaired).throwIfError()))
        assertEquals(emptyList(), service.scanIntegrity().throwIfError().unprotected)
    }

    private fun gpgEncrypt(key: TestKey, content: ByteArray): ByteArray {
        val file = gnupgHome.resolve("plaintext").apply { writeBytes(content) }
        val recipient = key.primaryFingerprint.hex
        return gpg("--trust-model", "always", "--recipient", recipient, "--output", "-", "--encrypt", file.toString())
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
