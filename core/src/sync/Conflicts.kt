package no.rosbach.pass.core.sync

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import kotlin.time.Instant

/** The two sides of a conflict: this device and the remote. */
enum class ConflictSide { LOCAL, REMOTE }

/**
 * One side's version of a file in conflict. [id] stands for its content and has no other meaning; it is null when that
 * side has no such file. [changedAt] is when that side last committed a change to it.
 *
 * [renamedTo] is the path of the file that an entry became, when that side renamed it and changed nothing else. So that
 * file has the content from before the change of the other side. It is null for any other entry that is gone, also one
 * that was changed after it was renamed, as that can't be told from a new one.
 */
data class ConflictVersion(val id: String?, val changedAt: Instant, val renamedTo: String? = null) {
    val deleted: Boolean get() = id == null
}

/**
 * A file that both sides changed, and that they now disagree about. [path] is relative to the store, with `/` as the
 * separator.
 *
 * It says which versions the user has seen, so a choice between them can't be applied to others.
 */
data class ConflictedFile(val path: String, val local: ConflictVersion, val remote: ConflictVersion) {
    /** The entry in the file, or null for another file, such as `.gpg-id`. */
    val entry: EntryName?
        get() {
            if (!path.endsWith(ENTRY_SUFFIX)) return null
            return when (val name = EntryName.parse(path.removeSuffix(ENTRY_SUFFIX))) {
                is Outcome.Ok -> name.value
                is Outcome.Err -> null
            }
        }

    private companion object {
        const val ENTRY_SUFFIX = ".gpg"
    }
}
