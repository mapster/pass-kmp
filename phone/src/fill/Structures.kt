package no.rosbach.pass.phone.fill

import android.app.assist.AssistStructure
import android.app.assist.AssistStructure.ViewNode
import android.content.ComponentName
import android.content.Intent
import android.view.View
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import no.rosbach.pass.app.fill.FormNode
import no.rosbach.pass.app.fill.readForeign
import no.rosbach.pass.phone.logFailure

/**
 * The windows of a screen, as `FormReader` wants them. Getting them can take a while, as Android sends a large screen
 * in parts, so don't call it on the main thread. It doesn't recurse, but Android does while it gets them.
 *
 * It is null when it can't be read, see [readForeign].
 */
internal fun AssistStructure.windows(): List<FormNode<AutofillId>>? =
    readForeign({ logFailure("The screen can't be read", it) }) {
        List(windowNodeCount) { getWindowNodeAt(it).rootViewNode.toFormNode() }
    }

/** The screen that Android gives with a suggestion that was taken, and of which app it is. Null as for [windows]. */
internal fun Intent.screen(): Pair<AssistStructure, String>? = readForeign({ logFailure("There is no screen", it) }) {
    val structure = getParcelableExtra(AutofillManager.EXTRA_ASSIST_STRUCTURE, AssistStructure::class.java)
    val activity: ComponentName? = structure?.activityComponent
    if (structure == null || activity == null) null else structure to activity.packageName
}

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
