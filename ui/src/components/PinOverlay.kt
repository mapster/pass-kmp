package no.rosbach.pass.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message

/**
 * A place for the focus where typing does nothing. Tab goes past it, but goes on from there. It is for when a PIN may
 * be typed on after its field is gone, or before that has come: those letters must not end up in a text field, and an
 * Enter must not press a button.
 */
internal class RestingPlace {
    private val requester = FocusRequester()
    private var isWanted by mutableStateOf(false)

    /** Whether it is on the screen. Asking a requester for the focus when it isn't makes Compose print a warning. */
    private var isAttached = false

    /** Returns whether it has the focus now. It hasn't when it isn't showing. */
    @IgnorableReturnValue
    fun takeFocus(): Boolean {
        if (!isAttached) return false
        isWanted = true
        return requester.requestFocus()
    }

    /** Tells [place] when it comes and goes. */
    private class Presence(var place: RestingPlace) : Modifier.Node() {
        override fun onAttach() {
            place.isAttached = true
        }

        override fun onDetach() {
            place.isAttached = false
        }
    }

    private data class PresenceElement(val place: RestingPlace) : ModifierNodeElement<Presence>() {
        override fun create() = Presence(place)

        override fun update(node: Presence) {
            if (node.place === place) return
            node.place.isAttached = false
            node.place = place
            place.isAttached = true
        }
    }

    val modifier: Modifier = PresenceElement(this)
        .focusRequester(requester)
        .onFocusChanged { if (!it.isFocused) isWanted = false }
        .focusProperties { canFocus = isWanted }
        .focusable()
}

/**
 * Keeps the PIN out of everything under a [PinOverlay] but its own field. Whoever starts something that may ask for the
 * PIN calls [rest] first, and every text field has the [guard].
 */
internal class PinGuard(private val phase: () -> QuickPhase) {
    val whole = RestingPlace()
    private var last = whole

    /** Whether typing is for the text fields. It goes by the models, since the screen can be a frame behind. */
    val takesTyping: Boolean
        get() = when (phase()) {
            QuickPhase.Searching, is QuickPhase.Failed -> true
            is QuickPhase.Pin, is QuickPhase.WaitingForCard, is QuickPhase.Tap, is QuickPhase.Working -> false
        }

    /** Undoes what the user types in a field while that isn't for it, also when it comes from an input method. */
    val guard = InputTransformation { if (!takesTyping) revertAllChanges() }

    /** Takes the focus away from any field or button, to [place], and back there when the PIN field goes away. */
    fun rest(place: RestingPlace = whole) {
        last = place
        restAgain()
    }

    internal fun restAgain() {
        if (!last.takeFocus()) whole.takeFocus()
    }
}

/**
 * Shows [content], and the PIN field over it while [phase] is [QuickPhase.Pin]. Then nothing under it can be used.
 * [phases] tells when [phase] may have changed. [onBack] is for Esc and Cancel, and returns whether there was something
 * to go back from. [subject] says what a PIN is for that isn't for an entry.
 *
 * From the first moment that a PIN is asked for, what is typed goes to its field. While something goes on that may ask
 * for one, it goes nowhere. When the field goes away, for whatever reason, the focus is never on a text field or a
 * button, as the user may still be typing.
 *
 * Keys only reach the screen while something in it has the focus. So when what has it goes away, or can't be used any
 * more, the focus goes to a [RestingPlace].
 */
@Composable
internal fun PinOverlay(
    phases: Flow<QuickPhase>,
    phase: () -> QuickPhase,
    onBack: () -> Boolean,
    subject: String? = null,
    content: @Composable (PinGuard) -> Unit,
) {
    val guard = remember(phases) { PinGuard(phase) }
    val pins = remember(phases) { PinInputs { (phase() as? QuickPhase.Pin)?.prompt } }
    LaunchedEffect(pins) { phases.collect { pins.follow() } }
    val current by phases.collectAsState(phase())
    val shown = current as? QuickPhase.Pin
    val pin = pins.current?.takeIf { it.prompt === shown?.prompt }

    val field = remember { FocusRequester() }
    val cancel = remember { FocusRequester() }
    var isCancelFocused by remember { mutableStateOf(false) }
    var hasFocus by remember { mutableStateOf(false) }
    if (pin != null) {
        DisposableEffect(guard) {
            onDispose {
                isCancelFocused = false
                guard.restAgain()
            }
        }
    }

    fun onPinKey(event: KeyEvent, pin: PinInput): Boolean {
        when (event.key) {
            Key.Enter, Key.NumPadEnter -> if (isCancelFocused) return false else pin.submit()
            Key.Tab -> (if (isCancelFocused) field else cancel).requestFocus()
            // For the field or the button, but for nothing under them before those have the focus.
            else -> return !pin.isFocused && !isCancelFocused
        }
        return true
    }

    fun onKey(event: KeyEvent): Boolean {
        val pin = pins.follow()
        return when {
            event.type == KeyEventType.KeyUp -> false
            event.type == KeyEventType.KeyDown ->
                if (event.key == Key.Escape) onBack() else pin != null && onPinKey(event, pin)
            // What is typed.
            guard.takesTyping || pin?.isFocused == true -> false
            else -> {
                if (!isCancelFocused) event.typed()?.let { pin?.type(it) }
                true
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent(::onKey)
            .onFocusChanged { hasFocus = it.hasFocus }
            .then(guard.whole.modifier),
    ) {
        Box(Modifier.fillMaxSize().then(if (pin == null) Modifier else Modifier.clearAndSetSemantics {})) {
            content(guard)
        }
        if (pin != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f))
                    // Keeps the mouse from what is under it.
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) for (change in awaitPointerEvent().changes) change.consume()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = Modifier.padding(24.dp).widthIn(max = 480.dp),
                    shape = MaterialTheme.shapes.large,
                    tonalElevation = 6.dp,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        PinEntry(pin, field, shown?.error?.message()) {
                            val entry = shown?.entry
                            if (entry != null) PinSubject(entry.path.forDisplay()) else subject?.let { PinSubject(it) }
                        }
                        TextButton(
                            onClick = { val _ = onBack() },
                            modifier = Modifier
                                .padding(bottom = 12.dp)
                                .focusRequester(cancel)
                                .onFocusChanged { isCancelFocused = it.isFocused },
                        ) { Text("Cancel") }
                    }
                }
            }
        }
    }
    // After the content, which may take the focus itself.
    LaunchedEffect(hasFocus) {
        if (!hasFocus) guard.restAgain()
    }
}

/** What the PIN is for. */
@Composable
internal fun PinSubject(text: String) = EndOfText(
    text = AnnotatedString(text),
    style = MaterialTheme.typography.bodyMedium
        .copy(color = MaterialTheme.colorScheme.onSurfaceVariant, textDirection = TextDirection.Ltr),
)
