package no.rosbach.pass.app.health

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.ClonedStore
import no.rosbach.pass.app.store.ClonedStore.Companion.expiredKey
import no.rosbach.pass.app.store.ClonedStore.Companion.testKey
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.cardsim.encryptUnprotected
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.IntegrityCheckFailed
import no.rosbach.pass.core.errors.NotIntegrityProtected
import no.rosbach.pass.core.errors.RecipientRevoked
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.pin.Pin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** With a clone of a store from a real SSH server, and a simulated card. */
@Timeout(30)
class StoreHealthTest {
    @TempDir
    lateinit var directory: Path

    private val clone by lazy { ClonedStore(directory) }
    private lateinit var health: StoreHealth

    @AfterEach
    fun close() = clone.close()

    /** Clones a store with [unprotected] entries, and one that is as it should be. */
    private suspend fun start(
        vararg unprotected: Pair<String, String>,
        recipients: List<TestKey> = listOf(testKey),
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) {
        clone.start(GOOD to "good\n", recipients = recipients)
        for ([path, content] in unprotected) commitUnprotected(path, content, recipients)
        clone.syncNow()
        val clipboard = SecretClipboard(FakeClipboard(), clone.settings.current, clone.scope)
        val copier = EntryCopier(clone.store, clone.card, clipboard, UsageFile(clone.paths), clone.scope)
        health = StoreHealth(clone.store, clone.sync, copier, clone.card, clone.scope + dispatcher, clone.clock)
    }

    /** As another device does. Each char is one byte. */
    private fun commitUnprotected(path: String, content: String, recipients: List<TestKey> = listOf(testKey)) =
        clone.commitFile("$path.gpg", recipients.encryptUnprotected(content.toByteArray(Charsets.ISO_8859_1)))

    private val state get() = health.state.value
    private val unprotected get() = checkNotNull(state.scan).unprotected.map { it.path }

    private suspend fun scan() {
        health.scan()
        clone.until { !state.isScanning }
    }

    private suspend fun scanAndRepair(vararg paths: String) {
        scan()
        health.repair(paths.map(clone::name))
    }

    private val shown: Entry? get() = (state.repair?.phase as? RepairPhase.Shown)?.entry

    /** Waits until the entry at [path] is shown, and what opened it is over. Until then, going back is about that. */
    @IgnorableReturnValue
    private suspend fun awaitShown(path: String): Entry {
        clone.until { state.repair?.name?.path == path && shown != null && state.phase == QuickPhase.Searching }
        return checkNotNull(shown)
    }

    private suspend fun awaitEnd() = clone.until { state.repair == null }

    private fun file(path: String): ByteArray = clone.paths.store.resolve("$path.gpg").readBytes()

    private fun assertWiped(entry: Entry) = assertTrue(entry.password.isNotEmpty() && entry.password.all { it == '\u0000' })

    @Test
    fun `the scan finds each kind of trouble and asks for no PIN`() = runBlocking {
        start("old" to "old\n")
        clone.commitFile("broken.gpg", "garbage".encodeToByteArray())
        clone.commitFile("team/.gpg-id", "${expiredKey.recipient}\n".encodeToByteArray())
        clone.commitFile("team/.gpg-identities", null)
        clone.commitFile(".gpg-identities/team.asc", expiredKey.publicArmored())
        clone.commit("team/mail" to "for the wrong key\n")
        clone.syncNow()
        clone.forgetPin()
        val card = checkNotNull(clone.reader.card)
        clone.reader.card = null
        val used = card.transmitted.size

        scan()

        val scan = assertNotNull(state.scan)
        assertEquals(listOf("old"), scan.unprotected.map { it.path })
        assertEquals(listOf("broken"), scan.malformed.map { it.path })
        assertEquals(listOf("team/mail"), scan.otherRecipients.map { it.path })
        assertEquals(4, scan.entries)
        assertEquals(0, clone.prompts.get())
        assertEquals(used, card.transmitted.size)
        assertEquals(QuickPhase.Searching, state.phase)
    }

    @Test
    fun `a repaired entry can be read as usual, has the same bytes, and the commit says so`() = runBlocking {
        // Not UTF-8, with both kinds of line ends, a CR on its own, and nothing after the last line.
        val content = "p\u00E5ss\u00FFword\r\nlogin: me\n\n\u00FE \r x\r\nlast"
        start(OLD to content)
        assertEquals(NotIntegrityProtected.err(), clone.store.passwords.read(clone.name(OLD)))
        scanAndRepair(OLD)
        val entry = awaitShown(OLD)
        assertTrue(clone.history().none { it.startsWith("Re-encrypt") }, "nothing before the yes")

        health.confirm()
        awaitEnd()

        assertEquals(content, clone.content(OLD))
        assertEquals("Re-encrypt $OLD with integrity protection.", clone.history().first())
        assertEquals(emptyList(), unprotected)
        clone.until { entry.password.all { it == '\u0000' } }
        clone.until { clone.unpushed == 0 }
        scan()
        assertEquals(emptyList(), unprotected)
    }

