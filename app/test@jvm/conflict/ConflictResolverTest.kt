package no.rosbach.pass.app.conflict

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.ClonedStore
import no.rosbach.pass.app.store.ClonedStore.Companion.testKey
import no.rosbach.pass.cardsim.encryptUnprotected
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.NotIntegrityProtected
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictSide.LOCAL
import no.rosbach.pass.core.sync.ConflictSide.REMOTE
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.pin.Pin
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Two devices: the clone here, and another one that commits on a real SSH server. */
@Timeout(30)
class ConflictResolverTest {
    @TempDir
    lateinit var directory: Path

    private val clone by lazy { ClonedStore(directory) }
    private lateinit var resolver: ConflictResolver

    @AfterEach
    fun close() = clone.close()

    private suspend fun start() {
        clone.start(MAIL to "base\n", SHOP to "base\n", WORK to "base\n")
        val clipboard = SecretClipboard(FakeClipboard(), clone.settings.current, clone.scope)
        val copier = EntryCopier(clone.store, clone.card, clipboard, UsageFile(clone.paths), clone.scope)
        resolver = ConflictResolver(clone.store, clone.sync, copier, clone.card, clone.scope, clone.clock)
    }

    private val state get() = resolver.state.value

    /** The one at [path], which is that of its first file. */
    private fun conflict(path: String) = state.conflicts.single { it.files.first().path == path }

    /** Saves the entry here. Null deletes it. */
    private suspend fun save(path: String, content: String?) {
        val opened = clone.open(path)
        clone.sync.change { passwords ->
            if (content == null) passwords.delete(clone.name(path), opened.version)
            else passwords.edit(clone.name(path), entry(content), opened.version)
        }.throwIfError()
        opened.entry.clear()
    }

    private fun entry(content: String) = Entry.parse(Plaintext(content.encodeToByteArray()))

    /** Commits a file here as it is. */
    private suspend fun saveFile(path: String, content: ByteArray) = checkNotNull(clone.store.repository).exclusive {
        change("Save it", listOf(FileChange(path, Ciphertext(content))))
    }.throwIfError()

    /** Changes the entries at [paths] on both sides, and has a sync find that. */
    private suspend fun conflicts(vararg paths: String) {
        for (path in paths) save(path, "mine of $path\n")
        clone.commit(*paths.map { it to "theirs of $it\n" }.toTypedArray())
        find(paths.size)
    }

    private suspend fun find(count: Int) {
        clone.syncNow()
        clone.until { state.conflicts.size == count }
    }

    private suspend fun resolve() {
        resolver.resolve()
        clone.until { !state.isResolving }
    }

    private fun shown(): String? = state.shown?.opened?.joinToString { it.entry.password.concatToString() }

    private suspend fun show(path: String, side: ConflictSide) {
        resolver.show(conflict(path), side)
        clone.until { state.shown?.let { it.conflict == conflict(path) && it.side == side } == true }
    }

    /** The entry's content in all commits here. */
    private suspend fun versions(path: String): List<String> {
        val git = Git.open(clone.paths.store.toFile())
        val contents = git.use {
            git.log().call().toList().mapNotNull { commit ->
                TreeWalk.forPath(git.repository, "$path.gpg", commit.tree)
                    ?.use { git.repository.open(it.getObjectId(0)).bytes }
            }
        }
        return contents.map { bytes ->
            val file = ConflictedFile("$path.gpg", ConflictVersion(id(bytes), Instant.DISTANT_PAST), NONE)
            val entry = clone.store.readConflict(file, LOCAL).throwIfError()
            entry.password.concatToString().also { entry.clear() }
        }
    }

    private fun id(bytes: ByteArray) = ObjectInserter.Formatter()
        .use { it.idFor(Constants.OBJ_BLOB, bytes).name }

    @Test
    fun `choosing the other side brings its version, and mine is in the history`() = runBlocking {
        start()
        conflicts(MAIL)
        assertFalse(state.canResolve)
        resolver.resolve()
        assertFalse(state.isResolving, "nothing is chosen for the user")

        resolver.choose(conflict("$MAIL.gpg"), REMOTE)
        assertTrue(state.canResolve)
        resolve()

        assertEquals(emptyList(), state.conflicts)
        assertEquals("theirs of $MAIL\n", clone.content(MAIL))
        assertContains(versions(MAIL), "mine of $MAIL")
        assertEquals(0, clone.unpushed)
        assertEquals(0, clone.prompts.get())
    }

