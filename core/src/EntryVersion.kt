package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Ciphertext
import java.security.MessageDigest
import kotlin.jvm.JvmInline

/**
 * Stands for the exact content of an entry's file. It is a hash of the encrypted file, so it isn't a secret. It isn't
 * for logs either, so [toString] leaves it out.
 */
@JvmInline
value class EntryVersion internal constructor(val sha256: String) {
    override fun toString(): String = "EntryVersion"

    internal companion object {
        fun of(ciphertext: Ciphertext): EntryVersion =
            EntryVersion(MessageDigest.getInstance("SHA-256").digest(ciphertext.bytes).toHexString())
    }
}

/**
 * A decrypted entry, and the version of the file that it was in. The caller clears [entry]. [lacksProtection] is whether
 * that had no integrity protection, so that anyone may have changed it. It can only be opened when that is allowed.
 */
class OpenedEntry(val entry: Entry, val version: EntryVersion, val lacksProtection: Boolean = false)
