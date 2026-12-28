package no.rosbach.pass.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.edit.EditorState
import no.rosbach.pass.app.fill.FillRules
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/**
 * What is different on a phone: the PIN can be remembered until the user forgets it, see [Settings.pinUntilForgotten].
 * That only holds while [canShowPin], which is whether the user can see that it is remembered, and swipe it away.
 * Otherwise it is remembered for [Settings.pinIdleMinutes], as on a computer. When that is because of a setting of
 * Android, [hiddenBy] says which, and [onAllow] opens the place where the user can change it.
 *
 * [fill] is about filling in other apps, or null where that can't be.
 */
class PhoneRules(
    val canShowPin: StateFlow<Boolean>,
    val hiddenBy: StateFlow<HiddenBy?> = MutableStateFlow(null),
    val fill: FillRules? = null,
    val onAllow: (HiddenBy) -> Unit = {},
) {
    /** Whether the user wants that. */
    fun isUntilForgotten(settings: Settings): Boolean = settings.pinUntilForgotten ?: true
}

/** What the user has set in Android that keeps the app from showing that the PIN is remembered. */
enum class HiddenBy {
    NOTIFICATIONS,

    /** The battery use is "Restricted". Android then takes the service away when it likes, without a word. */
    BATTERY,
}

/** The first thing to change, or null when nothing is in the way. */
fun hiddenBy(canNotify: Boolean, isRestricted: Boolean): HiddenBy? = when {
    !canNotify -> HiddenBy.NOTIFICATIONS
    isRestricted -> HiddenBy.BATTERY
    else -> null
}

/**
 * Whether the PIN is remembered, and the user could be asked to let a notification show that, as they want it to be
 * remembered until they forget it. Not while the card is in use or waited for, since a question on the screen takes a
 * key at the phone away from the app.
 */
fun isPinHidden(card: CardAccess, settings: StateFlow<Settings>): Flow<Boolean> = combine(
    settings, card.pinCached, card.phone?.canShowPin ?: flowOf(true), card.busySince, card.wanted,
) { settings, isCached, canShow, busySince, wanted ->
    card.phone?.isUntilForgotten(settings) == true && isCached && !canShow && busySince == null && wanted == null
}.distinctUntilChanged()

/** Why the app must go on in the background. */
data class KeepAlive(val pin: Boolean, val clipboardUntil: Instant?, val unsaved: Boolean) {
    val isNeeded: Boolean get() = notice != null

    /** What the notification says, or null when it isn't needed. With the PIN, it tells of a draft too. */
    val notice: KeepAliveNotice?
        get() = when {
            pin -> if (unsaved) KeepAliveNotice.PIN_AND_DRAFT else KeepAliveNotice.PIN
            clipboardUntil != null -> KeepAliveNotice.COPY
            unsaved -> KeepAliveNotice.DRAFT
            else -> null
        }

    internal companion object {
        val NOTHING = KeepAlive(pin = false, clipboardUntil = null, unsaved = false)
    }
}

/** What the notification can say. It tells nothing that is from the store. */
enum class KeepAliveNotice(val title: String, val text: String) {
    PIN("YubiKey PIN remembered", "Swipe away to forget it."),
    PIN_AND_DRAFT(PIN.title, PIN.text + "\nA password isn't saved yet. Tap to open it."),
    COPY("Copied", "Cleared from the clipboard soon."),
    DRAFT("Unsaved password", "Open pass to save it."),
    ;

    /** Whether it says that the PIN is remembered. Swiping it away then forgets that, and only that. */
    val isPinShown: Boolean get() = this == PIN || this == PIN_AND_DRAFT
}

/** Follows what the user would lose if the app ended now, with the drafts in all [editors]. */
fun keepAlive(card: CardAccess, clipboard: SecretClipboard, editors: List<StateFlow<EditorState?>>): Flow<KeepAlive> {
    // Without any, a combination of them would never say anything.
    val unsaved = if (editors.isEmpty()) flowOf(false)
    else combine(editors) { states -> states.any { it?.isDirty == true } }
    return combine(card.pinCached, clipboard.clearsAt, unsaved, ::KeepAlive).distinctUntilChanged()
}

/** The service that keeps the app alive while it runs, and has the notification. */
interface KeepAliveRunner {
    /** Has the notification say [notice], also when it was swiped away. Returns false when Android refuses that. */
    fun show(notice: KeepAliveNotice): Boolean

    /** Takes the notification away and ends the service. */
    fun end()
}

