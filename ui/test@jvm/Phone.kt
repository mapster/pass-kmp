package no.rosbach.pass.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalPlatformWindowInsets
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.PlatformInsets
import androidx.compose.ui.platform.PlatformWindowInsets
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.test.assertTrue

/** A phone for the tests, whose screen is [size]. One dp is one pixel. The keyboard on it is [keyboard] high. */
@OptIn(InternalComposeUiApi::class)
internal class Phone(size: DpSize = SMALL, private val fontScale: Float = 1f, keyboard: Dp = 0.dp) {
    /** Changes when it is turned. */
    var size: DpSize by mutableStateOf(size)

    /** 0 while there is none. */
    var keyboard: Dp by mutableStateOf(keyboard)

    /** That of the language. */
    var direction by mutableStateOf(LayoutDirection.Ltr)

    private val insets = object : PlatformWindowInsets {
        override val ime get() = PlatformInsets(bottom = this@Phone.keyboard.value.toInt())
    }
    private val window = object : WindowInfo {
        override val isWindowFocused get() = true
        override val containerSize
            get() = IntSize(this@Phone.size.width.value.toInt(), this@Phone.size.height.value.toInt())
        override val containerDpSize get() = this@Phone.size
    }

    /** Whether the system's way to go back is for the app now. Otherwise it leaves that. */
    var canGoBack = false
        private set
    private var onBack: () -> Unit = {}

    /** What the user has felt. */
    val vibrations = mutableListOf<HapticFeedbackType>()

    val device = Device(hasPinPad = true, hasTap = true) { enabled, onBack ->
        SideEffect {
            canGoBack = enabled
            this.onBack = onBack
        }
    }

    fun back() {
        check(canGoBack) { "this would leave the app" }
        onBack()
    }

    private var registry: SaveableStateRegistry by mutableStateOf(SaveableStateRegistry(null) { true })
    private var isShown: Boolean by mutableStateOf(true)

    /** What Android would keep on the disk now, for when it has ended the process. */
    fun saved(): Map<String, List<Any?>> = registry.performSave()

    /** Makes everything on the screen anew, as after the process has ended. [ended] happens meanwhile. */
    @OptIn(ExperimentalTestApi::class)
    fun restart(test: ComposeUiTest, ended: () -> Unit) {
        val saved = saved()
        isShown = false
        test.waitForIdle()
        ended()
        registry = SaveableStateRegistry(saved) { true }
        isShown = true
        test.waitForIdle()
    }

    @Composable
    fun Screen(content: @Composable () -> Unit) {
        val haptics = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                vibrations += hapticFeedbackType
            }
        }
        CompositionLocalProvider(
            LocalDevice provides device,
            LocalDensity provides Density(1f, fontScale),
            LocalLayoutDirection provides direction,
            LocalHapticFeedback provides haptics,
            LocalSaveableStateRegistry provides registry,
            LocalPlatformWindowInsets provides insets,
            LocalWindowInfo provides window,
        ) { AppTheme { Box(Modifier.requiredSize(size)) { if (isShown) content() } } }
    }

    companion object {
        val SMALL = DpSize(360.dp, 640.dp)
        val LARGE = DpSize(411.dp, 914.dp)
        val TURNED = DpSize(914.dp, 411.dp)

        /** The least that a turned phone has. */
        val SMALL_TURNED = DpSize(640.dp, 360.dp)

        /** What the keyboard of Android takes from a turned phone. */
        val TURNED_KEYBOARD = 200.dp
    }
}

/** With a screen that is as large as that of [phone], so that nothing outside of it is seen. */
@OptIn(ExperimentalTestApi::class)
internal fun runPhoneTest(phone: Phone, block: suspend ComposeUiTest.() -> Unit) {
    runSkikoComposeUiTest(Size(phone.size.width.value, phone.size.height.value)) { block() }
}

private val takesInput = SemanticsMatcher("is a button or a field") {
    SemanticsActions.OnClick in it.config || SemanticsActions.SetText in it.config
}

/**
 * Checks that the user can get at everything that can be tapped, scrolling where that is possible: it is whole on the
 * screen then, large enough for a finger, and what a button says isn't cut off. Returns what there is.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertReachable(): List<String> {
    val screen = onRoot().fetchSemanticsNode().size
    val count = onAllNodes(takesInput).fetchSemanticsNodes().size
    return List(count) { index ->
        val found = onAllNodes(takesInput)[index]
        val name = found.fetchSemanticsNode().label()
        reveal(found)
        val node = found.fetchSemanticsNode()
        val touched = node.touchBoundsInRoot
        val whole = node.positionInRoot
        val visible = node.boundsInRoot
        fun check(condition: Boolean, what: String) =
            assertTrue(condition, "$name $what: $touched of $screen, seen: $visible")

        check(whole.x >= 0 && whole.x + node.size.width <= screen.width, "is beside the screen")
        check(whole.y >= 0 && whole.y + node.size.height <= screen.height, "is above or below the screen")
        // Rounded, and a field may be scrolled within.
        check(visible.width >= node.size.width - 1 && visible.height >= node.size.height - 1, "is partly hidden")
        // What has no room left is as large to the finger as ever, but can't be seen or pressed.
        check(node.size.width >= 16 && node.size.height >= 16, "has no room")
        check(touched.width >= 47.5f && touched.height >= 47.5f, "is too small for a finger")
        for (text in node.layouts()) {
            val said = text.layoutInput.text.text
            assertTrue(!text.isCutOff, "\"$said\" is cut off")
            if (node.config.getOrNull(SemanticsProperties.Role) == Role.Button) {
                assertTrue(text.lineCount <= 2, "\"$said\" is on ${text.lineCount} lines")
            }
        }
        name
    }
}

/** Scrolls until [found] is whole on the screen, or as much of it as there is room for, in everything that it is in. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.reveal(found: SemanticsNodeInteraction) {
    val scrolling = generateSequence(found.fetchSemanticsNode().parent) { it.parent }
        .filter { SemanticsActions.ScrollBy in it.config && VerticalScrollAxisRange in it.config }
        .map { it.id }.toList()
    for (id in scrolling) {
        val node = found.fetchSemanticsNode()
        val area = onNode(SemanticsMatcher("has the ID $id") { it.id == id }, useUnmergedTree = true)
            .fetchSemanticsNode()
        val above = area.positionInRoot.y - node.positionInRoot.y
        val below = node.positionInRoot.y + node.size.height - area.positionInRoot.y - area.size.height
        val by = if (above > 0) -above else below.coerceIn(0f, maxOf(0f, -above))
        if (by != 0f) runOnUiThread { val _ = area.config[SemanticsActions.ScrollBy].action?.invoke(0f, by) }
        waitForIdle()
    }
}

private fun SemanticsNode.label(): String {
    val said = config.getOrNull(SemanticsProperties.ContentDescription) ?: config.getOrNull(SemanticsProperties.Text)
    return said?.joinToString(" ") { it.toString() } ?: "(nothing)"
}

private fun SemanticsNode.layouts(): List<TextLayoutResult> = buildList {
    val _ = config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(this)
}

/** What `hasVisualOverflow` says isn't true for the layouts that a node makes for its semantics. */
private val TextLayoutResult.isCutOff: Boolean
    get() = multiParagraph.didExceedMaxLines || lineCount > 0 && isLineEllipsized(lineCount - 1) ||
        !layoutInput.softWrap && multiParagraph.maxIntrinsicWidth > size.width + 1
