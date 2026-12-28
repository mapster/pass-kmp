package no.rosbach.pass.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.KeepAliveNotice.COPY
import no.rosbach.pass.app.KeepAliveNotice.DRAFT
import no.rosbach.pass.app.KeepAliveNotice.PIN
import no.rosbach.pass.app.KeepAliveNotice.PIN_AND_DRAFT
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.edit.Draft
import no.rosbach.pass.app.edit.EditorPhase
import no.rosbach.pass.app.edit.EditorState
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** In virtual time, as `CardAccessTest`. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeepAliveTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_800_000_000) + scheduler.currentTime.milliseconds
    }
    private val settings = MutableStateFlow(Settings())
    private val system = FakeClipboard()
    private val clipboard = SecretClipboard(system, settings, scope, clock)
    private val editor = MutableStateFlow<EditorState?>(null)
    private val otherEditor = MutableStateFlow<EditorState?>(null)

    /** Whether Android lets the service start. */
    private var isStartAllowed = true
    private var startFailure: Exception? = null
    private var starts = 0
    private val failures = mutableListOf<Exception>()
    private val control: KeepAliveControl = KeepAliveControl(
        needs = flow { emitAll(needs()) },
        scope = scope,
        start = {
            starts++
            startFailure?.let { throw it }
            isStartAllowed
        },
        forgetPin = { forgetPin() },
        clearClipboard = clipboard::clearNow,
        onFailure = failures::add,
    )
    private val card = CardAccess(
        SimCardConnector(SoftwareOpenPgpCard(testKey)), settings, scope, clock, PhoneRules(control.canShowPin),
    )

    private fun needs(): Flow<KeepAlive> = keepAlive(card, clipboard, listOf(editor, otherEditor))
    private fun forgetPin() {
        card.clearPin()
    }

    /** As Android's, which only comes when the main thread is free. */
    private inner class Service(private val canShow: Boolean = true) : KeepAliveRunner {
        val shown = mutableListOf<KeepAliveNotice>()
        var failure: Exception? = null
        var hasEnded = false

        override fun show(notice: KeepAliveNotice): Boolean {
            check(!hasEnded)
            failure?.let { throw it }
            shown += notice
            return canShow
        }

        override fun end() {
            hasEnded = true
        }
    }

    @AfterTest
    fun stop() = scope.cancel()

    private fun pass(time: Duration) {
        scheduler.advanceTimeBy(time)
        scheduler.runCurrent()
    }

    private fun settle() = scheduler.runCurrent()

    /**
     * Uses the card with the PIN, which is remembered then. The card may still be in use, to be locked in [scope] after
     * a PIN has expired, so that goes on meanwhile. Not with [atOnce], before [scope] has done anything more.
     */
    private fun unlock(atOnce: Boolean = false) = runBlocking {
        val using = async(Dispatchers.Default) {
            card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }
        }
        withTimeout(10.seconds) {
            while (!using.isCompleted) {
                card.prompt.value?.submit(Pin("123456".toCharArray()))
                if (!atOnce) settle()
                delay(1)
            }
        }
        using.await().throwIfError()
        settle()
    }

    private fun copy() {
        val _ = clipboard.copy("secret".toCharArray(), secret = true).throwIfError()
        settle()
    }

    private fun edit(isDirty: Boolean?, editor: MutableStateFlow<EditorState?> = this.editor) {
        editor.value = isDirty?.let(::draft)
        settle()
    }

    private fun draft(isDirty: Boolean) = EditorState(
        draftNumber = 1, editing = null, draft = Draft("", "", "", ""), isDirty = isDirty, isPasswordExact = true,
        losesBytes = false, passwordNumber = 1, isPasswordShown = false, areOtherLinesShown = true, failedSaves = 0,
        hasPassword = false, nameProblem = null, nameWarning = null, passwordProblem = null, canSave = false,
        phase = EditorPhase.Editing,
    )

    /** With the app in front, and notifications allowed. */
    private fun open() {
        control.onHidden(null)
        control.onFront(true)
        settle()
    }

    /** What Android does after it was asked for the service. */
    private fun startService(service: Service = Service()): Service {
        control.onStarted(service)
        settle()
        return service
    }

    private fun assertRemembered(expected: Boolean, message: String? = null) {
        settle()
        assertEquals(expected, card.pinCached.value, message)
    }

    @Test
    fun `it is needed for the PIN, a copy and a draft with changes, and says the first of them`() {
        val now = clock.now()
        fun notice(pin: Boolean, until: Instant?, unsaved: Boolean): KeepAliveNotice? {
            val needs = KeepAlive(pin, until, unsaved)
            assertEquals(needs.notice != null, needs.isNeeded)
            return needs.notice
        }
        assertNull(notice(false, null, false))
        for (until in listOf(null, now)) {
            assertEquals(PIN, notice(true, until, unsaved = false))
            assertEquals(PIN_AND_DRAFT, notice(true, until, unsaved = true))
        }
        for (unsaved in listOf(false, true)) assertEquals(COPY, notice(false, now, unsaved))
        assertEquals(DRAFT, notice(false, null, true))
        assertEquals("YubiKey PIN remembered" to "Swipe away to forget it.", PIN.title to PIN.text)
        // One more line, and nothing of what it is.
        assertEquals(PIN.title, PIN_AND_DRAFT.title)
        assertEquals("${PIN.text}\nA password isn't saved yet. Tap to open it.", PIN_AND_DRAFT.text)
        assertEquals("Copied" to "Cleared from the clipboard soon.", COPY.title to COPY.text)
        assertEquals("Unsaved password" to "Open pass to save it.", DRAFT.title to DRAFT.text)
    }

    @Test
    fun `it follows a copy, a draft and the PIN`() {
        var last: KeepAlive? = null
        val _ = scope.launch { needs().collect { last = it } }
        settle()
        val nothing = KeepAlive(pin = false, clipboardUntil = null, unsaved = false)
        assertEquals(nothing, last)

        copy()
        assertEquals(nothing.copy(clipboardUntil = clock.now() + 45.seconds), last)
        pass(45.seconds)
        assertEquals(nothing, last)

        // One without changes is nothing to lose.
        edit(isDirty = false)
        assertEquals(nothing, last)
        edit(isDirty = true)
        assertEquals(nothing.copy(unsaved = true), last)
        edit(isDirty = null)
        assertEquals(nothing, last)
        edit(isDirty = true, otherEditor)
        assertEquals(nothing.copy(unsaved = true), last)
        edit(isDirty = null, otherEditor)

        unlock()
        assertEquals(nothing.copy(pin = true), last)
        forgetPin()
        settle()
        assertEquals(nothing, last)
    }

    @Test
    fun `without an editor, it still tells about the others`() {
        var last: KeepAlive? = null
        val _ = scope.launch { keepAlive(card, clipboard, emptyList()).collect { last = it } }
        copy()
        assertEquals(KeepAlive(false, clock.now() + 45.seconds, false), last)
    }

    @Test
    fun `the service starts once, only while the app is in front, and ends when nothing needs it`() {
        control.onHidden(null)
        copy()
        assertEquals(0, starts)
        control.onFront(true)
        settle()
        assertEquals(1, starts)
        edit(isDirty = true)
        assertEquals(1, starts, "it is starting")

        val service = startService()
        assertEquals(listOf(COPY), service.shown)
        control.onFront(false)
        pass(45.seconds)
        assertEquals(listOf(COPY, DRAFT), service.shown)
        assertFalse(service.hasEnded)
        edit(isDirty = null)
        assertTrue(service.hasEnded)
        control.onEnded(service)

        edit(isDirty = true)
        assertEquals(1, starts, "Android wouldn't let it")
        control.onFront(true)
        assertEquals(2, starts)
    }

    @Test
    fun `a service that isn't needed any more when it comes shows something, as it must, and ends`() {
        open()
        copy()
        clipboard.clearNow()
        settle()

        val service = startService()

        assertEquals(listOf(COPY), service.shown)
        assertTrue(service.hasEnded)
        // The end of the first may come when the next one is on its way.
        copy()
        assertEquals(2, starts)
        control.onEnded(service)
        assertEquals(listOf(COPY), startService().shown)
        assertEquals(2, starts)
    }

    @Test
    fun `the PIN is remembered without a limit while the notification shows it`() {
        open()
        unlock()
        val service = startService()
        assertEquals(listOf(PIN), service.shown)
        control.onFront(false)

        pass(48.hours)

        assertRemembered(true)
        assertFalse(service.hasEnded)
    }

    @Test
    fun `with the PIN, it also says that a password isn't saved, and swiping it away only forgets the PIN`() {
        open()
        unlock()
        val service = startService()
        edit(isDirty = true, otherEditor)
        assertEquals(listOf(PIN, PIN_AND_DRAFT), service.shown)
        assertTrue(control.canShowPin.value)
        control.onFront(false)
        pass(48.hours)
        assertRemembered(true)

        control.onSwiped(PIN_AND_DRAFT)
        assertRemembered(false)
        assertEquals(true, otherEditor.value?.isDirty)
        assertEquals(listOf(PIN, PIN_AND_DRAFT, DRAFT), service.shown)
        assertFalse(service.hasEnded)
    }

    @Test
    fun `once it is saved, it only says that the PIN is remembered`() {
        open()
        edit(isDirty = true, otherEditor)
        val service = startService()
        unlock()
        edit(isDirty = null, otherEditor)
        assertEquals(listOf(DRAFT, PIN_AND_DRAFT, PIN), service.shown)
    }

    @Test
    fun `when Android refuses the service, the PIN is forgotten after the idle time`() {
        isStartAllowed = false
        open()
        assertTrue(control.canShowPin.value)
        unlock()
        assertFalse(control.canShowPin.value)

        pass(15.minutes - 1.seconds)
        assertRemembered(true)
        pass(31.seconds)
        assertRemembered(false)
    }

    @Test
    fun `after a refusal, it is tried again when the app comes to the front`() {
        isStartAllowed = false
        open()
        unlock()
        control.onFront(false)
        isStartAllowed = true
        pass(10.minutes)
        assertEquals(1, starts)

        control.onFront(true)
        startService()

        assertEquals(2, starts)
        assertTrue(control.canShowPin.value)
        pass(2.hours)
        assertRemembered(true)
    }

    @Test
    fun `a PIN that is accepted with no screen in front is forgotten after the idle time`() {
        control.onHidden(null)
        unlock()
        assertEquals(0, starts)
        pass(15.minutes + 30.seconds)
        assertRemembered(false)
    }

    @Test
    fun `a service that never comes, or can't show its notification, counts as none`() {
        open()
        unlock()
        pass(15.minutes + 30.seconds)
        assertRemembered(false)

        unlock()
        val service = startService(Service(canShow = false))
        assertTrue(service.hasEnded)
        assertFalse(control.canShowPin.value)
        pass(15.minutes + 30.seconds)
        assertRemembered(false)
    }

    @Test
    fun `when Android ends the service, an idle PIN goes at once, and another after the idle time`() {
        open()
        unlock()
        val service = startService()
        control.onFront(false)
        pass(3.hours)
        control.onEnded(service)
        assertRemembered(false)

        control.onFront(true)
        unlock()
        val next = startService()
        pass(5.minutes)
        control.onEnded(next)
        assertRemembered(true)
        pass(10.minutes + 30.seconds)
        assertRemembered(false)
    }

    @Test
    fun `when notifications are blocked, an idle PIN is forgotten, and when allowed, it is shown again`() {
        open()
        unlock()
        val service = startService()
        pass(10.minutes)
        control.onHidden(HiddenBy.NOTIFICATIONS)
        assertRemembered(true)
        assertFalse(control.canShowPin.value)

        control.onHidden(null)
        settle()
        // Android took it away.
        assertEquals(listOf(PIN, PIN), service.shown)
        pass(1.hours)
        assertRemembered(true)

        control.onHidden(HiddenBy.NOTIFICATIONS)
        assertRemembered(false)
        assertTrue(service.hasEnded)
    }

    @Test
    fun `swiping the PIN away forgets it, and shows what is left`() {
        open()
        edit(isDirty = true)
        unlock()
        copy()
        val service = startService()

        control.onSwiped(PIN_AND_DRAFT)
        assertRemembered(false)
        assertEquals("secret", system.text)
        assertEquals(listOf(PIN_AND_DRAFT, COPY), service.shown)

        control.onSwiped(COPY)
        settle()
        assertNull(system.text)
        assertEquals(listOf(PIN_AND_DRAFT, COPY, DRAFT), service.shown)

        control.onSwiped(DRAFT)
        settle()
        assertTrue(editor.value?.isDirty == true)
        assertFalse(service.hasEnded)
        assertEquals(listOf(PIN_AND_DRAFT, COPY, DRAFT), service.shown, "it was swiped away")
    }

    @Test
    fun `a swipe that comes late forgets the PIN, but never a draft or what is copied since`() {
        open()
        unlock()
        edit(isDirty = true)
        copy()
        val service = startService()
        control.onSwiped(DRAFT)
        assertRemembered(true)
        assertEquals("secret", system.text)
        assertEquals(listOf(PIN_AND_DRAFT), service.shown)

        forgetPin()
        settle()
        control.onSwiped(PIN)
        settle()
        assertEquals("secret", system.text)
        assertTrue(editor.value?.isDirty == true)
        // Whatever was swiped away, what is kept is shown.
        assertEquals(COPY, service.shown.last())
    }

    @Test
    fun `a PIN that is entered right after the swipe is shown again`() {
        open()
        unlock()
        val service = startService()

        control.onSwiped(PIN)
        // Before the notification could follow.
        unlock(atOnce = true)

        assertRemembered(true)
        assertEquals(listOf(PIN, PIN), service.shown)
        assertTrue(control.canShowPin.value)
    }

    @Test
    fun `when the start fails in an unexpected way, the PIN counts as hidden, and what comes next is followed`() {
        startFailure = SecurityException("not expected")
        open()
        unlock()
        assertFalse(control.canShowPin.value)
        assertTrue(failures.isNotEmpty() && failures.all { it === startFailure })
        pass(15.minutes + 30.seconds)
        assertRemembered(false)

        startFailure = null
        val before = starts
        copy()
        assertEquals(before + 1, starts)
        val service = startService()
        assertEquals(listOf(COPY), service.shown)
        unlock()
        assertTrue(control.canShowPin.value)
    }

    @Test
    fun `when showing the PIN fails in an unexpected way, it counts as hidden, and what comes next is followed`() {
        open()
        copy()
        val service = startService()
        service.failure = SecurityException("not expected")

        unlock()
        assertFalse(control.canShowPin.value)
        assertEquals(listOf<Exception?>(service.failure), failures)
        assertTrue(service.hasEnded, "it doesn't say what is true")

        // The app comes to the front.
        control.onFront(true)
        assertEquals(listOf(PIN), startService().shown)
        assertTrue(control.canShowPin.value)
    }

    @Test
    fun `being cancelled is no failure, and leaves the PIN hidden`() {
        startFailure = CancellationException()
        open()
        unlock()
        assertEquals(emptyList(), failures)
        assertFalse(control.canShowPin.value)
        control.onHidden(null)
        assertFalse(control.canShowPin.value, "nobody follows what is needed any more")
        pass(15.minutes + 30.seconds)
        assertRemembered(false)
        assertFalse(control.canShowPin.value)
    }

    @Test
    fun `blocked notifications and restricted battery use hide the PIN`() {
        assertNull(hiddenBy(canNotify = true, isRestricted = false))
        assertEquals(HiddenBy.BATTERY, hiddenBy(canNotify = true, isRestricted = true))
        assertEquals(HiddenBy.NOTIFICATIONS, hiddenBy(canNotify = false, isRestricted = false))
        assertEquals(HiddenBy.NOTIFICATIONS, hiddenBy(canNotify = false, isRestricted = true))

        open()
        unlock()
        val _ = startService()
        control.onHidden(HiddenBy.BATTERY)
        assertEquals(HiddenBy.BATTERY, control.hiddenBy.value)
        assertRemembered(true)
        pass(15.minutes + 30.seconds)
        assertRemembered(false)
    }

    @Test
    fun `the user is only asked about notifications for a PIN that they want remembered until they forget it`() {
        var isHidden: Boolean? = null
        val _ = scope.launch { isPinHidden(card, settings).collect { isHidden = it } }
        control.onHidden(HiddenBy.NOTIFICATIONS)
        settle()
        assertEquals(false, isHidden)
        unlock()
        assertEquals(true, isHidden)
        settings.value = Settings(pinUntilForgotten = false)
        settle()
        assertEquals(false, isHidden, "they chose a time")
        settings.value = Settings(pinUntilForgotten = true)
        settle()
        assertEquals(true, isHidden)
        control.onHidden(null)
        control.onFront(true)
        val _ = startService()
        assertEquals(false, isHidden)
    }

    private companion object {
        val testKey = TestKeys.rsa(bits = 1024)
    }
}
