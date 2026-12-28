package no.rosbach.pass.app.fill

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.GeneratorSettings
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.keepAlive
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.ClonedStore
import no.rosbach.pass.app.store.ClonedStore.Companion.expiringKey
import no.rosbach.pass.app.store.ClonedStore.Companion.revokedKey
import no.rosbach.pass.app.store.ClonedStore.Companion.testKey
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.savedMessage
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.RecipientRevoked
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.site.PublicSuffixes
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.pin.Pin
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

/** On a phone: the user brings the card when it is asked for. */
@Timeout(60)
class NewLoginTest {
    @TempDir
    lateinit var directory: Path

    private val phone = ManualTap()
    private val clone by lazy { ClonedStore(directory, phone) }
    private val copied = FakeClipboard()
    private lateinit var clipboard: SecretClipboard
    private lateinit var filling: Filling
    private lateinit var model: NewLogin

    /** With the PIN remembered, and the card taken away again. */
    private suspend fun start(recipients: List<TestKey> = listOf(testKey)) {
        clone.start(SHOP to "pw\nlogin: alice\nrecovery: 1234\n", BANK to "b", recipients = recipients)
        clone.settings.update { it.copy(activeProfile = "personal") }.throwIfError()
        clone.answersPrompts = false
        phone.remove()
        clipboard = SecretClipboard(copied, clone.settings.current, clone.scope, clone.clock)
        val usage = UsageFile(clone.paths, clone.clock)
        filling = Filling(
            clone.store, clone.sync, EntryCopier(clone.store, clone.card, clipboard, usage, clone.scope), clone.card,
            usage, clone.settings, clone.associations, JustFilled(clone.clock, clone.scope),
            CompletableDeferred(PublicSuffixes.parse(sequenceOf("com", "example"))), clone.scope,
        )
    }

    @AfterTest
    fun stop() {
        if (::model.isInitialized) model.close()
        clone.close()
    }

    @IgnorableReturnValue
    private suspend fun begin(
        target: FillTarget = NEW_SITE,
        isChange: Boolean = false,
        typed: String? = null,
        username: String? = null,
    ): NewLogin {
        if (::model.isInitialized) model.close()
        val login = typed?.let { TypedLogin(target, username, it.toCharArray()) }
        return NewLogin.begin(filling, target, "Shop", isChange, login).also { model = it }
    }

    private val state get() = model.state.value
    private val open get() = assertIs<NewLoginState.Open>(state)
    private val draft get() = assertNotNull(model.editor.state.value)
    private fun password() = model.editor.password().concatToString()

    private suspend fun saved(): Filled {
        clone.until { state is NewLoginState.Saved }
        return assertIs<NewLoginState.Saved>(state).filled
    }

    private suspend fun problem(): SaveProblem {
        clone.until { (state as? NewLoginState.Open)?.problem != null }
        return assertNotNull(open.problem)
    }

    private suspend fun untilTap() = clone.until { model.phase.value is QuickPhase.Tap }

    private suspend fun tap() {
        untilTap()
        phone.hold(checkNotNull(clone.reader.card))
        clone.until { state is NewLoginState.Saved || (state as? NewLoginState.Open)?.problem != null }
        phone.remove()
    }

    @Test
    fun `a new login has a name, a password like the last one, and nothing that needs the key`() = runBlocking {
        start()
        clone.settings.update { it.copy(generator = GeneratorSettings(length = 31, symbols = null)) }.throwIfError()
        clone.forgetPin()
        val opens = phone.opens
        begin()
        assertEquals("personal/new.example", draft.draft.name)
        assertEquals("https://new.example", draft.draft.url)
        assertEquals("", draft.draft.login)
        assertEquals(31, password().length)
        assertTrue(password().all { it.isLetterOrDigit() })
        assertFalse(draft.isPasswordShown)
        assertEquals(NewLoginState.Open(updates = null, problem = null, isBusy = false), state)
        assertEquals(emptyList(), model.existing)
        val typed = password()

        model.editor.change { it.copy(login = "carol") }
        model.save()
        val filled = saved()
        assertEquals("carol" to typed, filled.username to filled.password?.concatToString())
        assertTrue(filled.isNew && filled.isRemembered)
        assertNull(filled.oldPassword)
        assertEquals("Saved as personal/new.example.", filled.savedMessage())
        // It was encrypted and committed, and is pushed with the next tap.
        assertEquals(opens, phone.opens)
        assertEquals(1, clone.unpushed)
        assertNull(clone.card.prompt.value)
        assertNull(clone.card.wanted.value)
        clone.until { clone.associations.of(NEW_SITE) == listOf(clone.name("personal/new.example")) }

        model.close()
        assertTrue(assertNotNull(filled.password).all { it == '\u0000' })
        clone.rememberPinWithCard()
        assertEquals("$typed\nlogin: carol\nurl: https://new.example\n", clone.content("personal/new.example"))
    }

