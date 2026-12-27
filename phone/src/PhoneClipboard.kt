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
 * Android 13 and later show for a while what was copied. For a secret they show dots, but their button for sharing it
 * still opens a sheet with the text, and no app can do anything about that.
 *
 * ## String exposure
 *
 * Android gets what is copied as a `String`, which can't be wiped.
 */
internal class PhoneClipboard(context: Context) : SystemClipboard {
    private val manager = context.getSystemService(ClipboardManager::class.java)

    /** How many times something was copied. It goes with each copy, to know the last one by. */
    private var copies = 0

    @Synchronized
    override fun put(text: CharArray, secret: Boolean): Outcome<Unit, ClipboardBusy> {
        val clip = ClipData.newPlainText(null, text.concatToString())
        clip.description.extras = PersistableBundle().apply {
            putInt(NUMBER, ++copies)
            if (secret) putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        manager.setPrimaryClip(clip)
        return Unit.ok()
    }

    /**
     * Leaves what another app has copied since alone only while this app is in front. In the background, Android lets
     * it clear the clipboard, but not see whose text is there. So it clears whatever that is.
     */
    @Synchronized
    override fun clearOwn(): Outcome<Unit, ClipboardBusy> {
        // Null when it is empty, or can't be seen. Reading only this doesn't have Android tell the user of it.
        val there = manager.primaryClipDescription
        if (there == null || there.extras?.getInt(NUMBER) == copies) manager.clearPrimaryClip()
        return Unit.ok()
    }

    private companion object {
        const val NUMBER = "no.rosbach.pass.copy"
    }
}
