package no.rosbach.pass.ui.fill

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.fill.FillModel
import no.rosbach.pass.app.fill.FillState
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.SEARCH_IN_PASS
import no.rosbach.pass.app.text.SENDING_CHANGES
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.rememberedNote
import no.rosbach.pass.app.text.shownName
import no.rosbach.pass.app.text.text
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.ui.components.AskedFor
import no.rosbach.pass.ui.components.Buttons
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.HitRow
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PinKeyboard
import no.rosbach.pass.ui.components.PinOverlay
import no.rosbach.pass.ui.components.PinSubject
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.workingText

/**
 * One fill, in a small window over the app that it is for, which calls itself [appName]. It always says for which site
 * or app it is. [onCancel] is when the user doesn't want it after all. When [FillModel.state] has come to an end, this
 * shows nothing, and whoever shows this is to go.
 */
@Composable
fun FillScreen(model: FillModel, appName: String, onCancel: () -> Unit) {
    val state by model.state.collectAsState()
    val purpose = remember(model, appName) { "Fill in ${model.target.shownName(appName)}" }
    val asked = remember(model) {
        object : AskedFor {
            @Composable
            override fun canStopUse(phase: QuickPhase) =
                model.cardUse.collectAsState().value != null || phase is QuickPhase.Working

            override fun stop() = model.stopAsked()
        }
    }
    val leave = { if (!model.back()) onCancel() }
    PinOverlay(
        phases = model.phase,
        phase = model.phase::value,
        asked = asked,
        onBack = { true.also { leave() } },
        canGoBack = true,
        keyboard = PinKeyboard(model.settings.collectAsState().value.pinKeyboard, model::choosePinKeyboard),
        cardSince = model.cardBusySince,
        cardMustStay = model.isCardNeeded,
        purpose = purpose,
        // Android tells no app of a key that was there before this window.
        tapNote = "If it is there already, take it away first.",
    ) { guard ->
        // What is asked for has the whole screen, and says itself what it is for.
        val phase by model.phase.collectAsState()
        val isCovered = phase is QuickPhase.Pin || phase is QuickPhase.Tap
        when (val state = state) {
            is FillState.Choosing -> Window { Search(model, state, purpose, appName, guard, leave) }
            is FillState.Confirming -> Message(purpose, state.entry) {
                Text(
                    text = state.question.text(appName),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
                )
                Buttons {
                    Button({ guard.rest(); model.confirm() }) {
                        Text(if (state.question.isInsecure) "Fill in anyway" else "Fill in")
                    }
                    TextButton(model::chooseAnother) { Text(SEARCH_IN_PASS) }
                    TextButton(leave) { Text("Cancel") }
                }
            }
            is FillState.Opening -> if (!isCovered) Message(purpose, state.entry) {
                PlainText(workingText((state.phase as? QuickPhase.Working)?.since))
                Buttons { TextButton(leave) { Text("Cancel") } }
            }
            is FillState.Failed -> Message(purpose, state.entry) {
                ErrorText(state.error.message(), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Buttons {
                    Button({ guard.rest(); model.confirm() }) { Text("Try again") }
                    TextButton(model::chooseAnother) { Text(SEARCH_IN_PASS) }
                    TextButton(leave) { Text("Cancel") }
                }
            }
            is FillState.Sending -> Message(purpose, state.entry) {
                PlainText(SENDING_CHANGES, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Buttons { Button({ model.fillNow() }) { Text("Fill now") } }
            }
            is FillState.Done, FillState.Cancelled -> {}
        }
    }
}

/** The part of the screen that isn't the other app, which Android dims. It is as high as it has to be. */
@Composable
private fun Window(content: @Composable () -> Unit) = Box(
    modifier = Modifier.fillMaxSize().padding(12.dp),
    contentAlignment = Alignment.Center,
) {
    Surface(
        modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        // As the rows of the list have it.
        color = MaterialTheme.colorScheme.surface,
    ) { content() }
}

@Composable
private fun Title(purpose: String) = Text(
    text = purpose,
    modifier = Modifier.semantics { heading() },
    style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
)

/** Something about [entry]. */
@Composable
private fun Message(purpose: String, entry: EntryName, content: @Composable ColumnScope.() -> Unit) = Window {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Title(purpose)
        PinSubject(entry.path.forDisplay())
        content()
    }
}

/** Everything scrolls as one when the screen is low, as a turned phone with a keyboard has no room for a list. */
@Composable
private fun Search(
    model: FillModel,
    state: FillState.Choosing,
    purpose: String,
    appName: String,
    guard: PinGuard,
    onCancel: () -> Unit,
) {
    // When the search shows again, it has what was searched for.
    val query = remember(model) { TextFieldState(state.query) }
    LaunchedEffect(query) { snapshotFlow { query.text.toString() }.collect(model::search) }
    val isLow = LocalWindowInfo.current.containerDpSize.height < LOW
    val cancel = @Composable { TextButton(onCancel) { Text("Cancel") } }
    val above = @Composable {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Title(purpose) }
                // Or it would be out of sight.
                if (isLow) cancel()
            }
            OutlinedTextField(
                state = query,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search" },
                placeholder = { Text("Search") },
                inputTransformation = guard.guard,
                lineLimits = TextFieldLineLimits.SingleLine,
            )
            NoteText(rememberedNote(model.target, appName, model.remembersChoice))
        }
    }
    Column {
        if (!isLow) above()
        LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 480.dp)) {
            if (isLow) item { above() }
            val hits = state.hits
            // Nothing is said before that is known.
            if (hits?.isEmpty() == true) item { Box(Modifier.padding(16.dp)) { PlainText("Nothing found.") } }
            items(hits.orEmpty(), key = { it.name.path }) { hit ->
                HitRow(hit, isSelected = false, profileWidth = 120.dp, minHeight = 48.dp) {
                    guard.rest()
                    model.choose(hit.name)
                }
            }
        }
        if (!isLow) Box(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) { cancel() }
    }
}

/** As in the main window, below this it is a turned phone. */
private val LOW = 480.dp
