package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.map
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinOverlay
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.now
import kotlin.time.Duration.Companion.seconds

/**
 * The entries on the left, and on the right the selected one, or the settings, with the sync below it. Esc goes back
 * from what is going on, and then from the settings. For [waitingCopy], see `AppScreen`. [onQuit] ends the app.
 */
@Composable
internal fun MainScreen(model: MainModel, waitingCopy: EntryName? = null, onQuit: () -> Unit) {
    val browser = model.browser
    var isSettingsShown by remember { mutableStateOf(false) }

    fun back(): Boolean {
        if (browser.back()) return true
        return isSettingsShown.also { isSettingsShown = false }
    }

    val phases = remember(browser) { browser.state.map { it.phase } }
    PinOverlay(phases, { browser.state.value.phase }, ::back) { guard ->
        val state by browser.state.collectAsState()
        Row(Modifier.fillMaxSize()) {
            EntryPane(
                state = state,
                profiles = model.profiles.collectAsState().value,
                onSearch = browser::search,
                onProfile = browser::showProfile,
                onSelect = {
                    isSettingsShown = false
                    browser.select(it)
                },
                guard = guard,
                modifier = Modifier.width(270.dp).fillMaxHeight(),
                isSettingsShown = isSettingsShown,
                onSettings = {
                    // An entry that isn't shown shouldn't stay open.
                    browser.hide()
                    isSettingsShown = !isSettingsShown
                },
            )
            VerticalDivider()
            Column(Modifier.weight(1f).fillMaxHeight()) {
                KeyWarnings(model.keyWarnings.collectAsState().value)
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    if (isSettingsShown) SettingsPanel(model, guard, onQuit)
                    else EntryDetails(state, model.listing.collectAsState().value.names.isEmpty(), browser, guard)
                }
                ClipboardNote(model.clipboard, waitingCopy)
                HorizontalDivider()
                SyncPanel(model, guard)
            }
        }
    }
}

/** All of [warnings], in the order they come in. */
@Composable
internal fun KeyWarnings(warnings: List<KeyWarning>) {
    if (warnings.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    ScrollArea(Modifier.heightIn(max = 120.dp), PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        for (warning in warnings) {
            Text(
                text = warning.message(),
                color = if (warning is KeyWarning.ExpiresSoon) colors.onSurface else colors.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    HorizontalDivider()
}

/** Tells that something was copied, until that is gone, or what it still takes for other programs to get it. */
@Composable
private fun ClipboardNote(clipboard: SecretClipboard, waiting: EntryName?) {
    val clearsAt = clipboard.clearsAt.collectAsState().value ?: return
    val isHandedOver by clipboard.isHandedOver.collectAsState()
    val text = when {
        isHandedOver -> {
            val left = (clearsAt - now(1.seconds)).inWholeSeconds.coerceAtLeast(0)
            "Copied. Cleared from the clipboard in $left s."
        }
        waiting != null -> "Ready to copy from ${waiting.path.forDisplay()}. Click this window to finish."
        else -> return
    }
    NoteText(text, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
}
