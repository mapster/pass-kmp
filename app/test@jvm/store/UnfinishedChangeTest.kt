package no.rosbach.pass.app.store

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.quick.QuickSearch
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.moveTo
import kotlin.io.path.setPosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What is recorded but isn't in the files yet: it is tried again, and nobody pastes an old password unknowingly. */
@Timeout(30)
class UnfinishedChangeTest {
    @TempDir
    lateinit var directory: Path

    private val clone by lazy { ClonedStore(directory) }
    private val folder get() = clone.paths.store.resolve("personal")
    private val note get() = clone.sync.changeNote.value
    private val lastError get() = clone.store.sync?.state?.value?.lastError

    @AfterEach
    fun close() {
        if (Files.exists(folder)) allow("rwx------")
        clone.close()
    }

    private suspend fun start() {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        clone.start(MAIL to "old\n", SHOP to "shop\n")
        clone.syncNow()
    }

    @IgnorableReturnValue
    private fun allow(permissions: String) =
        folder.setPosixFilePermissions(PosixFilePermissions.fromString(permissions))

    /** Renames [MAIL], which is recorded, but not finished, as the index is locked. */
    private suspend fun renameBlocked() {
        val [from, to] = clone.name(MAIL) to clone.name("personal/new")
        clone.block()
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(clone.sync.change { it.move(from, to) }).error)
        clone.unblock()
        assertNotNull(note)
    }

    /** As [renameBlocked], but the files are as before, and stay so until the folder can be written to. */
    private suspend fun renameWithoutFiles() {
        renameBlocked()
        val _ = folder.resolve("new.gpg").moveTo(folder.resolve("mail.gpg"))
        allow("r-x------")
        clone.store.refresh().throwIfError()
        assertEquals(listOf(MAIL, SHOP), clone.listed)
    }

    @Test
    fun `a change that couldn't be finished at the start is told, and tried again without a PIN`() = runBlocking {
        start()
        renameWithoutFiles()
        clone.reopen()

        assertNotNull(note)
        assertNull(lastError)
        assertTrue(clone.sync.isWaiting(clone.name(MAIL)))
        assertFalse(clone.sync.isWaiting(clone.name(SHOP)))
        clone.forgetPin()
        clone.sync.inBackground()
        assertNotNull(note, "it still can't be")

        allow("rwx------")
        clone.sync.inBackground()

        assertNull(note)
        assertFalse(clone.sync.isWaiting(clone.name(MAIL)))
        assertEquals(listOf("personal/new", SHOP), clone.listed)
        assertEquals(1, clone.unpushed)
        assertEquals(0, clone.prompts.get())
    }

    @Test
    fun `a sync that couldn't be finished at the start is told, and tried again without a PIN`() = runBlocking {
        start()
        clone.commit("personal/new" to "new\n")
        allow("r-x------")
        val _ = assertIs<Outcome.Err<*>>(clone.sync.now())
        clone.reopen()

        assertIs<GitIoFailure>(lastError)
        assertNull(note)
        clone.forgetPin()
        clone.sync.inBackground()
        assertIs<GitIoFailure>(lastError, "it still can't be")

        allow("rwx------")
        clone.sync.inBackground()

        assertNull(lastError)
        assertEquals(listOf(MAIL, "personal/new", SHOP), clone.listed)
        assertEquals(0, clone.prompts.get())
    }

    @Test
    fun `a change that isn't made after it finished the one before clears the note about that`() = runBlocking {
        start()
        renameBlocked()

        // There is one with this name.
        val _ = assertIs<Outcome.Err<*>>(clone.sync.change { it.move(clone.name(SHOP), clone.name("personal/new")) })

        assertNull(note)
        assertEquals(listOf("personal/new", SHOP), clone.listed)
    }

    @Test
    fun `a copy of an entry whose change waits for the files may be old, and says so until the search goes on`() =
        runBlocking {
            start()
            val clipboard = FakeClipboard()
            val usage = UsageFile(clone.paths)
            val secrets = SecretClipboard(clipboard, clone.settings.current, clone.scope)
            val copier = EntryCopier(clone.store, clone.card, secrets, usage, clone.scope)
            val search = QuickSearch(clone.store, clone.sync, copier, clone.card, usage, clone.settings, clone.scope)
            clone.until { search.state.value.hits.size == 2 }
            renameWithoutFiles()

            suspend fun copy(path: String) = withTimeout(10.seconds) {
                val copies = clipboard.given.size
                search.choose(clone.name(path))
                clone.until { clipboard.given.size > copies && search.state.value.phase == QuickPhase.Searching }
                clone.until { search.state.value.outdated?.path == path || path != MAIL }
            }
            copy(SHOP)
            assertNull(search.state.value.outdated)
            copy(MAIL)
            search.search("shop")
            assertNull(search.state.value.outdated)
            search.search("")
            clone.until { search.state.value.hits.size == 2 }
            copy(MAIL)
            // The copy itself goes on with a sync in the background, which can't finish it either.
            copy(SHOP)
            assertNull(search.state.value.outdated)

            allow("rwx------")
            search.opened()
            clone.until { note == null && clone.listed == listOf("personal/new", SHOP) }
        }

    private companion object {
        const val MAIL = "personal/mail"
        const val SHOP = "personal/shop"
    }
}
