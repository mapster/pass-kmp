package no.rosbach.pass.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.core.errors.UnknownHostKey

/**
 * Asks whether the host is the right one. Enter chooses nothing, not even on a button, as it may be the one after a
 * PIN or an address. Space and the mouse do. Without [onReject] there is only the one button.
 */
@Composable
internal fun HostKeyQuestion(key: UnknownHostKey, onTrust: () -> Unit, onReject: (() -> Unit)? = null) = Column(
    modifier = Modifier.onPreviewKeyEvent { it.key == Key.Enter || it.key == Key.NumPadEnter },
    verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    val host = key.host.forDisplay() + if (key.port == SSH_PORT) "" else " (port ${key.port})"
    PlainText("$host isn't known yet. Trust it only if this is the fingerprint of its key:")
    ExactlyText(key.fingerprint.forDisplay())
    Buttons {
        OutlinedButton(onTrust) { Text("Trust") }
        if (onReject != null) TextButton(onReject) { Text("Don't trust") }
    }
}

private const val SSH_PORT = 22
