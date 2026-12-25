package no.rosbach.pass.ui.edit

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.map
import no.rosbach.pass.app.edit.Draft
import no.rosbach.pass.app.edit.EditorPhase
import no.rosbach.pass.app.edit.EditorState
import no.rosbach.pass.app.edit.EntryEditor
import java.nio.CharBuffer

/**
 * What the fields of the form hold, for the draft in [editor] that is there when this is made. They are filled from it
 * once, and the password again when the editor makes another one. What is typed goes to the draft by [push].
 *
 * ## String exposure
 *
 * Compose keeps the text of a field in `String`s and buffers that can't be wiped: one for every change of the text, and
 * those of the undo history. So the password that is typed, pasted, generated or edited here stays in memory until
 * those are collected, also while it is hidden. They are let go of when the form goes away, and the undo history when
 * the field is left or filled. The same goes for the key events, and for what an input method or an accessibility
 * service puts in the field. While the password is shown, it is also in the layout and the semantics made from it. The
 * other fields are `String`s in the draft in any case.
 */
internal class DraftFields(private val editor: EntryEditor, begun: EditorState) {
    private val draftNumber = begun.draftNumber
    val name = TextFieldState(begun.draft.name)
    val login = TextFieldState(begun.draft.login)
    val url = TextFieldState(begun.draft.url)
    val otherLines = TextFieldState(begun.draft.otherLines)
    val password = TextFieldState()

    /** That of the password that the field was filled with, so that what was in it before isn't taken for a change. */
    private var passwordNumber = begun.passwordNumber
    private var isLeft = false

    /** Whether the last text for the password had a line break, and wasn't taken. */
    var isPasswordRefused by mutableStateOf(false)

    init {
        fillPassword(begun.passwordNumber)
    }

    /** Undoes what the user changes while the draft is being saved, as that can't take it. */
    val whileEditing = InputTransformation { if (isSaving) revertAllChanges() }

    val isSaving: Boolean get() = editor.state.value?.phase == EditorPhase.Saving

    /** Fills the password again if the editor has made another one. */
    fun follow(state: EditorState) {
        if (state.draftNumber == draftNumber && state.passwordNumber != passwordNumber) {
            fillPassword(state.passwordNumber)
        }
    }

    private fun fillPassword(number: Int) {
        val chars = editor.password()
        try {
            password.edit {
                replace(0, length, CharBuffer.wrap(chars))
                placeCursorAtEnd()
            }
        } finally {
            chars.fill('\u0000')
        }
        password.undoState.clearHistory()
        passwordNumber = number
        isPasswordRefused = false
    }

    /** Gives the draft what is in the fields, unless there is another draft by now. */
    fun push() {
        if (isLeft || editor.state.value?.draftNumber != draftNumber) return
        val [name, login, url, otherLines] = listOf(name, login, url, otherLines).map { it.text.toString() }
        editor.change { Draft(name, login, url, otherLines) }
        val typed = password.text
        val chars = CharArray(typed.length) { typed[it] }
        editor.typePassword(chars, passwordNumber)
        chars.fill('\u0000')
    }

    /** Gives the draft what is typed, until it is cancelled. */
    suspend fun pushChanges(): Nothing {
        snapshotFlow { listOf(name, login, url, otherLines, password).map { it.text } }.collect { push() }
        awaitCancellation()
    }

    /** Lets go of the password when the form goes away. The draft has it. */
    fun leave() {
        push()
        isLeft = true
        password.clearText()
        for (field in listOf(name, login, url, otherLines, password)) field.undoState.clearHistory()
    }
}
