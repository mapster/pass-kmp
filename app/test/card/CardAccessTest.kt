package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.PhoneRules
import no.rosbach.pass.app.Settings
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTap
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

/**
 * [CardAccess] runs its own jobs in virtual time, which only moves when a test moves it. `runTest` would run ahead of
 * the card, which is used on `Dispatchers.IO`, and the PIN would expire meanwhile.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CardAccessTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_800_000_000) + scheduler.currentTime.milliseconds
    }
    private val card = SoftwareOpenPgpCard(testKey)
    private val connector = SimCardConnector(card)
    private val settings = MutableStateFlow(Settings())

    @Volatile
    private var opened = 0

    /** Whether the card is lost whenever it is to be locked. */
    private var isLostOnLock = false
    private val access = CardAccess(
        {
            opened++
            connector.open().map { transport ->
                object : CardTransport by transport {
                    override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
                        if (!isLostOnLock || !apdu.contentEquals(LOCK)) return transport.transmit(apdu)
                        return CardUnavailable(CardUnavailableReason.REMOVED).err()
                    }
                }
            }
        },
        settings, scope, clock,
    )

    @AfterTest
    fun stop() = scope.cancel()

    private fun pass(time: Duration) {
        scheduler.advanceTimeBy(time)
        scheduler.runCurrent()
    }

    /** Runs what is due in the scope of [access], without moving its time, until [condition] holds. */
    private suspend fun waitUntil(condition: () -> Boolean) = withTimeout(10.seconds) {
        scheduler.runCurrent()
        while (!condition()) {
            delay(1)
            scheduler.runCurrent()
        }
    }

    private fun CoroutineScope.use(cachedOnly: Boolean = false): Deferred<Outcome<String, CardFailure>> =
        async(Dispatchers.Default) {
            access.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT, cachedOnly) { _, info -> info.serial }
        }

    private suspend fun answerPrompt(pin: String = "123456") {
        waitUntil { access.prompt.value != null }
        assertNotNull(access.prompt.value).submit(Pin(pin.toCharArray()))
    }

    private suspend fun CoroutineScope.unlock() {
        val result = use()
        answerPrompt()
        assertEquals("0000ABCD".ok(), result.await())
        assertTrue(access.pinCached.value)
    }

    /** Waits until the lock that [CardAccess.clearPin] started is over, by queueing for the card behind it. */
    private suspend fun CoroutineScope.finishLocking() {
        scheduler.runCurrent()
        val next = async(Dispatchers.Default) { access.isPresent() }
        waitUntil { next.isCompleted }
        val _ = next.await()
    }

    /** Whether each PIN command so far was a lock, and not a PIN. Leaves out those that only ask. */
    private fun pinCommands() = card.transmitted.filter { it[1] == 0x20.toByte() && !it.contentEquals(ASK) }
        .map { it.contentEquals(LOCK) }

    @Test
    fun `the PIN is asked for once and then cached`() = runBlocking {
        assertFalse(access.pinCached.value)
        unlock()

        assertEquals("0000ABCD".ok(), use().await())

        assertNull(access.prompt.value)
        assertTrue(access.pinCached.value)
    }

    @Test
    fun `a wrong PIN isn't cached, and drops a cached one`() = runBlocking {
        val result = use()
        answerPrompt("000000")
        assertEquals(WrongPin(2).err(), result.await())
        assertFalse(access.pinCached.value)

        unlock()
        connector.card = SoftwareOpenPgpCard(testKey, pin = "654321")
        assertEquals(WrongPin(2).err(), use().await())
        assertFalse(access.pinCached.value)
    }

    @Test
    fun `an idle PIN is wiped without anyone asking for it`() = runBlocking {
        unlock()

        pass(15.minutes - 1.seconds)
        assertTrue(access.pinCached.value)
        pass(31.seconds)
        assertFalse(access.pinCached.value)
    }

    @Test
    fun `using the PIN keeps it cached for longer`() = runBlocking {
        unlock()
        pass(14.minutes)
        assertEquals("0000ABCD".ok(), use().await())

        pass(14.minutes)
        assertTrue(access.pinCached.value)
    }

    @Test
    fun `a request that may only use a cached PIN never prompts`() = runBlocking {
        assertEquals(PinEntryCancelled.err(), use(cachedOnly = true).await())
        unlock()
        assertEquals("0000ABCD".ok(), use(cachedOnly = true).await())

        // Nothing has looked at the cache since the PIN expired.
        scheduler.advanceTimeBy(15.minutes)
        assertEquals(PinEntryCancelled.err(), use(cachedOnly = true).await())
        assertNull(access.prompt.value)
    }

    @Test
    fun `clearing the PIN also locks the card`() = runBlocking {
        unlock()
        assertEquals(listOf(false), pinCommands())

        access.clearPin()

        // Before anything has run in the scope.
        assertFalse(access.pinCached.value)
        assertEquals(PinEntryCancelled.err(), use(cachedOnly = true).await())
        finishLocking()
        assertEquals(listOf(false, true), pinCommands())
        assertNull(access.busySince.value)
    }

    @Test
    fun `whoever depends on the PIN is told when it is forgotten`() = runBlocking {
        var told = 0
        access.onForgotten { told++ }
        val use = use()
        answerPrompt()
        val _ = use.await()
        assertEquals(0, told)
        access.clearPin()
        assertEquals(1, told)

        val second = use()
        answerPrompt()
        val _ = second.await()
        pass(16.minutes)
        waitUntil { told == 2 }
        access.clearPinAtEnd()
        assertEquals(3, told)
    }

    @Test
    fun `a card that is too old to be locked is reset instead, and only then`() = runBlocking {
        val old = SoftwareOpenPgpCard(testKey, forgetsPin = false)
        connector.card = old
        unlock()
        assertEquals(0, old.resets)

        finish(access.clearPin())
        assertEquals(1, old.resets)

        connector.card = card
        unlock()
        finish(access.clearPin())
        assertEquals(0, card.resets)
    }

    @Test
    fun `clearing the PIN gives a job that ends when the card is locked`() = runBlocking {
        unlock()

        val locking = access.clearPin()

        assertFalse(access.pinCached.value)
        assertFalse(locking.isCompleted)
        waitUntil { locking.isCompleted }
        assertEquals(listOf(false, true), pinCommands())
        assertTrue(card.closed)
    }

    @Test
    fun `an expired PIN locks the card`() = runBlocking {
        unlock()
        pass(15.minutes)
        finishLocking()
        assertEquals(listOf(false, true), pinCommands())
        val before = opened

        // Only once for each PIN.
        pass(2.hours)
        finishLocking()
        assertEquals(listOf(false, true), pinCommands())
        assertEquals(before + 1, opened, "only finishLocking may have opened the card")

        unlock()
        pass(15.minutes)
        finishLocking()
        assertEquals(listOf(false, true, false, true), pinCommands())
    }

    @Test
    fun `a PIN found expired by a background request locks the card`() = runBlocking {
        unlock()
        // Nothing has looked at the cache since the PIN expired.
        scheduler.advanceTimeBy(15.minutes)

        assertEquals(PinEntryCancelled.err(), use(cachedOnly = true).await())
        finishLocking()

        assertEquals(listOf(false, true), pinCommands())
        assertFalse(access.pinCached.value)
    }

    @Test
    fun `the regular check doesn't touch the card while no PIN has expired`() = runBlocking {
        pass(2.hours)
        assertEquals(0, opened)

        unlock()
        pass(14.minutes)
        assertEquals(1, opened)

        access.clearPin()
        finishLocking()
        val before = opened
        pass(2.hours)
        finishLocking()
        assertEquals(before + 1, opened, "only finishLocking may have opened the card")
    }

    @Test
    fun `a rejected PIN doesn't lock the card`() = runBlocking {
        unlock()
        val other = SoftwareOpenPgpCard(testKey, pin = "654321")
        connector.card = other
        assertEquals(WrongPin(2).err(), use().await())

        pass(2.hours)
        finishLocking()

        assertTrue(other.transmitted.none { it.contentEquals(LOCK) })
    }

    @Test
    fun `clearing the PIN without a card doesn't fail`() = runBlocking {
        unlock()
        connector.card = null

        access.clearPin()
        finishLocking()

        assertFalse(access.pinCached.value)
        connector.card = card
        unlock()
    }

    @Test
    fun `clearing the PIN while a prompt waits leaves the prompt, but doesn't cache its PIN`() = runBlocking {
        val result = use()
        waitUntil { access.prompt.value != null }
        val prompt = access.prompt.value

        access.clearPin()
        scheduler.runCurrent()

        assertEquals(prompt, access.prompt.value)
        assertEquals(0, opened)
        answerPrompt()
        assertEquals("0000ABCD".ok(), result.await())
        assertFalse(access.pinCached.value)
        // The lock waited for the session.
        finishLocking()
        assertEquals(listOf(false, true), pinCommands())
    }

    @Test
    fun `clearing the PIN while the card uses it keeps it from being cached`() = runBlocking {
        val result = async(Dispatchers.Default) {
            access.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, info ->
                access.clearPin()
                info.serial
            }
        }
        answerPrompt()

        assertEquals("0000ABCD".ok(), result.await())
        assertFalse(access.pinCached.value)
        finishLocking()
        assertEquals(PinEntryCancelled.err(), use(cachedOnly = true).await())
    }

    private suspend fun finish(locking: Job) {
        waitUntil { locking.isCompleted }
        locking.join()
    }

    @Test
    fun `at the end, a card that got no PIN isn't touched`() = runBlocking {
        finish(access.clearPinAtEnd())
        assertEquals(0, opened)

        val result = use()
        answerPrompt("000000")
        assertEquals(WrongPin(2).err(), result.await())
        finish(access.clearPinAtEnd())
        assertEquals(1, opened)
    }

    @Test
    fun `at the end, a card that accepted a PIN is locked, once`() = runBlocking {
        unlock()

        val locking = access.clearPinAtEnd()

        assertFalse(access.pinCached.value)
        finish(locking)
        assertEquals(listOf(false, true), pinCommands())

        finish(access.clearPinAtEnd())
        assertEquals(listOf(false, true), pinCommands())

        unlock()
        finish(access.clearPinAtEnd())
        assertEquals(listOf(false, true, false, true), pinCommands())
    }

    @Test
    fun `at the end, a card that was locked since the PIN isn't locked again`() = runBlocking {
        unlock()
        pass(15.minutes)
        finishLocking()
        val before = opened

        finish(access.clearPinAtEnd())

        assertEquals(before, opened)
    }

    @Test
    fun `at the end, a card that couldn't be locked before is locked`() = runBlocking {
        unlock()
        isLostOnLock = true
        finish(access.clearPin())
        connector.card = null
        finish(access.clearPin())
        assertEquals(listOf(false), pinCommands())
        connector.card = card
        isLostOnLock = false

        finish(access.clearPinAtEnd())

        assertEquals(listOf(false, true), pinCommands())
    }

    @Test
    fun `at the end, a card that is just being unlocked is locked after that`() = runBlocking {
        val result = use()
        waitUntil { access.prompt.value != null }
        val locking = access.clearPinAtEnd()
        scheduler.runCurrent()
        assertFalse(locking.isCompleted)

        answerPrompt()

        assertEquals("0000ABCD".ok(), result.await())
        finish(locking)
        assertEquals(listOf(false, true), pinCommands())
    }

    @Test
    fun `clearing the PIN locks also a card that got none`() = runBlocking {
        finish(access.clearPin())
        assertEquals(listOf(true), pinCommands())
    }

    @Test
    fun `a shorter idle time in the settings applies at once`() = runBlocking {
        unlock()
        pass(5.minutes)
        assertTrue(access.pinCached.value)

        settings.value = Settings(pinIdleMinutes = 5)
        scheduler.runCurrent()

        assertFalse(access.pinCached.value)
    }

    @Test
    fun `the idle time in the settings applies from the start`() = runBlocking {
        settings.value = Settings(pinIdleMinutes = 60)
        scheduler.runCurrent()
        unlock()

        pass(59.minutes)
        assertTrue(access.pinCached.value)
        pass(90.seconds)
        assertFalse(access.pinCached.value)
    }

    /** One for the same card and settings on a phone, whose notification shows the PIN when [canShowPin]. */
    private fun onPhone(canShowPin: MutableStateFlow<Boolean>) =
        CardAccess(connector, settings, scope, clock, PhoneRules(canShowPin))

    /** Whether the PIN is remembered by [access] after more than the idle time, and for how long that is. */
    private suspend fun CoroutineScope.outlivesIdleTime(access: CardAccess): Boolean {
        val use = async(Dispatchers.Default) {
            access.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, info -> info.serial }
        }
        waitUntil { access.prompt.value != null }
        assertNotNull(access.prompt.value).submit(Pin("123456".toCharArray()))
        assertEquals("0000ABCD".ok(), use.await())
        pass(15.minutes - 1.seconds)
        assertTrue(access.pinCached.value)
        pass(31.seconds)
        return access.pinCached.value.also { finish(access.clearPin()) }
    }

    @Test
    fun `the PIN is only remembered without a limit on a phone that shows it`() = runBlocking {
        for ([wanted, untilForgotten] in listOf(null to true, true to true, false to false)) {
            settings.value = Settings(pinUntilForgotten = wanted)
            assertEquals(untilForgotten, outlivesIdleTime(onPhone(MutableStateFlow(true))), "$wanted, shown")
            assertFalse(outlivesIdleTime(onPhone(MutableStateFlow(false))), "$wanted, not shown")
            // A computer has nothing to swipe away.
            assertFalse(outlivesIdleTime(access), "$wanted, on a computer")
        }
    }

    @Test
    fun `a PIN that can't be shown any more is wiped when it has been idle for too long`() = runBlocking {
        val canShowPin = MutableStateFlow(true)
        val phone = onPhone(canShowPin)
        suspend fun unlockPhone() {
            val use = async(Dispatchers.Default) {
                phone.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }
            }
            waitUntil { phone.prompt.value != null }
            assertNotNull(phone.prompt.value).submit(Pin("123456".toCharArray()))
            assertEquals(Unit.ok(), use.await())
        }
        unlockPhone()
        pass(5.minutes)
        canShowPin.value = false
        scheduler.runCurrent()
        assertTrue(phone.pinCached.value)
        canShowPin.value = true
        pass(2.hours)
        assertTrue(phone.pinCached.value)

        canShowPin.value = false
        scheduler.runCurrent()

        assertFalse(phone.pinCached.value)
        finish(phone.clearPin())

        canShowPin.value = true
        scheduler.runCurrent()
        unlockPhone()
        settings.value = Settings(pinUntilForgotten = false)
        pass(15.minutes + 30.seconds)
        assertFalse(phone.pinCached.value)
    }

    @Test
    fun `time asleep counts, also when the clock is set back, and an overdue PIN goes as soon as someone looks`() =
        runBlocking {
            var clockOffset = Duration.ZERO
            val moved = object : Clock {
                override fun now(): Instant = clock.now() + clockOffset
            }
            val runningTime = TestTimeSource()
            val phone = CardAccess(connector, settings, scope, moved, timeSource = runningTime)
            val sleeps = listOf(
                { clockOffset += 15.minutes },
                { runningTime += 15.minutes; clockOffset -= 2.hours },
            )
            for (sleep in sleeps) {
                val use = async(Dispatchers.Default) {
                    phone.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }
                }
                waitUntil { phone.prompt.value != null }
                assertNotNull(phone.prompt.value).submit(Pin("123456".toCharArray()))
                assertEquals(Unit.ok(), use.await())
                phone.forgetIfDue()
                assertTrue(phone.pinCached.value)

                sleep()
                phone.forgetIfDue()

                assertFalse(phone.pinCached.value)
                finish(phone.clearPin())
            }
        }

    @Test
    fun `busySince is null again after an error`() = runBlocking {
        unlock()
        var during: Instant? = null
        val result = access.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { openPgpCard, _ ->
            during = access.busySince.value
            card.removed = true
            openPgpCard.info()
        }

        assertEquals(CardUnavailable(CardUnavailableReason.REMOVED).err().ok(), result)
        assertEquals(clock.now(), during)
        assertNull(access.busySince.value)

        assertEquals(CardUnavailable(CardUnavailableReason.REMOVED).err(), use().await())
        assertNull(access.busySince.value)
    }

    @Test
    fun `nothing is left to stop when a use is cancelled between the key and its opening`() = runBlocking {
        lateinit var use: Job
        var stops = 0
        val slot = object : CardConnector {
            override val tap = object : CardTap {
                // The key is found, and at that moment the user goes to something else.
                override suspend fun await() = use.cancel()
            }

            override fun open() = error("It isn't wanted any more")
        }
        val access = CardAccess(slot, settings, scope, clock)
        use = launch(Dispatchers.Default + access.begin { stops++ }, CoroutineStart.LAZY) {
            val _ = access.session.withBroughtCard { _, _ -> }
        }
        use.join()
        assertTrue(use.isCancelled)
        assertNull(access.use.value)
        assertFalse(access.stopUse())
        assertEquals(0, stops)

        // The same with a PIN.
        use = launch(Dispatchers.Default + access.begin { stops++ }, CoroutineStart.LAZY) {
            val _ = access.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }
        }
        use.start()
        waitUntil { access.prompt.value != null }
        assertNotNull(access.prompt.value).submit(Pin("123456".toCharArray()))
        use.join()
        assertNull(access.use.value)
    }

    @Test
    fun `isPresent asks for nothing`() = runBlocking {
        assertEquals(Unit.ok(), access.isPresent())
        assertTrue(card.transmitted.none { it[1] == 0x20.toByte() })
        connector.card = null
        assertEquals(CardUnavailable(CardUnavailableReason.NO_CARD).err(), access.isPresent())
        assertNull(access.prompt.value)
    }

    private companion object {
        val testKey = TestKeys.rsa(bits = 1024)
        val LOCK: ByteArray = "0020ff82".hexToByteArray()
        val ASK: ByteArray = "00200082".hexToByteArray()
    }
}
