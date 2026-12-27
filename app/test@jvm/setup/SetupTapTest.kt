package no.rosbach.pass.app.setup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.PassApp
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.errors.PinEntryCancelled
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** The setup on a phone, whose card is held to it when it is asked for. */
@Timeout(30)
class SetupTapTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `choosing the card waits for the tap, without a PIN, and can be cancelled`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        val phone = ManualTap()
        val app = PassApp(AppPaths(directory), phone, scope)
        try {
            val setup = assertIs<AppState.SettingUp>(app.state.first { it != AppState.Starting }).setup
            val cancelled = scope.launch { setup.readCard() }
            withTimeout(5.seconds) { val _ = app.card.wanted.first { it != null } }
            cancelled.cancelAndJoin()
            assertEquals(SetupStep.Card(busy = false, error = null), setup.step.value)
            assertNull(app.card.wanted.value)

            val stopped = scope.launch { setup.readCard() }
            withTimeout(5.seconds) { val _ = app.card.wanted.first { it != null } }
            app.card.stopAsking()
            withTimeout(5.seconds) { stopped.join() }
            assertEquals(SetupStep.Card(busy = false, error = PinEntryCancelled), setup.step.value)

            val reading = scope.launch { setup.readCard() }
            withTimeout(5.seconds) { val _ = app.card.wanted.first { it != null } }
            phone.hold(SoftwareOpenPgpCard(TestKeys.rsa()))
            withTimeout(5.seconds) { reading.join() }
            assertIs<SetupStep.Remote>(setup.step.value)
            assertNull(app.card.prompt.value)
        } finally {
            app.close()
            withTimeout(10.seconds) { scope.coroutineContext.job.cancelAndJoin() }
        }
    }
}
