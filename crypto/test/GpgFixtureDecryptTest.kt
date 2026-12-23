package no.rosbach.pass.crypto

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** Decrypts messages made by gpg 2.4 with its default settings. See `testResources/gpg/README.md`. */
class GpgFixtureDecryptTest {
    private val key = TestKey.loadSecret(fixture("test-secret-key.asc"))
    private val pins = object : PinProvider {
        override suspend fun requestPin(request: PinRequest) = Pin("123456".toCharArray())
    }
    private val crypto = PassCrypto(
        PublicKeyring.of(key.publicRing),
        setOf(key.primaryFingerprint),
        CardSession(SimCardConnector(SoftwareOpenPgpCard(key, pin = "123456")), pins),
    )

    @Test
    fun `decrypts a binary message`() = assertDecryptsToEntry("entry-binary.gpg")

    @Test
    fun `decrypts an armored message`() = assertDecryptsToEntry("entry-armored.asc")

    @Test
    fun `decrypts a message with a hidden recipient`() = assertDecryptsToEntry("entry-hidden-recipient.gpg")

    @Test
    fun `decrypts a message where the card's key is the second recipient`() =
        assertDecryptsToEntry("entry-two-recipients.gpg")

    private fun assertDecryptsToEntry(name: String) = runBlocking {
        assertContentEquals(fixture("entry.txt"), crypto.decrypt(Ciphertext(fixture(name))).throwIfError().bytes)
    }

    private fun fixture(name: String): ByteArray =
        checkNotNull(GpgFixtureDecryptTest::class.java.getResourceAsStream("/gpg/$name")) { "No fixture $name" }
            .use { it.readBytes() }
}
