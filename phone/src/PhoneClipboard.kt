package no.rosbach.pass.phone

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import no.rosbach.pass.app.copy.SystemClipboard
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.ok

/**
 * The clipboard of Android, which is never busy.
 *
 * ## String exposure
 *
 * Android gets what is copied as a `String`, which can't be wiped.
 */
internal class PhoneClipboard(context: Context) : SystemClipboard {
    private val manager = context.getSystemService(ClipboardManager::class.java)

    override fun put(text: CharArray, secret: Boolean): Outcome<Unit, ClipboardBusy> {
        val clip = ClipData.newPlainText(null, text.concatToString())
        if (secret) {
            clip.description.extras =
                PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        manager.setPrimaryClip(clip)
        return Unit.ok()
    }

    /**
     * Also clears what another app has copied since, as Android doesn't let an app in the background see what it is.
     */
    override fun clearOwn(): Outcome<Unit, ClipboardBusy> {
        manager.clearPrimaryClip()
        return Unit.ok()
    }
}
