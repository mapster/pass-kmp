package no.rosbach.pass.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * Asks something above what it is about, which stays usable. It takes the focus, but not for one of its buttons: none
 * is chosen by an Enter that was meant for something else, and Tab goes on to the first. [error] is why the last answer
 * couldn't be carried out, and [note] is less important. [content] comes between them and the [buttons].
 */
@Composable
internal fun Question(
    text: String,
    guard: PinGuard,
    note: String? = null,
    error: String? = null,
    content: @Composable ColumnScope.() -> Unit = {},
    buttons: @Composable () -> Unit,
) = Column {
    val place = remember { RestingPlace() }
    LaunchedEffect(text) { if (guard.takesTyping) guard.rest(place) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        ScrollArea(Modifier.heightIn(max = 230.dp), PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
            Text(
                text = text,
                modifier = place.modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall)
            content()
            if (error != null) ErrorText(error)
            Buttons(buttons)
        }
    }
    HorizontalDivider()
}