    @Test
    fun `an entry that is there keeps its place, and isn't touched`() = runBlocking {
        start()
        val before = clone.paths.store.resolve("$SHOP.gpg").toFile().readBytes()
        begin(SITE, typed = "typed", username = "bob")
        assertEquals("$SHOP/bob", draft.draft.name)
        assertEquals("bob", draft.draft.login)
        assertEquals(listOf(clone.name(SHOP)), model.existing)
        // Its name doesn't say whose it is, so it may be this very one.
        assertEquals(clone.name(SHOP), open.updates)
        model.choose(null)
        assertNull(open.updates)
        model.save()
        val _ = saved()
        assertContains(clone.listed, "$SHOP/bob")
        assertTrue(before.contentEquals(clone.paths.store.resolve("$SHOP.gpg").toFile().readBytes()))

        // That one is certainly for another user.
        begin(SITE, typed = "typed", username = "bob")
        assertEquals(clone.name("$SHOP/bob"), open.updates)
        begin(SITE)
        assertNull(open.updates)
    }

    @Test
    fun `an entry whose name has another user is no update, but can be chosen`() = runBlocking {
        start()
        begin(typed = "typed", username = "bob")
        model.editor.change { it.copy(name = "personal/new.example/bob") }
        model.save()
        val bobs = saved().entry
        clone.until { clone.associations.of(NEW_SITE) == listOf(bobs) }

        begin(typed = "typed", username = "carol")
        assertNull(open.updates)
        assertEquals("personal/new.example", draft.draft.name)
        assertEquals(listOf(bobs), model.existing)
        model.choose(bobs)
        assertEquals(bobs, open.updates)
        begin(typed = "typed", username = "bob")
        assertEquals(bobs, open.updates)
    }

    @Test
    fun `an update needs the PIN and one tap, and keeps the other lines`() = runBlocking {
        start()
        clone.forgetPin()
        begin(SITE, isChange = true)
        val new = password()
        assertEquals(clone.name(SHOP), open.updates)
        model.update(clone.name(SHOP))
        assertTrue(open.isBusy)
        clone.until { model.phase.value is QuickPhase.Pin }
        assertNull(clone.card.wanted.value)
        assertIs<QuickPhase.Pin>(model.phase.value).prompt.submit(Pin("123456".toCharArray()))
        val before = phone.opens
        tap()
        val filled = saved()
        assertEquals("alice" to new, filled.username to filled.password?.concatToString())
        assertEquals("pw", filled.oldPassword?.concatToString())
        assertEquals("The password of $SHOP is updated.", filled.savedMessage())
        assertTrue(phone.opens > before)
        // The key was still there.
        clone.until { clone.unpushed == 0 }
        val old = assertNotNull(filled.oldPassword)
        model.close()
        assertTrue(old.all { it == '\u0000' })
        phone.hold(checkNotNull(clone.reader.card))
        assertEquals("$new\nlogin: alice\nrecovery: 1234\n", clone.content(SHOP))
    }

    @Test
    fun `while the change is sent, it is saved already, and that can go on alone`() = runBlocking {
        start()
        val held = CountDownLatch(1)
        clone.server.beforeCommand = { held.await() }
        try {
            begin(SITE, isChange = true)
            model.update(clone.name(SHOP))
            untilTap()
            phone.hold(checkNotNull(clone.reader.card))
            clone.until { state is NewLoginState.Sending }
            assertTrue(model.isCardNeeded.value)
            assertTrue(model.stopSending())
            val _ = saved()
            assertFalse(model.isCardNeeded.value)
            assertEquals(1, clone.unpushed)
            model.close()
        } finally {
            held.countDown()
        }
        clone.until { clone.unpushed == 0 }
    }

