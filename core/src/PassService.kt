package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.ReadEntryError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.WriteEntryError
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/** Reads and writes the entries of [store], encrypted with [crypto]. */
class PassService(
    val store: PasswordStore,
    private val crypto: EntryCrypto,
    private val clock: Clock = Clock.System,
) {
    fun list(): Outcome<List<EntryName>, StoreIoFailure> = store.list()

    /**
     * Decrypts and parses an entry. A message without integrity protection is an error unless [allowUnprotected],
     * which is only for repairing it. The caller clears the returned entry when done.
     *
     * String exposure: the decrypted bytes are zeroed here, but the entry keeps all lines except the password as
     * `String`s, which [Entry.clear] can't wipe. See [Entry].
     */
    suspend fun read(name: EntryName, allowUnprotected: Boolean = false): Outcome<Entry, ReadEntryError> {
        val ciphertext = store.read(name).ifError { return it.err() }
        val plaintext = crypto.decrypt(ciphertext, allowUnprotected).ifError { return it.err() }
        try {
            return Entry.parse(plaintext).ok()
        } finally {
            plaintext.fill(0)
        }
    }

    /**
     * Finds entries that lack integrity protection or can't be parsed as encrypted messages. Judges by the packets
     * only, so it needs no card. An entry deleted during the scan is left out; one that can't be read fails the scan.
     */
    fun scanIntegrity(): Outcome<IntegrityScan, StoreIoFailure> {
        val unprotected = mutableListOf<EntryName>()
        val malformed = mutableListOf<EntryName>()
        for (name in store.list().ifError { return it.err() }) {
            val ciphertext = store.read(name).ifError { error ->
                when (error) {
                    is EntryNotFound -> continue
                    is StoreIoFailure -> return error.err()
                }
            }
            when (val isProtected = crypto.isIntegrityProtected(ciphertext)) {
                is Outcome.Ok -> if (!isProtected.value) unprotected += name
                is Outcome.Err -> malformed += name
            }
        }
        return IntegrityScan(unprotected, malformed).ok()
    }

    /**
     * Encrypts [entry] to the recipients that apply to [name] and stores it, replacing any existing entry. Expired
     * recipient keys are an error unless [allowExpiredRecipients]. The caller still owns [entry].
     */
    fun write(
        name: EntryName,
        entry: Entry,
        allowExpiredRecipients: Boolean = false,
    ): Outcome<Unit, WriteEntryError> {
        val recipients = store.recipientsFor(name).ifError { return it.err() }
        val plaintext = entry.toBytes()
        val ciphertext = try {
            crypto.encrypt(plaintext, recipients, allowExpiredRecipients)
        } finally {
            plaintext.fill(0)
        }.ifError { return it.err() }
        return store.write(name, ciphertext)
    }

    /** Key health of every recipient in the store's `.gpg-id` files, once each. */
    fun keyHealth(warnWithin: Duration = 60.days): Outcome<List<KeyHealth>, StoreIoFailure> =
        store.allRecipientSets().map { sets -> crypto.keyHealth(sets.flatten().distinct(), clock.now(), warnWithin) }
}

/** Entries that need attention: [unprotected] ones can be repaired by re-encrypting; [malformed] ones can't be read. */
data class IntegrityScan(val unprotected: List<EntryName>, val malformed: List<EntryName>)
