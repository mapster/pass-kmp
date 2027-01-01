package no.rosbach.pass.app.edit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.store.ClonedStore
import no.rosbach.pass.app.store.ClonedStore.Companion.expiredKey
import no.rosbach.pass.app.store.ClonedStore.Companion.expiringKey
import no.rosbach.pass.app.store.ClonedStore.Companion.revokedKey
import no.rosbach.pass.app.store.ClonedStore.Companion.testKey
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.core.OpenedEntry
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.RecipientRevoked
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.generator.CharacterClass
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.core.generator.PasswordGenerator
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** With a card, a clone and a real SSH server. */
@Timeout(30)
class EntryEditorTest {
    @TempDir
    lateinit var directory: Path

    private val clone by lazy { ClonedStore(directory) }
    private lateinit var editor: EntryEditor
    private val saved = CopyOnWriteArrayList<String>()

    @AfterEach
    fun close() = clone.close()

    private suspend fun start(
        vararg entries: Pair<String, String> = arrayOf(MAIL to CONTENT),
        recipients: List<TestKey> = listOf(testKey),
    ) {
        clone.start(*entries, recipients = recipients)
        editor = EntryEditor(clone.store, clone.sync, clone.settings, clone.scope, PasswordGenerator())
        val _ = clone.scope.launch(start = CoroutineStart.UNDISPATCHED) { editor.saved.collect { saved += it.path } }
    }

    private val state get() = assertNotNull(editor.state.value)
    private val phase get() = state.phase
    private val error get() = assertIs<EditorPhase.Failed>(phase).error

    private fun type(password: String) = editor.typePassword(password.toCharArray(), state.passwordNumber)

    private fun password() = editor.password().concatToString()

    @IgnorableReturnValue
    private suspend fun edit(path: String = MAIL): OpenedEntry =
        clone.open(path).also { assertTrue(editor.edit(it, clone.name(path))) }

    private fun createNew(name: String = NEW, password: String = "new password") {
        assertTrue(editor.create(null))
        editor.change { it.copy(name = name) }
        type(password)
    }

    /** Saves, and waits until that has ended, with a closed editor or something to tell. */
    private suspend fun save(how: () -> Unit = editor::save) {
        how()
        clone.until { editor.state.value?.phase != EditorPhase.Saving }
    }

    private suspend fun assertSaved(vararg names: String) {
        assertNull(editor.state.value)
        clone.until { saved.size >= names.size }
        assertEquals(names.toList(), saved)
    }

    /** As [assertSaved], for more than one save. */
    private suspend fun assertSavedAtLast(name: String) {
        clone.until { editor.state.value == null }
        assertSaved(name)
    }

    private fun isWiped(password: CharArray) = password.isNotEmpty() && password.all { it == '\u0000' }

    // New entries.

    @Test
    fun `a new entry can be read afterwards, and is pushed when the PIN is remembered`() = runBlocking {
        start()
        assertTrue(editor.create("personal"))
        assertEquals("personal/", state.draft.name)
        assertNull(state.editing)
        assertNotNull(state.nameProblem)
        editor.change { it.copy(name = "personal/new", login = "me", url = "https://example.com", otherLines = "a\nb") }
        type("pw")
        assertNull(state.nameProblem)

        save()

        assertSaved("personal/new")
        assertContains(clone.listed, "personal/new")
        assertEquals("pw\nlogin: me\nurl: https://example.com\na\nb\n", clone.content("personal/new"))
        clone.until { "personal/new" in clone.pushed() }
        clone.until { clone.unpushed == 0 }
        assertEquals(0, clone.prompts.get())
    }