    @Test
    fun `choosing mine pushes it`() = runBlocking {
        start()
        conflicts(MAIL)
        resolver.choose(conflict("$MAIL.gpg"), LOCAL)
        resolve()

        assertEquals("mine of $MAIL\n", clone.content(MAIL))
        assertContains(versions(MAIL), "theirs of $MAIL")
        assertEquals(0, clone.unpushed)
        val onServer = clone.server.repository.let { repository ->
            TreeWalk.forPath(repository, "$MAIL.gpg", repository.resolve("refs/heads/main^{tree}"))
                .use { repository.open(it.getObjectId(0)).bytes }
        }
        assertContentEquals(clone.paths.store.resolve("$MAIL.gpg").readBytes(), onServer)
    }

    @Test
    fun `a side that deleted the entry`() = runBlocking {
        start()
        save(MAIL, null)
        save(SHOP, "mine\n")
        clone.commit(MAIL to "theirs\n", SHOP to null)
        find(2)
        val [mail, shop] = listOf(conflict("$MAIL.gpg"), conflict("$SHOP.gpg"))
        assertTrue(mail.isDeleted(LOCAL) && !mail.isDeleted(REMOTE))
        assertTrue(shop.isDeleted(REMOTE) && !shop.isDeleted(LOCAL))
        resolver.show(mail, LOCAL)
        assertEquals(QuickPhase.Searching, state.phase, "there is nothing to show")
        assertEquals(EntryNotFound("$MAIL.gpg").err(), clone.store.readConflict(mail.files.single(), LOCAL))

        resolver.choose(mail, LOCAL)
        resolver.choose(shop, LOCAL)
        resolve()

        assertEquals(listOf(SHOP, WORK), clone.listed)
        assertEquals(listOf(SHOP, WORK), clone.pushed())
        assertEquals("mine\n", clone.content(SHOP))
    }

    @Test
    fun `a file and a directory of the same name are one choice`() = runBlocking {
        start()
        val bytes = clone.paths.store.resolve("$MAIL.gpg").readBytes()
        saveFile("new.gpg", bytes)
        clone.commit("new.gpg/one" to "first\n", "new.gpg/two" to "second\n")
        find(1)
        val conflict = state.conflicts.single()
        assertEquals(listOf("new.gpg", "new.gpg/one.gpg", "new.gpg/two.gpg"), conflict.files.map { it.path })

        show("new.gpg", REMOTE)
        assertEquals("first, second", shown())
        show("new.gpg", LOCAL)
        assertEquals("base", shown())

        resolver.choose(conflict, REMOTE)
        resolve()
        assertEquals(emptyList(), state.conflicts)
        assertContains(clone.listed, "new.gpg/two")
        assertFalse("new" in clone.listed)
    }

    @Test
    fun `a conflict that changed meanwhile keeps the other choices and asks about that one again`() = runBlocking {
        start()
        conflicts(MAIL, SHOP)
        resolver.choose(conflict("$MAIL.gpg"), LOCAL)
        resolver.choose(conflict("$SHOP.gpg"), REMOTE)
        val seen = conflict("$MAIL.gpg")
        clone.commit(MAIL to "theirs again\n")
        resolve()

        assertEquals(2, state.conflicts.size)
        assertEquals("mine of $MAIL\n", clone.content(MAIL), "none was applied")
        assertEquals("mine of $SHOP\n", clone.content(SHOP))
        assertEquals(mapOf(conflict("$SHOP.gpg") to REMOTE), state.choices)
        assertEquals(setOf(conflict("$MAIL.gpg")), state.changed)
        assertFalse(state.canResolve)

        // As from a screen that is a moment behind.
        resolver.choose(seen, LOCAL)
        assertFalse(state.canResolve)

        resolver.choose(conflict("$MAIL.gpg"), LOCAL)
        assertEquals(emptySet(), state.changed)
        resolve()
        assertEquals(emptyList(), state.conflicts)
        assertEquals("mine of $MAIL\n", clone.content(MAIL))
        assertEquals("theirs of $SHOP\n", clone.content(SHOP))
    }

    @Test
    fun `a version that is shown goes away when another device changes it`() = runBlocking {
        start()
        conflicts(MAIL, SHOP)
        show("$MAIL.gpg", REMOTE)
        clone.commit(SHOP to "other\n")
        clone.syncNow()
        clone.until { state.conflicts.size == 2 }
        delay(50)
        assertEquals("theirs of $MAIL", shown(), "it is still that")

        clone.commit(MAIL to "other\n")
        clone.syncNow()
        clone.until { state.shown == null }
        assertEquals(setOf(conflict("$MAIL.gpg")), state.changed)
    }

