package no.rosbach.pass.phone.fill

import android.app.assist.AssistStructure
import android.content.pm.PackageManager
import android.view.autofill.AutofillId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.fill.Browsers
import no.rosbach.pass.app.fill.FillWish
import no.rosbach.pass.app.fill.FormKind
import no.rosbach.pass.app.fill.FormReader
import no.rosbach.pass.app.fill.fillTarget
import no.rosbach.pass.core.site.AppId

/**
 * The form that the user is at in the app [packageName], or null when there is none that this fills in. Waits for the
 * other app and for Android, but never on the main thread. A new password isn't filled in yet. A screen that can't be
 * read has no form either.
 */
internal suspend fun PackageManager.readWish(structure: AssistStructure, packageName: String): FillWish<AutofillId>? {
    val windows = withContext(Dispatchers.IO) { structure.windows() } ?: return null
    val form = withContext(Dispatchers.Default) { FormReader().read(windows) } ?: return null
    if (form.kind == FormKind.NEW_PASSWORD) return null
    return FillWish(fillTarget(withContext(Dispatchers.IO) { appId(packageName) }, form, Browsers()), form)
}

/**
 * Who the app is by its certificate. Android only tells of the apps that `<queries>` in the manifest names, so it can
 * be unknown, and then the user is asked each time.
 */
private fun PackageManager.appId(packageName: String): AppId {
    val signers = try {
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        // Never the history, as an old key may be in other hands.
        getPackageInfo(packageName, flags).signingInfo?.apkContentsSigners
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
    return AppId.of(packageName, signers.orEmpty().map { it.toByteArray() })
}

/** What the app calls itself, which can be anything, or [packageName] when that isn't known. */
internal fun PackageManager.nameOf(packageName: String): String = try {
    getApplicationLabel(getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))).toString()
} catch (_: PackageManager.NameNotFoundException) {
    packageName
}
