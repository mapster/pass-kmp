package no.rosbach.pass.phone

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.os.IBinder
import android.util.Log
import no.rosbach.pass.app.KeepAliveControl
import no.rosbach.pass.app.KeepAliveNotice
import no.rosbach.pass.app.KeepAliveRunner

/**
 * Keeps Android from ending the app while something would be lost, and says so in a notification. [KeepAliveControl]
 * decides when it runs, and what it says.
 *
 * It isn't started again after Android has ended the process, as what it was for is gone then. When the user swipes the
 * app from the list of recent ones, it goes on, and the notification still shows the PIN. When they stop the app in the
 * list of active ones, the process ends, with the PIN.
 *
 * Its intents have nothing but an action. No other app can send one.
 */
class KeepAliveService : Service(), KeepAliveRunner {
    private val phone get() = (application as PhoneApplication).phone
    private val notices by lazy { PhoneNotices(this) }

    /** Whether it has the notification, and so stays. */
    private var isInForeground = false

    /** Whether it was started to stay, and hasn't been told to end since. */
    private var isWanted = false
    private var lastStart = 0

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val action = intent?.action
        if (action == START) {
            isWanted = true
            phone.keepAlive.onStarted(this)
        } else {
            KeepAliveNotice.entries.find { it.swiped == action }?.let(phone.keepAlive::onSwiped)
            // It was gone already when the user swiped.
            if (!isWanted) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun show(notice: KeepAliveNotice): Boolean {
        val notification = notices.keepAlive(notice)
        // Later, in the background, Android could refuse to do the same again.
        if (isInForeground) {
            notices.showKeepAlive(notification)
            return true
        }
        return try {
            startForeground(PhoneNotices.KEEP_ALIVE_ID, notification, FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            isInForeground = true
            true
        } catch (_: ForegroundServiceStartNotAllowedException) {
            logRefusal()
            false
        }
    }

    override fun end() {
        isWanted = false
        isInForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Not when it was asked for again meanwhile.
        stopSelf(lastStart)
    }

    /** Android sets no limit for services of this kind now. If it does, the app would be ended if this went on. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        phone.keepAlive.onEnded(this)
        end()
    }

    override fun onDestroy() {
        phone.keepAlive.onEnded(this)
        super.onDestroy()
    }

    internal companion object {
        private const val START = "no.rosbach.pass.phone.KEEP_ALIVE"

        /** The action for when the notification was swiped away while it said this. */
        private val KeepAliveNotice.swiped: String get() = "no.rosbach.pass.phone.SWIPED_$name"

        /** Asks for it. Returns false when Android refuses, which it does unless the app is in front, or just was. */
        fun start(context: Context): Boolean = try {
            context.startForegroundService(intent(context, START)) != null
        } catch (_: ForegroundServiceStartNotAllowedException) {
            logRefusal()
            false
        }

        /** Has Android forget it at once. If it still ran when the process ends, Android would start the app again. */
        fun stop(context: Context) {
            val _ = context.stopService(Intent(context, KeepAliveService::class.java))
        }

        /** Does what swiping [notice] away does. */
        fun swiping(context: Context, notice: KeepAliveNotice): PendingIntent =
            PendingIntent.getService(context, 0, intent(context, notice.swiped), PendingIntent.FLAG_IMMUTABLE)

        private fun intent(context: Context, action: String) =
            Intent(context, KeepAliveService::class.java).setAction(action)

        private fun logRefusal() {
            val _ = Log.w(TAG, "Android doesn't let the app stay in the background")
        }
    }
}
