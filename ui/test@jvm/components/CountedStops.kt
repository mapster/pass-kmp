package no.rosbach.pass.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import no.rosbach.pass.app.quick.QuickPhase

/** Only counts how often it should stop what the user is asked for. */
internal class CountedStops : AskedFor {
    var stops = 0
        private set
    var isStoppable: Boolean by mutableStateOf(true)

    @Composable
    override fun canStopUse(phase: QuickPhase): Boolean = isStoppable

    override fun stop() {
        stops++
    }
}
