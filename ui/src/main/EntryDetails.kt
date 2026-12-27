package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.map
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.BrowserState
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.ExactText
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.forExactDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.tapMessage
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.ui.components.Buttons
import no.rosbach.pass.ui.components.CardHint
import no.rosbach.pass.ui.components.CardWorking
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.ExactlyText
import no.rosbach.pass.ui.components.Hint
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.RestingPlace
import no.rosbach.pass.ui.components.ScrollArea

/** The entry that is selected in the browser of [model], whose state is [state]. [onEdit] is for an unlocked one. */
@Composable
internal fun EntryDetails(state: BrowserState, model: MainModel, guard: PinGuard, onEdit: () -> Unit) {
    val browser = model.browser
    val name = state.selected
    if (name == null) {
        val isEmpty = model.listing.collectAsState().value.names.isEmpty()
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            NoteText(if (isEmpty) "There are no entries in this store." else "Choose an entry to see it here.")
        }
        return
    }
    // By the title, so that Tab goes on from there.
    val place = remember { RestingPlace() }
    val change by browser.changing.collectAsState()
    Column(Modifier.fillMaxSize()) {
        change?.let { ChangeQuestion(it, browser, guard) }
        ScrollArea(Modifier.weight(1f)) { SelectedEntry(name, state, model, guard, place, onEdit) }
    }
    val isAsking = change != null
    var wasAsking by remember { mutableStateOf(false) }
    LaunchedEffect(isAsking) {
        // Tab went on from the question.
        if (wasAsking && !isAsking && guard.takesTyping) guard.rest(place)
        wasAsking = isAsking
    }
}

@Composable
private fun SelectedEntry(
    name: EntryName,
    state: BrowserState,
    model: MainModel,
    guard: PinGuard,
    place: RestingPlace,
    onEdit: () -> Unit,
) {
    val browser = model.browser
    Text(
        text = name.path.forDisplay(),
        modifier = place.modifier.semantics { heading() },
        style = MaterialTheme.typography.titleLarge.copy(textDirection = TextDirection.Ltr),
    )
    val entry = state.entry
    if (entry != null) {
        LaunchedEffect(entry) { guard.rest(place) }
        UnlockedEntry(entry) { browser.copy(it) }
    } else when (val phase = state.phase) {
        is QuickPhase.WaitingForCard -> Waiting(browser) { CardHint(phase.reason) }
        is QuickPhase.Tap -> Waiting(browser) { Hint(tapMessage(phase.lastProblem)) }
        is QuickPhase.Working -> Waiting(browser) { CardWorking(phase.since) }
        is QuickPhase.Pin, is QuickPhase.Failed, QuickPhase.Searching -> {
            if (phase is QuickPhase.Failed) ErrorText(phase.error.message())
            LockedEntry(
                onUnlock = {
                    guard.rest(place)
                    browser.unlock()
                },
                onCopy = {
                    guard.rest(place)
                    browser.copy(it)
                },
            )
        }
    }
    HorizontalDivider()
    Buttons {
        if (entry != null) OutlinedButton(onEdit, enabled = model.canChange) { Text("Edit") }
        TextButton(browser::askRename, enabled = model.canChange) { Text("Rename") }
        TextButton(browser::askDelete, enabled = model.canChange) { Text("Delete") }
    }
}

/** Something is going on, which can be stopped. */
@Composable
private fun Waiting(browser: Browser, hint: @Composable () -> Unit) = Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    hint()
    TextButton(onClick = { val _ = browser.back() }) { Text("Cancel") }
}

@Composable
private fun LockedEntry(onUnlock: () -> Unit, onCopy: (EntryField) -> Unit) = Buttons {
    Button(onUnlock) { Text("Unlock") }
    for ([field, label] in listOf(
        EntryField.PASSWORD to "Copy password", EntryField.LOGIN to "Copy login", EntryField.URL to "Copy URL",
    )) {
        OutlinedButton(onClick = { onCopy(field) }) { Text(label) }
    }
}

