package no.rosbach.pass.crypto

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AwaitCardError
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinKdfUnsupported
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardInfo
import no.rosbach.pass.crypto.card.CardTap
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.OpenPgpCard
import no.rosbach.pass.crypto.card.PinReference
import no.rosbach.pass.crypto.card.ResponseApdu
import no.rosbach.pass.crypto.card.utf8Size
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
import kotlin.time.Duration.Companion.milliseconds

/** That the user is to bring the card. [lastProblem] is why the last try didn't do, or null when this is the first. */
data class CardWanted(val lastProblem: CardIoError?)

/**
 * Runs operations on the card, PIN-verified or not. Calls are serialized from PIN request to close, both because there
 * is one card and because a caching [pinProvider] relies on it.
 *
 * With a [CardConnector.tap], the user brings the card when it is [wanted], after the PIN. If it is gone too soon, or
 * was no OpenPGP card, it is waited for again, and everything done again with the same PIN, for as long as the caller
 * isn't cancelled and nobody calls [stopWaiting].
 */
class CardSession(private val connector: CardConnector, private val pinProvider: PinProvider) {
    private val mutex = Mutex()
    private val mutableWanted = MutableStateFlow<CardWanted?>(null)

    /**
     * That a card is waited for, and why the last try didn't do. It stays until a try has found an OpenPGP card, so it
     * doesn't change while the wrong thing is tried again. A [CardTap.trouble] takes its place, but not one that was
     * there before that try, which was with another card then. Null when none is waited for, as always without a tap.
     */
    val wanted: StateFlow<CardWanted?> = mutableWanted.asStateFlow()

    /** How many times [stopWaiting] was called. */
    private val stops = MutableStateFlow(0)

    /** The last PIN that was sent without the answer being heard, with a tap. Null once a card has answered one. */
    private var unanswered: Unanswered? = null

    /** The card's PIN retry counter as last reported. Null when unknown, as after an accepted PIN, which resets it. */
    @Volatile
    var lastKnownRetriesLeft: Int? = null
        private set

    /**
     * Asks for the PIN, opens the card, verifies the PIN and runs [block] on [Dispatchers.IO]. The PIN comes first so
     * that a phone can prompt before the card is tapped. An empty PIN counts as cancelled.
     *
     * One of the card's keys must be in [acceptKeyIds]: for [PinPurpose.DECRYPT] its decryption key, and for
     * [PinPurpose.AUTHENTICATE] its authentication key. An empty set or the ID 0 (a hidden recipient) accepts any
     * card.
     *
     * With [cachedOnly] the user is never asked: when no PIN is cached at that moment, the result is
     * [PinEntryCancelled]. It still waits for a session that is running, which may be asking for the PIN itself.
     *
     * The provider is told to drop the PIN when the card answers VERIFY with any error, or reports that the PIN is
     * blocked, so a stale cached PIN costs at most one attempt. A PIN that can't be right, because it is too long or
     * the card wants it hashed, is never sent.
     *
     * A PIN that was remembered from another card isn't sent either, see [PinProvider.mayUseFor]. The card is then
     * closed and the user asked once more, while other sessions still wait. With [cachedOnly] the result is
     * [PinEntryCancelled] instead.
     *
     * The errors here are about reaching and unlocking the card. A [block] that can fail returns its own [Outcome],
     * which is passed on as the value.
     *
     * With a tap, [block] may run again, when the card was lost in it. That is known from the connection, whatever the
     * block made of it. Only an [Outcome.Ok] that it returns is kept all the same. So a block that can fail must return
     * an [Outcome], leave nothing behind when it does, and be able to start over.
     *
     * The same PIN is sent again after a loss, but only to the same card, and never when the card answered it with an
     * error. If the card was lost before it answered, its counter tells: when that has gone down, the PIN was wrong.
     * Another card counts as one that the PIN isn't remembered from. With [cachedOnly], nobody is asked for the card
     * either, and one that is missing or lost gives [PinEntryCancelled]. So does [stopWaiting].
     *
     * The PIN is zeroed and the card closed however this ends. [block] must not keep the card, or start another
     * session.
     */
    suspend fun <R> withUnlockedCard(
        acceptKeyIds: Set<Long>,
        purpose: PinPurpose,
        cachedOnly: Boolean = false,
        block: (OpenPgpCard, CardInfo) -> R,
    ): Outcome<R, CardFailure> = mutex.withLock {
        repeat(if (cachedOnly) 1 else 2) {
            val pin = pinProvider.requestPin(PinRequest(purpose, lastKnownRetriesLeft, cachedOnly))
                ?: return PinEntryCancelled.err()
            val outcome = pin.use {
                if (pin.chars.isEmpty()) return PinEntryCancelled.err()
                if (pin.chars.utf8Size() > OpenPgpCard.MAX_PIN_BYTES) return PinTooLong.err()
                val use = PinUse(pin, acceptKeyIds, purpose)
                if (cachedOnly) tryOnce(use, block) else tryUntilDone(use, block)
            }
            if (outcome != null) return outcome
        }
        PinEntryCancelled.err()
    }

