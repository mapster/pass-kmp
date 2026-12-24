package no.rosbach.pass

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.quick.Copied
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.quick.QuickSearch
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.quick.QuickPopup
import org.slf4j.LoggerFactory
import java.awt.Component
import java.awt.Container
import java.awt.EventQueue
import java.awt.FocusTraversalPolicy
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusEvent
import java.awt.event.FocusListener
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * When the window of [search] shows, and when it closes by itself. Everything here is for the UI thread, which [scope]
 * must run on.
 *
 * Whatever it was doing, [show] ends with a window that has the focus. The window manager gives that to a window that
 * appears. Asking for it leaves the popup without keys under Sway. So a window that is there without the focus, or is
 * still on its way off the screen, is hidden for good and shown again, and once more if that didn't help. One that has
 * the focus and still gets no keys then is replaced by a new one, which takes longer to show.
 *
 * It closes when something was copied, and when the focus has been gone for 300 ms while nothing goes on. A shorter
 * loss is common when it has just been shown.
 *
 * When [copiesNeedFocus], as under Sway, other programs only get what is copied while a window of the app has the
 * focus, and for a moment after. So it then closes only after that moment. When the user went to another window while
 * the copy waited for the card, it stays open and shows [waiting]. Once it has the focus, [clipboard] offers the text
 * again, also when it was asked for by [show], and then it stays open for the new search. The text is cleared in time
 * all the same, and then a popup that only waits closes too.
 *
 * Sway sometimes takes the clipboard back a moment after that, for what it had before, and no event tells. So when the
 * text is gone at the end of that moment, it is offered again. If that doesn't help either, [search] shows an error.
 *
 * [onDelivered] is called when other programs can get what was copied.
 */
