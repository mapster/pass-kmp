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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.quick.QuickSearch
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.quick.QuickPopup
import org.slf4j.LoggerFactory
import java.awt.EventQueue
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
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
 * It closes when something was copied, and when the focus has been gone for 300 ms while nothing goes on. A shorter
 * loss is common when it has just been shown.
 *
 * When [copiesNeedFocus], as under Sway, other programs only get what is copied while a window of the app has the
 * focus, and for a moment after. So it then closes only after that moment. When the user went to another window while
 * the copy waited for the card, it stays open and shows [waiting]. Once it has the focus, [clipboard] offers the text
 * again. The text is cleared in time all the same, and then this closes too.
 */
class Popup(
    val search: QuickSearch,
    private val secrets: SecretClipboard,
    private val clipboard: DesktopClipboard,
    private val copiesNeedFocus: Boolean,
    private val scope: CoroutineScope,
) {
    private enum class Focus { NOT_YET, HERE, GONE }

    var isVisible: Boolean by mutableStateOf(false)
        private set

    /** The entry that something was copied from, which other programs only get when the popup has the focus again. */
    var waiting: EntryName? by mutableStateOf(null)
        private set

    /** How many times it was shown. */
    var showings: Int by mutableStateOf(0)
        private set

    /** The time from the last [show] to the first frame after it, or null until there is one. */
    @Volatile
    var firstFrameAfter: Duration? = null
        private set

    private var shownAt = TimeSource.Monotonic.markNow()
    private var focus = Focus.NOT_YET
    private val isOnScreen = MutableStateFlow(false)

    /** What was copied, until other programs have it. */
    private var copied: EntryName? = null

    /** Closes it later, after a copy or without the focus. */
    private var closing: Job? = null

    /** Shows the window again once it is gone from the screen. */
    private var reopening: Job? = null
    private val isReopening: Boolean get() = reopening?.isActive == true

    init {
        // At once, or a copy could be missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { search.copied.collect(::onCopied) }
        scope.launch { search.state.collect { closeWithoutFocus() } }
        scope.launch { secrets.clearsAt.collect { if (copied != null && secrets.clearsAt.value == null) hide() } }
    }

    /** Shows it with an empty search. When it is open behind another window, it comes back to the front. */
    fun show() {
        stopClosing()
        copied = null
        // Before the window is there, so that the old search never shows.
        search.opened()
        waiting = null
        shownAt = TimeSource.Monotonic.markNow()
        firstFrameAfter = null
        showings++
        if (isReopening) return
        val wasLeft = isVisible && focus == Focus.GONE
        if (wasLeft) {
            // The window manager gives the focus to a window that appears. Asking for it leaves the popup without keys.
            isVisible = false
            focus = Focus.NOT_YET
            reopening = scope.launch {
                val _ = withTimeoutOrNull(1.seconds) { isOnScreen.first { !it } }
                isVisible = true
            }
        } else {
            if (!isVisible) focus = Focus.NOT_YET
            isVisible = true
        }
    }

    /** Closes it, and stops what goes on in it, since nobody would see that. */
    fun hide() {
        stopClosing()
        reopening?.cancel()
        copied = null
        waiting = null
        isVisible = false
        val _ = search.back()
    }

    internal fun onFocusGained() {
        focus = Focus.HERE
        stopClosing()
        if (copied == null) return
        if (clipboard.offerAgain()) closeAfterCopy() else hide()
    }

    internal fun onFocusLost() {
        focus = Focus.GONE
        copied?.let(::waitForFocus)
        closeWithoutFocus()
    }

    internal fun onScreen(isThere: Boolean) {
        isOnScreen.value = isThere
    }

    internal fun onFirstFrame() {
        val time = shownAt.elapsedNow()
        firstFrameAfter = time
        LOG.debug("The popup was drawn after {}", time)
    }

    private fun onCopied(name: EntryName) {
        if (!isVisible && !isReopening) return
        if (!copiesNeedFocus) return hide()
        copied = name
        if (focus == Focus.HERE) return closeAfterCopy()
        waitForFocus(name)
    }

    private fun waitForFocus(name: EntryName) {
        stopClosing()
        clipboard.hold()
        waiting = name
    }

    private fun closeAfterCopy() = closeAfter(HAND_OVER)

    private fun closeWithoutFocus() {
        if (copied != null) return
        val isLeft = isVisible && focus == Focus.GONE && search.state.value.phase == QuickPhase.Searching
        if (!isLeft) stopClosing() else if (closing == null) closeAfter(LEFT_FOR)
    }

    private fun closeAfter(time: Duration) {
        stopClosing()
        // When this is cancelled, it doesn't go on after the delay, even if that was over.
        closing = scope.launch {
            delay(time)
            hide()
        }
    }

    private fun stopClosing() {
        closing?.cancel()
        closing = null
    }

    private companion object {
        val LOG = LoggerFactory.getLogger(Popup::class.java)

        val LEFT_FOR = 300.milliseconds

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
internal fun PopupWindow(popup: Popup) {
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
                window.removeWindowFocusListener(focus)
                window.removeComponentListener(showing)
            }
        }
        AppTheme {
            val waiting = popup.waiting
            if (waiting != null) Waiting(waiting) else QuickPopup(popup.search, popup::hide, field)
        }
        LaunchedEffect(popup.showings) {
            if (popup.showings == 0) return@LaunchedEffect
            state.position = CENTER
            // The second one starts when the first has been drawn.
            repeat(2) { withFrameNanos {} }
            popup.onFirstFrame()
        }
    }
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
