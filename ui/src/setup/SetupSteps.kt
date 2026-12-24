package no.rosbach.pass.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.setup.RecipientKey
import no.rosbach.pass.app.setup.SetupStep
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.ui.components.Buttons
import no.rosbach.pass.ui.components.ExactlyText
import no.rosbach.pass.ui.components.HostKeyQuestion
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.PublicKey

@Composable
internal fun CardStep(step: SetupStep.Card, actions: SetupActions, isBusy: Boolean) {
    StepTitle("Connect your YubiKey")
    PlainText("It opens your passwords, and logs in to the git host that has them. No PIN is needed yet.")
    StepError(step.error?.message(), isBusy)
    Button(actions::readCard, enabled = !isBusy) { Text("Use this YubiKey") }
}

@Composable
internal fun RemoteStep(
    step: SetupStep.Remote,
    url: TextFieldState,
    actions: SetupActions,
    isBusy: Boolean,
    clipboard: SecretClipboard,
    guard: PinGuard,
) {
    fun clone() = actions.clone(url.text.toString())

    val field = remember { FocusRequester() }
    LaunchedEffect(step.error) {
        // Nothing has asked for the PIN then, so the user can go on typing the address.
        if (step.error is UnsupportedRemote) field.requestFocus()
    }
    StepTitle("Get your passwords")
    PlainText("Add the SSH key of this YubiKey at your git host, if it isn't there yet:")
    PublicKey(step.publicKey, clipboard)
    PlainText("Then enter the address of the repository.")
    OutlinedTextField(
        state = url,
        modifier = Modifier.fillMaxWidth().focusRequester(field).onPreviewKeyEvent { event ->
            val isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter
            if (isEnter && event.type == KeyEventType.KeyDown && !isBusy) clone()
            isEnter
        },
        // Not disabled, as a field that is loses the focus without telling where it goes.
        readOnly = isBusy,
        label = { Text("Address") },
        placeholder = { Text("git@example.com:store.git") },
        inputTransformation = guard.guard,
        lineLimits = TextFieldLineLimits.SingleLine,
    )
    // Cancelling is the user's own choice, which is no error.
    StepError(step.error?.takeUnless { it == PinEntryCancelled }?.message(), isBusy)
    Buttons {
        Button(::clone, enabled = !isBusy) { Text("Clone") }
        TextButton(actions::readCard, enabled = !isBusy) { Text("Use another YubiKey") }
    }
}

@Composable
internal fun HostKeyStep(step: SetupStep.HostKey, actions: SetupActions) {
    StepTitle("Is this the right host?")
    HostKeyQuestion(step.key, actions::trustHost, actions::rejectHost)
}

@Composable
internal fun TrustKeysStep(step: SetupStep.TrustKeys, actions: SetupActions, isBusy: Boolean) {
    val hasKeys = step.keys.any { it.fingerprint != null }
    StepTitle("Trust the keys of this store?")
    if (hasKeys) {
        PlainText(
            "Your passwords are encrypted to these keys, and new ones will be too. Check that you know each " +
                "fingerprint.",
        )
    }
    for (key in step.keys) KeyCard(key)
    StepError(step.error?.message(), isBusy)
    Buttons {
        Button(actions::trustKeys, enabled = !isBusy) { Text(if (hasKeys) "Trust these keys" else "Try again") }
        if (step.canStartOver) OutlinedButton(actions::startOver, enabled = !isBusy) { Text("Start over") }
    }
    if (step.canStartOver) NoteText("Start over deletes this copy of the store, and asks for another address.")
}

@Composable
private fun KeyCard(key: RecipientKey) = Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = (key.userId ?: key.spec).forDisplay(),
            style = MaterialTheme.typography.titleSmall,
        )
        val fingerprint = key.fingerprint
        if (fingerprint == null) NoteText("The store doesn't have this key, so it won't be trusted.")
        else ExactlyText(fingerprint.forDisplay())
        if (key.onThisCard) {
            Text(
                text = "On this YubiKey",
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}
