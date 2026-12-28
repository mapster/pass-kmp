package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import no.rosbach.pass.app.PhoneRules
import no.rosbach.pass.app.Settings
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.CardWanted
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * The card, with one PIN cache, for everything in the app. Everything must go through this one [session], which lets
 * one user at a time have the card, and which the cache depends on.
 *
 * An accepted PIN is kept until the user hasn't used it for [Settings.pinIdleMinutes]; background use doesn't count. A
 * job in [scope] looks for an expired one every 30 seconds, so it is wiped within that time also when nobody asks for
 * it. The card is then locked as by [clearPin], once for each PIN that expired. With a [phone], which is null on a
 * computer, the PIN can be kept until it is forgotten, see [PhoneRules]. The idle time is over when either the clock or
 * the time source says so. Only a time source that counts the time asleep still does when the clock is set back.
 */
class CardAccess(
    connector: CardConnector,
    settings: StateFlow<Settings>,
    private val scope: CoroutineScope,
    clock: Clock = Clock.System,
    val phone: PhoneRules? = null,
    timeSource: TimeSource = TimeSource.Monotonic,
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
    private val cache = CachingPinProvider(pins, settings.value.idleTimeout(), timeSource, clock) {
        forgotten()
        val _ = lockCard()
    }

    /** See [onForgotten]. */
    private val forgetting = CopyOnWriteArrayList<() -> Unit>()
    private val mutableUse = MutableStateFlow<CardUse?>(null)

    private val observed = ObservedCardConnector(
        connector, clock, onTap = ::beforeTap, onNoCard = { mutableUse.value = null },
        onClosed = {
            mutableUse.value = null
            checkPin()
        },
    )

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

    /** Whether the user brings the card when it is asked for, see [CardConnector.tap]. */
    internal val hasTap: Boolean get() = observed.tap != null

    /** That a card is waited for after the PIN, and why the last try didn't do. Null when none is. */
    val wanted: StateFlow<CardWanted?> get() = session.wanted

    /** Whom the card was waited for last, or null when that was for something else than an entry, such as a sync. */
    @Volatile
    internal var wantedFor: PromptSource? = null
        private set

    /**
     * What the user was asked to bring the card for, if [stopUse] can stop it: from when the card is waited for until
     * it isn't in use any more. Null for anything else, such as what goes on in the background, and on a computer,
     * where nobody is asked for the card.
     */
    val use: StateFlow<CardUse?> = mutableUse.asStateFlow()

    /**
     * Stops what the user was asked to bring the card for, and returns whether there was something. What the card is
     * doing at that moment is finished first, and [busySince] tells when that is.
     */
    @IgnorableReturnValue
    fun stopUse(): Boolean {
        val stopped = mutableUse.getAndUpdate { null } ?: return false
        stopped.stop()
        return true
    }

    private val mutableUses = MutableStateFlow(0)

    /** How many times the user has used the card for an entry, and it worked. Follows once the card is free again. */
    internal val uses: StateFlow<Int> = mutableUses.asStateFlow()

    init {
        scope.launch {
            combine(settings, phone?.canShowPin ?: flowOf(false), ::pinPolicy).collectLatest {
                cache.policy = it
                while (true) {
                    checkPin()
                    delay(PIN_CHECK_INTERVAL)
                }
            }
        }
    }

    /** Those of uses that wait for their turn, and may have a PIN already. Empty without a tap. */
    private val queued = CopyOnWriteArraySet<PinPrompt>()

    /** Has [clearPin] forget the PIN in [prompt] too, until the returned handle is closed. Only with a tap. */
    internal fun forgetsToo(prompt: PinPrompt): AutoCloseable {
        if (hasTap) queued += prompt
        return AutoCloseable { queued -= prompt }
    }

    /** Ends what has a PIN and waits, for its turn or for a tap. */
    private fun stopWithPin() {
        for (prompt in queued) prompt.forget()
        session.stopWaiting()
    }

    private suspend fun beforeTap() {
        val source = currentCoroutineContext()[PromptSource]
        wantedFor = source
        mutableUse.value = (source?.stop ?: currentCoroutineContext()[BegunAt]?.stop)?.let(::CardUse)
        // It got its PIN before that, and would only find out now.
        if (prompts.isStopped()) session.stopWaiting()
    }

    /** Ends what waits for a tap, whatever it is for, as if the user had cancelled its PIN prompt. */
    internal fun stopWaiting() = session.stopWaiting()

    internal fun used() = mutableUses.update { it + 1 }

    /**
     * Whether an OpenPGP card is connected. Asks for nothing. Waits while the [session] is in use, also when it is the
     * user who is being waited for.
     */
    suspend fun isPresent(): Outcome<Unit, CardIoError> = session.withCard { _, _ -> }

    /**
     * Has [action] called whenever the PIN is forgotten, by the user, at the end, or as its time is over: before
     * [clearPin] returns, and on any thread. It is for what only stays decrypted while the PIN is remembered.
     */
    fun onForgotten(action: () -> Unit) {
        forgetting += action
    }

    private fun forgotten() {
        for (action in forgetting) action()
    }

    /**
     * Forgets the PIN. The cached one is wiped before this returns, and one that is being entered or used now won't be
     * cached. A prompt that is showing stays. What waits for a tap ends without one, since it has the PIN already. So
     * does an entry's use that has its PIN and waits for its turn, when the user brings the card.
     *
     * The card is locked afterwards, in [scope], once the [session] is free. That is best effort, as there may be no
     * card. The returned job ends when that is over, whether or not the card was locked. Wait for it with a time limit,
     * since a prompt can keep the session busy for as long as the user likes.
     */
    @IgnorableReturnValue
    fun clearPin(): Job {
        cache.clear()
        checkPin()
        forgotten()
        stopWithPin()
        return lockCard()
    }

    /**
     * Answers a PIN prompt that shows with no, and ends what waits for a tap. What began before this, and has
     * [begin] in its context, can't ask for either any more. To forget one, too, call [clearPin] after this.
     */
    fun stopAsking() {
        prompts.stop()
        session.stopWaiting()
    }

    /**
     * For the coroutine context of something that begins now, and may ask for the PIN, see [stopAsking]. [stop] ends it
     * for [stopUse], on any thread. Without that, it can't be stopped while it uses the card.
     */
    internal fun begin(stop: (() -> Unit)? = null): CoroutineContext = prompts.begin(stop)

    /**
     * As [clearPin], for when the app ends. But it leaves the card alone unless that has accepted a PIN here since it
     * was last locked: it may be unlocked for another program. After a lock that failed, it tries again.
     */
    @IgnorableReturnValue
    fun clearPinAtEnd(): Job {
        cache.clear()
        checkPin()
        forgotten()
        stopWithPin()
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

    /** Wipes the PIN if it has been idle for too long, for when the computer wakes up. */
    fun forgetIfDue() {
        checkPin()
    }

    /** Whether the PIN is cached at this moment, where [pinCached] can miss for a while that it has expired. */
    internal fun isPinCached(): Boolean = checkPin()

    /** Wipes the PIN if it has expired, updates [pinCached], and returns it. */
    @IgnorableReturnValue
    private fun checkPin(): Boolean = synchronized(pinCheck) { cache.isCached.also { cached.value = it } }

    private fun pinPolicy(settings: Settings, canShowPin: Boolean): PinCachePolicy =
        if (canShowPin && phone?.isUntilForgotten(settings) == true) PinCachePolicy.UntilCleared
        else settings.idleTimeout()

    private fun Settings.idleTimeout() = PinCachePolicy.IdleTimeout(pinIdleMinutes.minutes)

    private companion object {
        val PIN_CHECK_INTERVAL = 30.seconds
    }
}

/** Something that the user has started and that has the card, or waits for it, see [CardAccess.use]. */
class CardUse internal constructor(internal val stop: () -> Unit)
