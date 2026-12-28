package no.rosbach.pass.app.fill

import kotlinx.coroutines.flow.StateFlow

/**
 * Whether this app fills in other apps, which only Android's settings decide, and [onTurnOn] opens. With
 * [hasNewChrome], there is a Chrome that uses it only after the user has said so there too, see [isNewChrome].
 */
class FillRules(val isOn: StateFlow<Boolean>, val hasNewChrome: StateFlow<Boolean>, val onTurnOn: () -> Unit)

/** Whether Chrome [version], such as `135.0.7049.38`, has a setting of its own for other services. */
fun isNewChrome(version: String?): Boolean =
    (version?.substringBefore('.')?.toIntOrNull() ?: 0) >= FIRST_WITH_SETTING

/** Its packages. */
val CHROME: List<String> = listOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary")

private const val FIRST_WITH_SETTING = 135
