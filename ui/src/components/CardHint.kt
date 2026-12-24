package no.rosbach.pass.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.errors.CardIoError
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What the user must do before the card can be used. */
@Composable
fun CardHint(reason: CardIoError) = Hint(reason.message())

/** The card is working [since] then, or isn't in use when that is null. */
@Composable
fun CardWorking(since: Instant?) = Hint(workingText(since))

/** What to say while the card is working, as in [CardWorking], or while something is that may use it. */
@Composable
internal fun workingText(since: Instant?, text: String = "Working…"): String =
    if (mayWaitForTouch(since)) "Touch your YubiKey if it blinks." else text

/** When it takes long, it probably waits for a touch. The card doesn't say so. */
@Composable
private fun mayWaitForTouch(since: Instant?): Boolean {
    var isSlow by remember(since) { mutableStateOf(false) }
    LaunchedEffect(since) {
        if (since == null) return@LaunchedEffect
        delay(TOUCH_AFTER)
        isSlow = true
    }
    return isSlow
}

/** A message in the place of what it is about, read aloud when it appears. [detail] says what the keys do. */
@Composable
internal fun Hint(text: String, detail: String? = null, color: Color = MaterialTheme.colorScheme.onSurface) {
    Column(
        modifier = Modifier.padding(horizontal = 40.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = text,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = color,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleMedium,
        )
        if (detail != null) {
            Text(
                text = detail,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

private val TOUCH_AFTER = 1.5.seconds
