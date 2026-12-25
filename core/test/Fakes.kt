package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.core.errors.ChangeError
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.PlainFiles
import no.rosbach.pass.core.sync.StoreHistory
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/** [plain], that records messages, and runs [beforeBlock] as a sync that held the store just before the block. */
internal class FakeHistory(private val plain: PlainFiles) : StoreHistory {
    val messages = mutableListOf<String>()
    var relyingOn = emptyList<String>()
    var blocks = 0
    var isHeld = false
    var beforeBlock: () -> Unit = {}
    var afterChange: () -> Unit = {}

    /** What a change that was made ends with. */
    var failure: GitIoFailure? = null

    /** What a change ends with that isn't made. */
    var refusal: NotChanged? = null

    private inner class Recording(private val scope: StoreHistory.Scope) : StoreHistory.Scope {
        override fun change(
            message: String,
            changes: List<FileChange>,
            relyingOn: List<String>,
        ): Outcome<Unit, ChangeError> {
            assertTrue(isHeld)
            refusal?.let { return it.err() }
            scope.change(message, changes, relyingOn).ifError { return it.err() }
            messages += message
            this@FakeHistory.relyingOn = relyingOn
            afterChange()
            return failure?.err() ?: Unit.ok()
        }
    }

    override suspend fun <T> exclusive(block: StoreHistory.Scope.() -> T): T {
        assertFalse(isHeld, "exclusive isn't reentrant")
        blocks++
        beforeBlock()
        isHeld = true
        try {
            return plain.exclusive { Recording(this).block() }
        } finally {
            isHeld = false
        }
    }
}

const val UNPROTECTED = "unprotected "

/** "Encrypts" to the recipients, a colon and the plaintext. */
internal class FakeCrypto : EntryCrypto {
    val encryptedTo = mutableListOf<List<String>>()
    val plaintexts = mutableListOf<ByteArray>()
    var onEncrypt: () -> Unit = {}
    var onDecrypt: () -> Unit = {}
    var failure: EncryptError? = null

    /** The state of each recipient's encryption subkey, for [keyHealth]. */
    var encryption = emptyMap<String, SubkeyState>()

    override fun encrypt(
        plaintext: Plaintext,
        recipients: List<String>,
        acceptedExpired: Set<String>,
    ): Outcome<Ciphertext, EncryptError> {
        onEncrypt()
        encryptedTo += recipients
        plaintexts += plaintext.bytes
        failure?.let { return it.err() }
        return Ciphertext("${recipients.joinToString()}:".encodeToByteArray() + plaintext.bytes).ok()
    }

    override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean): Outcome<Plaintext, DecryptError> {
        onDecrypt()
        val bytes = ciphertext.bytes
        return Plaintext(bytes.copyOfRange(bytes.indexOf(':'.code.toByte()) + 1, bytes.size)).ok()
    }

    /** Those that lack integrity protection start with this. */
    override fun isIntegrityProtected(ciphertext: Ciphertext): Outcome<Boolean, MalformedMessage> =
        (!ciphertext.bytes.decodeToString().startsWith(UNPROTECTED)).ok()

    override fun matchesRecipients(ciphertext: Ciphertext, recipients: List<String>) = error("unused")
    override fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration): List<KeyHealth> =
        recipients.map { KeyHealth(it, null, encryption[it] ?: SubkeyState.Missing, SubkeyState.Missing) }
}
