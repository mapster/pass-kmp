package no.rosbach.pass.card

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.map
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardInfo
import no.rosbach.pass.crypto.card.OpenPgpCard
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import java.nio.file.Path
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Clock

/**
 * Decrypts on a real test YubiKey. It runs only with these environment variables:
 * - `PASSKMP_HW_TEST=1`
 * - `PASSKMP_HW_CARD_SERIAL`: the test card's OpenPGP serial, 8 hex digits, as `gpg --card-status` prints it
 * - `PASSKMP_HW_PIN`: the test card's user PIN
 * - `PASSKMP_HW_PUBKEY`: path to the test key's `.asc`, with the uid `pass-kmp test <test@example.invalid>`
 * - `PASSKMP_HW_WRONG_PIN_OK=1` (optional): also try one wrong PIN
 *
 * Any other card aborts the test before a PIN or ciphertext is sent, so it can't touch someone's real key.
 */
@Tag("hardware")
class PcscHardwareTest {
    /** One test, so that a mistyped `PASSKMP_HW_PIN` costs a single PIN attempt. */
    @Test
    fun `decrypts on the test card`() = runBlocking {
        assumeTrue(System.getenv("PASSKMP_HW_TEST") == "1", "PASSKMP_HW_TEST is not 1")
        val connector = onlyCard(serial = requiredEnv("PASSKMP_HW_CARD_SERIAL"))
        val correctPin = requiredEnv("PASSKMP_HW_PIN")
        val keyring = PublicKeyring.load(listOf(Path.of(requiredEnv("PASSKMP_HW_PUBKEY"))))
        assumeTrue(readInfo(connector).userPinRetriesLeft > 0, "The test card's PIN is blocked")

        var pin = correctPin
        val pins = object : PinProvider {
            override suspend fun requestPin(request: PinRequest) = Pin(pin.toCharArray())
        }
        val session = CardSession(connector, pins)
        val fingerprint = assertNotNull(
            PassCrypto(keyring, emptySet(), session)
                .keyHealth(listOf(TEST_EMAIL), Clock.System.now()).single().primaryFingerprint,
            "PASSKMP_HW_PUBKEY has no key for $TEST_EMAIL: ${keyring.warnings}",
        )
        val crypto = PassCrypto(keyring, setOf(fingerprint), session)
        val plaintext = Plaintext(ByteArray(64).also(SecureRandom()::nextBytes))
        val message = crypto.encrypt(plaintext, listOf(fingerprint.hex), allowExpired = false).throwIfError()

        assertContentEquals(plaintext.bytes, crypto.decrypt(message).throwIfError().bytes)

        if (System.getenv("PASSKMP_HW_WRONG_PIN_OK") != "1") return@runBlocking
        // The correct PIN above reset the counter, so this is its full value.
        val retries = readInfo(connector).userPinRetriesLeft
        assumeTrue(retries > 1, "A wrong PIN would block the card")

        pin = wrongPin(correctPin)
        assertEquals(WrongPin(retries - 1).err(), crypto.decrypt(message))
        pin = correctPin
        assertContentEquals(plaintext.bytes, crypto.decrypt(message).throwIfError().bytes)
        assertEquals(retries, readInfo(connector).userPinRetriesLeft)
    }

    /**
     * Opens cards like [PcscCardConnector], but aborts the test unless the card has this [serial]. Every connection is
     * checked, since the card may be swapped between two of them.
     */
    private fun onlyCard(serial: String): CardConnector {
        val pcsc = PcscCardConnector()
        return CardConnector {
            pcsc.open().map { transport ->
                var accepted = false
                try {
                    val card = OpenPgpCard(transport)
                    card.select().throwIfError()
                    assumeTrue(
                        card.info().throwIfError().serial == serial,
                        "The inserted card is not PASSKMP_HW_CARD_SERIAL",
                    )
                    accepted = true
                    transport
                } finally {
                    if (!accepted) transport.close()
                }
            }
        }
    }

    private fun readInfo(connector: CardConnector): CardInfo = connector.open().throwIfError().use { transport ->
        val card = OpenPgpCard(transport)
        card.select().throwIfError()
        card.info().throwIfError()
    }

    /** As long as [pin], so the card rejects its value and not its length. */
    private fun wrongPin(pin: String): String = (if (pin.first() == '0') '1' else '0') + pin.drop(1)

    private fun requiredEnv(name: String): String {
        val value = System.getenv(name)
        assumeTrue(!value.isNullOrEmpty(), "$name is not set")
        return value
    }

    private companion object {
        const val TEST_EMAIL = "test@example.invalid"
    }
}
