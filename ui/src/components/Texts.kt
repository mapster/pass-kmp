package no.rosbach.pass.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.main.LocalIsNarrow

/** Read aloud when it appears. */
@Composable
internal fun ErrorText(text: String, modifier: Modifier = Modifier) = Text(
    text = text,
    modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    color = MaterialTheme.colorScheme.error,
    style = MaterialTheme.typography.bodyMedium,
)

@Composable
internal fun PlainText(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium)

/** Less important than [PlainText]. */
@Composable
internal fun NoteText(text: String, modifier: Modifier = Modifier) = Text(
    text = text,
    modifier = modifier,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    style = MaterialTheme.typography.bodySmall,
)

/** For what is compared or typed letter by letter. It isn't reordered by letters written from right to left. */
@Composable
internal fun ExactlyText(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) = Text(
    text = text,
    modifier = modifier,
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
    style = exactStyle(),
)

/** That of [ExactlyText]. */
@Composable
internal fun exactStyle(): TextStyle = MaterialTheme.typography.bodyMedium
    .copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr)

/** On a phone, high enough for a finger. Material sees to that itself for its buttons. */
@Composable
internal fun Modifier.fingerHeight(): Modifier = if (LocalDevice.current.isPhone) heightIn(min = 48.dp) else this

/** Buttons side by side, or below each other when there is no room for that. */
@Composable
internal fun Buttons(content: @Composable () -> Unit) = FlowRow(
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    itemVerticalAlignment = Alignment.CenterVertically,
) { content() }

/** A row, or as many lines as it takes when it [is narrow][LocalIsNarrow]. */
@Composable
internal fun RowOrLines(arrangement: Arrangement.Horizontal, content: @Composable () -> Unit) =
    if (LocalIsNarrow.current) FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = arrangement,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) { content() } else Row(Modifier.fillMaxWidth(), arrangement, Alignment.CenterVertically) { content() }

/**
 * A [text] that is no secret, to take elsewhere, such as the key to add at a git host. It stays on the clipboard, since
 * the user takes a while to get there. [what] it is tells its button from others, for who can't see where that is.
 */
@Composable
internal fun TextToCopy(text: String, what: String, clipboard: SecretClipboard) = Column(
    modifier = Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    var outcome by remember(text) { mutableStateOf<Outcome<Unit, ClipboardBusy>?>(null) }
    ExactlyText(text.forDisplay(), maxLines = 3)
    Buttons {
        OutlinedButton(
            onClick = { outcome = clipboard.copyToKeep(text.toCharArray()) },
            modifier = Modifier.semantics { contentDescription = "Copy $what" },
        ) { Text("Copy") }
        if (outcome is Outcome.Ok) NoteText("Copied.", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    (outcome as? Outcome.Err)?.let { ErrorText(it.error.message()) }
}
