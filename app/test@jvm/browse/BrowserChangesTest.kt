package no.rosbach.pass.app.browse

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.store.ClonedStore
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.InvalidEntryName
import no.rosbach.pass.core.errors.NameTooSimilar
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Renaming and deleting, which take a clone. The rest is in `BrowserTest`. */
@Timeout(30)
class BrowserChangesTest {
    @TempDir
    lateinit var directory: Path

    private val clone by lazy { ClonedStore(directory) }
    private lateinit var browser: Browser

    @AfterEach
    fun close() = clone.close()

    private suspend fun start(vararg entries: String = arrayOf(MAIL, SHOP)) {
        clone.start(*entries.map { it to "secret of $it\n" }.toTypedArray())
        val clipboard = SecretClipboard(FakeClipboard(), clone.settings.current, clone.scope)
        val copier = EntryCopier(clone.store, clone.card, clipboard, UsageFile(clone.paths), clone.scope)
        browser = Browser(clone.store, clone.sync, copier, clone.card, clone.scope)
    }

    private val changing get() = browser.changing.value
    private val failure get() = browser.failedChange.value
    private val selected get() = browser.state.value.selected?.path

    private fun select(path: String) = browser.select(clone.name(path))

    /** Waits until the question is gone, or has an error. */
    private suspend fun awaitDone() = clone.until { changing?.isBusy != true }

    private suspend fun rename(to: String) {
        browser.askRename()
        browser.confirmRename(to)
        awaitDone()
    }

    private suspend fun unlock() {
        browser.unlock()
        clone.until { browser.state.value.entry != null }
    }

    @Test
    fun `renaming selects the new name`() = runBlocking {
        start()
        select(MAIL)
        browser.askRename()
        assertEquals(ChangeState.Renaming(clone.name(MAIL), isBusy = false, error = null), changing)
        browser.confirmRename(" work / new ")
        awaitDone()

        assertNull(changing)
        clone.until { selected == "work/new" }
        assertEquals(listOf(SHOP, "work/new"), clone.listed)
        assertEquals("secret of $MAIL\n", clone.content("work/new"))
        clone.until { "work/new" in clone.pushed() }
        assertFalse(MAIL in clone.pushed())
        assertEquals("work/new", selected, "also after the sync")
    }

    @Test
    fun `renaming to a name that is taken changes nothing`() = runBlocking {
        start()
        select(MAIL)
        val before = clone.history()
        rename(SHOP)

        val state = assertIs<ChangeState.Renaming>(changing)
        assertEquals(EntryAlreadyExists(SHOP), state.error)
        assertEquals(listOf(MAIL, SHOP), clone.listed)
        assertEquals(before, clone.history())
        assertEquals(MAIL, selected)

        browser.confirmRename("a//b")
        assertIs<InvalidEntryName>(assertIs<ChangeState.Renaming>(changing).error)
        browser.confirmRename("work/new")
        clone.until { changing == null && selected == "work/new" }
    }

    @Test
    fun `a name that isn't changed is no change, also one that is stored as NFD`() = runBlocking {
        val stored = Normalizer.normalize("personal/café", Normalizer.Form.NFD)
        start(stored, SHOP)
        val before = clone.history()
        select(stored)
        rename(stored)
        assertNull(changing)
        assertEquals(before, clone.history())

        // It can't become NFC here, and the words for that make sense.
        val composed = Normalizer.normalize(stored, Normalizer.Form.NFC)
        rename(composed)
        val error = assertIs<NameTooSimilar>(assertIs<ChangeState.Renaming>(changing).error)
        assertContains(error.message(), "some computers can't tell them apart")

        browser.confirmRename("work/café")
        clone.until { selected == Normalizer.normalize("work/café", Normalizer.Form.NFC) }
    }

    @Test
    fun `deleting an entry deselects it`() = runBlocking {
        start()
        select(MAIL)
        unlock()
        val entry = assertNotNull(browser.state.value.entry)
        browser.askDelete()
        assertEquals(ChangeState.Deleting(clone.name(MAIL), isBusy = false, error = null), changing)
        assertEquals(listOf(MAIL, SHOP), clone.listed, "nothing yet")
        browser.confirmDelete()
        clone.until { changing == null && selected == null }

        assertEquals(listOf(SHOP), clone.listed)
        assertEquals('\u0000', entry.password.first())
        clone.until { clone.pushed() == listOf(SHOP) }
    }

    @Test
    fun `deleting an entry that changed since the question fails`() = runBlocking {
        for (isUnlocked in listOf(false, true)) {
            if (!isUnlocked) start() else unlock()
            if (!isUnlocked) select(MAIL)
            browser.askDelete()
            // The version is read in the background when the entry is locked.
            if (!isUnlocked) browser.awaitVersion()
            clone.commit(MAIL to "theirs $isUnlocked\n")
            clone.syncNow()
            browser.confirmDelete()
            awaitDone()

            assertEquals(EntryChanged(MAIL), assertIs<ChangeState.Deleting>(changing).error)
            assertContains(clone.listed, MAIL)
            assertEquals("theirs $isUnlocked\n", clone.content(MAIL))
            browser.cancelChange()
            assertNull(changing)
        }
    }

    @Test
    fun `a deletion that was confirmed is done, also when the window is closed at once`() = runBlocking {
        start()
        select(MAIL)
        browser.askDelete()
        browser.confirmDelete()
        browser.hide()
        assertNull(changing)
        clone.until { selected == null && clone.listed == listOf(SHOP) }

        // And another change can be made after it.
        select(SHOP)
        clone.until { browser.askRename(); changing != null }
        browser.confirmRename("work/new")
        browser.hide()
        clone.until { selected == "work/new" }
    }

