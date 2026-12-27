package no.rosbach.pass.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.search.SearchHit
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.ui.LocalDevice

/** The [hits] with the one at the index [selected] in view, or the first when that is null. The rows get no focus. */
@Composable
internal fun HitList(
    hits: List<SearchHit>,
    selected: Int?,
    modifier: Modifier = Modifier,
    profileWidth: Dp = 160.dp,
    onClick: (EntryName) -> Unit,
) {
    val list = rememberLazyListState()
    LaunchedEffect(hits, selected) { list.showRow(selected ?: 0, hits.size) }
    val minHeight = if (LocalDevice.current.isPhone) 48.dp else 36.dp
    LazyColumn(modifier.fillMaxSize().selectableGroup(), list) {
        itemsIndexed(hits) { i, hit -> HitRow(hit, i == selected, profileWidth, minHeight) { onClick(hit.name) } }
    }
}

/** Scrolls no further than needed to have all of the row at [index] in view. All rows are equally high. */
private suspend fun LazyListState.showRow(index: Int, count: Int) {
    // The list may not have been laid out with these rows yet.
    val info = snapshotFlow { layoutInfo }.first { it.totalItemsCount == count && it.visibleItemsInfo.isNotEmpty() }
    val height = info.viewportEndOffset - info.viewportStartOffset
    val row = info.visibleItemsInfo.find { it.index == index }
    val first = info.visibleItemsInfo.first()
    when {
        index < first.index || row != null && row.offset < info.viewportStartOffset -> scrollToItem(index)
        row == null || row.offset + row.size > info.viewportEndOffset ->
            scrollToItem(index, (first.size - height).coerceAtMost(0))
    }
}

/** One of the [HitList]. [after] is at the end of it. */
@Composable
internal fun HitRow(
    hit: SearchHit,
    isSelected: Boolean,
    profileWidth: Dp,
    minHeight: Dp,
    after: @Composable () -> Unit = {},
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val profile = hit.name.profile
    // The indices of the matches fit this too.
    val name = hit.name.path.forDisplay()
    val rest = profile?.let { it.length + 1 } ?: 0
    val match = SpanStyle(color = colors.primary, fontWeight = FontWeight.Bold)
    // Not reordered by letters that are written from right to left.
    val style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (isSelected) colors.secondaryContainer else colors.surface)
            // The focus stays in the search field, or on the list.
            .focusProperties { canFocus = false }
            .pointerHoverIcon(PointerIcon.Hand)
            .selectable(isSelected, onClick = onClick)
            .heightIn(min = minHeight)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (profile != null) {
            Text(
                text = highlighted(name, 0, profile.length, hit.matched, match),
                modifier = Modifier.widthIn(max = profileWidth),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
            )
        }
        EndOfText(
            text = highlighted(name, rest, name.length, hit.matched, match),
            style = style.copy(color = if (isSelected) colors.onSecondaryContainer else colors.onSurface),
            modifier = Modifier.weight(1f),
        )
        after()
    }
}

/** The part of [text] from [start] to [end], with those of [matched] that are in it in [style]. */
private fun highlighted(text: String, start: Int, end: Int, matched: List<Int>, style: SpanStyle): AnnotatedString =
    buildAnnotatedString {
        append(text, start, end)
        for (index in matched) if (index in start..<end) addStyle(style, index - start, index - start + 1)
    }

/**
 * One line of text, with its end in view when it is too long, since that is what tells long names apart. Compose has
 * `TextOverflow.StartEllipsis` for this, but not on the desktop.
 */
@Composable
internal fun EndOfText(text: AnnotatedString, style: TextStyle, modifier: Modifier = Modifier) {
    Layout(
        content = {
            Text(
                text = text,
                modifier = Modifier.clipToBounds().layout { measurable, constraints ->
                    val whole = measurable.measure(Constraints())
                    val width = whole.width.coerceAtMost(constraints.maxWidth)
                    layout(width, whole.height) { whole.place(width - whole.width, 0) }
                },
                softWrap = false,
                maxLines = 1,
                style = style,
            )
            Text("…", Modifier.clearAndSetSemantics {}, style = style)
        },
        modifier = modifier,
    ) { [text, dots], constraints ->
        val dotsShown = dots.measure(Constraints())
        val isWhole = text.maxIntrinsicWidth(Constraints.Infinity) <= constraints.maxWidth
        val start = if (isWhole) 0 else dotsShown.width
        val shown = text.measure(Constraints(maxWidth = (constraints.maxWidth - start).coerceAtLeast(0)))
        layout((start + shown.width).coerceAtLeast(constraints.minWidth), shown.height) {
            if (!isWhole) dotsShown.place(0, 0)
            shown.place(start, 0)
        }
    }
}