    @Test
    fun `an entry that has changed since keeps the new version, and what was typed`() = runBlocking {
        start()
        begin(SITE, typed = "typed", username = "alice")
        // The commit of the other change gets there after the entry was opened.
        val held = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        val holding = clone.scope.launch {
            checkNotNull(clone.store.repository).exclusive {
                reached.complete(Unit)
                held.await()
            }
        }
        reached.await()
        model.update(clone.name(SHOP))
        untilTap()
        phone.hold(checkNotNull(clone.reader.card))
        clone.until { clone.card.wanted.value == null && clone.card.busySince.value == null && !phoneIsAsked() }
        val file = clone.paths.store.resolve("$SHOP.gpg").toFile()
        val before = file.readBytes()
        file.writeBytes(clone.paths.store.resolve("$BANK.gpg").toFile().readBytes())
        held.countDown()
        holding.join()
        val problem = problem()
        assertIs<EntryChanged>(assertIs<SaveProblem.NotSaved>(problem).error)
        assertEquals("typed", password())
        assertFalse(open.isBusy)

        // Again, with what is there now.
        file.writeBytes(before)
        clone.commit(SHOP to "theirs\nlogin: alice\nanother: line\n")
        clone.syncNow()
        phone.remove()
        model.update(clone.name(SHOP))
        tap()
        assertEquals("theirs", saved().oldPassword?.concatToString())
        phone.hold(checkNotNull(clone.reader.card))
        assertEquals("typed\nlogin: alice\nanother: line\n", clone.content(SHOP))
    }

    private fun phoneIsAsked() = model.phase.value is QuickPhase.Tap || model.phase.value is QuickPhase.Pin

    @Test
    fun `a failed save keeps the draft, and says why`() = runBlocking {
        start()
        begin(typed = "typed", username = "bob")
        model.editor.change { it.copy(name = BANK) }
        model.save()
        assertIs<EntryAlreadyExists>(assertIs<SaveProblem.NotSaved>(problem()).error)
        assertEquals("typed", password())
        assertEquals("bob", draft.draft.login)
        // Nothing is given to anyone.
        assertFalse(state is NewLoginState.Saved)
        assertEquals(emptyList(), clone.associations.of(NEW_SITE))
        assertTrue(model.back())
        assertNull(open.problem)
        assertFalse(model.back())

        model.editor.change { it.copy(name = "work/free") }
        model.save()
        assertEquals("work/free", saved().entry.path)
        clone.until { clone.associations.of(NEW_SITE) == listOf(clone.name("work/free")) }
    }

    @Test
    fun `an entry to update that is gone by then keeps the draft`() = runBlocking {
        start()
        begin(typed = "typed")
        model.update(clone.name("personal/gone"))
        clone.until { model.phase.value is QuickPhase.Tap || open.problem != null }
        if (open.problem == null) tap()
        assertIs<EntryNotFound>(assertIs<SaveProblem.NotOpened>(problem()).error)
        assertEquals("typed", password())
        model.dismiss()
        assertNull(open.problem)
    }

    @Test
    fun `a change that is recorded but not in the files yet is saved`() = runBlocking {
        start()
        begin()
        clone.block()
        model.save()
        val _ = saved()
        assertNotNull(clone.sync.changeNote.value)
        clone.unblock()
        phone.hold(checkNotNull(clone.reader.card))
        clone.syncNow()
        assertNull(clone.sync.changeNote.value)
        assertContains(clone.pushed(), "personal/new.example")
    }

    @Test
    fun `an expired key asks, for a new entry and for an update`() = runBlocking {
        start(recipients = listOf(testKey, expiringKey))
        clone.clock.time += 2.days
        begin(typed = "typed")
        model.save()
        val question = assertIs<SaveProblem.Expired>(problem())
        assertEquals(1, question.keys.size)
        assertFalse(open.isBusy)
        model.dismiss()
        assertNull(open.problem)
        assertFalse(clone.listed.contains("personal/new.example"))

        begin(SITE, isChange = true)
        model.update(clone.name(SHOP))
        tapAfterPin()
        assertIs<SaveProblem.Expired>(problem())
        // What is saved is what is there when the user says yes.
        model.generateAgain()
        val newest = password()
        model.confirmExpired()
        val filled = saved()
        assertEquals(newest, filled.password?.concatToString())
        phone.hold(checkNotNull(clone.reader.card))
        assertEquals("$newest\nlogin: alice\nrecovery: 1234\n", clone.content(SHOP))
        phone.remove()

        // That holds until the app ends.
        begin(typed = "typed")
        model.save()
        val _ = saved()
    }

    /** The clock was put forward, so the PIN is forgotten. */
    private suspend fun tapAfterPin() {
        clone.until { phoneIsAsked() }
        (model.phase.value as? QuickPhase.Pin)?.prompt?.submit(Pin("123456".toCharArray()))
        tap()
    }

    @Test
    fun `a revoked key refuses, and says what to do`() = runBlocking {
        start(recipients = listOf(testKey, revokedKey))
        begin(typed = "typed")
        model.save()
        val error = assertIs<SaveProblem.NotSaved>(problem()).error
        assertIs<RecipientRevoked>(error)
        assertContains(error.message(), "Commit a new public key")
        model.confirmExpired()
        assertEquals("typed", password())
        assertFalse(clone.listed.contains("personal/new.example"))
    }

