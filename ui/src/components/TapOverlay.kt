package no.rosbach.pass.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.READING_CARD
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.tapMessage
import no.rosbach.pass.core.EntryName
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** What the user does with the card at a phone. */
internal sealed interface TapStep {
    /** Hold it there. [phase] says for what, and why the last try didn't do. */
    data class Hold(val phase: QuickPhase.Tap) : TapStep

    /** Keep it there, for [entry] if that is known. It has been in use [since] then. */
    data class Keep(val since: Instant, val entry: EntryName?) : TapStep
}

/**
 * What to ask for now, or null when nothing. A card that was asked for is to be kept there until it isn't in use any
 * more, whatever [phases] say, as those may not know of something else in the app. The phone vibrates when it has found
 * the card, and when the user can take that away.
 */
@Composable
internal fun tapStep(phases: Flow<QuickPhase>, cardSince: StateFlow<Instant?>): TapStep? {
    var step by remember(phases) { mutableStateOf<TapStep?>(null) }
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(phases, cardSince, haptics) {
        /** Whether the user is still to feel that the card may go. */
        var isOwed = false
        combine(phases, cardSince) { phase, _ -> phase }.collectLatest { phase ->
            // As it is now, since one of the two may be behind the other.
            val since = cardSince.value
            val before = step
            step = when {
                phase is QuickPhase.Tap -> TapStep.Hold(phase)
                since == null || phase is QuickPhase.Pin -> null
                before is TapStep.Hold -> TapStep.Keep(since, before.phase.entry)
                before is TapStep.Keep -> before
                phase is QuickPhase.Working -> TapStep.Keep(since, entry = null)
                else -> null
            }
            if (before !is TapStep.Keep && step is TapStep.Keep) {
                haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            }
            if (before is TapStep.Keep) isOwed = true
            if (step != null) isOwed = false
            if (isOwed) {
                // When it was lost, it is asked for again at once.
                delay(LOST_TIME)
                isOwed = false
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            }
        }
    }
    return step
}

/**
 * Asks for the card, and says when it must stay. [onCancel] is null when what it is for can't be stopped now. For
 * [purpose] and [note], see [PinOverlay].
 */
@Composable
internal fun TapOverlay(
    step: TapStep,
    onCancel: (() -> Unit)?,
    purpose: String? = null,
    note: String? = null,
) = Column(
    modifier = Modifier.padding(top = 12.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    val entry = when (step) {
        is TapStep.Hold -> step.phase.entry
        is TapStep.Keep -> step.entry
    }
    if (purpose != null && entry != null) Purpose(purpose)
    when (step) {
        is TapStep.Hold -> Hint(tapMessage(step.phase.lastProblem), note.takeIf { step.phase.lastProblem == null })
        // One that is plugged in may want a touch, which the card doesn't say.
        is TapStep.Keep -> Hint(READING_CARD, workingText(step.since, "").ifEmpty { null })
    }
    if (entry != null) Column(Modifier.padding(horizontal = 24.dp)) { PinSubject(entry.path.forDisplay()) }
    if (onCancel != null) CancelButton(onCancel) else Spacer(Modifier.height(24.dp))
}

private val LOST_TIME = 100.milliseconds