    @Test
    fun `a new entry can begin with what is known, and its password is wiped with the draft`() = runBlocking {
        start()
        val password = "typed elsewhere".toCharArray()
        assertTrue(editor.create("personal", "example.com", "me\nand you", "https://example.com", password))
        assertEquals("personal/example.com", state.draft.name)
        // As when it is pasted.
        assertEquals("me and you", state.draft.login)
        assertFalse(state.isPasswordShown)
        assertTrue(state.isDirty)
        assertTrue(state.canSave)
        assertEquals("typed elsewhere", password())

        // Another one can't take its place, and doesn't stay in memory either.
        val refused = "refused".toCharArray()
        assertFalse(editor.create(null, "other", "", "", refused))
        assertTrue(isWiped(refused))
        assertEquals("personal/example.com", state.draft.name)

        editor.discard()
        assertNull(editor.state.value)
        assertTrue(isWiped(password))
        // Without a password, nothing is lost with it.
        assertTrue(editor.create(null, "a", "me", "", null))
        assertFalse(state.isDirty)
        assertFalse(state.canSave)
    }

    @Test
    fun `a name from elsewhere is checked like a typed one`() = runBlocking {
        start()
        assertTrue(editor.create(null, "../a\u0000", "", "", "pw".toCharArray()))
        assertNotNull(state.nameProblem)
        assertFalse(state.canSave)
        editor.save()
        assertEquals(EditorPhase.Editing, phase)
    }

    @Test
    fun `without a PIN it stays unpushed and nothing asks`() = runBlocking {
        start()
        clone.forgetPin()
        val connections = clone.server.connections
        createNew()

        save()

        assertSaved(NEW)
        assertEquals(1, clone.unpushed)
        clone.sync.afterChange()
        assertEquals(connections, clone.server.connections)
        assertEquals(0, clone.prompts.get())
    }

    @Test
    fun `a sync that goes on doesn't delay the end of a save, nor the wiping of the password`() = runBlocking {
        start()
        val copies = CopyOnWriteArrayList<CharArray>()
        editor.onSave = { copies += it.password }
        val release = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        clone.server.beforeCommand = {
            reached.complete(Unit)
            release.await()
        }
        try {
            createNew()
            save()
            assertSaved(NEW)
            reached.await()
            assertNull(editor.state.value)
            assertTrue(isWiped(copies.single()), "the password must be wiped before the sync")
        } finally {
            release.countDown()
        }
        clone.until { NEW in clone.pushed() }
    }

    @Test
    fun `a name that is taken or invalid is told about, and keeps the draft`() = runBlocking {
        start()
        createNew(name = MAIL)
        save()
        assertEquals(EntryAlreadyExists(MAIL), error)
        assertEquals("new password", password())

        editor.change { it.copy(name = "a\nb") }
        assertNotNull(state.nameProblem)
        assertFalse(state.canSave)
        editor.save()
        assertEquals(EditorPhase.Editing, phase)

        editor.change { it.copy(name = "work/con") }
        assertNull(state.nameProblem)
        assertContains(assertNotNull(state.nameWarning), "con")
        assertTrue(state.canSave)
        editor.change { it.copy(name = NEW) }
        assertNull(state.nameWarning)
        save()
        assertSaved(NEW)
    }

    @Test
    fun `what is pasted into a field for one line never crashes a save`() = runBlocking {
        start()
        createNew()
        editor.change { it.copy(login = "me\r\nyou\n", url = "a\rb", otherLines = "x\r\ny\rz") }
        assertEquals("me you ", state.draft.login)
        type("a\rb")
        assertNotNull(state.passwordProblem)
        assertFalse(state.canSave)
        editor.save()
        assertEquals(EditorPhase.Editing, phase)
        type("ab")
        assertNull(state.passwordProblem)

        save()

        assertSaved(NEW)
        assertEquals("ab\nlogin: me you\nurl: a b\nx\ny\rz\n", clone.content(NEW))
    }

    @Test
    fun `a new entry needs a password`() = runBlocking {
        start()
        createNew(password = "")
        assertFalse(state.hasPassword)
        assertFalse(state.canSave)
        editor.save()
        assertEquals(EditorPhase.Editing, phase)
    }