    @Test
    fun `resolving while a background sync runs waits for it`() = runBlocking {
        start()
        conflicts(MAIL)
        resolver.choose(conflict("$MAIL.gpg"), REMOTE)
        clone.clock.time += 11.minutes // a sync is due, and the PIN is still remembered
        val reached = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        clone.server.beforeCommand = {
            reached.countDown()
            goOn.await()
        }
        val syncing = clone.scope.launch { clone.sync.inBackground() }
        clone.until { reached.count == 0L }
        clone.server.commands.clear()
        resolver.resolve()
        delay(100)
        assertTrue(state.isResolving)
        assertEquals("mine of $MAIL\n", clone.content(MAIL))
        assertEquals(emptyList(), clone.server.commands.toList())
        goOn.countDown()
        syncing.join()

        clone.until { !state.isResolving }
        assertEquals(emptyList(), state.conflicts)
        assertEquals("theirs of $MAIL\n", clone.content(MAIL))
    }

    @Test
    fun `while resolving runs a background sync does nothing, and can't keep it from asking for the PIN`() = runBlocking {
        start()
        conflicts(MAIL)
        resolver.choose(conflict("$MAIL.gpg"), REMOTE)
        clone.clock.time += 11.minutes // a sync is due, and the PIN is still remembered
        val reached = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        clone.server.beforeCommand = {
            reached.countDown()
            goOn.await()
        }
        try {
            resolver.resolve()
            clone.until { reached.count == 0L }
            // Were it to wait for the other, the store wouldn't let that one ask.
            assertNotNull(withTimeoutOrNull(5.seconds) { clone.sync.inBackground() }, "It waits")
            assertTrue(clone.store.syncMayPrompt)
            assertTrue(state.isResolving)
        } finally {
            goOn.countDown()
        }
        clone.until { !state.isResolving }
        assertEquals("theirs of $MAIL\n", clone.content(MAIL))
    }

    @Test
    fun `showing a version clears the one before, and after 60 s`() = runBlocking {
        start()
        conflicts(MAIL, SHOP)
        show("$MAIL.gpg", LOCAL)
        assertEquals("mine of $MAIL", shown())
        val first = assertNotNull(state.shown).opened.single().entry
        show("$MAIL.gpg", REMOTE)
        assertEquals("theirs of $MAIL", shown())
        assertTrue(first.password.all { it == '\u0000' })

        val second = assertNotNull(state.shown).opened.single().entry
        clone.clock.time += 59.seconds
        delay(1200)
        assertNotNull(state.shown)
        clone.clock.time += 2.seconds
        clone.until { state.shown == null }
        clone.until { second.password.all { it == '\u0000' } }
    }

    @Test
    fun `hiding, resolving and closing the app wipe what is shown`() = runBlocking {
        start()
        conflicts(MAIL)
        show("$MAIL.gpg", LOCAL)
        val hidden = assertNotNull(state.shown).opened.single().entry
        resolver.choose(conflict("$MAIL.gpg"), LOCAL)
        resolver.hide()
        assertNull(state.shown)
        assertTrue(hidden.password.all { it == '\u0000' })
        assertEquals(1, state.choices.size, "the choice stays")

        show("$MAIL.gpg", LOCAL)
        val closed = assertNotNull(state.shown).opened.single().entry
        clone.scope.coroutineContext.job.cancelAndJoin()
        clone.until { closed.password.all { it == '\u0000' } }
    }

    @Test
    fun `hiding while a version is decrypted shows nothing afterwards`() = runBlocking {
        start()
        conflicts(MAIL)
        resolver.show(conflict("$MAIL.gpg"), LOCAL)
        resolver.hide()
        assertEquals(QuickPhase.Searching, state.phase)
        delay(300)
        assertNull(state.shown)
    }

    @Test
    fun `without a remembered PIN, showing asks for it, and going back ends that`() = runBlocking {
        start()
        conflicts(MAIL)
        clone.forgetPin()
        clone.answersPrompts = false
        resolver.show(conflict("$MAIL.gpg"), REMOTE)
        assertEquals(clone.name(MAIL), assertIs<QuickPhase.Pin>(state.phase).entry)
        assertTrue(resolver.back())
        assertEquals(QuickPhase.Searching, state.phase)
        assertFalse(resolver.back())

        resolver.show(conflict("$MAIL.gpg"), REMOTE)
        assertIs<QuickPhase.Pin>(state.phase).prompt.submit(Pin("123456".toCharArray()))
        clone.until { shown() == "theirs of $MAIL" }
    }

    @Test
    fun `a version without integrity protection isn't shown, and can be chosen`() = runBlocking {
        start()
        save(MAIL, "mine\n")
        val unprotected = listOf(testKey).encryptUnprotected("theirs\n".encodeToByteArray())
        clone.commitFile("$MAIL.gpg", unprotected)
        find(1)
        resolver.show(conflict("$MAIL.gpg"), REMOTE)
        clone.until { state.phase is QuickPhase.Failed }
        assertEquals(NotIntegrityProtected, (state.phase as QuickPhase.Failed).error)
        assertNull(state.shown)

        resolver.choose(conflict("$MAIL.gpg"), REMOTE)
        resolve()
        assertEquals(emptyList(), state.conflicts)
        assertContentEquals(unprotected, clone.paths.store.resolve("$MAIL.gpg").readBytes())
    }

