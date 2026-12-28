package no.rosbach.pass.phone

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED
import android.app.NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.Uri
import android.provider.Settings
import no.rosbach.pass.app.HiddenBy
import no.rosbach.pass.app.KeepAliveNotice
import no.rosbach.pass.app.hiddenBy
import no.rosbach.pass.app.notices.Notice
import no.rosbach.pass.app.notices.NoticeKind
import no.rosbach.pass.phone.fill.SaveActivity

/**
 * The notifications: the one of [KeepAliveService], and what the app tells by itself. None has a secret or the name of
 * an entry in it. Without the user's permission, showing one does nothing.
 */
internal class PhoneNotices(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val activities = context.getSystemService(ActivityManager::class.java)

    init {
        val keepAlive = NotificationChannel(KEEP_ALIVE, "PIN and passwords", NotificationManager.IMPORTANCE_LOW).apply {
            description = "While the PIN is remembered, a password is copied, or a new one isn't saved"
            lockscreenVisibility = Notification.VISIBILITY_SECRET
            setShowBadge(false)
        }
        val store = NotificationChannel(STORE, "Keys and sync", NotificationManager.IMPORTANCE_DEFAULT)
        manager.createNotificationChannels(listOf(keepAlive, store))
    }

    /** What keeps the user from seeing that of [KeepAliveService], or null when they can. */
    fun keepAliveHiddenBy(): HiddenBy? = hiddenBy(canShow(KEEP_ALIVE), activities.isBackgroundRestricted)

    /** Whether the user can see what [show] shows. */
    fun canShowNews(): Boolean = canShow(STORE)

    /** They can block all of ours, or only some. */
    private fun canShow(channel: String): Boolean {
        val importance = manager.getNotificationChannel(channel)?.importance
        return manager.areNotificationsEnabled() && importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Opens where the user can change that, or the settings of the phone when it has no such place. */
    fun openSettings(by: HiddenBy) {
        val intent = when (by) {
            HiddenBy.NOTIFICATIONS -> notificationSettings()
            HiddenBy.BATTERY -> Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null),
            )
        }
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** Android hides a single kind among others, so its own page is opened. */
    private fun notificationSettings(): Intent {
        val intent =
            if (!manager.areNotificationsEnabled()) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, KEEP_ALIVE)
        return intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }

    /** Calls [look] on the main thread when the user blocks or allows some, for as long as the process lives. */
    fun onBlocking(look: () -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = look()
        }
        val actions = IntentFilter(ACTION_APP_BLOCK_STATE_CHANGED).apply {
            addAction(ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
        }
        val _ = context.registerReceiver(receiver, actions, Context.RECEIVER_NOT_EXPORTED)
    }

    /** That of [KeepAliveService] when it says [notice]. */
    fun keepAlive(notice: KeepAliveNotice): Notification {
        val swiping = KeepAliveService.swiping(context, notice)
        val builder = Notification.Builder(context, KEEP_ALIVE)
            .setSmallIcon(ICON)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            // It may have two lines.
            .setStyle(Notification.BigTextStyle().bigText(notice.text))
            // It opens the app when there is no such draft.
            .setContentIntent(opening(SaveActivity.intent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
            .setDeleteIntent(swiping)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_SERVICE)
            // Not on a watch, where swiping it away may do something else.
            .setLocalOnly(true)
            .setShowWhen(false)
            // Android waits for 10 seconds otherwise.
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (notice.isPinShown) {
            val icon = Icon.createWithResource(context, ICON)
            builder.addAction(Notification.Action.Builder(icon, "Forget PIN", swiping).build())
        }
        return builder.build()
    }

    /** Changes what that of the running service says, or shows it again. */
    fun showKeepAlive(notification: Notification) = manager.notify(KEEP_ALIVE_ID, notification)

    /** It takes the place of the last one of its kind. */
    fun show(notice: Notice) = manager.notify(
        notice.kind.name, STORE_ID,
        Notification.Builder(context, STORE)
            .setSmallIcon(ICON)
            .setContentTitle(notice.title)
            .setContentText(notice.body)
            .setStyle(Notification.BigTextStyle().bigText(notice.body))
            .setContentIntent(opening(MainActivity.opening(context)))
            .setAutoCancel(true)
            .setLocalOnly(true)
            .build(),
    )

    /** Takes away that of this [kind], if it is still there. */
    fun remove(kind: NoticeKind) = manager.cancel(kind.name, STORE_ID)

    private fun opening(activity: Intent): PendingIntent =
        PendingIntent.getActivity(context, 0, activity, PendingIntent.FLAG_IMMUTABLE)

    companion object {
        const val KEEP_ALIVE_ID = 1
        private const val STORE_ID = 2
        private const val KEEP_ALIVE = "keep-alive"
        private const val STORE = "store"
        private const val ICON = android.R.drawable.ic_lock_lock
    }
}