/**
 * Decides when the [KeepAliveRunner] runs, and what it says. It runs while [needs] say so, but Android only lets it
 * start while the app is in front, see [onFront]. [start] asks for it, and returns false when Android refuses. If not,
 * Android calls [onStarted] soon.
 *
 * [canShowPin] is only true while notifications are allowed, see [onHidden], and nothing is remembered that no
 * notification shows, whatever the reason: a start that was refused, or a service that Android has ended. So the PIN is
 * never remembered without a limit, and unseen. The time that it has been idle for counts from its last use. The same
 * goes for a start, or a [KeepAliveRunner], that throws, which [onFailure] is told of.
 *
 * Only to be used on one thread, that of [scope], which is where [needs] are followed too.
 */
class KeepAliveControl(
    private val needs: Flow<KeepAlive>,
    private val scope: CoroutineScope,
    private val start: () -> Boolean,
    private val forgetPin: () -> Unit,
    private val clearClipboard: () -> Unit,
    private val onFailure: (Exception) -> Unit,
) {
    private var needed = KeepAlive.NOTHING
    private var isAllowed = false
    private var isInFront = false

    /** Whether [needs] are followed, without which [needed] says nothing. */
    private var isFollowing = true

    /** Null when there is none, or it was told to end. */
    private var service: KeepAliveRunner? = null

    /** What the service was asked for with, until it comes. */
    private var startingWith: KeepAliveNotice? = null

    /** What the notification says, or would, if the user hadn't swiped it away. Null when it has to be shown anew. */
    private var shown: KeepAliveNotice? = null

    private val mutableCanShowPin = MutableStateFlow(false)

    /** For [PhoneRules]. */
    val canShowPin: StateFlow<Boolean> = mutableCanShowPin.asStateFlow()

    init {
        val _ = scope.launch {
            try {
                needs.collect(::follow)
            } finally {
                isFollowing = false
                updateRules()
            }
        }
    }

    /** Whether any screen of the app can be seen. */
    fun onFront(isInFront: Boolean) {
        this.isInFront = isInFront
        update()
    }

    private val mutableHiddenBy = MutableStateFlow<HiddenBy?>(null)

    /** For [PhoneRules]. */
    val hiddenBy: StateFlow<HiddenBy?> = mutableHiddenBy.asStateFlow()

    /** Whether something in Android's settings keeps the user from seeing this notification. */
    fun onHidden(by: HiddenBy?) {
        mutableHiddenBy.value = by
        val isAllowed = by == null
        // While they weren't, Android took it away.
        if (isAllowed && !this.isAllowed) shown = null
        this.isAllowed = isAllowed
        update()
    }

    /** That [service] runs, as [start] asked for. It has shown something when this returns, or Android ends the app. */
    fun onStarted(service: KeepAliveRunner) {
        val asked = startingWith
        startingWith = null
        this.service = service
        shown = null
        // It isn't needed any more, and is about to end.
        if (!needed.isNeeded) {
            val _ = attempt { service.show(asked ?: KeepAliveNotice.DRAFT) }
        }
        update()
    }

    /** That [service] is gone, or going, whoever wanted that. */
    fun onEnded(service: KeepAliveRunner) {
        // Another may be on its way already.
        if (this.service !== service) return
        this.service = null
        shown = null
        // Not started again until the app comes to the front, or it could go on like that.
        updateRules()
    }

    /**
     * That the user has swiped the notification away while it said [notice], or has chosen what is in it. Does what it
     * said. What it says may have changed just before that, and then this can forget a PIN that was given since, but it
     * never touches a draft. What is still needed is shown, but for a draft whose own notice was swiped away.
     */
    fun onSwiped(notice: KeepAliveNotice) {
        when (notice) {
            KeepAliveNotice.PIN, KeepAliveNotice.PIN_AND_DRAFT -> forgetPin()
            KeepAliveNotice.COPY -> clearClipboard()
            KeepAliveNotice.DRAFT -> return
        }
        shown = null
        // Not only through the collector, which hears of nothing when the PIN is given again right after this.
        val _ = scope.launch { follow(needs.first()) }
    }

    private fun follow(next: KeepAlive) {
        needed = next
        update()
    }

    private val canStart get() = isFollowing && isInFront

    private fun update() {
        val notice = needed.notice
        val running = service
        when {
            running == null ->
                if (notice != null && canStart && startingWith == null && attempt(start)) startingWith = notice
            notice == null -> end(running)
            notice != shown -> if (attempt { running.show(notice) }) shown = notice else end(running)
        }
        updateRules()
    }

    private fun end(running: KeepAliveRunner) {
        service = null
        shown = null
        val _ = attempt {
            running.end()
            true
        }
    }

    /** Whether Android did it. One that throws in a way that nobody expected didn't. */
    private fun attempt(ask: () -> Boolean): Boolean = try {
        ask()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onFailure(e)
        false
    }

    private fun updateRules() {
        val isPinShown = service != null && shown?.isPinShown == true
        mutableCanShowPin.value = isFollowing && isAllowed && (!needed.pin || isPinShown)
    }
}
