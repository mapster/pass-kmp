package no.rosbach.pass.ui.edit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.then
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.map
import no.rosbach.pass.core.generator.CharacterClass
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.ui.components.Buttons
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.OnOneLine
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.exactStyle
import no.rosbach.pass.ui.components.fingerHeight

/** What the user is choosing in a [GeneratorPanel]. It starts as [saved]. */
internal class GeneratorFields(saved: GeneratorOptions) {
    class ClassFields(val characterClass: CharacterClass, minimum: Int?) {
        var isUsed by mutableStateOf(minimum != null)
        val minimum = TextFieldState((minimum ?: 1).toString())
    }

    val length = TextFieldState(saved.length.toString())
    val classes = CharacterClass.entries.map { ClassFields(it, saved.minimums[it]) }
    val symbols = TextFieldState(saved.symbols)

    /** Without what isn't a number, for which the [problem] is another one. */
    fun options() = GeneratorOptions(
        length = length.number() ?: 0,
        minimums = classes.filter { it.isUsed }.associate { it.characterClass to (it.minimum.number() ?: 0) },
        symbols = symbols.text.toString(),
    )

    fun problem(): String? =
        if (classes.any { it.isUsed && it.minimum.number() == null }) "Enter a number for each minimum."
        else options().problem()

    private fun TextFieldState.number(): Int? = text.toString().trim().toIntOrNull()
}

/** Chooses what a password is like, and has [onGenerate] make one, unless something is wrong or it [isBusy]. */
@Composable
internal fun GeneratorPanel(
    saved: GeneratorOptions,
    isBusy: Boolean,
    guard: PinGuard,
    onGenerate: (GeneratorOptions) -> Unit,
) {
    val fields = remember { GeneratorFields(saved) }
    val problem = fields.problem()
    Surface(
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Password generator" },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Buttons {
                PlainText("Length")
                NumberField(fields.length, "Length", guard)
                // Up here, so that the password above can be seen as it changes, also in a small window.
                Button(onClick = { onGenerate(fields.options()) }, enabled = problem == null && !isBusy) {
                    Text("New password")
                }
            }
            if (problem != null) ErrorText(problem)
            for (each in fields.classes) ClassRow(each, guard)
            if (fields.classes.any { it.characterClass == CharacterClass.SYMBOLS && it.isUsed }) {
                OutlinedTextField(
                    state = fields.symbols,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = exactStyle(),
                    label = { Text("Symbols to choose from") },
                    inputTransformation = guard.guard.then(OnOneLine),
                    lineLimits = TextFieldLineLimits.SingleLine,
                )
            }
        }
    }
}

@Composable
private fun ClassRow(fields: GeneratorFields.ClassFields, guard: PinGuard) = FlowRow(
    modifier = Modifier.heightIn(min = 56.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalArrangement = Arrangement.Center,
    itemVerticalAlignment = Alignment.CenterVertically,
) {
    val label = when (fields.characterClass) {
        CharacterClass.LOWERCASE -> "Lower case"
        CharacterClass.UPPERCASE -> "Upper case"
        CharacterClass.DIGITS -> "Digits"
        CharacterClass.SYMBOLS -> "Symbols"
    }
    Row(
        modifier = Modifier
            .width(150.dp)
            .fingerHeight()
            .toggleable(fields.isUsed, role = Role.Checkbox, onValueChange = { fields.isUsed = it }),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(fields.isUsed, onCheckedChange = null, Modifier.padding(4.dp))
        PlainText(label)
    }
    if (fields.isUsed) {
        NoteText("at least")
        NumberField(fields.minimum, "$label, at least", guard)
    }
}

@Composable
private fun NumberField(text: TextFieldState, label: String, guard: PinGuard) = OutlinedTextField(
    state = text,
    modifier = Modifier.width(80.dp).semantics { contentDescription = label },
    inputTransformation = guard.guard.then(OnOneLine).then(InputTransformation.maxLengthReject(4)),
    lineLimits = TextFieldLineLimits.SingleLine,
)