    @Test
    fun `each entry needs its own yes, and skipping leaves the entry as it was`() = runBlocking {
        start("a" to "a\n", "b" to "b\n", "c" to "c\n")
        val [a, b] = listOf("a", "b").map(::file)
        scanAndRepair("a", "b", "c", GOOD)
        assertEquals(3, state.repair?.names?.size, "one that is protected isn't repaired")
        val first = awaitShown("a")
        health.skip()
        assertWiped(first)

        awaitShown("b")
        health.confirm()
        // Twice does no more than once.
        health.confirm()
        val last = awaitShown("c")
        health.stop()

        assertWiped(last)
        assertNull(state.repair)
        assertContentEquals(a, file("a"))
        assertFalse(b.contentEquals(file("b")))
        assertEquals(listOf("a", "c"), unprotected)
        assertEquals(1, clone.history().count { it.startsWith("Re-encrypt") })
    }

    @Test
    fun `an entry that a sync replaced meanwhile isn't overwritten`() = runBlocking {
        start(OLD to "mine\n")
        scanAndRepair(OLD)
        awaitShown(OLD)
        commitUnprotected(OLD, "theirs\n")
        clone.syncNow()
        val theirs = file(OLD)

        health.confirm()
        clone.until { state.failed.isNotEmpty() }

        assertEquals(mapOf(clone.name(OLD) to EntryChanged(OLD)), state.failed)
        assertEquals(RepairPhase.Closed, state.repair?.phase)
        assertContentEquals(theirs, file(OLD))

        // The user can look at that one, and accept it.
        health.openAgain()
        assertEquals("theirs", awaitShown(OLD).password.concatToString())
        health.confirm()
        awaitEnd()
        assertEquals("theirs\n", clone.content(OLD))
        assertEquals(emptyMap(), state.failed)
    }

    @Test
    fun `an entry that another device has repaired isn't offered`() = runBlocking {
        start(OLD to "old\n", "older" to "older\n")
        scan()
        clone.commit(OLD to "repaired\n")
        clone.syncNow()
        val theirs = file(OLD)

        health.repair(listOf(OLD, "older").map(clone::name))
        awaitShown("older")

        assertEquals(listOf("older"), unprotected)
        assertContentEquals(theirs, file(OLD))
    }

    @Test
    fun `an entry whose integrity check fails isn't repaired`() = runBlocking {
        start(OLD to "old\n")
        scan()
        val tampered = file(GOOD).also { it[it.lastIndex - 30] = (it[it.lastIndex - 30] + 1).toByte() }
        clone.commitFile("$OLD.gpg", tampered)
        clone.syncNow()

        health.repair(listOf(clone.name(OLD)))
        clone.until { state.phase is QuickPhase.Failed }

        assertEquals(IntegrityCheckFailed, (state.phase as QuickPhase.Failed).error)
        assertEquals(listOf(OLD), state.damaged.map { it.path })
        assertEquals(emptyList(), unprotected)
        health.confirm()
        health.openAgain()
        assertEquals(RepairPhase.Closed, state.repair?.phase)
        assertIs<QuickPhase.Failed>(state.phase)
        health.skip()
        health.repair(listOf(clone.name(OLD)))
        assertNull(state.repair)
        scan()
        assertEquals(emptyList(), unprotected, "it has protection, which it doesn't pass")
        assertContentEquals(tampered, file(OLD))
    }

    /** Keeps the next thing that it is to run, after [keepNext], until [runKept]. */
    private class LateDispatcher : CoroutineDispatcher() {
        private val isKeeping = AtomicBoolean()
        private val kept = AtomicReference<Runnable>()

        fun keepNext() = isKeeping.set(true)