/**
 * The content of [entry]. Without [onCopy], it can only be looked at. With [areLinesShown], the lines after the
 * password are shown from the start, for when the user must see them. The password is only in what Compose knows while
 * it is shown, and so are the lines that aren't the login or the URL, as they may be secrets too.
 *
 * ## String exposure
 *
 * Compose shows only `String`s, which can't be wiped. So these stay in memory, also after [Entry.clear], until they are
 * collected:
 * - the password, from when **Show** is pressed: the text that is shown, and the layout and semantics made from it.
 * - the login and the URL, from when the entry is unlocked, and the other lines from when they are shown. The [Entry]
 *   has all of them as `String`s in any case.
 *
 * They are let go of when the entry is cleared or hidden, as this is left then. An accessibility service gets what is
 * shown.
 */
@Composable
internal fun UnlockedEntry(entry: Entry, areLinesShown: Boolean = false, onCopy: ((EntryField) -> Unit)? = null) {
    fun copying(field: EntryField): (() -> Unit)? = onCopy?.let { { it(field) } }
    var isPasswordShown by remember(entry) { mutableStateOf(false) }
    val password = remember(entry, isPasswordShown) {
        if (isPasswordShown) entry.password.concatToString().forExactDisplay() else null
    }
    EntryLine("Password", password, entry.isPasswordExact, copying(EntryField.PASSWORD)) {
        TextButton(onClick = { isPasswordShown = !isPasswordShown }) { Text(if (isPasswordShown) "Hide" else "Show") }
    }
    val login = remember(entry) { entry.login }
    val url = remember(entry) { entry.url }
    if (!login.isNullOrEmpty()) {
        EntryLine("Login", login.forExactDisplay(), remember(entry) { entry.isExact(login) }, copying(EntryField.LOGIN))
    }
    if (!url.isNullOrEmpty()) {
        EntryLine("URL", url.forExactDisplay(), remember(entry) { entry.isExact(url) }, copying(EntryField.URL))
    }

    // The login and the URL are each on a line of their own.
    if (entry.lines.size > listOfNotNull(login, url).size) AllLines(entry, areLinesShown)
}

/** Whether the line that [value] is from is text. When not, the value may have U+FFFD for what isn't. */
private fun Entry.isExact(value: String): Boolean =
    '\uFFFD' !in value || lines.indices.none { value in lines[it] && !isLineExact(it) }

/** [text] is null while it is hidden. Without [isExact], it has bytes that aren't text. */
@Composable
private fun EntryLine(
    label: String,
    text: ExactText?,
    isExact: Boolean,
    onCopy: (() -> Unit)?,
    toggle: @Composable () -> Unit = {},
) = Column(Modifier.fillMaxWidth()) {
    NoteText(label)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        // Always as many dots, so that they don't tell how long it is.
        if (text == null) ExactlyText(DOTS, Modifier.weight(1f).semantics { contentDescription = "Hidden" })
        else ExactlyText(text.text, Modifier.weight(1f))
        toggle()
        if (onCopy != null) TextButton(onCopy) { Text("Copy") }
    }
    val what = if (label == "URL") label else label.lowercase()
    if (!isExact) {
        // Also while it is hidden, as it can be copied then too.
        val copying = if (onCopy != null) " Copy gives \uFFFD for them too." else ""
        NoteText("The $what has bytes that aren't text, shown as \uFFFD here.$copying")
    } else if (text?.hasHidden == true) {
        val copying = if (onCopy != null) " Copy gives the real ones." else ""
        NoteText("The $what has characters that can't be seen, shown as \uFFFD here.$copying")
    }
}

@Composable
private fun AllLines(entry: Entry, isShownAtFirst: Boolean) {
    var isShown by remember(entry) { mutableStateOf(isShownAtFirst) }
    TextButton(onClick = { isShown = !isShown }) { Text(if (isShown) "Hide all lines" else "Show all lines") }
    if (!isShown) return
    val lines = remember(entry) { entry.lines.map { it.forExactDisplay() } }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (line in lines) ExactlyText(line.text)
    }
    val areExact = remember(entry) { entry.lines.indices.all(entry::isLineExact) }
    if (!areExact) NoteText("\uFFFD stands for bytes that aren't text, or for a character that can't be seen.")
    else if (lines.any { it.hasHidden }) NoteText("\uFFFD stands for a character that can't be seen.")
}

private const val DOTS = "••••••••••"
