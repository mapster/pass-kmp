package no.rosbach.pass.core.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.ENTRY_SUFFIX
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ChangeError
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.StoreMoveError
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok

/** What a file is to become. [path] is relative to the store, with `/`. [content] is null for a deletion. */
class FileChange(val path: String, val content: Ciphertext?)

/** Makes and records the changes to a store's files. */
interface StoreHistory {
    /**
     * Runs [block] while nothing else changes the store's files. It may block, as it runs on `Dispatchers.IO`.
     *
     * Once started, [block] runs to its end even when the caller is cancelled, so what it looks at and the change it
     * makes stay together. It isn't reentrant: [block] must not wait for another call to this.
     */
    suspend fun <T> exclusive(block: Scope.() -> T): T

    /** What can only be done inside [exclusive]. Not to be used after the block has ended. */
    interface Scope {
        /**
         * Makes [changes], all or none, and records them as one commit. Files that changed in any other way are never
         * part of it. When this gives what the last commit has, there is no new one.
         *
         * [relyingOn] are paths that must be as in the last commit, or missing in both, or this is [NotChanged]. It is
         * that too when a file in [changes] was changed by something else since the last commit.
         *
         * On `GitIoFailure` the change **was recorded**, and won't be undone, but the files may not have it yet. They
         * get it before the next [exclusive] block, or when the store is opened again. Until then, reading a file may
         * give its old content, and no other change can be made.
         */
        fun change(
            message: String,
            changes: List<FileChange>,
            relyingOn: List<String> = emptyList(),
        ): Outcome<Unit, ChangeError>
    }
}

/**
 * For tests, and a store that no one shares: makes the changes with [store], without a history. So it can't tell
 * whether what a change relies on is as it was. A change is of one entry, or renames one.
 */
class PlainFiles(private val store: PasswordStore) : StoreHistory {
    private val mutex = Mutex()

    private val scope = object : StoreHistory.Scope {
        override fun change(
            message: String,
            changes: List<FileChange>,
            relyingOn: List<String>,
        ): Outcome<Unit, ChangeError> {
            val single = changes.singleOrNull()
            return if (single != null) changeOne(single) else rename(changes)
        }
    }

    private fun changeOne(change: FileChange): Outcome<Unit, NotChanged> {
        val name = nameOf(change).ifError { return it.err() }
        val content = change.content
        return if (content != null) store.write(name, content).ifError { return NotChanged(it.detail).err() }.ok()
        else store.delete(name).ifError { error ->
            return when (error) {
                is EntryNotFound -> NotChanged("there is no such file")
                is StoreIoFailure -> NotChanged(error.detail)
            }.err()
        }.ok()
    }

    private fun rename(changes: List<FileChange>): Outcome<Unit, NotChanged> {
        val from = changes.singleOrNull { it.content == null }
        val to = changes.singleOrNull { it.content != null }
        require(changes.size == 2 && from != null && to != null) { "neither one entry nor a rename" }
        val [source, target] = listOf(from, to).map { change -> nameOf(change).ifError { return it.err() } }
        val current = store.read(source).ifError { return NotChanged("the entry can't be read").err() }
        require(current.bytes.contentEquals(to.content?.bytes)) { "a rename can't change the content" }
        return store.move(source, target).ifError { return NotChanged(it.reason()).err() }.ok()
    }

    private fun StoreMoveError.reason(): String = when (this) {
        is EntryNotFound -> "there is no such file"
        is EntryAlreadyExists -> "something is in the way"
        is StoreIoFailure -> detail
    }

    private fun nameOf(change: FileChange): Outcome<EntryName, NotChanged> {
        if (!change.path.endsWith(ENTRY_SUFFIX)) return NotChanged("the file is not an entry").err()
        return EntryName.parse(change.path.removeSuffix(ENTRY_SUFFIX))
            .ifError { return NotChanged(it.reason).err() }.ok()
    }

    override suspend fun <T> exclusive(block: StoreHistory.Scope.() -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { scope.block() } }
}

/** For a store whose clone can't be opened: every change is [NotChanged], with [reason]. */
class NoChanges(private val reason: String) : StoreHistory {
    private val mutex = Mutex()

    private val scope = object : StoreHistory.Scope {
        override fun change(
            message: String,
            changes: List<FileChange>,
            relyingOn: List<String>,
        ): Outcome<Unit, ChangeError> = NotChanged(reason).err()
    }

    override suspend fun <T> exclusive(block: StoreHistory.Scope.() -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { scope.block() } }
}
