package no.rosbach.pass.test

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * The simulated YubiKey, which a self-test or a person holds to the phone and takes away. Its key is that of the test
 * server, in [file], and it is always the same card, which so remembers how often a wrong PIN was typed.
 */
class SimulatedKey(private val file: File) {
    enum class Move {
        HOLD,
        TAKE_AWAY,

        /** Holds it, and takes it away in the middle of what the app does with it. */
        HOLD_TOO_SHORTLY,
    }

    /** What the app looks for cards with. */
    val connector = ManualTap()

    /** That of the card, for a self-test that needs another. It counts until the key is first held to the phone. */
    var pin = TestPhone.PIN

    private val card by lazy { SoftwareOpenPgpCard(TestKey.loadSecret(file.readBytes()), pin) }

    private val mutableIsHeld = MutableStateFlow(false)
    val isHeld: StateFlow<Boolean> = mutableIsHeld.asStateFlow()

    /** Only there once scripts/android-selftest.sh, or whoever tries the app, has put it on the phone. */
    val exists: Boolean get() = file.exists()

    /** Reads a file, so don't call it on the main thread. */
    fun make(move: Move) {
        connector.afterCommand = {}
        when (move) {
            Move.HOLD -> hold()
            Move.TAKE_AWAY -> takeAway()
            Move.HOLD_TOO_SHORTLY -> {
                val left = AtomicInteger(COMMANDS_BEFORE_GONE)
                connector.afterCommand = { if (left.decrementAndGet() == 0) takeAway() }
                hold()
            }
        }
    }

    private fun hold() {
        connector.hold(card)
        mutableIsHeld.value = true
    }

    private fun takeAway() {
        connector.remove()
        mutableIsHeld.value = false
    }

    private companion object {
        const val COMMANDS_BEFORE_GONE = 2
    }
}

/** For self-tests, also those in another process than the app: makes the [SimulatedKey.Move] that is the action. */
class KeyMoveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val move = SimulatedKey.Move.valueOf(checkNotNull(intent.action))
        val key = (context.applicationContext as TestApplication).key
        val pending = goAsync()
        val _ = scope.launch {
            try {
                key.make(move)
                pending.resultCode = Activity.RESULT_OK
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
