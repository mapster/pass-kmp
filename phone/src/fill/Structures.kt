package no.rosbach.pass.phone.fill

import android.app.assist.AssistStructure
import android.app.assist.AssistStructure.ViewNode
import android.view.View
import android.view.autofill.AutofillId
import no.rosbach.pass.app.fill.FormNode

/**
 * The windows of a screen, as `FormReader` wants them. Getting them can take a while, as Android sends a large screen
 * in parts, so don't call it on the main thread. It doesn't recurse, so a deep page can't end the app.
 */
internal fun AssistStructure.windows(): List<FormNode<AutofillId>> =
    List(windowNodeCount) { getWindowNodeAt(it).rootViewNode.toFormNode() }

private fun ViewNode.toFormNode(): FormNode<AutofillId> {
    /** Each node with where it goes, parents before their children. */
    class Visit(val node: ViewNode, val siblings: MutableList<FormNode<AutofillId>>)

    val roots = mutableListOf<FormNode<AutofillId>>()
    val left = ArrayDeque(listOf(Visit(this, roots)))
    while (left.isNotEmpty()) {
        val visit = left.removeLast()
        val children = ArrayList<FormNode<AutofillId>>(visit.node.childCount)
        visit.siblings += visit.node.withChildren(children)
        for (i in visit.node.childCount - 1 downTo 0) left.addLast(Visit(visit.node.getChildAt(i), children))
    }
    return roots.single()
}

/** [children] is filled later. A web view gives a page's host and scheme, and nothing for a field when it has none. */
private fun ViewNode.withChildren(children: List<FormNode<AutofillId>>) = FormNode(
    id = autofillId,
    host = webDomain,
    isSecure = webScheme?.let { it.equals("https", ignoreCase = true) },
    hints = autofillHints.orEmpty().toList(),
    htmlTag = htmlInfo?.tag,
    htmlAttributes = htmlInfo?.attributes.orEmpty().associate { it.first.orEmpty() to it.second.orEmpty() },
    inputType = inputType,
    idEntry = idEntry,
    label = hint,
    // Only what is typed in a field: `text` is also what a label says.
    text = autofillValue?.takeIf { it.isText }?.textValue?.toString(),
    isFocused = isFocused,
    isVisible = visibility == View.VISIBLE,
    children = children,
)