    /**
     * Opens whatever card is present and runs [block] on [Dispatchers.IO], without asking for the PIN. [block] can
     * read what the card tells anyone, and [lock][OpenPgpCard.lock] the card, but can't rely on the PIN being verified.
     * Otherwise like [withUnlockedCard]. The user is never asked for the card.
     */
    suspend fun <R> withCard(block: (OpenPgpCard, CardInfo) -> R): Outcome<R, CardIoError> =
        mutex.withLock { withContext(Dispatchers.IO) { openAndRun(block) }.outcome }

    /**
     * As the other one, but with [awaitTap] the user is asked for the card, if there is a tap, and asked again when it
     * is lost. That is for when they are waiting for this. After [stopWaiting] the result is [PinEntryCancelled].
     */
    suspend fun <R> withCard(
        awaitTap: Boolean,
        block: (OpenPgpCard, CardInfo) -> R,
    ): Outcome<R, AwaitCardError> = mutex.withLock { openUntilDone(connector.tap.takeIf { awaitTap }, block) }

    private suspend fun <R> openUntilDone(
        tap: CardTap?,
        block: (OpenPgpCard, CardInfo) -> R,
    ): Outcome<R, AwaitCardError> {
        val before = stops.value
        var problem: CardUnavailable? = null
        var trouble: CardUnavailable? = null
        try {
            while (true) {
                if (tap != null && !awaitTap(tap, problem, trouble, before)) return PinEntryCancelled.err()
                trouble = tap?.trouble?.value
                val attempt = withContext(Dispatchers.IO) { openAndRun(block) }
                problem = attempt.lost
                if (tap == null || problem == null) return attempt.outcome
            }
        } finally {
            mutableWanted.value = null
        }
    }

    /**
     * Ends what waits for a tap now, and keeps what uses the card now from waiting for one again. The PIN of that is
     * wiped. What gets its PIN after this can wait as before. Can be called on any thread.
     */
    fun stopWaiting() = stops.update { it + 1 }

    /** Waits until the sessions that were asked for before this are over. Doesn't use the card. */
    suspend fun awaitFree() = mutex.withLock {}

    /** Null as for [unlockAndRun]. */
    private suspend fun <R> tryOnce(use: PinUse, block: (OpenPgpCard, CardInfo) -> R): Outcome<R, CardFailure>? {
        val attempt = withContext(Dispatchers.IO) { unlockAndRun(use, block) } ?: return null
        // Without a tap, a missing card is an error as any other. With one, only the user could help.
        return if (attempt.lost != null && connector.tap != null) PinEntryCancelled.err() else attempt.outcome
    }

    /** Null as for [unlockAndRun]. */
    private suspend fun <R> tryUntilDone(use: PinUse, block: (OpenPgpCard, CardInfo) -> R): Outcome<R, CardFailure>? {
        val tap = connector.tap
        val before = stops.value
        var problem: CardUnavailable? = null
        var trouble: CardUnavailable? = null
        try {
            while (true) {
                if (tap != null && !awaitTap(tap, problem, trouble, before)) return PinEntryCancelled.err()
                trouble = tap?.trouble?.value
                val attempt = withContext(Dispatchers.IO) { unlockAndRun(use, block) } ?: return null
                problem = attempt.lost
                if (tap == null || problem == null) return attempt.outcome
            }
        } finally {
            mutableWanted.value = null
        }
    }