    /** Confirms a deletion of [MAIL] that will fail, calls [leave] while it goes on, and lets it end. */
    private suspend fun failToDelete(leave: () -> Unit) {
        select(MAIL)
        browser.askDelete()
        browser.awaitVersion()
        val held = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        val holding = clone.scope.launch {
            checkNotNull(clone.store.repository).exclusive { reached.complete(Unit); held.await() }
        }
        reached.await()
        browser.confirmDelete()
        leave()
        // Something else changes it before the deletion gets that far.
        val file = clone.paths.store.resolve("$MAIL.gpg")
        val content = file.readBytes()
        file.writeBytes(content + 1)
        held.countDown()
        holding.join()
        clone.until { failure != null || changing?.isBusy == false }
        file.writeBytes(content)
    }

    @Test
    fun `a confirmed deletion that fails after the question was left is told about until it is dismissed`() =
        runBlocking {
            start()
            for (leave in listOf(browser::hide, { select(SHOP) }, browser::cancelChange)) {
                failToDelete(leave)
                assertNull(changing)
                assertEquals(ChangeState.Deleting(clone.name(MAIL), false, EntryChanged(MAIL)), failure)
                browser.hide()
                select(SHOP)
                assertNotNull(failure)
                browser.dismissFailure()
                assertNull(failure)
            }
        }

    @Test
    fun `a failure that the question shows is kept when that is left, but not when it is cancelled`() = runBlocking {
        start()
        failToDelete {}
        assertNotNull(changing)
        assertNull(failure)
        browser.cancelChange()
        assertNull(failure)

        failToDelete {}
        browser.hide()
        assertNull(changing)
        assertNotNull(failure)
        browser.dismissFailure()

        // This one was never tried.
        select(MAIL)
        browser.askRename()
        browser.confirmRename("a//b")
        select(SHOP)
        assertNull(failure)
    }

    @Test
    fun `a failure is told about until the next change works, whoever makes that`() = runBlocking {
        start()
        failToDelete { select(SHOP) }
        rename(MAIL)
        assertNotNull(failure, "that didn't work")
        browser.confirmRename("work/new")
        clone.until { failure == null && selected == "work/new" }

        failToDelete(browser::hide)
        assertNotNull(failure)
        clone.sync.change { it.delete(clone.name("work/new"), it.versionOf(clone.name("work/new")).throwIfError()) }
            .throwIfError()
        clone.until { failure == null }
    }

    @Test
    fun `another selection, hiding and cancelling end the question`() = runBlocking {
        start()
        val ways = listOf(browser::cancelChange, browser::hide, { select(SHOP) })
        for (end in ways) for (ask in listOf(browser::askRename, browser::askDelete)) {
            select(MAIL)
            ask()
            assertNotNull(changing)
            end()
            assertNull(changing)
            browser.confirmDelete()
            browser.confirmRename("work/new")
            assertNull(changing)
        }
        select(MAIL)
        browser.select(null)
        browser.askRename()
        browser.askDelete()
        assertNull(changing, "nothing is selected")
        assertEquals(listOf(MAIL, SHOP), clone.listed)
    }

    @Test
    fun `a rename or deletion that is recorded, but whose files can't follow, is no error to try again after`() =
        runBlocking {
            for (isDeletion in listOf(false, true)) {
                if (!isDeletion) start()
                select(if (isDeletion) SHOP else MAIL)
                clone.block()
                if (isDeletion) {
                    browser.askDelete()
                    browser.confirmDelete()
                } else {
                    browser.askRename()
                    browser.confirmRename("work/new")
                }
                clone.until { changing == null && clone.sync.changeNote.value != null }
                clone.unblock()
                clone.syncNow()
                assertNull(clone.sync.changeNote.value)
                assertEquals(if (isDeletion) listOf("work/new") else listOf(SHOP, "work/new"), clone.listed)
            }
        }

    /** The entries that are remembered for the site, which [MAIL] is from the start. */
    private fun remembered() = clone.associations.of(SITE).map { it.path }

    private suspend fun startRemembering() {
        start()
        clone.associations.remember(SITE, clone.name(MAIL)).throwIfError()
        select(MAIL)
    }

    @Test
    fun `a site follows its entry to the new name, and is forgotten with it`() = runBlocking {
        startRemembering()
        rename("work/new")
        assertEquals(listOf("work/new"), remembered())

        clone.until { selected == "work/new" }
        browser.askDelete()
        browser.confirmDelete()
        awaitDone()
        assertEquals(emptyList(), remembered())
    }

    @Test
    fun `a site stays with its entry when that isn't renamed or deleted`() = runBlocking {
        startRemembering()
        rename(SHOP)
        assertIs<ChangeState.Renaming>(changing)
        assertEquals(listOf(MAIL), remembered())

        browser.cancelChange()
        failToDelete { select(SHOP) }
        assertEquals(listOf(MAIL), remembered())
    }

    @Test
    fun `a site follows also when the files can't yet`() = runBlocking {
        startRemembering()
        clone.block()
        rename("work/new")
        assertNotNull(clone.sync.changeNote.value)

        assertEquals(listOf("work/new"), remembered())
        clone.unblock()
    }

    private companion object {
        val SITE = FillTarget.Website("example.com", isSecure = true, AppId("com.example.browser", AppId.UNKNOWN))
        const val MAIL = "personal/mail.example"
        const val SHOP = "personal/shop.example"
    }
}
