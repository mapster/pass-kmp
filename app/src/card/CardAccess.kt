package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineScope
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
import no.rosbach.pass.crypto.pin.PinCachePolicy
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The card, with one PIN cache, for everything in the app. Everything must go through this one [session], which lets
 * one user at a time have the card, and which the cache depends on.
 *
 * An accepted PIN is kept until it hasn't been used for [Settings.pinIdleMinutes]. A job in [scope] looks for an
 * expired one every 30 seconds, so it is wiped within that time also when nobody asks for it. The card itself isn't
 * locked then, only by [clearPin].
 */
class CardAccess(
    connector: CardConnector,
    settings: StateFlow<Settings>,
    private val scope: CoroutineScope,
    clock: Clock = Clock.System,
) {
    private val prompts = PinPrompts()
    private val cache = CachingPinProvider(prompts, settings.value.pinPolicy(), clock = clock)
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
     * or one too old to be locked, which stays unlocked until it is unplugged.
     */
    fun clearPin() {
        cache.clear()
        checkPin()
        scope.launch {
            val _ = session.withCard { card, _ -> card.lock() }
        }
    }

    /** Wipes the PIN if it has expired, and updates [pinCached]. */
    private fun checkPin() = synchronized(pinCheck) { cached.value = cache.isCached }

    private fun Settings.pinPolicy() = PinCachePolicy.IdleTimeout(pinIdleMinutes.minutes)

    private companion object {
        val PIN_CHECK_INTERVAL = 30.seconds
    }
}
