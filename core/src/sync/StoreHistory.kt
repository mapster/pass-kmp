package no.rosbach.pass.core.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.ok

/** Records the changes to a store's files. */
interface StoreHistory {
    /**
     * Runs [block] while nothing else changes the store's files. It may block, as it runs on `Dispatchers.IO`.
     *
     * Once started, [block] runs to its end even when the caller is cancelled, so a change and its commit in the same
     * block stay together. It isn't reentrant: [block] must not wait for another call to this.
     */
    suspend fun <T> exclusive(block: Scope.() -> T): T

    /** What can only be done inside [exclusive]. Not to be used after the block has ended. */
    interface Scope {
        /** Records everything that has changed in the store. Does nothing when nothing has. */
        fun commit(message: String): Outcome<Unit, GitIoFailure>
    }
}

/** For a store without history: commits do nothing. All such stores share one lock. */
object NoHistory : StoreHistory {
    private val mutex = Mutex()

    private object NoCommits : StoreHistory.Scope {
        override fun commit(message: String): Outcome<Unit, GitIoFailure> = Unit.ok()
    }

    override suspend fun <T> exclusive(block: StoreHistory.Scope.() -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { NoCommits.block() } }
}
