package no.rosbach.pass.ui.main

import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.requestFocus
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.browse.BrowserState
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.components.HitList
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard

/**
 * The search for the [query], the profiles, and the entries that are found. Up and Down select another entry, from the
 * search field and from the list, which is one stop for Tab. [onCreate] is null when no entry can be made.
 */
@Composable
internal fun EntryPane(
    state: BrowserState,
    query: TextFieldState,
    profiles: List<String>,
    onProfile: (String?) -> Unit,
    onSelect: (EntryName) -> Unit,
    isSettingsShown: Boolean,
    onSettings: () -> Unit,
    onCreate: (() -> Unit)?,
    guard: PinGuard,
    modifier: Modifier = Modifier,
) {
    val isPhone = LocalDevice.current.isPhone
    val selected = state.hits.indexOfFirst { it.name == state.selected }.takeIf { it >= 0 }

    fun onListKey(event: KeyEvent): Boolean {
        val last = state.hits.lastIndex
        val next = when (event.key) {
            Key.DirectionDown -> if (selected == null) 0 else selected + 1
            Key.DirectionUp -> if (selected == null) last else selected - 1
            Key.PageDown -> (selected ?: 0) + PAGE
            Key.PageUp -> (selected ?: 0) - PAGE
            else -> return false
        }
        if (event.type == KeyEventType.KeyDown && last >= 0) onSelect(state.hits[next.coerceIn(0, last)].name)
        return true
    }

    Column(modifier) {
        val field = remember { FocusRequester() }
        // Only when the window is made. When a PIN is asked for, that field takes the focus from here.
        // On a phone, that would open the keyboard, which hides the entries.
        LaunchedEffect(field) { if (guard.takesTyping && !isPhone) field.requestFocus() }
        OutlinedTextField(
            state = query,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 12.dp)
                .focusRequester(field)
                .onPreviewKeyEvent(::onListKey)
                .semantics { contentDescription = "Search" },
            placeholder = { Text("Search") },
            inputTransformation = guard.guard,
            lineLimits = TextFieldLineLimits.SingleLine,
        )
        if (profiles.isNotEmpty()) Profiles(profiles, state.profile, onProfile)
        HorizontalDivider()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (state.hits.isEmpty()) {
                NoteText("Nothing found.", Modifier.padding(16.dp))
            } else {
                var isFocused by remember { mutableStateOf(false) }
                val border = if (isFocused) MaterialTheme.colorScheme.primary else Color.Transparent
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .onPreviewKeyEvent(::onListKey)
                        .onFocusChanged { isFocused = it.isFocused }
                        .border(1.dp, border)
                        .semantics { contentDescription = "Entries" }
                        .focusable(),
                ) { HitList(state.hits, selected, profileWidth = 90.dp, onClick = onSelect) }
            }
        }
        HorizontalDivider()
        Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) {
            TextButton(onClick = { onCreate?.invoke() }, enabled = onCreate != null) { Text("New entry") }
            TextButton(onSettings) { Text(if (isSettingsShown) "Close settings" else "Settings") }
        }
    }
}

@Composable
internal fun Profiles(profiles: List<String>, shown: String?, onProfile: (String?) -> Unit) = FlowRow(
    modifier = Modifier
        .fillMaxWidth()
        .heightIn(max = 112.dp)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 12.dp, vertical = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(6.dp),
) {
    for (profile in listOf(null) + profiles) {
        FilterChip(
            selected = profile == shown,
            onClick = { onProfile(profile) },
            label = {
                Text(
                    text = profile?.forDisplay() ?: "All",
                    modifier = Modifier.widthIn(max = 180.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )
    }
}

private const val PAGE = 10