    @Test
    fun `an app that can't be told from others isn't remembered, and a claimed site only by saving`() = runBlocking {
        start()
        val unknown = FillTarget.App(AppId("com.example.android", AppId.UNKNOWN))
        begin(unknown, typed = "typed")
        assertFalse(model.isRemembered)
        val claimed = FillTarget.Claimed(APP, "new.example", isSecure = true)
        begin(claimed, typed = "typed")
        assertTrue(model.isRemembered)
        assertEquals(emptyList(), clone.associations.of(claimed))
        model.save()
        assertEquals("personal/new.example", saved().entry.path)
        clone.until { clone.associations.of(claimed).isNotEmpty() }
        assertEquals(emptyList(), clone.associations.of(claimed.copy(id = APP.copy(certificate = "c".repeat(64)))))
    }

    @Test
    fun `leaving it stops what it asks for, hides the password, and keeps the draft and the app`() = runBlocking {
        start()
        val logins = NewLogins(clone.scope)
        begin(SITE, isChange = true)
        logins.add(model)
        assertEquals(model, logins.latest)
        val password = password()
        assertFalse(model.mayBeInUse)
        model.showPassword(true)
        assertTrue(model.mayBeInUse)
        model.update(clone.name(SHOP))
        untilTap()
        model.leave()
        clone.until { clone.card.wanted.value == null }
        assertEquals(NewLoginState.Open(clone.name(SHOP), problem = null, isBusy = false), state)
        assertFalse(draft.isPasswordShown)
        assertEquals(password, password())
        val needs = mutableListOf<Boolean>()
        val watching = clone.scope.launch {
            keepAlive(clone.card, clipboard, logins.all.value.map { it.editor.state })
                .collect { needs += it.unsaved }
        }
        clone.until { needs.lastOrNull() == true }
        model.close()
        clone.until { needs.last() == false }
        clone.until { logins.all.value.isEmpty() }
        assertNull(logins.latest)
        watching.cancelAndJoin()
        assertEquals(NewLoginState.Discarded, state)
        assertEquals("", password())
    }

    @Test
    fun `cancelling the PIN or the tap goes back to the draft`() = runBlocking {
        start()
        begin(SITE, isChange = true)
        model.update(clone.name(SHOP))
        untilTap()
        model.stopAsked()
        clone.until { !open.isBusy }
        clone.forgetPin()
        model.update(clone.name(SHOP))
        clone.until { model.phase.value is QuickPhase.Pin }
        assertTrue(model.back())
        clone.until { !open.isBusy }
        assertNull(open.problem)
        assertFalse(model.back())
        phone.hold(checkNotNull(clone.reader.card))
        clone.rememberPinWithCard()
        assertEquals("pw\nlogin: alice\nrecovery: 1234\n", clone.content(SHOP))
    }

    @Test
    fun `another password can be made, and copied as a secret`() = runBlocking {
        start()
        begin()
        val first = password()
        model.generateAgain()
        assertNotEquals(first, password())
        assertFalse(draft.isPasswordShown)
        assertFalse(model.mayBeInUse)
        val name = draft.draft.name
        model.editor.change { it.copy(name = "$name/me") }
        assertTrue(model.mayBeInUse)
        model.editor.change { it.copy(name = name) }
        assertFalse(model.mayBeInUse)
        // So is one that is typed over it, until another one is made.
        model.editor.typePassword("by hand".toCharArray(), draft.passwordNumber)
        assertTrue(model.mayBeInUse)
        model.generateAgain()
        assertFalse(model.mayBeInUse)
        model.copyPassword()
        assertTrue(model.mayBeInUse)
        assertNull(model.copyError.value)
        assertNotNull(clipboard.clearsAt.value)
        // It is known to the user already.
        begin(typed = "typed")
        assertTrue(model.mayBeInUse)
    }

    /** With the card there, for looking at the store. */
    private suspend fun ClonedStore.rememberPinWithCard() {
        phone.hold(checkNotNull(reader.card))
        answersPrompts = true
        rememberPin()
        answersPrompts = false
    }

    private companion object {
        const val SHOP = "personal/example.com"
        const val BANK = "work/bank"
        val BROWSER = AppId("com.android.chrome", "a".repeat(64))
        val APP = AppId("com.example.android", "b".repeat(64))
        val SITE = FillTarget.Website("example.com", isSecure = true, BROWSER)
        val NEW_SITE = SITE.copy(host = "new.example")
    }
}
