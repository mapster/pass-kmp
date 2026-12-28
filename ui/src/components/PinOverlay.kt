package no.rosbach.pass.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.ui.Device
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.LocalIsAsking
import kotlin.time.Instant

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

/** What stops what the user is asked for by a [PinOverlay], and only that. */
internal interface AskedFor {
    /** Whether [stop] can stop what uses the card now, while [phase] is what the screen shows. */
    @Composable
    fun canStopUse(phase: QuickPhase): Boolean

    /** Ends the PIN prompt that shows, what waits for the card, or what uses it. Does nothing when that is over. */
    fun stop()
}

/**
 * Shows [content], and the PIN field over it while [phase] is [QuickPhase.Pin]. Then nothing under it can be used.
 * [phases] tells when [phase] may have changed. [subject] says what a PIN is for that isn't for an entry.
 *
 * While something is over the content, Esc, the system's way to go back and Cancel only [stop][AskedFor.stop] what that
 * [asks for][asked]. When it can't be stopped, there is no Cancel, and the others do nothing. Otherwise Esc is for
 * [onBack], which returns whether there was something to go back from, and so is the system's way while [canGoBack].
 *
 * From the first moment that a PIN is asked for, what is typed goes to its field. While something goes on that may ask
 * for one, it goes nowhere. When the field goes away, for whatever reason, the focus is never on a text field or a
 * button, as the user may still be typing.
 *
 * Keys only reach the screen while something in it has the focus. So when what has it goes away, or can't be used any
 * more, the focus goes to a [RestingPlace].
 *
 * On a [Device] with a pad, that takes the place of the field, unless the user has chosen the [keyboard]. Without that,
 * the choice is only remembered here. On one with a tap, the [TapOverlay] shows in the same place while the card is
 * waited for, and then until it is read, which [cardSince] tells: since when it is in use.
 *
 * [purpose] is what an entry is opened for, in both. It doesn't show for what is asked for elsewhere in the app, which
 * has another. [tapNote] is what else to know before the card is brought. For [cardMustStay], see [tapStep].
 * Without [LocalIsAsking], neither shows, and only typing is kept away.
 */
