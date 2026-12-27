package no.rosbach.pass.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import no.rosbach.pass.crypto.pin.Pin

/** How the PIN is typed where there is a pad: with the keyboard if that [isChosen]. [choose] remembers a new choice. */
internal class PinKeyboard(val isChosen: Boolean, val choose: (Boolean) -> Unit)

/** The digits that were typed on a [PinPad]. They are never in a `String`, and wiped when they are taken or cleared. */
internal class TypedDigits {
    private val digits = CharArray(MAX_DIGITS)

    var count: Int by mutableIntStateOf(0)
        private set

    /** More than any card takes are ignored. */
    fun type(digit: Char) {
        require(digit in '0'..'9')
        if (count < MAX_DIGITS) digits[count++] = digit
    }

    fun delete() {
        if (count > 0) digits[--count] = '\u0000'
    }

    fun clear() {
        digits.fill('\u0000')
        count = 0
    }

    /** Gives them to the caller, who closes them. There are none here afterwards. */
    fun take(): Pin = Pin(digits.copyOf(count)).also { clear() }

    private companion object {
        const val MAX_DIGITS = 127
    }
}

/**
 * Types the PIN in [typed], which only shows how many digits there are, also to accessibility services. [onDone] sends
 * it.
 *
 * ## String exposure
 *
 * The digits are only in [TypedDigits]. But an accessibility service that the user has turned on hears which buttons
 * are pressed, as for every button, and the touches themselves are in the memory of Compose until they are collected.
 */
@Composable
internal fun PinPad(typed: TypedDigits, onDone: () -> Unit) = Column(
    // The focus stays where it is, so that Enter on a real keyboard sends the PIN and doesn't press a digit.
    modifier = Modifier.widthIn(max = 300.dp).focusProperties { canFocus = false },
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(4.dp),
) {
    val count = typed.count
    Text(
        text = DOT.repeat(count),
        modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).clearAndSetSemantics {
            contentDescription = if (count == 0) "No digits typed" else "${counted(count, "digit")} typed"
            liveRegion = LiveRegionMode.Polite
        },
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.headlineMedium,
    )
    for (row in listOf("123", "456", "789")) KeyRow { for (digit in row) Digit(digit, typed) }
    KeyRow {
        TextButton(typed::delete, key(), enabled = count > 0, contentPadding = KEY_PADDING) { KeyText("Delete") }
        Digit('0', typed)
        Button(onDone, key(), enabled = count > 0, contentPadding = KEY_PADDING) { KeyText("OK") }
    }
}

/** From left to right in every language, as a PIN is often known by the places of its digits. */
@Composable
private fun KeyRow(keys: @Composable RowScope.() -> Unit) =
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            content = keys,
        )
    }

private fun RowScope.key(): Modifier = Modifier.weight(1f).height(KEY_HEIGHT)

@Composable
private fun RowScope.Digit(digit: Char, typed: TypedDigits) =
    FilledTonalButton({ typed.type(digit) }, key(), contentPadding = KEY_PADDING) {
        Text(digit.toString(), style = MaterialTheme.typography.titleLarge)
    }

@Composable
private fun KeyText(text: String) = Text(text, maxLines = 1, softWrap = false)

private val KEY_HEIGHT = 56.dp
private val KEY_PADDING = PaddingValues(horizontal = 4.dp)
