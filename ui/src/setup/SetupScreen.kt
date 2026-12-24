package no.rosbach.pass.ui.setup

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.setup.Setup
import no.rosbach.pass.app.setup.SetupStep
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PinOverlay
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.workingText
import kotlin.time.Instant

/** The first run: the step that [setup] is at. What it does runs in [scope], and goes on when this is closed. */
@Composable
internal fun SetupScreen(setup: Setup, card: CardAccess, clipboard: SecretClipboard, scope: CoroutineScope) {
    val actions = remember(setup, scope) { RunningSetup(setup, scope) }

    /** While a step works, a PIN may come to be asked for at any time. */
    fun phase(): QuickPhase {
        val prompt = card.prompt.value
        return when {
            prompt != null -> QuickPhase.Pin(prompt)
            setup.step.value.isBusy -> QuickPhase.Working(card.busySince.value)
            else -> QuickPhase.Searching
        }
    }

    val phases = remember(setup, card) { combine(setup.step, card.prompt) { _, _ -> phase() } }
    PinOverlay(
        phases = phases,
        phase = ::phase,
        onBack = { card.prompt.value?.cancel() != null },
        subject = "To log in to your git host",
    ) { guard ->
        val step by setup.step.collectAsState()
        val since by card.busySince.collectAsState()
        SetupStepView(step, actions, actions.isRunning, since, clipboard, guard)
    }
}

/** What the user can do. Each belongs to a step, see [Setup]. */
internal interface SetupActions {
    fun readCard()
    fun clone(url: String)
    fun trustHost()
    fun rejectHost()
    fun trustKeys()
    fun startOver()
}

private class RunningSetup(private val setup: Setup, private val scope: CoroutineScope) : SetupActions {
    /** Also for the steps that don't say that they are busy. */
    var isRunning by mutableStateOf(false)
        private set

    override fun readCard() = run { readCard() }
    override fun clone(url: String) = run { clone(url) }
    override fun trustHost() = run { trustHost() }
    override fun rejectHost() = setup.rejectHost()
    override fun trustKeys() = run { trustKeys() }
    override fun startOver() = run { startOver() }

    private fun run(action: suspend Setup.() -> Unit) {
        if (isRunning) return
        isRunning = true
        // At once, so that the step is busy before the next key.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { setup.action() }
        val _ = job.invokeOnCompletion { isRunning = false }
    }
}

private val SetupStep.isBusy: Boolean
    get() = when (this) {
        is SetupStep.Card -> busy
        is SetupStep.Remote -> busy
        is SetupStep.HostKey, is SetupStep.TrustKeys -> false
    }

/** Shows [step]. [isRunning] is whether something goes on, and [cardSince] is since when the card is in use. */
@Composable
internal fun SetupStepView(
    step: SetupStep,
    actions: SetupActions,
    isRunning: Boolean,
    cardSince: Instant?,
    clipboard: SecretClipboard,
    guard: PinGuard,
) {
    // Here, so that it is still there after the question about the host.
    val url = remember { TextFieldState() }
    // Never on a button or a field of the new step: an Enter or a PIN may still be on its way.
    DisposableEffect(step::class) {
        guard.rest()
        onDispose {}
    }
    val resting = remember(actions, guard) { RestingFirst(actions, guard) }
    val isBusy = isRunning || step.isBusy
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        ScrollArea(Modifier.widthIn(max = 640.dp), PaddingValues(horizontal = 24.dp, vertical = 32.dp)) {
            when (step) {
                is SetupStep.Card -> CardStep(step, resting, isBusy)
                is SetupStep.Remote -> RemoteStep(step, url, resting, isBusy, clipboard, guard)
                is SetupStep.HostKey -> HostKeyStep(step, resting)
                is SetupStep.TrustKeys -> TrustKeysStep(step, resting, isBusy)
            }
            if (isBusy) PlainText(workingText(cardSince))
        }
    }
}

/** Anything may ask for the PIN, or move on to another step. */
private class RestingFirst(private val actions: SetupActions, private val guard: PinGuard) : SetupActions {
    override fun readCard() = guard.rest().also { actions.readCard() }
    override fun clone(url: String) = guard.rest().also { actions.clone(url) }
    override fun trustHost() = guard.rest().also { actions.trustHost() }
    override fun rejectHost() = guard.rest().also { actions.rejectHost() }
    override fun trustKeys() = guard.rest().also { actions.trustKeys() }
    override fun startOver() = guard.rest().also { actions.startOver() }
}

@Composable
internal fun StepTitle(text: String) = Text(
    text = text,
    modifier = Modifier.semantics { heading() },
    style = MaterialTheme.typography.headlineSmall,
)

/** Why the last try failed, unless another one is going on. */
@Composable
internal fun StepError(message: String?, isBusy: Boolean) {
    if (message != null && !isBusy) ErrorText(message)
}
