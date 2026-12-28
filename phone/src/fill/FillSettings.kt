package no.rosbach.pass.phone.fill

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.autofill.AutofillManager
import kotlinx.coroutines.flow.MutableStateFlow
import no.rosbach.pass.app.fill.CHROME
import no.rosbach.pass.app.fill.FillRules
import no.rosbach.pass.app.fill.isNewChrome

/** What Android says about filling in other apps, as of the last [look]. [context] must be that of the application. */
internal class FillSettings(private val context: Context) {
    private val isOn = MutableStateFlow(false)
    private val hasNewChrome = MutableStateFlow(false)
    val rules = FillRules(isOn, hasNewChrome, onTurnOn = ::open)

    fun look() {
        // An activity of ours has another manager, which does nothing.
        isOn.value = context.getSystemService(AutofillManager::class.java)?.hasEnabledAutofillServices() == true
        hasNewChrome.value = CHROME.any { isNewChrome(versionOf(it)) }
    }

    private fun versionOf(packageName: String): String? = try {
        context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    /** Android asks the user whether they want this app. */
    private fun open() {
        val asking = Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE, Uri.parse("package:${context.packageName}"))
        try {
            context.startActivity(asking.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
