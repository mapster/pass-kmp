package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.errors.DeleteEntryError
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.MoveEntryError
import no.rosbach.pass.core.errors.ReadEntryError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.WriteEntryError
import no.rosbach.pass.core.sync.NoHistory
import no.rosbach.pass.core.sync.StoreHistory
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * Reads and writes the entries of [store], encrypted with [crypto]. Every change is committed to [history], together
 * with any earlier change whose commit failed.
 */
class PassService(
    private val store: PasswordStore,
    private val crypto: EntryCrypto,
    private val history: StoreHistory = NoHistory,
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
     * On [GitIoFailure] the entry **was saved**, and only the commit failed. The next commit or sync picks it up. On
     * any other error nothing was saved.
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
        store.write(name, ciphertext).ifError { return it.err() }
        return commit(message)
    }

    /**
     * Deletes the entry. On [GitIoFailure] it **was deleted**, and only the commit failed. The next commit or sync
     * picks that up. On any other error nothing was deleted.
     */
    suspend fun delete(name: EntryName): Outcome<Unit, DeleteEntryError> = history.exclusive {
        store.delete(name).ifError { return@exclusive it.err() }
        commit("Remove ${name.path} from store.")
    }

    /**
     * Renames [from] to [to], refusing to overwrite. The entry isn't encrypted again, so it keeps its recipients also
     * when others apply to [to]. On [GitIoFailure] it **was renamed**, and only the commit failed. The next commit or
     * sync picks that up. On any other error nothing was renamed.
     */
    suspend fun move(from: EntryName, to: EntryName): Outcome<Unit, MoveEntryError> = history.exclusive {
        store.move(from, to).ifError { return@exclusive it.err() }
        commit("Rename ${from.path} to ${to.path}.")
    }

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
