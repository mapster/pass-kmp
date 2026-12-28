package no.rosbach.pass.phone.card

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.card.CardListening
import no.rosbach.pass.app.card.CardSlot
import no.rosbach.pass.app.card.FrontScreen
import no.rosbach.pass.app.card.PluggedKeys
import no.rosbach.pass.app.card.UsbPort
import no.rosbach.pass.card.connectNfc
import no.rosbach.pass.card.connectUsb
import no.rosbach.pass.card.isYubiKey
import kotlin.time.Duration.Companion.milliseconds

/**
 * Tells [slot] about YubiKeys while [activity] is in front: NFC in reader mode, and USB when permission is given. To be
 * made on the main thread, in its `onCreate`, where all of this runs.
 *
 * It listens whether or not a card is wanted. Otherwise Android would open the web page that a YubiKey tells phones to
 * open. For the same reason, a key that is still at the phone when the activity goes is ignored until it has been away.
 * So the next activity doesn't hear of it before the user has taken it away, and holds it there again.
 *
 * Only a key in the USB port can still be used when the activity has gone, see [letLinger]. Android gives an app no NFC
 * key while none of its screens is in front.
 */
class KeyListener(private val activity: ComponentActivity, private val slot: CardSlot) {
    private val nfc: Nfc? = NfcAdapter.getDefaultAdapter(activity)?.let(::Nfc)
    private val usb: PluggedKeys<UsbDevice>? =
        activity.getSystemService(UsbManager::class.java)
            ?.let { PluggedKeys(slot, Port(it), asked, activity.lifecycleScope) }

    private val mutableIsNfcOff = MutableStateFlow(false)

    /** Whether the phone has NFC, and the user has turned it off. */
    val isNfcOff: StateFlow<Boolean> = mutableIsNfcOff.asStateFlow()

    private val usbChanges = receiver { usb?.look() }
    private val nfcChanges = receiver { nfc?.listen() }

    private val listening = object : CardListening {
        override fun start() {
            nfc?.start()
            usb?.look()
        }

        override fun stop() {
            nfc?.stop()
            usb?.stop()
        }

        override fun linger() {
            nfc?.stop()
        }
    }

    init {
        activity.lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onResume(owner: LifecycleOwner) = resume()
                override fun onPause(owner: LifecycleOwner) = pause()
            },
        )
    }

    /** Leaves a key that is plugged in where it is when the activity goes next, until [endLingering]. */
    internal fun letLinger() = front.letLinger(listening)

    internal fun endLingering() = front.endLingering(listening)

    private fun resume() {
        // First, so that nothing is missed that comes or goes from the first look on.
        val usbActions = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_ANSWERED)
        }
        val _ = activity.registerReceiver(usbChanges, usbActions, Context.RECEIVER_NOT_EXPORTED)
        // Android sends it from its NFC app, which one that isn't exported wouldn't hear. No other app can send it.
        val nfcActions = IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED)
        val _ = activity.registerReceiver(nfcChanges, nfcActions, Context.RECEIVER_EXPORTED)
        front.came(listening)
    }

    private fun pause() {
        activity.unregisterReceiver(usbChanges)
        activity.unregisterReceiver(nfcChanges)
        front.left(listening)
    }

    /** One that only looks at how things are now, whatever the message says. */
    private fun receiver(look: () -> Unit) = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (front.isInFront(listening)) look()
        }
    }

    private inner class Nfc(private val adapter: NfcAdapter) {
        private var isOn = false

        /** The last one that was found. It may be gone. */
        private var tag: Tag? = null

        fun start() {
            isOn = true
            listen()
        }

        /** Also after NFC was turned on, as Android has forgotten the reader mode, or never heard of it. */
        fun listen() {
            mutableIsNfcOff.value = !adapter.isEnabled
            // On a thread of Android's.
            adapter.enableReaderMode(activity, { activity.runOnUiThread { found(it) } }, READER_FLAGS, null)
        }

        private fun found(found: Tag) {
            if (!isOn) return ignore(found)
            tag = found
            slot.arrived(this) { connectNfc(found) }
        }

        fun stop() {
            // It may have stopped before the USB port.
            if (!isOn) return
            isOn = false
            slot.removed(this)
            // Before the reader mode ends, as another app could hear of it from then on.
            tag?.let(::ignore)
            tag = null
            // Android would do it too, but later, when another activity may have turned it on.
            adapter.disableReaderMode(activity)
        }

        /**
         * Also ends what is going on with the key. Android waits for the answer to a command first, which can take as
         * long as a touch does. The main thread can't, and the activity may be gone by then.
         */
        private fun ignore(tag: Tag) {
            val ignoring = ignoringScope.launch {
                // False when it is gone already.
                val _ = adapter.ignore(tag, IGNORED_MILLIS, null, null)
            }
            val _ = runBlocking { withTimeoutOrNull(IGNORING_TIME) { ignoring.join() } }
        }
    }

    private inner class Port(private val manager: UsbManager) : UsbPort<UsbDevice> {
        override fun attached(): List<UsbDevice> = manager.deviceList.values.filter(::isYubiKey)
        override fun mayUse(key: UsbDevice): Boolean = manager.hasPermission(key)

        override fun ask(key: UsbDevice) {
            // Android can add nothing to it, as the answer is looked up.
            val answered = Intent(ACTION_ANSWERED).setPackage(activity.packageName)
            manager.requestPermission(
                key,
                PendingIntent.getBroadcast(activity, 0, answered, PendingIntent.FLAG_IMMUTABLE),
            )
        }

        override fun connect(key: UsbDevice) = connectUsb(manager, key)
    }

    /** For all activities. */
    internal companion object {
        private val front = FrontScreen()

        /** For the end of the app, which no activity may live to see: as when the one in front goes, but for good. */
        fun end() = front.end()

        private val ignoringScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** The keys that the user was asked about. Android gives a key another name when it is plugged in again. */
        private val asked = mutableSetOf<UsbDevice>()

        private const val ACTION_ANSWERED = "no.rosbach.pass.phone.card.USB_ANSWERED"
        private const val READER_FLAGS =
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK

        /** How long a key must have been away before Android tells anyone of it. */
        private const val IGNORED_MILLIS = 1000

        private val IGNORING_TIME = 300.milliseconds
    }
}
