package no.rosbach.pass.app.copy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import kotlin.time.Duration.Companion.milliseconds

enum class EntryField { PASSWORD, LOGIN, URL }

/**
 * Copies from the entries of [store] to [clipboard]. Uses are counted in [scope], in the background, so nobody waits
 * for the disk. A use may be lost when the scope is cancelled right after a copy.
 *
 * ## String exposure
 *
 * A login or URL is a `String` in the [Entry] it comes from, which can't be wiped. The password never is one here.
 */
class EntryCopier(
    private val store: StoreSession,
    private val card: CardAccess,
    private val clipboard: SecretClipboard,
    private val usage: UsageFile,
    private val scope: CoroutineScope,
) {
    /** Held by a [copy] or [open], so that [waitingFor] is about one at a time. */
    private val copying = Mutex()
    private val mutableWaitingFor = MutableStateFlow<CardIoError?>(null)

    /** Why [copy] or [open] can't use the card yet, or null when it isn't waiting for one. */
    val waitingFor: StateFlow<CardIoError?> = mutableWaitingFor.asStateFlow()

    /**
     * Copies [field] of the entry. When there is no card, it waits for one, looking again every 700 ms, and
     * [waitingFor] says what for. Only then is the user asked for the PIN. With a cached PIN the card isn't looked for
     * first, since that takes time, and it is waited for only if it turns out to be missing.
     *
     * It waits for everything that the user can put right with a YubiKey in hand: no reader or card, one that was
     * removed or that another program holds, and also one that has no OpenPGP application or gives a strange answer,
     * since another YubiKey may do. A smart-card service that isn't running is an error at once. So is a card that goes
     * missing after the user was asked for the PIN, rather than asking for it again.
     *
     * A second call waits for the first one to end. After cancelling and joining a call, nothing more is copied by it.
     */
    suspend fun copy(name: EntryName, field: EntryField): Outcome<Unit, CopyError> = whenCardIsThere {
        read(name) { entry ->
            try {
                copyFrom(entry, name, field)
            } finally {
                entry.clear()
            }
        }
    }

    /**
     * Decrypts the entry and gives it to [onOpened], who clears it. Waits for a card in the same way as [copy], and in
     * the same queue. This isn't a use of the entry. After cancelling and joining a call, [onOpened] isn't called.
     */
    suspend fun open(name: EntryName, onOpened: (Entry) -> Unit): Outcome<Unit, CopyError> = whenCardIsThere {
        read(name) { onOpened(it).ok() }
    }

    /** Copies [field] of [entry], which was opened as [name], so this needs no card. The caller still owns [entry]. */
    fun copyFrom(entry: Entry, name: EntryName, field: EntryField): Outcome<Unit, CopyError> {
        val text = when (field) {
            EntryField.PASSWORD -> entry.password.copyOf()
            EntryField.LOGIN -> entry.login.toChars() ?: return FieldMissing("login").err()
            EntryField.URL -> entry.url.toChars() ?: return FieldMissing("url").err()
        }
        try {
            clipboard.copy(text, secret = field == EntryField.PASSWORD).ifError { return it.err() }
        } finally {
            text.fill('\u0000')
        }
        scope.launch(Dispatchers.IO) { usage.record(name) }
        return Unit.ok()
    }

    /** Runs [use], and once more when it turns out that there was no card. */
    private suspend fun whenCardIsThere(use: suspend () -> Outcome<Unit, CopyError>): Outcome<Unit, CopyError> =
        copying.withLock {
            try {
                if (card.isPinCached()) {
                    val outcome = use()
                    if (!outcome.isMissingCard()) return outcome
                }
                waitForCard().ifError { return it.err() }
                use()
            } finally {
                mutableWaitingFor.value = null
            }
        }

    private suspend fun waitForCard(): Outcome<Unit, CardIoError> {
        while (true) {
            val error = when (val present = card.isPresent()) {
                is Outcome.Ok -> break
                is Outcome.Err -> present.error
            }
            if (!error.isWorthWaitingFor()) return error.err()
            mutableWaitingFor.value = error
            delay(CARD_INTERVAL)
        }
        mutableWaitingFor.value = null
        return Unit.ok()
    }

    /** Decrypts the entry and gives it to [use], who clears it. */
    private suspend fun read(name: EntryName, use: (Entry) -> Outcome<Unit, CopyError>): Outcome<Unit, CopyError> {
        // Outside, as a cancelled withContext drops what its block returned.
        var opened: Entry? = null
        try {
            val entry = withContext(Dispatchers.IO) {
                store.passwords.read(name).also { opened = (it as? Outcome.Ok)?.value }
            }.ifError { return it.err() }
            currentCoroutineContext().ensureActive()
            opened = null
            return use(entry)
        } finally {
            opened?.clear()
        }
    }

    private fun String?.toChars(): CharArray? = this?.takeIf { it.isNotEmpty() }?.toCharArray()

    /** Whether the card couldn't be reached. Any other error of it is about more than waiting can help with. */
    private fun Outcome<Unit, CopyError>.isMissingCard(): Boolean {
        val error = (this as? Outcome.Err)?.error
        return error is CardUnavailable && error.isWorthWaitingFor()
    }

    /** See [copy]. */
    private fun CardIoError.isWorthWaitingFor(): Boolean = when (this) {
        is CardUnavailable -> when (reason) {
            CardUnavailableReason.NO_READER,
            CardUnavailableReason.NO_CARD,
            CardUnavailableReason.HELD_BY_OTHER_PROCESS,
            CardUnavailableReason.NOT_OPENPGP,
            CardUnavailableReason.REMOVED,
            -> true
            CardUnavailableReason.NO_SERVICE -> false
        }
        is CardStatusError, is MalformedCardData -> true
    }

    private companion object {
        val CARD_INTERVAL = 700.milliseconds
    }
}
