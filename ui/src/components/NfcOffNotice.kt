package no.rosbach.pass.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.text.NFC_OFF

/** For a phone that waits for the card, but can't hear of one over NFC. */
@Composable
fun NfcOffNotice(modifier: Modifier = Modifier, onOpenSettings: () -> Unit) = Surface(
    modifier = Modifier.fillMaxWidth(),
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
) {
    Column(modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PlainText(NFC_OFF)
        OutlinedButton(onOpenSettings) { Text("NFC settings") }
    }
}
