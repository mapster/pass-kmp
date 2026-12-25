package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import no.rosbach.pass.app.Settings
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The card, with one PIN cache, for everything in the app. Everything must go through this one [session], which lets
 * one user at a time have the card, and which the cache depends on.
 *
 * An accepted PIN is kept until the user hasn't used it for [Settings.pinIdleMinutes]; background use doesn't count. A
 * job in [scope] looks for an expired one every 30 seconds, so it is wiped within that time also when nobody asks for
 * it. The card is then locked as by [clearPin], once for each PIN that expired.
 */
class CardAccess(
    connector: CardConnector,
    settings: StateFlow<Settings>,
    private val scope: CoroutineScope,
    clock: Clock = Clock.System,
) {
    private val prompts = PinPrompts()

    /** Whether the card has accepted a PIN since it was last locked. Only changes within a [session]. */
    @Volatile
    private var isUnlocked = false
    private val pins = object : PinProvider by prompts {
        override fun pinAccepted(pin: Pin, serial: String) {
            isUnlocked = true
        }
    }
    private val cache = CachingPinProvider(pins, settings.value.pinPolicy(), clock = clock) {
        val _ = lockCard()
    }
    private val observed = ObservedCardConnector(connector, clock, onClosed = ::checkPin)

    /** Also guards that [pinCached] follows [cache]: whoever writes it last has read the cache last. */
    private val pinCheck = Any()
    private val cached = MutableStateFlow(false)

    val session: CardSession = CardSession(observed, cache)

    /** The PIN prompt to show, or null. */
    val prompt: StateFlow<PinPrompt?> = prompts.pending

    /** Since when the card has been in use, which may be because it waits for a touch. Null when it isn't in use. */
    val busySince: StateFlow<Instant?> = observed.busySince

    /** Whether the card can be used without asking for the PIN. Updated after each use of the card. */
    val pinCached: StateFlow<Boolean> = cached.asStateFlow()

    init {
        scope.launch {
            settings.collectLatest {
                cache.policy = it.pinPolicy()
                while (true) {
                    checkPin()
                    delay(PIN_CHECK_INTERVAL)
                }
            }
        }
    }

    /**
     * Whether an OpenPGP card is connected. Asks for nothing. Waits while the [session] is in use, also when it is the
     * user who is being waited for.
     */
    suspend fun isPresent(): Outcome<Unit, CardIoError> = session.withCard { _, _ -> }

    /**
     * Forgets the PIN. The cached one is wiped before this returns, and one that is being entered or used now won't be
     * cached. A prompt that is showing stays.
     *
     * The card is locked afterwards, in [scope], once the [session] is free. That is best effort: there may be no card,
     * or one too old to be locked, which stays unlocked until it is unplugged. The returned job ends when that is over,
     * whether or not the card was locked. Wait for it with a time limit, since a prompt can keep the session busy for as
     * long as the user likes.
     */
    @IgnorableReturnValue
    fun clearPin(): Job {
        cache.clear()
        checkPin()
        return lockCard()
    }

    /**
     * Answers a PIN prompt that shows with no. What began before this, and has [begin] in its context, can't ask for
     * the PIN any more. To forget one, too, call [clearPin] after this.
     */
    fun stopAsking() = prompts.stop()

    /** For the coroutine context of something that begins now, and may ask for the PIN, see [stopAsking]. */
    internal fun begin(): CoroutineContext = prompts.begin()

    /**
     * As [clearPin], for when the app ends. But it leaves the card alone unless that has accepted a PIN here since it
     * was last locked: it may be unlocked for another program. After a lock that failed, it tries again.
     */
    @IgnorableReturnValue
    fun clearPinAtEnd(): Job {
        cache.clear()
        checkPin()
        return scope.launch {
            // One that is going on may be about to unlock it.
            session.awaitFree()
            if (isUnlocked) lockCard().join()
        }
    }

    /** Locks the card once the [session] is free. Doesn't wait, so it can be called within a session. */
    private fun lockCard(): Job = scope.launch {
        val _ = session.withCard { card, _ -> if (card.lock() is Outcome.Ok) isUnlocked = false }
    }

    /** Whether the PIN is cached at this moment, where [pinCached] can miss for a while that it has expired. */
    internal fun isPinCached(): Boolean = checkPin()

    /** Wipes the PIN if it has expired, updates [pinCached], and returns it. */
    @IgnorableReturnValue
    private fun checkPin(): Boolean = synchronized(pinCheck) { cache.isCached.also { cached.value = it } }

    private fun Settings.pinPolicy() = PinCachePolicy.IdleTimeout(pinIdleMinutes.minutes)

    private companion object {
        val PIN_CHECK_INTERVAL = 30.seconds
    }
}
