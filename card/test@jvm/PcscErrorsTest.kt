package no.rosbach.pass.card

import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.CardUnavailableReason.HELD_BY_OTHER_PROCESS
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_OPENPGP
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_READER
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_SERVICE
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.OpenPgpCard
import java.nio.ByteBuffer
import java.security.NoSuchAlgorithmException
import java.security.Provider
import javax.smartcardio.ATR
import javax.smartcardio.Card
import javax.smartcardio.CardChannel
import javax.smartcardio.CardException
import javax.smartcardio.CardTerminal
import javax.smartcardio.CardTerminals
import javax.smartcardio.CommandAPDU
import javax.smartcardio.ResponseAPDU
import javax.smartcardio.TerminalFactory
import javax.smartcardio.TerminalFactorySpi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** PC/SC failures as errors, and how [PcscCardConnector] picks a card. Uses fake terminals, never real ones. */
class PcscErrorsTest {
    private val simulator = SoftwareOpenPgpCard(TestKeys.rsa(bits = 1024))

    @Test
    fun `each PCSC code in the cause maps to its reason`() {
        val expected = mapOf(
            "SCARD_E_SHARING_VIOLATION" to HELD_BY_OTHER_PROCESS,
            "SCARD_E_NO_SERVICE" to NO_SERVICE,
            "SCARD_E_SERVICE_STOPPED" to NO_SERVICE,
            "SCARD_E_NO_READERS_AVAILABLE" to NO_READER,
            "SCARD_W_REMOVED_CARD" to REMOVED,
            "SCARD_E_NO_SMARTCARD" to REMOVED,
            "SCARD_W_RESET_CARD" to REMOVED,
            "SCARD_E_READER_UNAVAILABLE" to REMOVED,
            "SCARD_F_COMM_ERROR" to NO_CARD,
        )

        assertEquals(expected, expected.mapValues { (code, _) -> mapPcscFailure(pcscFailure(code)).reason })
    }

    @Test
    fun `the code is found in the exception's own message and deeper in the cause chain`() {
        assertEquals(CardUnavailable(REMOVED), mapPcscFailure(CardException("SCARD_W_REMOVED_CARD")))
        assertEquals(
            CardUnavailable(REMOVED),
            mapPcscFailure(CardException("outer", pcscFailure("SCARD_W_REMOVED_CARD"))),
        )
    }

    @Test
    fun `an exception without a message or cause is NO_CARD`() {
        assertEquals(CardUnavailable(NO_CARD), mapPcscFailure(CardException(null as String?)))
    }

    @Test
    fun `a held card tells the user how to release it`() {
        assertEquals(
            "gpg is holding your YubiKey. Run \"gpgconf --kill scdaemon\" and try again.",
            mapPcscFailure(pcscFailure("SCARD_E_SHARING_VIOLATION")).reason.userMessage,
        )
    }

    @Test
    fun `no terminals is NO_READER`() = assertOpenFails(NO_READER)

    @Test
    fun `terminals without a card are NO_CARD`() = assertOpenFails(NO_CARD, FakeTerminal(null), FakeTerminal(null))

    @Test
    fun `cards without the OpenPGP application are NOT_OPENPGP and are released`() {
        val notFound = FakeCard { byteArrayOf(0x6A, 0x82.toByte()) }
        val notSupported = FakeCard { byteArrayOf(0x6D, 0x00) }

        assertOpenFails(NOT_OPENPGP, FakeTerminal(notFound), FakeTerminal(notSupported))

        assertEquals(listOf(false), notFound.disconnects)
        assertEquals(listOf(false), notSupported.disconnects)
    }

    @Test
    fun `a held card is reported even when another card is not OpenPGP`() = assertOpenFails(
        HELD_BY_OTHER_PROCESS,
        FakeTerminal(FakeCard { byteArrayOf(0x6A, 0x82.toByte()) }),
        FakeTerminal(simulatorCard(), connectFailure = pcscFailure("SCARD_E_SHARING_VIOLATION")),
    )

    @Test
    fun `a card removed during the probe is REMOVED`() {
        val card = FakeCard { throw pcscFailure("SCARD_W_REMOVED_CARD") }

        assertOpenFails(REMOVED, FakeTerminal(card))

        assertEquals(listOf(false), card.disconnects)
    }

    @Test
    fun `a failure to list terminals is mapped`() {
        val factory = fakeFactory { throw pcscFailure("SCARD_E_SERVICE_STOPPED") }

        assertEquals(CardUnavailable(NO_SERVICE).err(), PcscCardConnector { factory }.open())
    }

    @Test
    fun `NO_SERVICE clears on the next open once PCSC has started`() {
        val none = fakeFactory(type = "None") { emptyList() }
        val started = fakeFactory { listOf(FakeTerminal(simulatorCard())) }
        var attempts = 0
        val connector = PcscCardConnector {
            pcscFactory(default = none) {
                if (++attempts == 1) throw NoSuchAlgorithmException("SCARD_E_NO_SERVICE")
                started
            }
        }

        assertEquals(CardUnavailable(NO_SERVICE).err(), connector.open())
        connector.open().throwIfError().close()

        assertEquals(2, attempts)
    }

    @Test
    fun `a usable default factory is kept`() {
        val default = fakeFactory { emptyList() }

        assertSame(default, pcscFactory(default) { error("must not create another factory") })
    }