    // Edits.

    @Test
    fun `an edit keeps the lines that weren't edited`() = runBlocking {
        start(MAIL to "pw\r\nn\u00FFte\r\nlogin:me\r\n\r\nurl: x")
        edit()
        assertFalse(state.isDirty)
        assertEquals("me", state.draft.login)
        editor.change { it.copy(name = "other", login = "you") }
        assertEquals(MAIL, state.draft.name)
        assertTrue(state.isDirty)

        save()

        assertSaved(MAIL)
        assertEquals("pw\r\nn\u00FFte\r\nlogin:you\r\n\r\nurl: x", clone.content(MAIL))
    }

    @Test
    fun `an entry with an empty login line and no other lines is saved byte for byte when only the password changes`() =
        runBlocking {
            start(MAIL to "pw\nlogin:")
            edit()
            type("other")
            save()
            assertSaved(MAIL)
            assertEquals("other\nlogin:", clone.content(MAIL))
        }

    @Test
    fun `an entry whose password isn't UTF-8 says so, and keeps it when only the login changes`() = runBlocking {
        start(MAIL to "p\u00FFw\nlogin: me\n")
        edit()
        assertFalse(state.isPasswordExact)
        // As a field does that is filled with it.
        type(password())
        assertFalse(state.isDirty)
        editor.change { it.copy(login = "you") }
        save()
        assertSaved(MAIL)
        assertEquals("p\u00FFw\nlogin: you\n", clone.content(MAIL))

        edit()
        type("new")
        assertTrue(state.isPasswordExact)
        save()
        assertEquals("new\nlogin: you\n", clone.content(MAIL))
    }

    @Test
    fun `an old password with a tab, or none at all, is no problem until it is changed`() = runBlocking {
        start(MAIL to "a\tb\n", SHOP to "\nnote\n")
        edit()
        assertNull(state.passwordProblem)
        editor.change { it.copy(login = "me") }
        save()
        assertEquals("a\tb\nlogin: me\n", clone.content(MAIL))

        edit(SHOP)
        assertFalse(state.hasPassword)
        editor.change { it.copy(login = "me") }
        assertTrue(state.canSave)
        save()
        assertEquals("\nnote\nlogin: me\n", clone.content(SHOP))
    }

    @Test
    fun `saving without a change makes no commit`() = runBlocking {
        start()
        val before = clone.history()
        edit()
        editor.save()
        assertNull(editor.state.value)
        assertEquals(before, clone.history())
        assertEquals(emptyList(), saved)
    }

    @Test
    fun `saving twice saves once, and nothing changes meanwhile`() = runBlocking {
        start()
        val held = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        val holding = clone.scope.launch {
            checkNotNull(clone.store.repository).exclusive { reached.complete(Unit); held.await() }
        }
        reached.await()
        createNew()

        editor.save()
        editor.save()
        assertEquals(EditorPhase.Saving, phase)
        editor.change { it.copy(login = "late") }
        type("late")
        editor.generate(GeneratorOptions())
        editor.discard()
        assertFalse(editor.create(null))
        assertEquals("" to "new password", state.draft.login to password())
        held.countDown()
        holding.join()
        clone.until { editor.state.value == null }

        assertSaved(NEW)
        assertEquals("new password\n", clone.content(NEW))
        assertEquals(1, clone.history().count { NEW in it })
    }

    // What others changed.

    @Test
    fun `a version that a sync brought isn't overwritten, and the draft stays`() = runBlocking {
        start()
        edit()
        type("mine")
        clone.commit(MAIL to "theirs\n")
        clone.syncNow()

        save()

        assertEquals(EntryChanged(MAIL), error)
        assertEquals("mine", password())
        assertEquals("theirs\n", clone.content(MAIL))
        val before = clone.history()

        save(editor::replaceNewer)

        assertSaved(MAIL)
        assertEquals("mine\nlogin: me\nnote\n", clone.content(MAIL))
        // On top of the other, which so is in the history.
        assertEquals(before, clone.history().drop(1))
    }

