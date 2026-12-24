package no.rosbach.pass.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * A column that scrolls when it is too high, and then shows how far down it is. Tab reaches it while it scrolls, and
 * the arrows and Page Up and Down move it, so that everything in it can be read without a mouse.
 */
@Composable
internal fun ScrollArea(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(16.dp),
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var isFocused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, if (isFocused) colors.primary else Color.Transparent)
            .scrollThumb(scroll, colors.onSurfaceVariant.copy(alpha = 0.5f))
            // After the children have had it, such as a text field.
            .onKeyEvent { event ->
                val by = when (event.key) {
                    Key.DirectionDown -> 40f
                    Key.DirectionUp -> -40f
                    Key.PageDown -> scroll.viewportSize * 0.9f
                    Key.PageUp -> -scroll.viewportSize * 0.9f
                    else -> return@onKeyEvent false
                }
                if (event.type == KeyEventType.KeyDown) scope.launch { val _ = scroll.animateScrollBy(by) }
                true
            }
            .onFocusChanged { isFocused = it.isFocused }
            .focusable(enabled = scroll.maxValue in 1..<Int.MAX_VALUE)
            .verticalScroll(scroll)
            .padding(padding),
        horizontalAlignment = horizontalAlignment,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/** Compose's own scrollbars are only for the desktop. */
private fun Modifier.scrollThumb(scroll: ScrollState, color: Color): Modifier = drawWithContent {
    drawContent()
    if (scroll.maxValue !in 1..<Int.MAX_VALUE) return@drawWithContent
    val whole = size.height + scroll.maxValue
    val width = 4.dp.toPx()
    drawRoundRect(
        color = color,
        topLeft = Offset(size.width - width - 2.dp.toPx(), scroll.value / whole * size.height),
        size = Size(width, size.height / whole * size.height),
        cornerRadius = CornerRadius(width / 2),
    )
}
