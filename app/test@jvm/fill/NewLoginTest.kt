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
    private lateinit var kept: KeptSecrets
    private lateinit var model: NewLogin

    /** With the PIN remembered, and the card taken away again. */
    private suspend fun start(recipients: List<TestKey> = listOf(testKey)) {
        clone.start(SHOP to "pw\nlogin: alice\nrecovery: 1234\n", BANK to "b", recipients = recipients)
        clone.settings.update { it.copy(activeProfile = "personal") }.throwIfError()
        clone.answersPrompts = false
        phone.remove()
        clipboard = SecretClipboard(copied, clone.settings.current, clone.scope, clone.clock)
        val usage = UsageFile(clone.paths, clone.clock)
        kept = KeptSecrets(clone.clock, clone.scope)
        clone.card.onForgotten(kept::clear)
        filling = Filling(
            clone.store, clone.sync, EntryCopier(clone.store, clone.card, clipboard, usage, clone.scope), clone.card,
            usage, clone.settings, clone.associations, kept,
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
        val file = clone.paths.store.resolve("$SHOP.gpg").toFile()
        val before = file.readBytes()
        // The commit of the other change gets there after the entry was opened.
        whileStoreIsHeld {
            model.update(clone.name(SHOP))
            untilTap()
            phone.hold(checkNotNull(clone.reader.card))
            clone.until { clone.card.wanted.value == null && clone.card.busySince.value == null && !phoneIsAsked() }
            file.writeBytes(clone.paths.store.resolve("$BANK.gpg").toFile().readBytes())
        }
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

    /** Runs [block] while nothing can be changed in the store, and waits until that is over. */
    private suspend fun <T> whileStoreIsHeld(block: suspend () -> T): T {
        val held = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        val holding = clone.scope.launch {
            checkNotNull(clone.store.repository).exclusive {
                reached.complete(Unit)
                held.await()
            }
        }
        reached.await()
        return try {
            block()
        } finally {
            held.countDown()
            holding.join()
        }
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

    /** Changes the password of [SHOP] for the form of [SITE], and returns what the form got as the old one. */
    private suspend fun changeShop(old: OldPassword? = null): String {
        begin(SITE, isChange = true)
        if (open.updates == null) model.choose(clone.name(SHOP))
        if (old != null) model.chooseOld(old)
        model.update(clone.name(SHOP))
        tap()
        return assertNotNull(saved().oldPassword).concatToString()
    }

    private fun replaced() = kept.justReplaced.copy(SITE, clone.name(SHOP))?.concatToString()

    @Test
    fun `another change of the same entry there begins with the old password from before the first`() = runBlocking {
        start()
        begin(SITE, isChange = true)
        assertNull(open.old)
        assertEquals("pw", changeShop())
        val first = password(SHOP)
        assertEquals("pw", replaced())

        begin(SITE, isChange = true)
        assertEquals(NewLoginState.Open(clone.name(SHOP), problem = null, isBusy = false, OldPassword.BEFORE), state)
        // A new entry has no old password.
        model.choose(null)
        assertNull(open.old)
        assertEquals("pw", changeShop())
        // The site may refuse that one too.
        assertEquals("pw", replaced())
        assertEquals("pw", changeShop())

        // The user knows that the last one was taken.
        val third = password(SHOP)
        assertNotEquals(first, third)
        assertEquals(third, changeShop(OldPassword.NOW))
        assertEquals(third, replaced())
        assertEquals(third, changeShop())
    }

    /** The password that [entry] has now. */
    private suspend fun password(entry: String) = contentOf(entry).lineSequence().first()

    @Test
    fun `the choice can be changed, and is only for that entry and that site`() = runBlocking {
        start()
        val _ = changeShop()
        begin(SITE, isChange = true)
        model.chooseOld(OldPassword.NOW)
        assertEquals(OldPassword.NOW, open.old)
        model.chooseOld(OldPassword.BEFORE)
        assertEquals(OldPassword.BEFORE, open.old)
        model.choose(clone.name(BANK))
        assertNull(open.old)
        model.choose(clone.name(SHOP))
        assertEquals(OldPassword.BEFORE, open.old)

        begin(SITE.copy(host = "www.example.com"), isChange = true)
        model.choose(clone.name(SHOP))
        assertNull(open.old)
        // Without a field for it there is nothing to choose.
        begin(SITE)
        model.choose(clone.name(SHOP))
        assertNull(open.old)
    }

    @Test
    fun `the old password from before is wiped with the PIN, and the choice is gone`() = runBlocking {
        start()
        val _ = changeShop()
        begin(SITE, isChange = true)
        assertEquals(OldPassword.BEFORE, open.old)
        clone.forgetPin()
        assertNull(replaced())
        clone.until { open.old == null }
    }

    @Test
    fun `an old password that is wiped while the key is waited for changes nothing, and says so`() = runBlocking {
        start()
        val _ = changeShop()
        val now = password(SHOP)
        begin(SITE, isChange = true)
        val made = password()
        val commits = clone.history()
        model.update(clone.name(SHOP))
        untilTap()
        kept.clear()
        tap()
        assertEquals(SaveProblem.OldPasswordGone, problem())
        assertEquals(commits, clone.history())
        assertEquals(made, password())
        assertTrue(decrypted().isEmpty())
        assertNull(open.old)
        // Then it is what the sheet says.
        model.update(clone.name(SHOP))
        tap()
        assertEquals(now, saved().oldPassword?.concatToString())
    }

    /**
     * Waits until [state] was made anew from all that is so now. A sync waits for the key and is stopped, and
     * [NewLogin.phase] shows both. When it shows the second, the state from the first is there.
     */
    private suspend fun untilStateIsNew() {
        assertFalse(model.phase.value is QuickPhase.Tap)
        val sync = clone.scope.launch { val _ = clone.sync.now() }
        untilTap()
        clone.card.stopWaiting()
        sync.join()
        clone.until { model.phase.value !is QuickPhase.Tap }
    }

    /** Another change of [SHOP] soon after the first, up to a question. By then, the password from before is wiped. */
    private suspend fun askAfterItIsWiped() {
        val _ = changeShop()
        begin(SITE, isChange = true)
        model.editor.change { it.copy(login = "bob") }
        model.update(clone.name(SHOP))
        tap()
        assertIs<SaveProblem.OtherUser>(problem())
        kept.justReplaced.clear()
        untilStateIsNew()
    }

    @Test
    fun `while a question is open, the sheet names the old password that the change uses`() = runBlocking {
        start()
        askAfterItIsWiped()
        assertIs<SaveProblem.OtherUser>(open.problem)
        assertEquals(OldPassword.BEFORE, open.old)
        whileStoreIsHeld {
            model.updateAnyway()
            assertTrue(open.isBusy)
            assertEquals(OldPassword.BEFORE, open.old)
        }
        assertEquals("pw", saved().oldPassword?.concatToString())
    }

    @Test
    fun `after the question, the sheet names the old password that the next change would use`() = runBlocking {
        start()
        askAfterItIsWiped()
        model.dismiss()
        assertNull(open.old)
    }

    @Test
    fun `an old password that is kept only after the question isn't said to be the one that the change uses`() =
        runBlocking {
            start()
            begin(SITE, isChange = true)
            model.editor.change { it.copy(login = "bob") }
            model.update(clone.name(SHOP))
            tap()
            assertIs<SaveProblem.OtherUser>(problem())
            kept.justReplaced.keep(SITE, clone.name(SHOP), "from before".toCharArray())
            untilStateIsNew()
            assertIs<SaveProblem.OtherUser>(open.problem)
            assertNull(open.old)
            whileStoreIsHeld {
                model.updateAnyway()
                assertTrue(open.isBusy)
                assertNull(open.old)
            }
            assertEquals("pw", saved().oldPassword?.concatToString())
        }

    @Test
    fun `the question about an expired key doesn't change which old password the sheet names`() = runBlocking {
        start(recipients = listOf(testKey, expiringKey))
        clone.clock.time += 2.days
        clone.forgetPin()
        kept.justReplaced.keep(SITE, clone.name(SHOP), "from before".toCharArray())
        begin(SITE, isChange = true)
        model.update(clone.name(SHOP))
        tapAfterPin()
        assertIs<SaveProblem.Expired>(problem())
        kept.justReplaced.clear()
        untilStateIsNew()
        assertIs<SaveProblem.Expired>(open.problem)
        assertEquals(OldPassword.BEFORE, open.old)
        whileStoreIsHeld {
            model.confirmExpired()
            assertTrue(open.isBusy)
            assertEquals(OldPassword.BEFORE, open.old)
        }
        assertEquals("from before", saved().oldPassword?.concatToString())
    }

    @Test
    fun `nothing is kept of an update that failed, of a new entry, or when the PIN is forgotten`() = runBlocking {
        start()
        val _ = updateAsBob(SHOP)
        assertNull(replaced())
        model.dismiss()
        assertNull(replaced())
        begin(SITE)
        model.editor.change { it.copy(login = "bob", name = "$SHOP/bob") }
        model.save()
        val entry = saved().entry
        assertNull(kept.justReplaced.copy(SITE, entry))

        // The PIN goes while the change is recorded.
        whileStoreIsHeld {
            begin(SITE, isChange = true)
            model.update(clone.name(SHOP))
            untilTap()
            phone.hold(checkNotNull(clone.reader.card))
            clone.until { clone.card.wanted.value == null && clone.card.busySince.value == null && !phoneIsAsked() }
            clone.forgetPin()
        }
        assertEquals("pw", saved().oldPassword?.concatToString())
        assertNull(replaced())
    }

    @Test
    fun `a typed new password may be refused too, and one that was typed to log in is right`() = runBlocking {
        start()
        begin(SITE, typed = "typed", username = "alice")
        model.update(clone.name(SHOP))
        tap()
        val _ = saved()
        assertEquals("pw", replaced())

        kept.clear()
        model.close()
        val login = TypedLogin(SITE, "alice", "logged in".toCharArray(), isLogin = true)
        model = NewLogin.begin(filling, SITE, "Shop", isChange = false, login)
        model.update(clone.name(SHOP))
        tap()
        val _ = saved()
        assertNull(replaced())
    }

    @Test
    fun `what was replaced is kept also when the window goes while it is saved`() = runBlocking {
        start()
        whileStoreIsHeld {
            begin(SITE, isChange = true)
            model.update(clone.name(SHOP))
            untilTap()
            phone.hold(checkNotNull(clone.reader.card))
            clone.until { clone.card.wanted.value == null && clone.card.busySince.value == null && !phoneIsAsked() }
            assertTrue(open.isBusy)
            model.close()
        }
        // The form never got the new one.
        assertEquals("pw", replaced())
    }

    @Test
    fun `a guess is never chosen beforehand, and is asked about before anything is decrypted or remembered`() =
        runBlocking {
            start()
            val app = FillTarget.App(AppId("com.example.evil", "c".repeat(64)))
            begin(app, isChange = true)
            assertNull(open.updates)
            assertEquals(listOf(clone.name(SHOP)), model.existing)
            model.choose(clone.name(SHOP))
            model.update(clone.name(SHOP))
            val question = problem()
            assertEquals(SaveProblem.Unsure(clone.name(SHOP)), question)
            assertNull(clone.card.wanted.value)
            assertFalse(open.isBusy)
            // Nothing else answers it.
            model.updateAnyway()
            model.confirmExpired()
            assertEquals(question, open.problem)
            assertEquals(emptyList(), clone.associations.of(app))
            assertTrue(model.back())
            assertNull(open.problem)
            model.confirmGuess()
            assertFalse(open.isBusy)

            model.update(clone.name(SHOP))
            model.confirmGuess()
            tap()
            assertEquals("pw", saved().oldPassword?.concatToString())
            // From then on, it was chosen for it.
            clone.until { clone.associations.of(app) == listOf(clone.name(SHOP)) }
            begin(app, isChange = true)
            assertEquals(clone.name(SHOP), open.updates)
            model.update(clone.name(SHOP))
            untilTap()
            // Not for another app.
            begin(FillTarget.App(AppId("com.example.other", "c".repeat(64))), typed = "typed", username = "alice")
            assertNull(open.updates)
        }

    /** Makes [entry] for `new.example`, without a word about it to anyone. */
    private suspend fun make(entry: String, content: String = "pw\n") {
        clone.commit(entry to content)
        phone.hold(checkNotNull(clone.reader.card))
        clone.syncNow()
        phone.remove()
    }

    private suspend fun fill(entry: String) {
        val fill = FillModel(filling, NEW_SITE, FormKind.LOGIN, clone.name(entry))
        clone.until { fill.phase.value is QuickPhase.Tap }
        phone.hold(checkNotNull(clone.reader.card))
        clone.until { fill.state.value is FillState.Done }
        fill.close()
        phone.remove()
    }

    @Test
    fun `with several entries for a site, only the one that was filled last or is remembered alone is chosen`() =
        runBlocking {
            start()
            val [alice, bob] = listOf("alice", "bob").map { "personal/new.example/$it" }
            make(alice)
            begin(NEW_SITE, isChange = true)
            assertEquals(clone.name(alice), open.updates)
            make(bob)
            begin(NEW_SITE, isChange = true)
            assertNull(open.updates)
            assertEquals(setOf(alice, bob), model.existing.map { it.path }.toSet())

            clone.associations.remember(NEW_SITE, clone.name(alice)).throwIfError()
            begin(NEW_SITE, isChange = true)
            assertEquals(clone.name(alice), open.updates)
            clone.associations.remember(NEW_SITE, clone.name(bob)).throwIfError()
            begin(NEW_SITE, isChange = true)
            assertNull(open.updates)

            // The one that the user is most likely logged in with.
            for (entry in listOf(alice, bob, alice)) {
                fill(entry)
                begin(NEW_SITE, isChange = true)
                assertEquals(clone.name(entry), open.updates)
            }
            begin(NEW_SITE.copy(host = "www.new.example"), isChange = true)
            assertNull(open.updates)
        }

    @Test
    fun `of two entries that are named after the user, none is chosen for what they typed`() = runBlocking {
        start()
        make("personal/new.example/bob")
        begin(typed = "typed", username = "bob")
        assertEquals(clone.name("personal/new.example/bob"), open.updates)
        make("work/new.example/bob")
        begin(typed = "typed", username = "bob")
        assertNull(open.updates)
        assertEquals(2, model.existing.size)
    }

    @Test
    fun `without a login line, the user in the name of the entry is whose it is`() = runBlocking {
        start()
        val alices = "personal/new.example/alice"
        make(alices)
        begin(typed = "typed", username = "Alice")
        model.update(clone.name(alices))
        tap()
        // There is no line to fill in.
        assertNull(saved().username)
        assertEquals("typed", password(alices))

        begin(typed = "typed", username = "bob")
        model.update(clone.name(alices))
        tap()
        assertEquals(SaveProblem.OtherUser(theirs = "alice", ours = "bob"), problem())

        // The line counts more than the name.
        make("personal/new.example/carol", "pw\nlogin: dave\n")
        begin(typed = "typed", username = "carol")
        model.update(clone.name("personal/new.example/carol"))
        tap()
        assertEquals(SaveProblem.OtherUser(theirs = "dave", ours = "carol"), problem())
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
