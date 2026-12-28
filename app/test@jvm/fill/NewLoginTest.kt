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
import no.rosbach.pass.app.text.text
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.core.OpenedEntry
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
        // Its name doesn't say whose it is. So it can be chosen, but nobody has done that.
        assertEquals(listOf(clone.name(SHOP)), model.existing)
        assertNull(open.updates)
        model.save()
        val _ = saved()
        assertContains(clone.listed, "$SHOP/bob")
        assertTrue(before.contentEquals(clone.paths.store.resolve("$SHOP.gpg").toFile().readBytes()))

        // That one is for this very user.
        for (username in listOf("bob", "Bob ")) {
            begin(SITE, typed = "typed", username = username)
            assertEquals(clone.name("$SHOP/bob"), open.updates)
        }
        begin(SITE, typed = "typed")
        assertNull(open.updates)
        assertEquals(setOf(clone.name(SHOP), clone.name("$SHOP/bob")), model.existing.toSet())
        begin(SITE)
        assertNull(open.updates)
    }

    /** With what was typed by `bob`, up to the question about whose entry it is. */
    private suspend fun updateAsBob(entry: String): SaveProblem.OtherUser {
        begin(SITE, typed = "typed", username = "bob")
        model.update(clone.name(entry))
        tap()
        return assertIs<SaveProblem.OtherUser>(problem())
    }

    private suspend fun contentOf(entry: String): String {
        phone.hold(checkNotNull(clone.reader.card))
        return clone.content(entry).also { phone.remove() }
    }

    @Test
    fun `the entry of another user is only updated after a question that names both`() = runBlocking {
        start()
        val commits = clone.history()
        val question = updateAsBob(SHOP)
        assertEquals(SaveProblem.OtherUser(theirs = "alice", ours = "bob"), question)
        assertEquals("This entry is for the user alice, but the password is for bob.", question.text())
        assertEquals(NewLoginState.Open(clone.name(SHOP), question, isBusy = false), state)
        assertEquals(commits, clone.history())
        assertEquals(emptyList(), clone.associations.of(SITE))
        // Nothing else answers it.
        model.confirmExpired()
        assertEquals(question, open.problem)

        // What is saved is what is there when the user says yes.
        model.editor.typePassword("typed again".toCharArray(), draft.passwordNumber)
        model.updateAnyway()
        val filled = saved()
        assertEquals("alice" to "typed again", filled.username to filled.password?.concatToString())
        assertEquals("pw", filled.oldPassword?.concatToString())
        assertEquals("typed again\nlogin: alice\nrecovery: 1234\n", contentOf(SHOP))
    }

    @Test
    fun `the entry of another user stays as it is when it is saved as another`() = runBlocking {
        start()
        val _ = updateAsBob(SHOP)
        model.choose(null)
        assertEquals(NewLoginState.Open(updates = null, problem = null, isBusy = false), state)
        assertEquals("$SHOP/bob" to "bob", draft.draft.name to draft.draft.login)
        // It was wiped, so there is nothing to say yes to.
        model.updateAnyway()
        assertFalse(open.isBusy)
        model.save()
        assertEquals("$SHOP/bob", saved().entry.path)
        assertEquals("pw\nlogin: alice\nrecovery: 1234\n", contentOf(SHOP))
        assertEquals("typed\nlogin: bob\nurl: https://example.com\n", contentOf("$SHOP/bob"))
    }

    @Test
    fun `an entry without a login is asked about too, and one with the same login isn't`() = runBlocking {
        start()
        val question = updateAsBob(BANK)
        assertEquals(SaveProblem.OtherUser(theirs = null, ours = "bob"), question)
        assertEquals("This entry has no login, so it may not be for the user bob.", question.text())
        model.updateAnyway()
        val filled = saved()
        assertNull(filled.username)
        assertEquals("typed", contentOf(BANK).trim())

        begin(SITE, typed = "typed", username = "ALICE")
        model.update(clone.name(SHOP))
        tap()
        assertEquals("alice", saved().username)

        // Nobody knows whose it is, so there is nothing to compare.
        begin(SITE, typed = "typed more")
        model.update(clone.name(SHOP))
        tap()
        assertEquals("alice", saved().username)
    }

    @Test
    fun `a user name that was only suggested is asked about by nobody, and one that the user gives is`() = runBlocking {
        start()
        begin()
        model.editor.change { it.copy(name = "personal/other.com/carol") }
        model.save()
        val _ = saved()

        val starts = listOf<suspend () -> Unit>({ begin(SITE, isChange = true) }, { begin(SITE, typed = "typed") })
        for (start in starts) {
            start()
            assertEquals("carol", draft.draft.login)
            assertNull(model.knownUsername(draft))
            model.update(clone.name(SHOP))
            tap()
            assertEquals("alice", saved().username)
        }
        begin(SITE, isChange = true)
        model.editor.change { it.copy(login = "dave") }
        assertEquals("dave", model.knownUsername(draft))
        model.update(clone.name(SHOP))
        tap()
        assertEquals(SaveProblem.OtherUser(theirs = "alice", ours = "dave"), problem())
    }

    @Test
    fun `every way out of a question wipes what was decrypted, and keeps the draft`() = runBlocking {
        start()
        val ways = listOf<() -> Unit>(
            { model.dismiss() }, { assertTrue(model.back()) }, { model.leave() }, { model.choose(null) },
            { model.choose(clone.name(BANK)) },
        )
        for (way in ways) {
            val _ = updateAsBob(SHOP)
            val secrets = decrypted()
            assertEquals(listOf("pw", "pw"), secrets.map { it.concatToString() })
            way()
            assertNull(open.problem)
            assertTrue(secrets.all { it.isWiped() })
            assertEquals("typed", password())
            model.updateAnyway()
            assertFalse(open.isBusy)
        }
        val _ = updateAsBob(SHOP)
        val secrets = decrypted()
        model.close()
        assertTrue(secrets.all { it.isWiped() })
    }

    @Test
    fun `leaving it at the question about an expired key wipes what was decrypted`() = runBlocking {
        start(recipients = listOf(testKey, expiringKey))
        clone.clock.time += 2.days
        begin(SITE, isChange = true)
        val made = password()
        model.update(clone.name(SHOP))
        tapAfterPin()
        assertIs<SaveProblem.Expired>(problem())
        val secrets = decrypted()
        assertEquals(2, secrets.size)
        model.leave()
        assertTrue(secrets.all { it.isWiped() })
        assertEquals(NewLoginState.Open(clone.name(SHOP), problem = null, isBusy = false), state)
        assertEquals(made, password())
        // One more tap, and the same question.
        model.update(clone.name(SHOP))
        tap()
        assertIs<SaveProblem.Expired>(problem())
        model.confirmExpired()
        assertEquals(made, saved().password?.concatToString())
    }

    /** What a question about an update holds: the old password for the form, and that of the entry itself. */
    private fun decrypted(): List<CharArray> {
        fun Any?.field(name: String): Any? =
            this?.javaClass?.getDeclaredField(name)?.apply { isAccessible = true }?.get(this)
        val opened = model.field("updater").field("open").field("opened") as OpenedEntry?
        return listOf(model.field("values").field("oldPassword") as CharArray?, opened?.entry?.password).filterNotNull()
    }

    private fun CharArray.isWiped() = isNotEmpty() && all { it == '\u0000' }

    /** As when quitting: what is in use, until there is none. */
    private fun NewLogins.askAboutAll(): List<NewLogin> =
        generateSequence { inUse?.also(NewLogin::close) }.toList()

    private suspend fun another(typed: String? = null): NewLogin = NewLogin.begin(
        filling, NEW_SITE, "Shop", isChange = false, typed?.let { TypedLogin(NEW_SITE, "bob", it.toCharArray()) },
    )

    @Test
    fun `quitting asks about a login that is behind a newer one that nobody has seen`() = runBlocking {
        start()
        val logins = NewLogins(clone.scope)
        assertNull(logins.inUse)
        val typed = another("typed").also(logins::add)
        val untouched = another().also(logins::add)
        assertEquals(untouched, logins.latest)
        assertEquals(typed, logins.inUse)
        assertEquals(listOf(typed), logins.askAboutAll())
        assertEquals(untouched, logins.latest)
        logins.closeAll()
        assertNull(logins.latest)
    }

    @Test
    fun `quitting asks about all that may be in use, one after the other`() = runBlocking {
        start()
        val logins = NewLogins(clone.scope)
        val typed = another("typed").also(logins::add)
        val untouched = another().also(logins::add)
        val shown = another().also(logins::add)
        assertEquals(typed, logins.inUse)
        shown.showPassword(true)
        assertEquals(shown, logins.inUse)
        // Saved is as good as discarded.
        shown.save()
        clone.until { shown.state.value is NewLoginState.Saved }
        assertEquals(typed, logins.inUse)
        untouched.copyPassword()
        assertEquals(listOf(untouched, typed), logins.askAboutAll())
        logins.closeAll()
        shown.close()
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
