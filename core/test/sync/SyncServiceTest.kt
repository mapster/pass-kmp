package no.rosbach.pass.core.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.ok
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class SyncServiceTest {
    private val clock = TestClock()
    private val remote = FakeRemote()
    private val service = SyncService(remote, clock)
    private val state get() = service.state.value

    private val synced = SyncResult.Synced(pulled = 1, pushed = 2).ok()
    private val unreachable = RemoteUnreachable("git.example.com")
    private val conflict = ConflictedFile(
        "personal/example.com.gpg",
        ConflictVersion("1", clock.now),
        ConflictVersion(id = null, clock.now),
    )
    private val conflicted = SyncResult.Conflicted(listOf(conflict)).ok()
    private val choices = mapOf(conflict to ConflictSide.LOCAL)

    /** Starts [block] at once, and returns when it has finished or has to wait. */
    private fun <T> CoroutineScope.start(block: suspend () -> T): Deferred<T> =
        async(start = CoroutineStart.UNDISPATCHED) { block() }

    @Test
    fun `an unfinished sync from before is an error until it is finished or there is another attempt`() = runBlocking {
        val unfinished = GitIoFailure("sync", "the disk is full")
        val finished = SyncService(remote, clock, unfinished)
        assertEquals(unfinished, finished.state.value.lastError)
        finished.refresh()
        assertEquals(unfinished, finished.state.value.lastError)
        finished.finished()
        assertNull(finished.state.value.lastError)

        val synced = SyncService(remote, clock, unfinished)
        remote.outcome = unreachable.err()
        assertEquals(unreachable.err(), synced.sync())
        synced.finished()
        assertEquals(unreachable, synced.state.value.lastError, "that one is newer")
    }

    // Staleness.

    @Test
    fun `the first syncIfStale syncs, the next within 10 minutes does not, and one after does`() = runBlocking<Unit> {
        assertEquals(synced, service.syncIfStale())

        clock.now += 10.minutes
        assertNull(service.syncIfStale())
        assertEquals(1, remote.calls)

        clock.now += 1.seconds
        assertEquals(synced, service.syncIfStale())
        assertEquals(2, remote.calls)
    }

    @Test
    fun `the caller chooses what is stale`() = runBlocking<Unit> {
        assertNotNull(service.syncIfStale())
        clock.now += 2.minutes

        assertNull(service.syncIfStale(3.minutes))
        assertNotNull(service.syncIfStale(1.minutes))
    }

    @Test
    fun `a failed attempt counts as recent, but sync always runs`() = runBlocking<Unit> {
        remote.outcome = PinEntryCancelled.err()
        assertEquals(PinEntryCancelled.err(), service.syncIfStale())

        assertNull(service.syncIfStale())
        assertEquals(1, remote.calls)

        assertEquals(PinEntryCancelled.err(), service.sync())
        assertEquals(2, remote.calls)
    }

    @Test
    fun `isStale tells whether syncIfStale would sync`() = runBlocking<Unit> {
        assertTrue(service.isStale(3.minutes))
        assertEquals(synced, service.sync())

        clock.now += 3.minutes
        assertFalse(service.isStale(3.minutes))
        assertTrue(service.isStale(2.minutes))
    }

    @Test
    fun `an unattended sync that lacked the PIN is as if it hadn't been tried`() = runBlocking<Unit> {
        remote.outcome = unreachable.err()
        assertEquals(unreachable.err(), service.sync())
        clock.now += 11.minutes
        remote.outcome = PinEntryCancelled.err()
        remote.unpushed = 3.ok()

        assertEquals(PinEntryCancelled.err(), service.syncIfStale(unattended = true))
        assertEquals(SyncState(false, 3, null, unreachable, emptyList()), state)
        assertTrue(service.isStale())
    }

    @Test
    fun `any other error of an unattended sync counts`() = runBlocking<Unit> {
        remote.outcome = unreachable.err()

        assertEquals(unreachable.err(), service.syncIfStale(unattended = true))
        assertEquals(unreachable, state.lastError)
        assertFalse(service.isStale())
    }

    @Test
    fun `sync and resolve count as attempts`() = runBlocking<Unit> {
        assertEquals(synced, service.sync())
        assertNull(service.syncIfStale())

        clock.now += 11.minutes
        assertEquals(synced, service.resolve(choices))
        assertNull(service.syncIfStale())
    }

    @Test
    fun `the age of an attempt is counted from its end`() = runBlocking<Unit> {
        val gate = remote.gateNextCall()
        val first = start { service.sync() }
        clock.now += 11.minutes
        gate.complete(Unit)
        assertEquals(synced, first.await())

        assertNull(service.syncIfStale())
        assertEquals(clock.now, state.lastSynced)
    }

    @Test
    fun `an attempt in the future is stale, as the clock was set back`() = runBlocking<Unit> {
        assertNotNull(service.syncIfStale())
        clock.now -= 1.hours

        assertNotNull(service.syncIfStale())
        assertNull(service.syncIfStale())
        assertEquals(2, remote.calls)
    }

    // Concurrent calls.

    @Test
    fun `two callers at once cause one sync`() = runBlocking<Unit> {
        val gate = remote.gateNextCall()
        val first = start { service.syncIfStale() }
        val second = start { service.syncIfStale() }
        assertFalse(second.isCompleted)
        gate.complete(Unit)

        assertEquals(synced, first.await())
        assertNull(second.await())
        assertEquals(1, remote.calls)
    }

    @Test
    fun `syncIfStale syncs itself when the sync it waited for was cancelled`() = runBlocking<Unit> {
        val gate = remote.gateNextCall()
        val first = start { service.syncIfStale() }
        val second = start { service.syncIfStale() }
        assertEquals(1, remote.calls)
        first.cancelAndJoin()

        assertEquals(synced, second.await())
        assertEquals(2, remote.calls)
        assertFalse(gate.isCompleted)
    }

    @Test
    fun `sync waits for a running one, then runs its own`() = runBlocking<Unit> {
        val firstGate = remote.gateNextCall()
        val secondGate = remote.gateNextCall()
        val first = start { service.sync() }
        val second = start { service.sync() }
        assertEquals(1, remote.calls)

        firstGate.complete(Unit)
        assertEquals(synced, first.await())
        remote.awaitCall(2)
        assertTrue(state.running)

        secondGate.complete(Unit)
        assertEquals(synced, second.await())
        assertFalse(state.running)
    }

    @Test
    fun `resolve waits for a running sync, then runs with the versions that were seen`() = runBlocking<Unit> {
        val gate = remote.gateNextCall()
        val first = start { service.sync() }
        val second = start { service.resolve(choices) }
        assertEquals(1, remote.calls)
        val newer = conflict.copy(remote = ConflictVersion("2", clock.now))
        remote.conflicts = listOf(newer).ok()
        gate.complete(Unit)

        assertEquals(synced, first.await())
        assertEquals(synced, second.await())
        // So the remote can tell that they aren't for what the sync found.
        assertEquals(listOf(null, choices), remote.choices)
        assertEquals(listOf(newer), state.conflicts)
    }

    // State.

    @Test
    fun `the state shows running, then the result`() = runBlocking<Unit> {
        assertEquals(SyncState(false, 0, null, null, emptyList()), state)
        val gate = remote.gateNextCall()
        val sync = start { service.sync() }
        assertEquals(SyncState(true, 0, null, null, emptyList()), state)
        gate.complete(Unit)

        assertEquals(synced, sync.await())
        assertEquals(SyncState(false, 0, clock.now, null, emptyList()), state)
    }

    @Test
    fun `an error keeps the time of the last sync`() = runBlocking<Unit> {
        val syncedAt = clock.now
        assertEquals(synced, service.sync())
        clock.now += 1.minutes
        remote.outcome = unreachable.err()
        assertEquals(unreachable.err(), service.sync())

        assertEquals(SyncState(false, 0, syncedAt, unreachable, emptyList()), state)
    }

    @Test
    fun `a conflict clears the error, and keeps the time of the last sync`() = runBlocking<Unit> {
        val syncedAt = clock.now
        assertEquals(synced, service.sync())
        clock.now += 1.minutes
        remote.outcome = unreachable.err()
        assertEquals(unreachable.err(), service.sync())
        remote.outcome = conflicted
        remote.conflicts = listOf(conflict).ok()
        assertEquals(conflicted, service.sync())

        assertEquals(SyncState(false, 0, syncedAt, null, listOf(conflict)), state)
    }

    @Test
    fun `success clears the error`() = runBlocking<Unit> {
        remote.outcome = unreachable.err()
        assertEquals(unreachable.err(), service.sync())
        remote.outcome = synced
        assertEquals(synced, service.resolve(choices))

        assertEquals(SyncState(false, 0, clock.now, null, emptyList()), state)
    }

    @Test
    fun `the conflicts are those of the remote from the start, and after every outcome`() = runBlocking<Unit> {
        remote.conflicts = listOf(conflict).ok()
        assertEquals(listOf(conflict), SyncService(remote, clock).state.value.conflicts)

        for (outcome in listOf(synced, conflicted, unreachable.err())) {
            for (conflicts in listOf(listOf(conflict), emptyList())) {
                remote.outcome = outcome
                remote.conflicts = conflicts.ok()
                assertEquals(outcome, service.sync())
                assertEquals(conflicts, state.conflicts, "$outcome")
            }
        }
    }

    @Test
    fun `the old conflicts are kept when they can't be found out`() = runBlocking<Unit> {
        remote.conflicts = listOf(conflict).ok()
        assertEquals(conflicted.also { remote.outcome = it }, service.sync())
        remote.conflicts = GitIoFailure("conflicts", "detail").err()
        assertEquals(synced.also { remote.outcome = it }, service.sync())

        assertEquals(listOf(conflict), state.conflicts)
    }

    // Cancellation.

    @Test
    fun `cancelling resets running, and does not count as an attempt`() = runBlocking<Unit> {
        val _ = remote.gateNextCall()
        val sync = start { service.sync() }
        assertTrue(state.running)
        remote.unpushed = 3.ok()
        remote.conflicts = listOf(conflict).ok()
        sync.cancelAndJoin()

        assertTrue(sync.isCancelled)
        assertEquals(SyncState(false, 3, null, null, listOf(conflict)), state)
        assertEquals(synced, service.syncIfStale())
    }

    @Test
    fun `cancelling a caller that waits leaves the running sync alone`() = runBlocking<Unit> {
        val gate = remote.gateNextCall()
        val first = start { service.sync() }
        val second = start { service.sync() }
        second.cancelAndJoin()
        assertTrue(state.running)
        gate.complete(Unit)

        assertEquals(synced, first.await())
        assertFalse(state.running)
        assertEquals(1, remote.calls)
    }

    // Unpushed commits.

    @Test
    fun `the unpushed commits are counted from the start`() {
        remote.unpushed = 4.ok()

        assertEquals(4, SyncService(remote, clock).state.value.unpushed)
    }

    @Test
    fun `refresh recounts, and changes nothing else`() = runBlocking<Unit> {
        remote.outcome = conflicted
        remote.conflicts = listOf(conflict).ok()
        assertEquals(conflicted, service.sync())
        val before = state
        remote.unpushed = 2.ok()
        service.refresh()

        assertEquals(before.copy(unpushed = 2), state)
    }

    @Test
    fun `every outcome recounts`() = runBlocking<Unit> {
        for ([i, outcome] in listOf(synced, conflicted, unreachable.err()).withIndex()) {
            remote.outcome = outcome
            remote.unpushed = (i + 1).ok()
            assertEquals(outcome, service.sync())
            assertEquals(i + 1, state.unpushed)
        }
    }

    @Test
    fun `a failed count keeps the old number`() = runBlocking<Unit> {
        remote.unpushed = 2.ok()
        service.refresh()
        remote.unpushed = GitIoFailure("unpushed commits", "detail").err()
        service.refresh()
        assertEquals(2, state.unpushed)

        assertEquals(synced, service.sync())
        assertEquals(2, state.unpushed)
    }

    @Test
    fun `an older count does not replace a newer one`() {
        val counted = CountDownLatch(1)
        val release = CountDownLatch(1)
        remote.unpushed = 1.ok()
        remote.afterNextCount = {
            counted.countDown()
            release.await()
        }
        val older = thread { service.refresh() }
        assertTrue(counted.await(10, TimeUnit.SECONDS))
        remote.unpushed = 2.ok()
        val newer = thread { service.refresh() }
        while (newer.state != Thread.State.BLOCKED && newer.state != Thread.State.TERMINATED) Thread.onSpinWait()
        release.countDown()
        older.join()
        newer.join()

        assertEquals(2, state.unpushed)
    }

    private class TestClock : Clock {
        var now = Instant.parse("2026-01-02T03:04:05Z")

        override fun now() = now
    }

    /** Answers with [outcome], once the gate for the call is open. */
    private class FakeRemote : StoreRemote {
        var outcome: Outcome<SyncResult, SyncError> = SyncResult.Synced(pulled = 1, pushed = 2).ok()

        @Volatile
        var unpushed: Outcome<Int, GitIoFailure> = 0.ok()

        /** What is in conflict, whatever [outcome] says. */
        @Volatile
        var conflicts: Outcome<List<ConflictedFile>, GitIoFailure> = emptyList<ConflictedFile>().ok()

        /** Runs once, between a count and its return. */
        @Volatile
        var afterNextCount: (() -> Unit)? = null

        /** The choices of each call, null for a [sync]. */
        val choices = mutableListOf<Map<ConflictedFile, ConflictSide>?>()
        val calls get() = choices.size

        private val gates = ArrayDeque<CompletableDeferred<Unit>>()
        private val started = List(6) { CompletableDeferred<Unit>() }

        /** Holds back the next call that has no gate yet, until the gate is completed. */
        fun gateNextCall() = CompletableDeferred<Unit>().also { gates.addLast(it) }

        /** Waits until call [number], counted from 1, has started. */
        suspend fun awaitCall(number: Int) = started[number - 1].await()

        override suspend fun sync() = answer(null)

        override suspend fun resolve(choices: Map<ConflictedFile, ConflictSide>) = answer(choices)

        private suspend fun answer(given: Map<ConflictedFile, ConflictSide>?): Outcome<SyncResult, SyncError> {
            choices += given
            val _ = started[calls - 1].complete(Unit)
            gates.removeFirstOrNull()?.await()
            return outcome
        }

        override fun conflicts(): Outcome<List<ConflictedFile>, GitIoFailure> = conflicts

        override fun conflictVersion(file: ConflictedFile, side: ConflictSide): Outcome<Ciphertext?, GitIoFailure> =
            error("not used")

        override fun unpushedCommits(): Outcome<Int, GitIoFailure> {
            val count = unpushed
            val hook = afterNextCount
            afterNextCount = null
            hook?.invoke()
            return count
        }
    }
}
