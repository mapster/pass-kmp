package no.rosbach.pass.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.core.errors.CreateEntryError
import no.rosbach.pass.core.errors.DeleteEntryError
import no.rosbach.pass.core.errors.EditEntryError
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.MoveEntryError
import no.rosbach.pass.core.errors.NameTooSimilar
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.errors.OtherRecipients
import no.rosbach.pass.core.errors.ReadEntryError
import no.rosbach.pass.core.errors.RecipientsError
import no.rosbach.pass.core.errors.SaveError
import no.rosbach.pass.core.errors.StoreAccessError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.WriteEntryError
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.StoreHistory
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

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
    suspend fun read(name: EntryName, allowUnprotected: Boolean = false): Outcome<Entry, ReadEntryError> =
        open(name, allowUnprotected).map { it.entry }

    /** As [read], with the version that was decrypted, which [edit] and [delete] need. */
    suspend fun open(name: EntryName, allowUnprotected: Boolean = false): Outcome<OpenedEntry, ReadEntryError> {
        val ciphertext = store.read(name).ifError { return it.err() }
        return crypto.decrypt(ciphertext, allowUnprotected).ifError { return it.err() }.use { plaintext ->
            OpenedEntry(
                Entry.parse(plaintext),
                EntryVersion.of(ciphertext),
                lacksProtection = allowUnprotected && lacksProtection(ciphertext),
            ).ok()
        }
    }

    private fun lacksProtection(ciphertext: Ciphertext): Boolean =
        crypto.isIntegrityProtected(ciphertext) == Outcome.Ok(false)

    /** The version that the entry has now. This reads its file, but needs no card. */
    fun versionOf(name: EntryName): Outcome<EntryVersion, StoreAccessError> = store.read(name).map(EntryVersion::of)

    /**
     * Finds entries that lack integrity protection, can't be parsed as encrypted messages, or aren't encrypted to those
     * in the `.gpg-id` of their folder. Judges by the packets only, so it needs no card. An entry deleted during the
     * scan is left out, and what can't be read is reported in the result. An error only when the store's root can't be
     * read. This reads every entry, and can be cancelled between two of them.
     */
    suspend fun scanIntegrity(): Outcome<IntegrityScan, StoreIoFailure> {
        val unprotected = mutableListOf<EntryName>()
        val malformed = mutableListOf<EntryName>()
        val otherRecipients = mutableListOf<EntryName>()
        val listing = store.list().ifError { return it.err() }
        val unreadable = listing.unreadable.toMutableList()
        var entries = listing.names.size
        // By folder, as they are the same for all that is in one.
        val recipients = mutableMapOf<String?, Outcome<List<String>, RecipientsError>>()
        for (name in listing.names) {
            currentCoroutineContext().ensureActive()
            val ciphertext = store.read(name).ifError { error ->
                when (error) {
                    is EntryNotFound -> entries--
                    is StoreIoFailure -> unreadable += name.path + ENTRY_SUFFIX
                }
                continue
            }
            when (val isProtected = crypto.isIntegrityProtected(ciphertext)) {
                is Outcome.Ok -> if (!isProtected.value) unprotected += name
                is Outcome.Err -> {
                    malformed += name
                    continue
                }
            }
            val expected = recipients.getOrPut(name.parent) { store.recipientsFor(name) }.ifError { error ->
                when (error) {
                    // There is nobody to compare with.
                    is NoGpgId -> Unit
                    is StoreIoFailure -> unreadable += name.path + ENTRY_SUFFIX
                }
                continue
            }
            if (crypto.matchesRecipients(ciphertext, expected) == Outcome.Ok(false)) otherRecipients += name
        }
        return IntegrityScan(unprotected, malformed, unreadable.sorted(), otherRecipients, entries).ok()
    }

    /**
     * Encrypts [entry] to the recipients that apply to [name] and stores it as a new entry. The key of a
     * recipient that has expired is an error unless its [ExpiredRecipient.keyId] is in [acceptedExpired], also when a
     * sync has only just made it a recipient. A revoked one always is. The caller still owns [entry].
     *
     * It never replaces an entry, and refuses a name that some system would take for one that is in the store already.
     *
     * It is a [StoreIoFailure] when a `.gpg-id` that could apply to the entry isn't as in the last commit, since that
     * could change who can read it. So it is when the last commit has an entry by that name, whose file was deleted by
     * something else.
     */
    suspend fun create(
        name: EntryName,
        entry: Entry,
        acceptedExpired: Set<String> = emptySet(),
    ): Outcome<Unit, CreateEntryError> = encrypted(name, entry, acceptedExpired) { ciphertext ->
        findSimilar(name).ifError { return@encrypted it.err() }?.let { return@encrypted it.err() }
        if (store.exists(name)) return@encrypted EntryAlreadyExists(name.path).err()
        val message = "Add given password for ${name.path} to store."
        save(message, listOf(FileChange(name.file, ciphertext)), relyingOn = name.gpgIds())
    }.ifError { return it.err() }

    /**
     * Encrypts [entry] as [create] does, and replaces the version [from] of the entry with it. When the entry has
     * another version by now, it is [EntryChanged].
     */
    suspend fun edit(
        name: EntryName,
        entry: Entry,
        from: EntryVersion,
        acceptedExpired: Set<String> = emptySet(),
    ): Outcome<Unit, EditEntryError> =
        replace(name, entry, acceptedExpired, "Edit password for ${name.path} using passkmp.") {
            checkVersion(name, from)
        }

    /**
     * As [edit], with the commit message of a repair. [name] must still lack integrity protection, or it is
     * [EntryChanged]. The user must have seen what is in [entry] and accepted it, as anyone may have written it.
     */
    suspend fun repair(
        name: EntryName,
        entry: Entry,
        from: EntryVersion,
        acceptedExpired: Set<String> = emptySet(),
    ): Outcome<Unit, EditEntryError> =
        replace(name, entry, acceptedExpired, "Re-encrypt ${name.path} with integrity protection.") {
            checkUnprotected(name, from)
        }

    /** Encrypts [entry], and saves it by [name] if [check], which runs inside `exclusive`, finds nothing wrong. */
    private suspend fun replace(
        name: EntryName,
        entry: Entry,
        acceptedExpired: Set<String>,
        message: String,
        check: () -> Outcome<Unit, EditEntryError>,
    ): Outcome<Unit, EditEntryError> {
        // Only so that nobody is asked about a key for what can't be saved. The check that counts is below.
        check().ifError { return it.err() }
        return encrypted(name, entry, acceptedExpired) { ciphertext ->
            check().ifError { return@encrypted it.err() }
            save(message, listOf(FileChange(name.file, ciphertext)), relyingOn = name.gpgIds())
        }.ifError { return it.err() }
    }

    private fun checkUnprotected(name: EntryName, expected: EntryVersion): Outcome<Unit, EditEntryError> {
        val current = store.read(name).ifError { return it.err() }
        val isAsSeen = EntryVersion.of(current) == expected && lacksProtection(current)
        return if (isAsSeen) Unit.ok() else EntryChanged(name.path).err()
    }

    private fun checkVersion(name: EntryName, expected: EntryVersion): Outcome<Unit, EditEntryError> {
        val current = versionOf(name).ifError { return it.err() }
        return if (current == expected) Unit.ok() else EntryChanged(name.path).err()
    }

    /**
     * Gives [save] the [entry], encrypted to the recipients that apply to [name]. They are still the same while [save]
     * runs, which is inside `exclusive`.
     */
    private suspend fun <T : Any> encrypted(
        name: EntryName,
        entry: Entry,
        acceptedExpired: Set<String>,
        save: StoreHistory.Scope.(Ciphertext) -> T,
    ): Outcome<T, WriteEntryError> {
        var recipients = store.recipientsFor(name).ifError { return it.err() }
        while (true) {
            val encryptedTo = recipients
            val ciphertext = entry.toBytes()
                .use { plaintext -> crypto.encrypt(plaintext, encryptedTo, acceptedExpired) }
                .ifError { return it.err() }
            // Null when a sync has changed the recipients since they were read, so the entry must be encrypted again.
            val saved: Outcome<T, WriteEntryError>? = history.exclusive {
                recipients = store.recipientsFor(name).ifError { return@exclusive it.err() }
                if (recipients == encryptedTo) save(ciphertext).ok() else null
            }
            if (saved != null) return saved
        }
    }

    /** Deletes the version [from] of the entry. When it has another by now, it is [EntryChanged]. */
    suspend fun delete(name: EntryName, from: EntryVersion): Outcome<Unit, DeleteEntryError> = history.exclusive {
        val current = versionOf(name).ifError { return@exclusive it.err() }
        if (current != from) return@exclusive EntryChanged(name.path).err()
        save("Remove ${name.path} from store.", listOf(FileChange(name.file, content = null)))
    }

    /**
     * Renames [from] to [to], refusing to overwrite. Moves the content as it is, whichever version that is. It isn't
     * encrypted again, so [to] must have the same recipients, or it is [OtherRecipients].
     *
     * A name that some system would take for one in the store is refused, and [from] is one of those. So changing only
     * the case takes two renames.
     */
    suspend fun move(from: EntryName, to: EntryName): Outcome<Unit, MoveEntryError> = history.exclusive {
        if (!store.exists(from)) return@exclusive EntryNotFound(from.path).err()
        findSimilar(to).ifError { return@exclusive it.err() }?.let { return@exclusive it.err() }
        if (store.exists(to)) return@exclusive EntryAlreadyExists(to.path).err()
        val [old, new] = listOf(from, to).map { name -> recipientsOf(name).ifError { return@exclusive it.err() } }
        if (old != new) return@exclusive OtherRecipients(to.parent.orEmpty()).err()
        val content = store.read(from).ifError { error ->
            return@exclusive when (error) {
                is EntryNotFound -> error.err()
                is StoreIoFailure -> error.err()
            }
        }
        val changes = listOf(FileChange(from.file, content = null), FileChange(to.file, content))
        save("Rename ${from.path} to ${to.path}.", changes, relyingOn = (from.gpgIds() + to.gpgIds()).distinct())
    }

    private fun findSimilar(name: EntryName): Outcome<NameTooSimilar?, StoreIoFailure> =
        store.list().map { name.findSimilar(it.names) }

    /** Everyone that [name] is to be encrypted to, whatever the order, and nobody when there is no `.gpg-id`. */
    private fun recipientsOf(name: EntryName): Outcome<Set<String>, StoreIoFailure> =
        store.recipientsFor(name).ifError { error ->
            return when (error) {
                is NoGpgId -> emptySet<String>().ok()
                is StoreIoFailure -> error.err()
            }
        }.toSet().ok()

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

    /** The recipients of [name] whose encryption subkey has expired. */
    fun expiredRecipients(name: EntryName): Outcome<List<ExpiredRecipient>, RecipientsError> =
        store.recipientsFor(name).map { recipients ->
            crypto.keyHealth(recipients.distinct(), clock.now(), warnWithin = Duration.ZERO).mapNotNull { health ->
                (health.encryption as? SubkeyState.Expired)
                    ?.let { ExpiredRecipient(health.recipient, it.keyId, it.expiredAt) }
            }
        }

    /** Key health of every recipient in the store's `.gpg-id` files, once each. */
    fun keyHealth(warnWithin: Duration = 60.days): Outcome<List<KeyHealth>, StoreIoFailure> =
        store.allRecipientSets().map { sets -> crypto.keyHealth(sets.flatten().distinct(), clock.now(), warnWithin) }
}

/**
 * Entries that need attention: [unprotected] ones can be repaired by re-encrypting, and [malformed] ones aren't
 * messages that can be read. [otherRecipients] aren't encrypted to exactly those that the `.gpg-id` for their folder
 * has, as far as can be told. [unreadable] are the store-relative paths of the directories and entry files (with
 * `.gpg`) that the filesystem wouldn't let us read, sorted. So nothing is known about what is in them, or for an entry
 * whose `.gpg-id` it is that can't be read, about its recipients. [entries] is how many there are, whatever their state.
 */
data class IntegrityScan(
    val unprotected: List<EntryName>,
    val malformed: List<EntryName>,
    val unreadable: List<String>,
    val otherRecipients: List<EntryName>,
    val entries: Int,
)

/** The `.gpg-id` line [spec] stands for a key whose encryption subkey [keyId] has expired. */
data class ExpiredRecipient(val spec: String, val keyId: String, val expiredAt: Instant)
