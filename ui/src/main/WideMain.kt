package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.ui.components.PinGuard

/** The entries on the left, and on the right the [content], with the sync below it. */
@Composable
internal fun WideMain(state: MainState, waitingCopy: Copied?, guard: PinGuard, content: @Composable () -> Unit) {
    val model = state.model
    val entries by model.browser.state.collectAsState()
    Row(Modifier.fillMaxSize()) {
        EntryPane(
            state = entries,
            profiles = model.profiles.collectAsState().value,
            onSearch = model.browser::search,
            onProfile = model.browser::showProfile,
            onSelect = state::select,
            guard = guard,
            modifier = Modifier.width(270.dp).fillMaxHeight(),
            isSettingsShown = state.panel == Panel.SETTINGS,
            onSettings = state::toggleSettings,
            onCreate = state::create.takeIf { model.canChange },
        )
        VerticalDivider()
        Column(Modifier.weight(1f).fillMaxHeight()) {
            NotesAbove(state, guard)
            Column(Modifier.weight(1f).fillMaxWidth()) { content() }
            NotesBelow(model, waitingCopy)
            HorizontalDivider()
            MainSync(state, guard)
        }
    }
}