    @Test
    fun `both versions of a gpg-id are there as text, without the card`() = runBlocking {
        start()
        val id = testKey.recipient + "\n"
        saveFile(".gpg-id", "${id}mine\n".encodeToByteArray())
        clone.commitFile(".gpg-id", "${id}theirs\n".encodeToByteArray())
        clone.forgetPin()
        clone.rememberPin()
        find(1)
        val file = state.conflicts.single().files.single()
        assertTrue(file.isGpgId)
        clone.until { file in state.texts }
        val [mine, theirs] = listOf("mine", "theirs").map { ConflictText("$id$it\n", notShown = 0).ok() }
        assertEquals(ConflictTexts(mine, theirs), state.texts[file])
        assertFalse(state.canResolve, "nothing is chosen for the user")
        resolver.show(state.conflicts.single(), LOCAL)
        assertEquals(QuickPhase.Searching, state.phase)
    }

    @Test
    fun `a long gpg-id is there as a whole, and of one that is too long it is known how much isn't`() = runBlocking {
        start()
        val long = testKey.recipient + "\n" + "# a comment\n".repeat(3000) + "last\n"
        val tooLong = long + "#".repeat(64 * 1024 - long.length) + "hidden"
        saveFile(".gpg-id", long.encodeToByteArray())
        clone.commitFile(".gpg-id", tooLong.encodeToByteArray())
        find(1)
        val file = state.conflicts.single().files.single()
        clone.until { file in state.texts }
        val texts = state.texts.getValue(file)
        assertTrue(ConflictText(long, notShown = 0).ok() == texts.local, "all of it")
        assertTrue(ConflictText(tooLong.removeSuffix("hidden"), "hidden".length).ok() == texts.remote)
    }

    @Test
    fun `one entry of a folder that can't be decrypted is named, and the others are shown`() = runBlocking {
        start()
        saveFile("new.gpg", clone.paths.store.resolve("$MAIL.gpg").readBytes())
        clone.commitFile("new.gpg/bad.gpg", listOf(testKey).encryptUnprotected("bad\n".encodeToByteArray()))
        clone.commit("new.gpg/one" to "first\n", "new.gpg/two" to "second\n")
        find(1)
        show("new.gpg", REMOTE)
        assertEquals("first, second", shown())
        val failed = assertNotNull(state.shown).failed.single()
        assertEquals("new.gpg/bad.gpg", failed.file.path)
        assertEquals(NotIntegrityProtected, failed.error)
        assertEquals(QuickPhase.Searching, state.phase)
    }

    @Test
    fun `a wrong PIN for a folder is no failure of an entry, and another PIN shows them all`() = runBlocking {
        start()
        saveFile("new.gpg", clone.paths.store.resolve("$MAIL.gpg").readBytes())
        clone.commit("new.gpg/one" to "first\n", "new.gpg/two" to "second\n")
        find(1)
        clone.forgetPin()
        clone.answersPrompts = false
        resolver.show(conflict("new.gpg"), REMOTE)
        assertIs<QuickPhase.Pin>(state.phase).prompt.submit(Pin("654321".toCharArray()))
        clone.until { (state.phase as? QuickPhase.Pin)?.error != null }
        assertNull(state.shown)
        assertIs<QuickPhase.Pin>(state.phase).prompt.submit(Pin("123456".toCharArray()))
        clone.until { shown() == "first, second" }
        assertEquals(emptyList(), state.shown?.failed)
    }

    @Test
    fun `when resolving fails, the error is in the sync, and the choices stay`() = runBlocking {
        start()
        conflicts(MAIL)
        resolver.choose(conflict("$MAIL.gpg"), REMOTE)
        clone.paths.store.resolve("notes.txt").writeText("mine")
        resolve()

        assertIs<FilesChangedOutside>(clone.store.sync?.state?.value?.lastError)
        assertEquals(mapOf(conflict("$MAIL.gpg") to REMOTE), state.choices)
        assertEquals("mine of $MAIL\n", clone.content(MAIL))

        val moved = clone.sync.undoOutsideChanges().throwIfError()
        assertEquals(listOf("notes.txt"), moved.moved)
        assertEquals(clone.paths.setAside, moved.directory.parent)
        assertTrue(moved.directory.resolve("notes.txt").exists())
        resolve()
        assertEquals("theirs of $MAIL\n", clone.content(MAIL))
    }

    private companion object {
        const val MAIL = "personal/mail"
        const val SHOP = "personal/shop"
        const val WORK = "work/mail"
        val NONE = ConflictVersion(id = null, Instant.DISTANT_PAST)
    }
}
