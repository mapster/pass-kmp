package no.rosbach.pass.crypto

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock

class PassCryptoTest {
    private val key = TestKeys.rsa(bits = TEST_KEY_BITS)
    private val pins = object : PinProvider {
        override suspend fun requestPin(request: PinRequest) = Pin("123456".toCharArray())
    }
    private val crypto: EntryCrypto = PassCrypto(
        PublicKeyring.of(key.publicRing),
        setOf(key.primaryFingerprint),
        CardSession(SimCardConnector(SoftwareOpenPgpCard(key)), pins),
    )

    @Test
    fun `an encrypted entry is protected and decrypts to the same bytes`() = runBlocking {
        val plaintext = Plaintext("example-password\nlogin: test\n".encodeToByteArray())

        val message = crypto.encrypt(plaintext, listOf(key.recipient), allowExpired = false).throwIfError()

        assertEquals(true.ok(), crypto.isIntegrityProtected(message))
        assertContentEquals(plaintext.bytes, crypto.decrypt(message).throwIfError().bytes)
    }

    @Test
    fun `the health of a usable key is Valid`() {
        val health = crypto.keyHealth(listOf(key.recipient), Clock.System.now()).single()

        assertEquals(key.primaryFingerprint, health.primaryFingerprint)
        assertIs<SubkeyState.Valid>(health.encryption)
        assertIs<SubkeyState.Valid>(health.authentication)
    }

    @Test
    fun `an unknown recipient has no keys`() {
        assertEquals(
            listOf(KeyHealth("nobody@example.invalid", null, SubkeyState.Missing, SubkeyState.Missing)),
            crypto.keyHealth(listOf("nobody@example.invalid"), Clock.System.now()),
        )
    }
}
