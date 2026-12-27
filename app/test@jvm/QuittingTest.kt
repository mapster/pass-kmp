package no.rosbach.pass.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.store.ClonedStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** With a real store, and an app that only counts. */
@Timeout(60)
class QuittingTest {
    @TempDir
    lateinit var directory: Path

    private val clone by lazy { ClonedStore(directory) }

    /** The one thread that a UI has. */
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val uiScope = CoroutineScope(SupervisorJob() + ui)

    private class CountingApp : QuittingApp {
        override var main: MainModel? = null
        override var isMainOpen = false
        override var canAsk = true
        override var isQuitWanted = false
        var opened = 0
        var quits = 0

        override fun openMain() {
            opened++
        }

        override fun onQuit() {
            quits++
        }
    }

    private val app = CountingApp()
    private val quitting = Quitting(uiScope, app)

    @AfterEach
    fun close() {
        uiScope.cancel()
        ui.close()
        clone.close()
    }

    private suspend fun start(): MainModel {
        clone.start(MAIL to "secret\n", SHOP to "secret\n")
        val secrets = SecretClipboard(FakeClipboard(), clone.settings.current, clone.scope)
        val copier = EntryCopier(clone.store, clone.card, secrets, UsageFile(clone.paths), clone.scope)
        val browser = Browser(clone.store, clone.sync, copier, clone.card, clone.scope)
        return MainModel(
            clone.store, clone.sync, browser, copier, clone.settings, clone.card, secrets, clone.scope,
        ).also { app.main = it }
    }

    /** Whether it says that the app goes on. */
    private suspend fun ask(): Boolean = withContext(ui) { quitting.ask() }
    private suspend fun quit() = withContext(ui) { quitting.quit() }

    /** Keeps every change to the store waiting until the latch is let go. */
    private suspend fun holdChanges(): CountDownLatch {
        val held = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        val _ = clone.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            checkNotNull(clone.store.repository).exclusive {
                reached.complete(Unit)
                held.await()
            }
        }
        reached.await()
        return held
    }

    private suspend fun MainModel.delete(path: String) {
        browser.select(clone.name(path))
        browser.askDelete()
        browser.awaitVersion()
        browser.confirmDelete()
        check(isChanging)
    }

    @Test
    fun `without a store, or without a draft, it quits at once and only once`() = runBlocking {
        assertFalse(ask())
        assertEquals(1, app.quits)
        val _ = start()
        assertFalse(ask())
        quit()
        assertEquals(1, app.quits)
        assertEquals(0, app.opened)
    }

    @Test
    fun `a changed draft is asked about, and quitting goes on once that is discarded`() = runBlocking {
        val main = start()
        assertTrue(main.editor.create(null))
        main.editor.change { it.copy(name = "personal/new") }
        assertTrue(ask())
        assertEquals(listOf(0, 1), listOf(app.quits, app.opened))
        assertTrue(app.isQuitWanted)

        // What the main window does with the answer.
        main.editor.discard()
        quit()
        assertEquals(1, app.quits)
    }

    @Test
    fun `a draft without changes is only asked about while its fields may have some`() = runBlocking {
        val main = start()
        assertTrue(main.editor.create(null))
        app.isMainOpen = true
        assertTrue(ask())
        assertTrue(app.isQuitWanted)

        app.isMainOpen = false
        assertFalse(ask())
        assertEquals(1, app.quits)
    }

    @Test
    fun `an app that can't ask quits with the draft`() = runBlocking {
        val main = start()
        assertTrue(main.editor.create(null))
        main.editor.change { it.copy(name = "personal/new") }
        app.canAsk = false
        assertFalse(ask())
        assertEquals(1, app.quits)
    }

    @Test
    fun `a deletion that was said yes to is made before it quits`() = runBlocking {
        val main = start()
        val held = holdChanges()
        main.delete(MAIL)
        assertTrue(ask())
        // Again, by an impatient user.
        assertTrue(ask())
        quit()
        assertEquals(0, app.quits)

        held.countDown()
        clone.until { app.quits == 1 }
        assertEquals(listOf(SHOP), clone.listed)
        assertEquals(0, app.opened)
    }

    @Test
    fun `when that fails, the app goes on and shows why`() = runBlocking {
        val main = start()
        val held = holdChanges()
        main.delete(MAIL)
        // Another device was faster, so this isn't the version that the user saw.
        app.isQuitWanted = true
        quit()
        clone.paths.store.resolve("$MAIL.gpg").toFile().writeText("changed")
        held.countDown()
        clone.until { app.opened == 1 }
        assertEquals(0, app.quits)
        assertFalse(app.isQuitWanted)
        assertTrue(main.browser.changing.value != null || main.browser.failedChange.value != null)

        // It can still be quit.
        main.browser.cancelChange()
        assertFalse(ask())
        assertEquals(1, app.quits)
    }

    private companion object {
        const val MAIL = "personal/mail"
        const val SHOP = "personal/shop"
    }
}
