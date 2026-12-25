package no.rosbach.pass.app.store

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll

/** The changes to the store that the user has said yes to, while they go on. Quitting waits for them. */
internal class ConfirmedChanges {
    private val lock = Any()
    private val going = mutableSetOf<CompletableDeferred<Boolean>>()

    val isEmpty: Boolean get() = synchronized(lock) { going.isEmpty() }

    /** One goes on from now, until the result is completed with whether it was made. */
    fun begin(): CompletableDeferred<Boolean> {
        val change = CompletableDeferred<Boolean>()
        val _ = synchronized(lock) { going.add(change) }
        val _ = change.invokeOnCompletion { synchronized(lock) { going -= change } }
        return change
    }

    /** Waits for those that go on now, and returns whether all of them were made. */
    suspend fun await(): Boolean = synchronized(lock) { going.toList() }.awaitAll().all { it }
}