class Popup(
    val search: QuickSearch,
    private val secrets: SecretClipboard,
    private val clipboard: DesktopClipboard,
    private val copiesNeedFocus: Boolean,
    private val scope: CoroutineScope,
    private val onDelivered: (Copied) -> Unit = {},
) {
    private enum class Focus { NOT_YET, HERE, GONE }

    /** What came of showing the window. */
    private enum class Result { READY, NO_KEYS, NO_FOCUS }

    /** The popup closes once others have what was copied, unless there is a new search since. */
    private data class Pending(val copy: Copied, val closes: Boolean)

    var isVisible: Boolean by mutableStateOf(false)
        private set

    /** The entry that something was copied from, which other programs only get when the popup has the focus again. */
    var waiting: EntryName? by mutableStateOf(null)
        private set

    /** How many times it was shown. */
    var showings: Int by mutableStateOf(0)
        private set

    /** How many times the window had to be replaced by a new one. */
    var replacements: Int by mutableStateOf(0)
        private set

    /** The time from the last [show] to the first frame after it, or null until there is one. */
    @Volatile
    var firstFrameAfter: Duration? = null
        private set

    private var shownAt = TimeSource.Monotonic.markNow()
    private val focus = MutableStateFlow(Focus.NOT_YET)
    private val hasKeys = MutableStateFlow(false)
    private val isOnScreen = MutableStateFlow(false)

    /** What was copied, until other programs have it. */
    private var copied: Pending? = null

    /** Closes it later, after a copy or without the focus. */
    private var closing: Job? = null

    /** Gets the window on the screen with the focus. Null once it has that, or won't get it. */
    @Volatile
    private var presenting: Job? = null

    /** Whether it still sees to it that the window gets the focus, and would take it back from another. */
    internal val isPresenting: Boolean get() = presenting != null

    init {
        // At once, or a copy could be missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { search.copied.collect(::onCopied) }
        scope.launch { search.state.collect { closeWithoutFocus() } }
        scope.launch { secrets.clearsAt.collect { if (secrets.clearsAt.value == null) onCleared() } }
    }

    /** Shows it with an empty search and the focus. When it is open behind another window, it comes to the front. */
    fun show() {
        stopClosing()
        // Before the window is there, so that the old search never shows.
        search.opened()
        waiting = null
        shownAt = TimeSource.Monotonic.markNow()
        firstFrameAfter = null
        showings++
        copied = copied?.copy(closes = false)
        if (copied != null && focus.value == Focus.HERE) finishCopySoon()
        // One that is there already sees that it was asked for again.
        if (presenting == null) presenting = scope.launch { present() }
    }

    private suspend fun present() {
        var request: Int
        do {
            request = showings
            if (!isVisible || focus.value != Focus.HERE) reappear()
            var result = awaitResult()
            if (result != Result.READY) {
                reappear()
                result = awaitResult()
            }
            if (result == Result.NO_KEYS) {
                LOG.warn("The popup gets no keys, and is replaced")
                reappear(anew = true)
                val _ = awaitResult()
            }
        } while (showings != request)
        presenting = null
        if (focus.value != Focus.HERE) copied?.let { waitForFocus(it.copy) }
        closeWithoutFocus()
    }

    private suspend fun reappear(anew: Boolean = false) {
        isVisible = false
        val _ = withTimeoutOrNull(1.seconds) { isOnScreen.first { !it } }
        if (anew) replacements++
        focus.value = Focus.NOT_YET
        hasKeys.value = false
        isVisible = true
    }

    /**
     * Waits until it is clear whether the window has the focus and gets keys. It can lose both and get them back when
     * it appears, and the keys also when a field gets the focus.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitResult(): Result {
        // The first one of a process takes its time.
        val _ = withTimeoutOrNull(5.seconds) { isOnScreen.first { it } } ?: return Result.NO_FOCUS
        val lasting = combine(focus, hasKeys) { focus, hasKeys ->
            when (focus) {
                Focus.NOT_YET -> null
                Focus.GONE -> Result.NO_FOCUS
                Focus.HERE -> if (hasKeys) Result.READY else Result.NO_KEYS
            }
        }.mapLatest {
            delay(if (it == Result.READY) HERE_FOR else LEFT_FOR)
            it
        }
        return withTimeoutOrNull(1.seconds) { lasting.first { it != null } } ?: Result.NO_FOCUS
    }

    /** Closes it, and stops what goes on in it, since nobody would see that. */
    fun hide() {
        stopClosing()
        presenting?.cancel()
        presenting = null
        forgetCopy()
        waiting = null
        isVisible = false
        val _ = search.back()
    }

    internal fun onFocusGained() {
        focus.value = Focus.HERE
        stopClosing()
        if (copied == null) return
        // When that fails, it is tried again.
        val _ = clipboard.offerAgain()
        finishCopySoon()
    }

    internal fun onFocusLost() {
        // The window from before it was hidden may still tell.
        if (focus.value == Focus.NOT_YET) return
        focus.value = Focus.GONE
        copied?.let { waitForFocus(it.copy) }
        closeWithoutFocus()
    }

    internal fun onScreen(isThere: Boolean) {
        isOnScreen.value = isThere
    }

    /** Whether the part of the window that takes keys has AWT's focus. */
    internal fun onKeys(areComing: Boolean) {
        hasKeys.value = areComing
    }

    internal fun onFirstFrame() {
        val time = shownAt.elapsedNow()
        firstFrameAfter = time
        LOG.debug("The popup was drawn after {}", time)
    }

    private fun onCopied(copy: Copied) {
        if (!copiesNeedFocus) onDelivered(copy)
        if (!isVisible && presenting == null) return
        // Otherwise it was asked for between the copy and this.
        val closes = copy.opening == search.openings.value
        if (!copiesNeedFocus) return if (closes) hide() else Unit
        copied = Pending(copy, closes)
        // Until it is finished, as the clipboard may be taken before the popup hears that the focus is gone.
        clipboard.hold()
        if (focus.value == Focus.HERE) finishCopySoon() else waitForFocus(copy)
    }

    private fun waitForFocus(copy: Copied) {
        stopClosing()
        // Otherwise the focus is on its way.
        if (presenting != null) return
        copied = Pending(copy, closes = true)
        waiting = copy.entry
    }

    private fun onCleared() {
        if (copied != null) finishCopy()
    }

    /** Other programs have what was copied, or can't get it any more. */
    private fun finishCopy() {
        val closes = copied?.closes == true
        forgetCopy()
        if (closes) hide()
    }

    private fun forgetCopy() {
        if (copied == null) return
        copied = null
        clipboard.release()
    }

    /** Finishes the copy once others have had the time to get it. It has the focus until then, or this is stopped. */
    private fun finishCopySoon(offersLeft: Int = 3): Unit = later(HAND_OVER) {
        when {
            // The time of the text has run out just now.
            secrets.clearsAt.value == null -> finishCopy()
            clipboard.hasText -> {
                copied?.let { onDelivered(it.copy) }
                finishCopy()
            }
            offersLeft > 0 -> {
                LOG.info("The clipboard was taken back, so the text is offered again")
                val _ = clipboard.offerAgain()
                finishCopySoon(offersLeft - 1)
            }
            else -> failCopy()
        }
    }

    private fun failCopy() {
        val failed = copied ?: return
        LOG.warn("The clipboard was taken back every time, so the copy failed")
        forgetCopy()
        // There is nothing to clear any more.
        secrets.clearNow()
        search.notDelivered(failed.copy)
    }

    private fun closeWithoutFocus() {
        if (copied != null) return
        val isLeft = isVisible && presenting == null && focus.value == Focus.GONE &&
            search.state.value.phase == QuickPhase.Searching
        if (!isLeft) stopClosing() else if (closing == null) later(LEFT_FOR, ::hide)
    }

    private fun later(time: Duration, block: () -> Unit) {
        stopClosing()
        // When this is cancelled, it doesn't go on after the delay, even if that was over.
        closing = scope.launch {
            delay(time)
            closing = null
            block()
        }
    }

    private fun stopClosing() {
        closing?.cancel()
        closing = null
    }

    internal companion object {
        private val LOG = LoggerFactory.getLogger(Popup::class.java)

        private val LEFT_FOR = 300.milliseconds

        /** Longer than it takes to hear that another window had just taken the focus. */
        private val HERE_FOR = 100.milliseconds

        /**
         * Sway asks for the types of what was copied before it passes it on, and drops it if the focus is gone by then.
         * That has always been quick enough, so this is only to be sure when the computer is busy.
         */
        val HAND_OVER = 100.milliseconds
    }
}