    @Test
    fun `replaceNewer saves over the version that is there now, and the other version is in the history`() =
        runBlocking {
            start()
            edit()
            type("mine")
            editor.replaceNewer()
            assertEquals(EditorPhase.Editing, phase, "nothing was refused")
            clone.commit(MAIL to "theirs\n")
            clone.syncNow()
            save()
            clone.commit(MAIL to "newest\n")
            clone.syncNow()

            save(editor::replaceNewer)

            assertSaved(MAIL)
            assertEquals("mine\nlogin: me\nnote\n", clone.content(MAIL))
            clone.until { clone.unpushed == 0 }
        }

    @Test
    fun `an entry deleted meanwhile can be saved as new`() = runBlocking {
        start(MAIL to "pw\r\nn\u00FFte\r\n", SHOP to CONTENT)
        edit()
        editor.change { it.copy(login = "you") }
        clone.commit(MAIL to null)
        clone.syncNow()

        save()
        assertEquals(EntryNotFound(MAIL), error)
        save(editor::saveAsNew)

        assertSaved(MAIL)
        assertEquals("pw\r\nn\u00FFte\r\nlogin: you\r\n", clone.content(MAIL))
    }

    @Test
    fun `an entry that is saved as new, but is there again, can get another name`() = runBlocking {
        start(MAIL to CONTENT, SHOP to CONTENT)
        edit()
        type("mine")
        clone.commit(MAIL to null)
        clone.syncNow()
        save()
        clone.commit(MAIL to "back\n")
        clone.syncNow()

        save(editor::saveAsNew)
        assertEquals(EntryAlreadyExists(MAIL), error)
        assertNull(state.editing)
        assertTrue(state.isDirty)
        editor.change { it.copy(name = NEW) }
        save()

        assertSaved(NEW)
        assertEquals("back\n", clone.content(MAIL))
        assertEquals("mine\nlogin: me\nnote\n", clone.content(NEW))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows can't have such a name")
    fun `an old name that can't be typed can be changed when it is saved as new`() = runBlocking {
        start(" /mail" to CONTENT, SHOP to CONTENT)
        edit(" /mail")
        type("mine")
        clone.commit(" /mail" to null)
        clone.syncNow()
        save()
        assertEquals(EntryNotFound(" /mail"), error)

        editor.saveAsNew()

        assertNull(state.editing)
        assertNotNull(state.nameProblem)
        assertEquals(EditorPhase.Editing, phase)
        editor.change { it.copy(name = NEW) }
        save()
        assertSaved(NEW)
        assertEquals("mine\nlogin: me\nnote\n", clone.content(NEW))
    }

    // Keys.

    @Test
    fun `an expired key asks once in a session`() = runBlocking {
        start(recipients = listOf(testKey, expiredKey))
        createNew()
        save()
        val question = assertIs<EditorPhase.ConfirmExpired>(phase)
        assertEquals(listOf(expiredKey.recipient), question.keys.map { it.spec })
        assertFalse(NEW in clone.listed)
        assertEquals("new password", password())

        save(editor::confirmExpired)
        assertSaved(NEW)

        edit()
        type("mine")
        save()
        assertSaved(NEW, MAIL)
    }

    @Test
    fun `a yes that comes before the save that asked is over begins another`() = runBlocking {
        start(recipients = listOf(testKey, expiredKey))
        createNew()
        val seen = mutableListOf<EditorPhase?>()
        // Unconfined, so it answers within that save.
        val _ = clone.scope.launch(Dispatchers.Unconfined) {
            editor.state.collect {
                seen += it?.phase
                if (it?.phase is EditorPhase.ConfirmExpired) editor.confirmExpired()
            }
        }
        editor.save()
        assertSavedAtLast(NEW)
        assertEquals(EditorPhase.Saving, seen.dropLast(1).last(), "$seen")
    }

    @Test
    fun `a question can be dismissed, and is asked again`() = runBlocking {
        start(recipients = listOf(testKey, expiredKey))
        createNew()
        save()
        editor.dismiss()
        assertEquals(EditorPhase.Editing, phase)
        editor.confirmExpired()
        assertEquals(EditorPhase.Editing, phase, "there is no question any more")
        save()
        assertIs<EditorPhase.ConfirmExpired>(phase)
        Unit
    }

    @Test
    fun `a second key that expires asks again`() = runBlocking {
        start(recipients = listOf(testKey, expiredKey, expiringKey))
        createNew()
        save()
        save(editor::confirmExpired)
        assertSaved(NEW)

        clone.clock.time += 2.hours
        createNew("$NEW-2")
        save()
        val question = assertIs<EditorPhase.ConfirmExpired>(phase)
        assertEquals(listOf(expiringKey.recipient), question.keys.map { it.spec })
        save(editor::confirmExpired)
        assertSaved(NEW, "$NEW-2")
    }

    @Test
    fun `all keys that have expired are asked about at once`() = runBlocking {
        start(recipients = listOf(testKey, expiredKey, expiringKey))
        clone.clock.time += 2.hours
        createNew()
        save()
        val question = assertIs<EditorPhase.ConfirmExpired>(phase)
        assertEquals(listOf(expiredKey.recipient, expiringKey.recipient), question.keys.map { it.spec })
        // One more would have to be asked about too.
        assertEquals(question.keys, clone.store.unconfirmed(question.keys))
        save(editor::confirmExpired)
        assertSaved(NEW)
        assertEquals(emptyList(), clone.store.unconfirmed(question.keys))
    }

    @Test
    fun `a newer version is found before an expired key is asked about, and replacing it still is after that`() =
        runBlocking {
            start(recipients = listOf(testKey, expiredKey))
            edit()
            type("mine")
            clone.commit(MAIL to "theirs\n")
            clone.syncNow()
            save()
            assertEquals(EntryChanged(MAIL), error)
            save(editor::replaceNewer)
            assertIs<EditorPhase.ConfirmExpired>(phase)
            save(editor::confirmExpired)
            assertSaved(MAIL)
            assertEquals("mine\nlogin: me\nnote\n", clone.content(MAIL))
        }

    @Test
    fun `a revoked key can't be confirmed`() = runBlocking {
        start(recipients = listOf(testKey, revokedKey))
        createNew()
        save()
        assertIs<RecipientRevoked>(error)
        editor.confirmExpired()
        assertIs<RecipientRevoked>(error)
        assertFalse(NEW in clone.listed)
    }

    // What can't be written.

    @Test
    fun `a save whose files can't follow closes the editor and says so`() = runBlocking {
        start()
        createNew()
        val internal = editor.passwordInPlace()
        clone.block()

        save()

        assertSaved(NEW)
        assertTrue(isWiped(assertNotNull(internal)))
        clone.until { clone.sync.changeNote.value != null }
        clone.unblock()
        clone.syncNow()
        assertNull(clone.sync.changeNote.value)
        assertContains(clone.listed, NEW)
        assertEquals("new password\n", clone.content(NEW))
        assertEquals(1, clone.history().count { NEW in it })
    }

    @Test
    fun `a save that is refused changes nothing, and the draft stays`() = runBlocking {
        start()
        clone.paths.store.resolve(".gpg-id").writeText(testKey.recipient + "\n# changed\n")
        createNew()
        save()
        assertIs<StoreIoFailure>(error)
        assertEquals("new password", password())
        assertNull(clone.sync.changeNote.value)
        assertEquals(emptyList(), saved)
    }

    // One draft at a time.

    @Test
    fun `a new entry or another edit never replaces a changed draft`() = runBlocking {
        start(MAIL to CONTENT, SHOP to CONTENT)
        createNew()
        assertFalse(editor.create("work"))
        val other = clone.open(SHOP)
        assertFalse(editor.edit(other, clone.name(SHOP)))
        assertTrue(isWiped(other.entry.password), "it was taken over all the same")
        assertEquals(NEW to "new password", state.draft.name to password())

        editor.discard()
        val first = edit(MAIL)
        // This one isn't changed.
        edit(SHOP)
        assertTrue(isWiped(first.entry.password))
        assertEquals(SHOP, state.editing?.path)
    }

    // The password.

    @Test
    fun `a password that was typed for an older number is ignored`() = runBlocking {
        start()
        createNew()
        val old = state.passwordNumber
        editor.generate(GeneratorOptions())
        val generated = password()
        assertTrue(state.passwordNumber > old)
        editor.typePassword("late".toCharArray(), old)
        assertEquals(generated, password())

        val number = state.passwordNumber
        editor.discard()
        assertTrue(editor.create(null))
        editor.typePassword("late".toCharArray(), number)
        assertFalse(state.hasPassword, "it was for the draft before")
    }

    @Test
    fun `what was typed is copied`() = runBlocking {
        start()
        assertTrue(editor.create(null))
        val typed = "typed".toCharArray()
        editor.typePassword(typed, state.passwordNumber)
        typed.fill('x')
        editor.password().fill('y')
        assertEquals("typed", password())
    }

    @Test
    fun `generating twice in a row leaves the second one, whole`() = runBlocking {
        start()
        assertTrue(editor.create(null))
        editor.generate(GeneratorOptions(length = 40))
        val [first, number] = password() to state.passwordNumber
        editor.generate(GeneratorOptions(length = 30))
        assertEquals(30, password().length)
        assertFalse(password() == first)
        assertTrue('\u0000' !in password())
        assertEquals(number + 1, state.passwordNumber)
        clone.until { clone.settings.current.value.generator.length == 30 }
        assertTrue(state.isDirty)
    }

    @Test
    fun `the draft's passwords are wiped`() = runBlocking {
        start()
        // After a save.
        val opened = edit()
        val original = opened.entry.password
        val before = assertNotNull(editor.passwordInPlace())
        type("typed")
        val typed = assertNotNull(editor.passwordInPlace())
        assertTrue(isWiped(before), "after a new password")
        save()
        assertTrue(isWiped(typed) && isWiped(original))

        // After a generated one is replaced, and a discard.
        assertTrue(editor.create(null))
        editor.generate(GeneratorOptions())
        val generated = assertNotNull(editor.passwordInPlace())
        editor.generate(GeneratorOptions())
        assertTrue(isWiped(generated))
        val last = assertNotNull(editor.passwordInPlace())
        editor.discard()
        assertTrue(isWiped(last))
        assertContentEquals(CharArray(0), editor.password())

        // After close(), which is for good.
        val unsaved = edit().entry.password
        type("typed")
        val open = assertNotNull(editor.passwordInPlace())
        editor.close()
        assertTrue(isWiped(open) && isWiped(unsaved))
        assertNull(editor.state.value)
        val late = clone.open(MAIL)
        assertFalse(editor.edit(late, clone.name(MAIL)))
        assertTrue(isWiped(late.entry.password))
        assertFalse(editor.create(null))
    }

    @Test
    fun `the draft is wiped when the app ends, also during a save`() = runBlocking {
        start()
        val held = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        val _ = clone.scope.launch {
            checkNotNull(clone.store.repository).exclusive { reached.complete(Unit); held.await() }
        }
        reached.await()
        createNew()
        val password = assertNotNull(editor.passwordInPlace())
        val copies = CopyOnWriteArrayList<CharArray>()
        editor.onSave = { copies += it.password }
        editor.save()
        clone.scope.cancel()
        try {
            clone.until { editor.state.value == null }
            assertTrue(isWiped(password))
        } finally {
            held.countDown()
        }
        clone.until { isWiped(copies.single()) }
    }

    @Test
    fun `the password is hidden at first, and a generated one is shown`() = runBlocking {
        start()
        createNew()
        assertFalse(state.isPasswordShown)
        editor.generate(GeneratorOptions())
        assertTrue(state.isPasswordShown)
        editor.showPassword(false)
        assertFalse(state.isPasswordShown)

        editor.discard()
        editor.showPassword(true)
        assertTrue(editor.create(null))
        assertFalse(state.isPasswordShown)
    }

    @Test
    fun `the other lines are shown until the draft is hidden, and then when asked for`() = runBlocking {
        start()
        createNew()
        editor.change { it.copy(otherLines = "example code") }
        editor.showPassword(true)
        assertTrue(state.areOtherLinesShown)

        editor.hide()

        assertFalse(state.areOtherLinesShown)
        assertFalse(state.isPasswordShown)
        editor.showPassword(true)
        assertFalse(state.areOtherLinesShown)
        editor.showOtherLines()
        assertTrue(state.areOtherLinesShown)
        assertEquals("example code", state.draft.otherLines)

        editor.hide()
        editor.discard()
        editor.hide()
        assertTrue(editor.create(null))
        assertTrue(state.areOtherLinesShown)
    }

    @Test
    fun `each draft has a number of its own`() = runBlocking {
        start()
        createNew()
        val first = state.draftNumber
        editor.generate(GeneratorOptions())
        editor.change { it.copy(login = "me") }
        assertEquals(first, state.draftNumber)
        editor.discard()
        createNew()
        assertNotEquals(first, state.draftNumber)
        editor.discard()
        val second = editor.create(null).let { state.draftNumber }
        edit()
        assertNotEquals(second, state.draftNumber)
    }

    @Test
    fun `it says when a changed line loses bytes that aren't text, and only then`() = runBlocking {
        start(MAIL to "pw\nlogin: m\u00FF\ncaf\u00E9 one\nplain\n\u00EF\u00BF\u00BD\n")
        edit()
        assertFalse(state.losesBytes)
        editor.change { it.copy(otherLines = it.otherLines.replace("plain", "other")) }
        assertFalse(state.losesBytes, "that line is text")
        editor.change { it.copy(otherLines = it.otherLines.replace("one", "two")) }
        assertTrue(state.losesBytes)
        editor.change { it.copy(otherLines = it.otherLines.replace("caf\uFFFD", "cafe")) }
        assertFalse(state.losesBytes, "the user has put something else there")
        editor.change { it.copy(login = it.login + "x") }
        assertTrue(state.losesBytes)
        editor.change { it.copy(login = "") }
        assertFalse(state.losesBytes)
    }

    @Test
    fun `generating keeps the options for next time`() = runBlocking {
        start()
        assertTrue(editor.create(null))
        val options = GeneratorOptions(12, mapOf(CharacterClass.DIGITS to 3, CharacterClass.SYMBOLS to 0), "#%")
        editor.generate(options)
        clone.until { clone.settings.current.value.generator.toOptions() == options }
        assertEquals(options, SettingsFile.open(clone.paths).throwIfError().current.value.generator.toOptions())

        val before = password()
        editor.generate(options.copy(length = 1))
        assertEquals(before, password(), "it has a problem")
    }

    @Test
    fun `nothing that was typed is in what is logged`() = runBlocking {
        start()
        createNew(name = "secret")
        editor.change { it.copy(login = "secret") }
        assertFalse("secret" in "$state")
    }

    private companion object {
        const val MAIL = "personal/mail.example"
        const val SHOP = "personal/shop.example"
        const val NEW = "work/new"
        const val CONTENT = "secret\nlogin: me\nnote\n"
    }
}