    /**
     * Waits for the user to bring the card, after [problem] if there was one, and while there was the [trouble] with
     * another card. False when [stopWaiting] was called since there were [before] stops. A card that is there already
     * is only [wanted] after a problem. The caller resets [wanted].
     */
    private suspend fun awaitTap(
        tap: CardTap,
        problem: CardUnavailable?,
        trouble: CardUnavailable?,
        before: Int,
    ): Boolean =
        coroutineScope {
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
                // What didn't do may still be there, such as a key without OpenPGP that is plugged in.
                if (problem != null) delay(RETRY_PAUSE)
                tap.await()
            }
            val telling = if (waiting.isCompleted) null else launch(start = CoroutineStart.UNDISPATCHED) {
                // What went wrong before a trouble says nothing any more after it.
                var last = problem
                tap.trouble.collect { now ->
                    val isOld = last != null && now == trouble
                    if (now != null && !isOld) last = null
                    mutableWanted.value = CardWanted(if (isOld) last else now ?: last)
                }
            }
            val stopping = launch(start = CoroutineStart.UNDISPATCHED) {
                val _ = stops.first { it != before }
                waiting.cancel()
            }
            waiting.join()
            stopping.cancel()
            telling?.cancelAndJoin()
            stops.value == before
        }

    /**
     * How one try went. [lost] is why another tap may help, when the card was missing or went away. Without a tap,
     * [outcome] is the result all the same.
     */
    private class Attempt<out R, out E : Any>(val outcome: Outcome<R, E>, val lost: CardUnavailable? = null)

    /** One that didn't get as far as a block. */
    private fun <E : Any> failed(error: E): Attempt<Nothing, E> =
        Attempt(error.err(), (error as? CardUnavailable)?.takeIf { it.reason.mayTapHelp() })

    /** One whose block returned [value]. When that is no success, it may be due to a loss that [transport] knows of. */
    private fun <R> ended(value: R, transport: NotingTransport): Attempt<R, Nothing> =
        Attempt(value.ok(), transport.lost?.takeIf { value !is Outcome.Ok<*> && it.reason.mayTapHelp() })

    private fun openNoting(): Outcome<NotingTransport, CardUnavailable> = connector.open().map(::NotingTransport)

    private fun <R> openAndRun(block: (OpenPgpCard, CardInfo) -> R): Attempt<R, CardIoError> =
        openNoting().ifError { return failed(it) }.use { transport ->
            val card = OpenPgpCard(transport)
            card.select().ifError { return failed(it) }
            mutableWanted.value = null
            val info = card.info().ifError { return failed(it) }
            ended(block(card, info), transport)
        }

    /** A [pin] from the user, and what it is for. */
    private class PinUse(val pin: Pin, val acceptKeyIds: Set<Long>, val purpose: PinPurpose) {
        /** The card that it was sent to, whatever that said. */
        var sentTo: CardIdentity? = null
    }

    /** Tells cards apart, also those without a serial, which report only zeros. */
    private data class CardIdentity(val serial: String, val decryption: Fingerprint?, val authentication: Fingerprint?)

    /** That [card] was sent a PIN when it had [retriesLeft], and wasn't heard from again. */
    private class Unanswered(val card: CardIdentity, val retriesLeft: Int)

    /** Null when the PIN was remembered from another card than the one that is there, or sent to another. */
    private fun <R> unlockAndRun(
        use: PinUse,
        block: (OpenPgpCard, CardInfo) -> R,
    ): Attempt<R, CardFailure>? = openNoting().ifError { return failed(it) }.use { transport ->
        val card = OpenPgpCard(transport)
        card.select().ifError { return failed(it) }
        mutableWanted.value = null
        val info = card.info().ifError { return failed(it) }
        lastKnownRetriesLeft = info.userPinRetriesLeft

        val cardKeyId = when (use.purpose) {
            PinPurpose.DECRYPT -> info.decryptionKeyId
            PinPurpose.AUTHENTICATE -> info.authenticationKeyId
        }
        val anyCard = use.acceptKeyIds.isEmpty() || WILDCARD_KEY_ID in use.acceptKeyIds
        if (!anyCard && cardKeyId !in use.acceptKeyIds) {
            return failed(NoMatchingKey(use.acceptKeyIds.map(::keyIdHex), cardKeyId?.let(::keyIdHex)))
        }
        if (info.userPinRetriesLeft == 0) {
            pinProvider.pinRejected()
            return failed(PinBlocked)
        }
        if (card.usesPinKdf().ifError { return failed(it) }) return failed(PinKdfUnsupported)
        if (!pinProvider.mayUseFor(info.serial)) return null
        val identity = CardIdentity(info.serial, info.decryptionFingerprint, info.authenticationFingerprint)
        if (use.sentTo != null && use.sentTo != identity) {
            // It may be remembered by now, from the other card.
            pinProvider.pinRejected()
            return null
        }
        if (wasRejectedUnheard(use, identity, info.userPinRetriesLeft)) {
            rejected(info.userPinRetriesLeft)
            return failed(WrongPin(info.userPinRetriesLeft))
        }

        use.sentTo = identity
        if (connector.tap != null) unanswered = Unanswered(identity, info.userPinRetriesLeft)
        // On a phone, the card is often gone by the time that it is asked how many attempts are left.
        val retriesBefore = info.userPinRetriesLeft.takeIf { connector.tap != null }
        val verified = card.verifyPin(use.pin, PinReference.USER, retriesBefore)
        // Nobody knows whether it counted when the card was lost before it answered.
        if ((verified as? Outcome.Err)?.error !is CardUnavailable) unanswered = null
        else if (connector.tap != null) lastKnownRetriesLeft = null
        verified.ifError { error ->
            when (error) {
                is WrongPin -> rejected(retriesLeft = error.retriesLeft)
                PinBlocked -> rejected(retriesLeft = 0)
                is CardStatusError -> rejected(retriesLeft = null)
                // The card didn't judge the PIN.
                is CardUnavailable, is MalformedCardData, is NoMatchingKey,
                PinEntryCancelled, PinTooLong, PinKdfUnsupported,
                -> Unit
            }
            return failed(error)
        }
        lastKnownRetriesLeft = null
        pinProvider.pinAccepted(use.pin, info.serial)

        ended(block(card, info), transport)
    }

    /**
     * Whether this same PIN was sent to this card before, its answer was lost, and the counter has gone down since. A
     * PIN that the user has given after that may be another one.
     */
    private fun wasRejectedUnheard(use: PinUse, card: CardIdentity, retriesLeft: Int): Boolean {
        val last = unanswered ?: return false
        val isSamePin = use.sentTo != null || pinProvider.isRemembered()
        return isSamePin && last.card == card && retriesLeft < last.retriesLeft
    }

    private fun rejected(retriesLeft: Int?) {
        lastKnownRetriesLeft = retriesLeft
        pinProvider.pinRejected()
    }

    private companion object {
        /** Before the card is looked for again. */
        val RETRY_PAUSE = 200.milliseconds
    }
}

/** Whether the user can put it right by holding the card to the phone (again), or a better one. */
private fun CardUnavailableReason.mayTapHelp(): Boolean = when (this) {
    CardUnavailableReason.REMOVED, CardUnavailableReason.NO_CARD, CardUnavailableReason.NOT_OPENPGP,
    CardUnavailableReason.NOT_ANSWERING, CardUnavailableReason.TRYING_AGAIN,
    -> true
    CardUnavailableReason.NO_SERVICE,
    CardUnavailableReason.NO_READER,
    CardUnavailableReason.HELD_BY_OTHER_PROCESS,
    CardUnavailableReason.SHORT_COMMANDS_ONLY,
    -> false
}

/** Notes in [lost] that the card behind [transport] couldn't be reached any more. */
private class NotingTransport(private val transport: CardTransport) : CardTransport by transport {
    var lost: CardUnavailable? = null
        private set

    override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> =
        transport.transmit(apdu).also { if (it is Outcome.Err) lost = it.error }
}

/** The key ID of a hidden recipient, as written by `gpg --throw-keyids`. */
internal const val WILDCARD_KEY_ID = 0L

private fun keyIdHex(keyId: Long): String = keyId.toHexString(HexFormat.UpperCase)
