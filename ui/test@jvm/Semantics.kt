package no.rosbach.pass.ui

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot

/** Everything in the semantics tree, also what is cleared away or merged. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.semantics(): String = buildString {
    fun add(node: SemanticsNode) {
        node.config.forEach { append(it.key.name).append('=').append(it.value).append('\n') }
        node.children.forEach(::add)
    }
    add(onRoot(useUnmergedTree = true).fetchSemanticsNode())
    add(onRoot().fetchSemanticsNode())
}
