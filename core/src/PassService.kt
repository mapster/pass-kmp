package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.errors.DeleteEntryError
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.MoveEntryError
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.errors.ReadEntryError
import no.rosbach.pass.core.errors.SaveError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.WriteEntryError
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.StoreHistory
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * Reads the entries of [store], encrypted with [crypto]. Every change is made by [history], which records it.
 *
 * On [GitIoFailure] a change **was recorded**, and only the files don't have it yet. They get it before the next
 * change, sync or start of the app, so it must not be made again. Until then, reading may give what was there before.
 * On any other error nothing was changed.
 */
class PassService(
    private val store: PasswordStore,
    private val crypto: EntryCrypto,
    private val history: StoreHistory,
    private val clock: Clock = Clock.System,
) {
    /** All entries, and the directories that can't be read. An error only when the store's root can't be read. */
    fun list(): Outcome<StoreListing, StoreIoFailure> = store.list()

    /** `false` also for a symlinked entry file and for a name that isn't inside the store, as for [read]. */
    fun exists(name: EntryName): Boolean = store.exists(name)

    /**
     * Decrypts and parses an entry. A message without integrity protection is an error unless [allowUnprotected],
     * which is only for repairing it. The caller clears the returned entry when done.
     *
     * String exposure: the decrypted bytes are zeroed here, but the entry keeps all lines except the password as
     * `String`s, which [Entry.clear] can't wipe. See [Entry].
     */
    suspend fun read(name: EntryName, allowUnprotected: Boolean = false): Outcome<Entry, ReadEntryError> {
        val ciphertext = store.read(name).ifError { return it.err() }
        return crypto.decrypt(ciphertext, allowUnprotected).ifError { return it.err() }
            .use { plaintext -> Entry.parse(plaintext).ok() }
    }

    /**
     * Finds entries that lack integrity protection or can't be parsed as encrypted messages. Judges by the packets
     * only, so it needs no card. An entry deleted during the scan is left out, and what can't be read is reported in
     * the result. An error only when the store's root can't be read.
     */
    fun scanIntegrity(): Outcome<IntegrityScan, StoreIoFailure> {
        val unprotected = mutableListOf<EntryName>()
        val malformed = mutableListOf<EntryName>()
        val listing = store.list().ifError { return it.err() }
        val unreadable = listing.unreadable.toMutableList()
        for (name in listing.names) {
            val ciphertext = store.read(name).ifError { error ->
                when (error) {
                    is EntryNotFound -> Unit
                    is StoreIoFailure -> unreadable += name.path + ENTRY_SUFFIX
                }
                continue
            }
            when (val isProtected = crypto.isIntegrityProtected(ciphertext)) {
                is Outcome.Ok -> if (!isProtected.value) unprotected += name
                is Outcome.Err -> malformed += name
            }
        }
        return IntegrityScan(unprotected, malformed, unreadable.sorted()).ok()
    }

    /**
     * Encrypts [entry] to the recipients that apply to [name] and stores it, replacing any existing entry. Expired
     * recipient keys are an error unless [allowExpiredRecipients]. The caller still owns [entry].
     *
     * It is a [StoreIoFailure] when a `.gpg-id` that could apply to the entry isn't as in the last commit, since that
     * could change who can read it.
     */
    suspend fun write(
        name: EntryName,
        entry: Entry,
        allowExpiredRecipients: Boolean = false,
    ): Outcome<Unit, WriteEntryError> {
        var recipients = store.recipientsFor(name).ifError { return it.err() }
        while (true) {
            val encryptedTo = recipients
            val ciphertext = entry.toBytes()
                .use { plaintext -> crypto.encrypt(plaintext, encryptedTo, allowExpiredRecipients) }
                .ifError { return it.err() }
            // Null when a sync has changed the recipients since they were read, so the entry must be encrypted again.
            val saved: Outcome<Unit, WriteEntryError>? = history.exclusive {
                recipients = store.recipientsFor(name).ifError { return@exclusive it.err() }
                if (recipients == encryptedTo) save(name, ciphertext) else null
            }
            if (saved != null) return saved
        }
    }

    private fun StoreHistory.Scope.save(name: EntryName, ciphertext: Ciphertext): Outcome<Unit, WriteEntryError> {
        val message =
            if (store.exists(name)) "Edit password for ${name.path} using passkmp."
            else "Add given password for ${name.path} to store."
        return save(message, listOf(FileChange(name.file, ciphertext)), relyingOn = name.gpgIds())
    }

    /** Deletes the entry. */
    suspend fun delete(name: EntryName): Outcome<Unit, DeleteEntryError> = history.exclusive {
        if (!store.exists(name)) return@exclusive EntryNotFound(name.path).err()
        save("Remove ${name.path} from store.", listOf(FileChange(name.file, content = null)))
    }

    /**
     * Renames [from] to [to], refusing to overwrite. The entry isn't encrypted again, so it keeps its recipients also
     * when others apply to [to].
     */
    suspend fun move(from: EntryName, to: EntryName): Outcome<Unit, MoveEntryError> = history.exclusive {
        if (!store.exists(from)) return@exclusive EntryNotFound(from.path).err()
        if (store.exists(to)) return@exclusive EntryAlreadyExists(to.path).err()
        val content = store.read(from).ifError { error ->
            return@exclusive when (error) {
                is EntryNotFound -> error.err()
                is StoreIoFailure -> error.err()
            }
        }
        val changes = listOf(FileChange(from.file, content = null), FileChange(to.file, content))
        save("Rename ${from.path} to ${to.path}.", changes, relyingOn = to.gpgIds())
    }

    private fun StoreHistory.Scope.save(
        message: String,
        changes: List<FileChange>,
        relyingOn: List<String> = emptyList(),
    ): Outcome<Unit, SaveError> = change(message, changes, relyingOn).ifError { error ->
        return when (error) {
            is NotChanged -> StoreIoFailure("save", error.detail).err()
            is GitIoFailure -> error.err()
        }
    }.ok()

    private val EntryName.file: String get() = path + ENTRY_SUFFIX

    /** Each `.gpg-id` that could apply to the entry, whether it exists or not: in its folder, and in all above. */
    private fun EntryName.gpgIds(): List<String> =
        generateSequence(parent) { it.substringBeforeLast('/', "").ifEmpty { null } }
            .map { "$it/$GPG_ID" }.toList() + GPG_ID

    /** Key health of every recipient in the store's `.gpg-id` files, once each. */
    fun keyHealth(warnWithin: Duration = 60.days): Outcome<List<KeyHealth>, StoreIoFailure> =
        store.allRecipientSets().map { sets -> crypto.keyHealth(sets.flatten().distinct(), clock.now(), warnWithin) }
}

/**
 * Entries that need attention: [unprotected] ones can be repaired by re-encrypting, and [malformed] ones aren't
 * messages that can be read. [unreadable] are the store-relative paths of the directories and entry files (with
 * `.gpg`) that the filesystem wouldn't let us read, sorted, so nothing is known about what is in them.
 */
data class IntegrityScan(
    val unprotected: List<EntryName>,
    val malformed: List<EntryName>,
    val unreadable: List<String>,
)