@Composable
internal fun PinOverlay(
    phases: Flow<QuickPhase>,
    phase: () -> QuickPhase,
    asked: AskedFor,
    onBack: () -> Boolean = { false },
    canGoBack: Boolean = false,
    subject: String? = null,
    keyboard: PinKeyboard? = null,
    cardSince: StateFlow<Instant?> = NOT_IN_USE,
    cardMustStay: StateFlow<Boolean> = NOT_NEEDED,
    purpose: String? = null,
    tapNote: String? = null,
    content: @Composable (PinGuard) -> Unit,
) {
    val device = LocalDevice.current
    val guard = remember(phases) { PinGuard(phase) }
    val pins = remember(phases) { PinInputs { (phase() as? QuickPhase.Pin)?.prompt } }
    LaunchedEffect(pins) { phases.collect { pins.follow() } }
    val current by phases.collectAsState(phase())
    val shown = current as? QuickPhase.Pin
    val isAsking = LocalIsAsking.current
    val pin = pins.current?.takeIf { isAsking && it.prompt === shown?.prompt }
    val tap = if (device.hasTap && isAsking) tapStep(phases, cardSince, cardMustStay) else null
    val canStop = tap !is TapStep.Keep || asked.canStopUse(current)
    var isKeyboardChosen by remember { mutableStateOf(false) }
    val typing = keyboard ?: PinKeyboard(isKeyboardChosen) { isKeyboardChosen = it }
    val hasPad = device.hasPinPad && !typing.isChosen

    val field = remember { FocusRequester() }
    val buttons = remember { PinButton.entries.associateWith { FocusRequester() } }
    var focused by remember { mutableStateOf<PinButton?>(null) }
    var hasFocus by remember { mutableStateOf(false) }
    if (pin != null) {
        DisposableEffect(guard) {
            onDispose {
                focused = null
                guard.restAgain()
            }
        }
        // Also closes the keyboard of the phone, if a text field had it.
        DisposableEffect(guard, hasPad) {
            if (hasPad) guard.whole.takeFocus()
            onDispose {}
        }
    }

    /** From where the PIN is typed to each button and back, or the other way around. */
    fun moveFocus(isBackwards: Boolean) {
        val stops = listOf(null) + if (device.hasPinPad) PinButton.entries else listOf(PinButton.CANCEL)
        val next = stops[(stops.indexOf(focused) + if (isBackwards) -1 else 1).mod(stops.size)]
        when {
            next != null -> buttons.getValue(next).requestFocus()
            hasPad -> guard.whole.takeFocus()
            else -> field.requestFocus()
        }
    }

    fun onPinKey(event: KeyEvent, pin: PinInput): Boolean {
        val focused = focused
        // Or the arrows could take the focus to what is under the pad.
        if (hasPad && event.key in ARROWS) {
            moveFocus(isBackwards = event.key == Key.DirectionUp || event.key == Key.DirectionLeft)
            return true
        }
        when (event.key) {
            Key.Enter, Key.NumPadEnter -> if (focused != null) return false else pin.submit()
            Key.Tab -> moveFocus(isBackwards = event.isShiftPressed)
            Key.Backspace if hasPad -> pin.digits.delete()
            // For the field or the button, but for nothing under them before those have the focus.
            else -> {
                if (!hasPad) return !pin.isFocused && focused == null
                if (focused != null) return false
                // Anything else is for the system, such as going back or the volume.
                if (!event.hasCharacter()) return false
                event.digit()?.let(pin.digits::type)
            }
        }
        return true
    }

    fun onKey(event: KeyEvent): Boolean {
        val pin = pins.follow()
        return when {
            event.type == KeyEventType.KeyUp -> false
            event.type == KeyEventType.KeyDown -> when {
                event.key != Key.Escape -> pin != null && onPinKey(event, pin)
                pin == null && tap == null -> onBack()
                else -> true.also { if (canStop) asked.stop() }
            }
            // What is typed.
            guard.takesTyping || pin?.isFocused == true -> false
            else -> {
                if (focused == null && !hasPad) event.typed()?.let { pin?.type(it) }
                true
            }
        }
    }

    val isCovered = pin != null || tap != null
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent(::onKey)
            .onFocusChanged { hasFocus = it.hasFocus }
            .then(guard.whole.modifier),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .then(if (isCovered) Modifier.clearAndSetSemantics {} else Modifier)
                .safeDrawingPadding(),
        ) { content(guard) }
        if (pin != null) Above {
            fun Modifier.button(which: PinButton) = focusRequester(buttons.getValue(which)).onFocusChanged {
                if (it.isFocused) focused = which else if (focused == which) focused = null
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (purpose != null && shown?.entry != null && !shown.isElsewhere) Purpose(purpose)
                PinEntry(
                    input = pin,
                    error = shown?.error?.message(),
                    subject = {
                        val entry = shown?.entry
                        if (entry != null) PinSubject(entry.path.forDisplay()) else subject?.let { PinSubject(it) }
                    },
                ) { if (hasPad) PinPad(pin.digits, pin::submit) else PinField(pin, field) }
                if (device.hasPinPad) {
                    TextButton(
                        onClick = {
                            pin.clear()
                            typing.choose(hasPad)
                        },
                        modifier = Modifier.button(PinButton.OTHER_WAY),
                    ) { Text(if (hasPad) "Use the keyboard" else "Use the PIN pad") }
                }
                CancelButton(asked::stop, Modifier.button(PinButton.CANCEL))
            }
        } else if (tap != null) Above {
            TapOverlay(tap, onCancel = asked::stop.takeIf { canStop }, purpose = purpose, note = tapNote)
        }
    }
    device.back(isCovered || canGoBack) {
        if (!isCovered) { val _ = onBack() } else if (canStop) asked.stop()
    }
    // After the content, which may take the focus itself.
    LaunchedEffect(hasFocus) {
        if (!hasFocus) guard.restAgain()
    }
}

/** Those below the place where the PIN is typed. [OTHER_WAY] is only there on a device with a pad. */
private enum class PinButton { OTHER_WAY, CANCEL }

private val ARROWS = setOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight)

@Composable
internal fun CancelButton(onCancel: () -> Unit, modifier: Modifier = Modifier) = TextButton(
    onClick = onCancel,
    modifier = Modifier.padding(bottom = 12.dp).then(modifier),
) { Text("Cancel") }

/** A card over everything else, which can't be used under it. It scrolls when there isn't room for all of it. */
@Composable
private fun Above(content: @Composable () -> Unit) = Box(
    modifier = Modifier
        .fillMaxSize()
        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f))
        // Keeps the mouse and fingers from what is under it. Being there is enough: if it consumed what they do, a
        // finger that moves a little would press no button.
        .pointerInput(Unit) {}
        .safeDrawingPadding(),
    contentAlignment = Alignment.Center,
) {
    val isPhone = LocalDevice.current.isPhone
    Surface(
        modifier = Modifier.padding(if (isPhone) 12.dp else 24.dp).widthIn(max = 480.dp),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 6.dp,
    ) { Box(if (isPhone) Modifier.verticalScroll(rememberScrollState()) else Modifier) { content() } }
}

private val NOT_IN_USE: StateFlow<Instant?> = MutableStateFlow(null)

/** What an entry is opened for, at the top. All of it shows, as the user has to know that. */
@Composable
internal fun Purpose(text: String) = Text(
    text = text,
    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp),
    textAlign = TextAlign.Center,
    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
)

/** What the PIN is for. */
@Composable
internal fun PinSubject(text: String) = EndOfText(
    text = AnnotatedString(text),
    style = MaterialTheme.typography.bodyMedium
        .copy(color = MaterialTheme.colorScheme.onSurfaceVariant, textDirection = TextDirection.Ltr),
)