    @Test
    fun `the first OpenPGP card is opened in shared mode and released without a reset`() {
        val held = FakeTerminal(simulatorCard(), connectFailure = pcscFailure("SCARD_E_SHARING_VIOLATION"))
        val card = simulatorCard()
        val terminal = FakeTerminal(card)
        val later = FakeTerminal(simulatorCard())

        val transport = connector(FakeTerminal(null), held, terminal, later).open().throwIfError()
        assertEquals("0000ABCD", OpenPgpCard(transport).info().throwIfError().serial)
        assertTrue(card.disconnects.isEmpty())
        transport.close()

        assertEquals(listOf("*"), terminal.connects)
        assertEquals(listOf(false), card.disconnects)
        assertTrue(later.connects.isEmpty())
    }

    @Test
    fun `losing the card after opening is REMOVED, and closing still succeeds`() =
        assertLossIsRemoved("SCARD_W_REMOVED_CARD")

    @Test
    fun `losing the reader with the card, as when unplugging a YubiKey, is REMOVED`() =
        assertLossIsRemoved("SCARD_E_READER_UNAVAILABLE")

    private fun assertLossIsRemoved(code: String) {
        var removed = false
        val simulated = simulatorCard()
        val card = FakeCard(disconnectFailure = pcscFailure("SCARD_E_READER_UNAVAILABLE")) { apdu ->
            if (removed) throw pcscFailure(code)
            simulated.respond(apdu)
        }
        val transport = connector(FakeTerminal(card)).open().throwIfError()
        removed = true

        assertEquals(CardUnavailable(REMOVED).err(), OpenPgpCard(transport).info())
        transport.close()
    }

    private fun assertOpenFails(reason: CardUnavailableReason, vararg terminals: FakeTerminal) =
        assertEquals(CardUnavailable(reason).err(), connector(*terminals).open())

    private fun connector(vararg terminals: FakeTerminal): PcscCardConnector {
        val factory = fakeFactory { terminals.toList() }
        return PcscCardConnector { factory }
    }

    private fun simulatorCard() = FakeCard { apdu ->
        val response = simulator.transmit(apdu).throwIfError()
        response.data + byteArrayOf((response.sw shr 8).toByte(), response.sw.toByte())
    }
}

/** A failure shaped like the JDK's: a generic message, with the code in the cause (`PCSCException` is internal). */
private fun pcscFailure(code: String) = CardException("connect() failed", Exception(code))

/** Answers with [respond], which gets the command and returns the data followed by the status word. */
private class FakeCard(
    private val disconnectFailure: CardException? = null,
    val respond: (ByteArray) -> ByteArray,
) : Card() {
    /** The `reset` argument of each [disconnect]. */
    val disconnects = mutableListOf<Boolean>()

    private val channel = object : CardChannel() {
        override fun getCard(): Card = this@FakeCard
        override fun getChannelNumber() = 0
        override fun transmit(command: CommandAPDU) = ResponseAPDU(respond(command.bytes))
        override fun transmit(command: ByteBuffer, response: ByteBuffer): Int = error("not used")
        override fun close() = error("the basic channel can't be closed")
    }

    override fun getBasicChannel(): CardChannel = channel
    override fun disconnect(reset: Boolean) {
        disconnects += reset
        disconnectFailure?.let { throw it }
    }

    override fun beginExclusive() = error("the card must stay shared")
    override fun endExclusive() = error("the card must stay shared")
    override fun getATR(): ATR = error("not used")
    override fun getProtocol() = "T=1"
    override fun openLogicalChannel(): CardChannel = error("not used")
    override fun transmitControlCommand(controlCode: Int, command: ByteArray): ByteArray = error("not used")
}

/** A terminal holding [card], or empty when it is null. */
private class FakeTerminal(private val card: Card?, private val connectFailure: CardException? = null) : CardTerminal() {
    /** The protocol of each [connect]. */
    val connects = mutableListOf<String>()

    override fun getName() = "fake"
    override fun isCardPresent() = card != null
    override fun connect(protocol: String): Card {
        connects += protocol
        connectFailure?.let { throw it }
        return checkNotNull(card) { "connected to an empty terminal" }
    }

    override fun waitForCardPresent(timeout: Long): Boolean = error("not used")
    override fun waitForCardAbsent(timeout: Long): Boolean = error("not used")
}

private fun fakeFactory(type: String = "PC/SC", list: () -> List<CardTerminal>): TerminalFactory {
    val terminals = object : CardTerminals() {
        override fun list(state: State): List<CardTerminal> = when (state) {
            State.ALL -> list()
            State.CARD_PRESENT -> list().filter { it.isCardPresent }
            else -> error("not used")
        }

        override fun waitForChange(timeout: Long): Boolean = error("not used")
    }
    val spi = object : TerminalFactorySpi() {
        override fun engineTerminals(): CardTerminals = terminals
    }
    return TerminalFactory.getInstance(type, null, FakeProvider(type, spi))
}

private class FakeProvider(type: String, spi: TerminalFactorySpi) : Provider("FakePCSC", "1.0", "Fake terminals") {
    init {
        putService(object : Service(this, "TerminalFactory", type, spi.javaClass.name, null, null) {
            override fun newInstance(constructorParameter: Any?): Any = spi
        })
    }
}