        fun runKept() = checkNotNull(kept.getAndSet(null)).run()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (isKeeping.compareAndSet(true, false)) kept.set(block) else Dispatchers.Default.dispatch(context, block)
        }
    }

    @Test
    fun `the question about an expired key stays when the time limit from before it ends late`() = runBlocking {
        val late = LateDispatcher()
        start(OLD to "old\n", recipients = listOf(testKey, expiredKey), dispatcher = late)
        scanAndRepair(OLD)
        val entry = awaitShown(OLD)
        // Confirming stops the time limit first.
        late.keepNext()
        health.confirm()
        clone.until { state.repair?.phase is RepairPhase.ConfirmExpired }
        late.runKept()
        assertIs<RepairPhase.ConfirmExpired>(state.repair?.phase)
        assertEquals("old", entry.password.concatToString())

        health.confirmExpired()
        awaitEnd()
        assertEquals(emptyList(), unprotected)
    }

    @Test
    fun `an expired key is asked about, and a yes counts for the next`() = runBlocking {
        start("a" to "a\n", "b" to "b\n", recipients = listOf(testKey, expiredKey))
        scanAndRepair("a", "b")
        val entry = awaitShown("a")
        health.confirm()
        clone.until { state.repair?.phase is RepairPhase.ConfirmExpired }
        val question = assertIs<RepairPhase.ConfirmExpired>(state.repair?.phase)
        assertEquals(listOf(expiredKey.recipient), question.keys.map { it.spec })
        health.confirm()
        assertEquals(question, state.repair?.phase, "that is another question")
        assertTrue(health.back())
        assertEquals(entry, shown)
        assertEquals("a", entry.password.concatToString())

        health.confirm()
        clone.until { state.repair?.phase is RepairPhase.ConfirmExpired }
        health.confirmExpired()
        awaitShown("b")
        health.confirm()
        awaitEnd()

        assertEquals(emptyList(), unprotected)
        assertEquals("a\n", clone.content("a"))
        assertEquals(emptyMap(), state.failed)
        assertTrue(clone.store.confirmedKeys.isNotEmpty())
    }

    @Test
    fun `a failure stays until it is read, also when the user has gone elsewhere`() = runBlocking {
        val revoked = ClonedStore.revokedKey
        start(OLD to "old\n", recipients = listOf(testKey, revoked))
        val before = file(OLD)
        scanAndRepair(OLD)
        val entry = awaitShown(OLD)

        health.confirm()
        health.hide()
        clone.until { state.failed.isNotEmpty() }

        assertNull(state.repair)
        assertIs<RecipientRevoked>(state.failed.values.single())
        assertContentEquals(before, file(OLD))
        clone.until { entry.password.all { it == '\u0000' } }
        scan()
        assertEquals(1, state.failed.size)
        health.dismissFailures()
        assertEquals(emptyMap(), state.failed)
    }

    @Test
    fun `a repair that git recorded but the files don't have is done, and the next is opened`() = runBlocking {
        start("a" to "a\n", "b" to "b\n")
        scanAndRepair("a", "b")
        awaitShown("a")
        clone.block()
        health.confirm()
        awaitShown("b")

        assertNotNull(clone.sync.changeNote.value)
        assertEquals(emptyMap(), state.failed)
        assertEquals(listOf("b"), unprotected)
        clone.unblock()
        health.confirm()
        awaitEnd()
        assertNull(clone.sync.changeNote.value)
        val commits = listOf("b", "a").map { "Re-encrypt $it with integrity protection." }
        assertEquals(commits, clone.history().take(2))
        assertEquals("a\n", clone.content("a"))
        assertEquals("b\n", clone.content("b"))
    }

    @Test
    fun `what is shown is wiped after 60 seconds, and can be opened again`() = runBlocking {
        start(OLD to "old\n")
        scanAndRepair(OLD)
        val entry = awaitShown(OLD)
        clone.clock.time += 61.seconds
        clone.until { state.repair?.phase == RepairPhase.Closed }
        assertWiped(entry)
        health.confirm()
        assertEquals(RepairPhase.Closed, state.repair?.phase, "it isn't shown")

        health.openAgain()
        awaitShown(OLD)
        assertTrue(health.back())
        assertNull(state.repair)
        assertFalse(health.back())
    }

    @Test
    fun `hiding wipes and ends the repair, and closing the app wipes`() = runBlocking {
        start(OLD to "old\n")
        scanAndRepair(OLD)
        val first = awaitShown(OLD)
        health.hide()
        assertNull(state.repair)
        assertWiped(first)

        health.repair(listOf(clone.name(OLD)))
        val second = awaitShown(OLD)
        clone.scope.coroutineContext.job.cancelAndJoin()
        // What wipes it then may still be at it.
        clone.until { second.password.all { it == '\u0000' } }
        assertEquals(RepairPhase.Closed, state.repair?.phase)
    }

    @Test
    fun `without a remembered PIN it is asked for, and no is no`() = runBlocking {
        start(OLD to "old\n")
        clone.answersPrompts = false
        clone.forgetPin()
        scanAndRepair(OLD)
        clone.until { state.phase is QuickPhase.Pin }
        assertEquals(clone.name(OLD), (state.phase as QuickPhase.Pin).entry)
        assertTrue(health.back())
        assertEquals(RepairPhase.Closed, state.repair?.phase)
        assertEquals(QuickPhase.Searching, state.phase)

        health.openAgain()
        clone.until { state.phase is QuickPhase.Pin }
        (state.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
        awaitShown(OLD)
        assertNull(clone.card.prompt.value)
    }

    @Test
    fun `stopping ends a scan of many entries, and the next one finds them all`() = runBlocking {
        start()
        val old = listOf(testKey).encryptUnprotected("old\n".encodeToByteArray())
        val folder = clone.paths.store.resolve("many").toFile().also { it.mkdir() }
        repeat(1000) { folder.resolve("$it.gpg").writeBytes(old) }
        health.scan()
        assertTrue(state.isScanning, "it doesn't wait for the files")
        health.repair(listOf(clone.name("many/1")))
        assertNull(state.repair)
        health.stop()
        assertFalse(state.isScanning)
        assertNull(state.scan)

        scan()
        assertEquals(1000, unprotected.size)
        assertEquals(1001, state.scan?.entries)
    }

    @Test
    fun `a damaged entry stays marked while its file is the same`() = runBlocking {
        start(OLD to "old\n")
        scan()
        val tampered = file(GOOD).also { it[it.lastIndex - 30] = (it[it.lastIndex - 30] + 1).toByte() }
        clone.commitFile("$OLD.gpg", tampered)
        clone.syncNow()
        health.repair(listOf(clone.name(OLD)))
        clone.until { state.damaged.isNotEmpty() }
        health.stop()

        repeat(2) {
            scan()
            assertEquals(listOf(OLD), state.damaged.map { it.path })
            assertEquals(emptyList(), unprotected)
        }

        clone.commit(OLD to "new\n")
        clone.syncNow()
        scan()
        assertEquals(emptyList(), state.damaged)
    }

    @Test
    fun `an entry that is only opened is still for other recipients, and one that is repaired isn't`() = runBlocking {
        start("a" to "a\n", "b" to "b\n")
        // Everything so far is only for the first of these.
        clone.commitFile(".gpg-identities/1.asc", other.publicArmored())
        clone.commitFile(".gpg-id", "${testKey.recipient}\n${other.recipient}\n".encodeToByteArray())
        clone.settings.update { it.copy(trustedKeys = it.trustedKeys + other.recipient) }.throwIfError()
        clone.syncNow()
        scan()
        fun others() = checkNotNull(state.scan).otherRecipients.map { it.path }
        assertEquals(listOf("a", "b", GOOD), others())
        // Another device protects it, and still only for the first.
        clone.commit("a" to "a\n")
        clone.syncNow()

        health.repair(listOf("a", "b").map(clone::name))
        awaitShown("b")
        assertEquals(listOf("b"), unprotected)
        assertEquals(listOf("a", "b", GOOD), others())
        health.confirm()
        awaitEnd()

        assertEquals(emptyList(), unprotected)
        assertEquals(listOf("a", GOOD), others())
        assertTrue(health.confirmed.isEmpty)
    }

    @Test
    fun `it can be awaited how a repair that the user confirmed went, also after leaving`() = runBlocking {
        start("a" to "a\n")
        scanAndRepair("a")
        awaitShown("a")
        val [held, reached] = CountDownLatch(1) to CompletableDeferred<Unit>()
        val _ = clone.scope.launch(Dispatchers.IO) {
            checkNotNull(clone.store.repository).exclusive { reached.complete(Unit); held.await() }
        }
        reached.await()
        assertTrue(health.confirmed.isEmpty)
        health.confirm()
        health.stop()
        assertFalse(health.confirmed.isEmpty)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { health.confirmed.await() }
        // Another device has replaced it meanwhile.
        clone.paths.store.resolve("a.gpg").writeBytes(file(GOOD))
        held.countDown()

        assertFalse(withTimeout(10.seconds) { waiting.await() })
        assertEquals(1, state.failed.size)
        assertTrue(health.confirmed.isEmpty)
    }

    private companion object {
        const val GOOD = "good"
        val other by lazy { TestKeys.rsa(bits = 1024) }
        const val OLD = "personal/old"
    }
}
