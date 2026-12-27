package no.rosbach.pass.app.copy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.quick.QuickSearch
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardWanted
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.git.ssh.KnownHosts
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Copies on a phone, whose card is held to it when it is asked for. */
@Timeout(30)
class EntryCopierTapTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(Dispatchers.Default)
    private val phone = ManualTap()
    private val simulator = SoftwareOpenPgpCard(testKey)
    private val system = FakeClipboard()
    private lateinit var card: CardAccess
    private lateinit var copier: EntryCopier
    private lateinit var search: QuickSearch

    @BeforeTest
    fun start() = runBlocking {
        val paths = AppPaths(directory)
        val settings = SettingsFile.open(paths).throwIfError()
        card = CardAccess(phone, settings.current, scope)
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), card.session)
        paths.store.resolve("personal").createDirectories()
        paths.store.resolve(".gpg-id").writeText(testKey.recipient + "\n")
        val ciphertext = Plaintext("secret\nlogin: me\n".encodeToByteArray())
            .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
        paths.store.resolve("$NAME.gpg").writeBytes(ciphertext.bytes)
        val hosts = KnownHosts(paths.knownHosts)
        val store = StoreSession.open(paths, settings, card, hosts).throwIfError()
        val usage = UsageFile(paths)
        copier = EntryCopier(store, card, SecretClipboard(system, settings.current, scope), usage, scope)
        val sync = StoreSync(store, card, settings, hosts, Associations(paths))
        search = QuickSearch(store, sync, copier, card, usage, settings, scope)
    }

    @AfterTest
    fun stop() = runBlocking { withTimeout(10.seconds) { scope.coroutineContext.job.cancelAndJoin() } }

    private fun copy(): Deferred<Outcome<Unit, CopyError>> =
        scope.async { copier.copy(name, EntryField.PASSWORD).map { } }

    private suspend fun until(condition: () -> Boolean) = withTimeout(5.seconds) { while (!condition()) delay(1) }

    private suspend fun enterPin(pin: String = "123456") {
        until { card.prompt.value != null }
        assertNotNull(card.prompt.value).submit(Pin(pin.toCharArray()))
    }

    private suspend fun untilTap(lost: Boolean = false) =
        until { card.wanted.value == CardWanted(if (lost) CardUnavailable(REMOVED) else null) }

    private suspend fun <T> Deferred<T>.result(): T = withTimeout(5.seconds) { await() }

    @Test
    fun `with a tap, a copy doesn't look for the card first`() = runBlocking {
        val copy = copy()
        until { card.prompt.value != null }
        assertEquals(0, phone.opens)
        assertEquals(0, phone.awaits)
        enterPin()
        untilTap()
        assertNull(copier.waitingFor.value)

        phone.hold(simulator)

        assertEquals(Unit.ok(), copy.result())
        assertEquals("secret", system.text)
        assertEquals(1, phone.opens)
    }

    @Test
    fun `a wrong PIN ends the copy, and nothing waits any more`() = runBlocking {
        phone.hold(simulator)
        val copy = copy()
        enterPin("654321")
        assertEquals(WrongPin(2).err(), copy.result())
        assertEquals(1, phone.opens)
    }

    @Test
    fun `the card is locked when the PIN is forgotten, if it is there, and without a tap`() = runBlocking {
        phone.hold(simulator)
        val copy = copy()
        enterPin()
        copy.result().throwIfError()
        val awaits = phone.awaits

        withTimeout(5.seconds) { card.clearPin().join() }
        assertEquals(1, locks())

        phone.remove()
        withTimeout(5.seconds) { card.clearPin().join() }
        assertEquals(1, locks())
        assertEquals(awaits, phone.awaits)
        assertNull(card.wanted.value)
    }

    private fun locks() = simulator.transmitted.count { it.toHexString().startsWith("0020ff82") }

    @Test
    fun `forgetting the PIN while a copy waits for the tap ends that`() = runBlocking {
        for (forget in listOf(card::clearPin, card::clearPinAtEnd)) {
            val copy = copy()
            enterPin()
            untilTap()
            withTimeout(5.seconds) { forget().join() }
            assertEquals(PinEntryCancelled.err(), copy.result())
            assertNull(card.wanted.value)
        }
        // It wasn't kept anywhere.
        phone.hold(simulator)
        val next = copy()
        enterPin()
        assertEquals(Unit.ok(), next.result())
    }

    // In a window.

    private val phase get() = search.state.value.phase

    private suspend fun choose() {
        until { search.state.value.hits.isNotEmpty() }
        search.choose(EntryField.PASSWORD)
        until { phase is QuickPhase.Pin }
        (phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
        until { phase == QuickPhase.Tap(name, null) }
    }

    @Test
    fun `it says that the card is waited for, and why again, and asks for the PIN once`() = runBlocking {
        choose()
        phone.beforeCommand = {
            if (it[1] == DECIPHER) {
                phone.beforeCommand = {}
                phone.remove()
            }
        }
        phone.hold(simulator)
        until { phase == QuickPhase.Tap(name, CardUnavailable(REMOVED)) }
        assertNull(card.prompt.value)

        phone.hold(simulator)

        until { system.text == "secret" && phase == QuickPhase.Searching }
        assertTrue(card.pinCached.value)
    }

    @Test
    fun `back stops waiting for the tap, and the PIN isn't used after that`() = runBlocking {
        choose()
        assertTrue(search.back())
        assertEquals(QuickPhase.Searching, phase)
        until { card.wanted.value == null }

        phone.hold(simulator)
        delay(50)
        assertEquals(0, phone.opens)
        assertNull(system.text)
        assertFalse(search.back())
    }

    private companion object {
        const val NAME = "personal/example.com"
        val name = EntryName.parse(NAME).throwIfError()
        const val DECIPHER: Byte = 0x2A
        val testKey = TestKeys.rsa(bits = 1024)
    }
}