/**
 * The window of [popup]. It is there as long as that is, and only hidden, as a new one takes longer to show. It must
 * never ask for the focus or to come to the front: under Sway, it then gets no keys.
 */
@Composable
internal fun PopupWindow(popup: Popup) = key(popup.replacements) {
    val state = rememberWindowState(position = CENTER, size = DpSize(640.dp, 420.dp))
    // It isn't shown before it has its content and its listeners, which would miss that it gets the focus. Letters that
    // are typed while that is still being made can be lost, too.
    var isMade by remember { mutableStateOf(false) }
    Window(
        onCloseRequest = popup::hide,
        state = state,
        visible = popup.isVisible && isMade,
        title = "passkmp-quick",
        undecorated = true,
        resizable = false,
        alwaysOnTop = true,
    ) {
        val field = remember { FocusRequester() }
        DisposableEffect(Unit) {
            val target = checkNotNull(window.keyTarget()) { "Nothing in the window takes keys" }
            // When a text field gets or loses the focus, Compose moves AWT's to an invisible component and back. If the
            // window is hidden meanwhile, AWT forgets which component had it, and asks this policy the next time. The
            // one that was there chooses the window itself, which takes no keys, and AWT then remembers that for good.
            window.focusTraversalPolicy = Only(target)
            val keys = object : FocusListener {
                override fun focusGained(e: FocusEvent) = popup.onKeys(true)
                override fun focusLost(e: FocusEvent) = popup.onKeys(false)
            }
            target.addFocusListener(keys)
            val focus = object : WindowFocusListener {
                override fun windowGainedFocus(e: WindowEvent) {
                    popup.onFocusGained()
                    // The field loses its focus each time that the window does, and that is soon after it is shown. Not
                    // now, as Compose hears about the focus of the window after this.
                    EventQueue.invokeLater { if (popup.isVisible && popup.waiting == null) field.requestFocus() }
                }

                override fun windowLostFocus(e: WindowEvent) = popup.onFocusLost()
            }
            val showing = object : ComponentAdapter() {
                override fun componentShown(e: ComponentEvent) = popup.onScreen(true)
                override fun componentHidden(e: ComponentEvent) = popup.onScreen(false)
            }
            window.addWindowFocusListener(focus)
            window.addComponentListener(showing)
            isMade = true
            onDispose {
                target.removeFocusListener(keys)
                window.removeWindowFocusListener(focus)
                window.removeComponentListener(showing)
            }
        }
        AppTheme {
            val waiting = popup.waiting
            if (waiting != null) Waiting(waiting) else QuickPopup(popup.search, popup::hide, field)
        }
        LaunchedEffect(popup.showings, popup.isVisible) {
            if (!popup.isVisible) return@LaunchedEffect
            state.position = CENTER
            // The second one starts when the first has been drawn.
            repeat(2) { withFrameNanos {} }
            popup.onFirstFrame()
        }
    }
}

/** The component in this window that Compose gets its keys from. */
private fun Container.keyTarget(): Component? = components.firstNotNullOfOrNull {
    if (it.keyListeners.isNotEmpty()) it else (it as? Container)?.keyTarget()
}

/** Gives the focus to nothing but [target]. */
private class Only(private val target: Component) : FocusTraversalPolicy() {
    override fun getComponentAfter(root: Container, component: Component) = target
    override fun getComponentBefore(root: Container, component: Component) = target
    override fun getFirstComponent(root: Container) = target
    override fun getLastComponent(root: Container) = target
    override fun getDefaultComponent(root: Container) = target
}

private val CENTER = WindowPosition(Alignment.Center)

/**
 * For when the focus was elsewhere during a copy from [entry], of its password, login or URL. A click gives the window
 * the focus, which is enough.
 */
@Composable
private fun Waiting(entry: EntryName) = Surface(Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        val typography = MaterialTheme.typography
        Text("Ready to copy", style = typography.titleMedium)
        Text("Click here to finish.", style = typography.bodyMedium)
        Text(
            text = entry.path.forDisplay(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            style = typography.bodyMedium,
        )
    }
}
