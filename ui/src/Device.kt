package no.rosbach.pass.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.PlatformTextInputInterceptor

/**
 * What differs between a computer and a phone. With [hasPinPad], the PIN is typed on a pad on the screen, unless the
 * user wants the keyboard. With [hasTap], the user brings the card when it is asked for. [back] has the system's own
 * way to go back do that here while it is enabled. [unlearned] asks the keyboard not to learn from what is typed, for
 * the fields where that can be a secret, and is null where there is nobody to ask.
 */
class Device(
    val hasPinPad: Boolean,
    val hasTap: Boolean,
    val unlearned: PlatformTextInputInterceptor? = null,
    val back: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit = { _, _ -> },
) {
    /**
     * Whether it is used with the fingers, and shows one thing at a time when it is narrow. The windows of a computer
     * keep their layout at every width, as tiling window managers make them narrower than they ask for.
     */
    internal val isPhone: Boolean get() = hasTap
}

/**
 * Whether what the app asks the user for, the PIN or the card, shows here. It doesn't while another window of the app
 * is over other apps and asks, so that both don't ask for the same.
 */
val LocalIsAsking: ProvidableCompositionLocal<Boolean> = staticCompositionLocalOf { true }

/** A computer, unless something else is said. */
val LocalDevice: ProvidableCompositionLocal<Device> = staticCompositionLocalOf {
    Device(hasPinPad = false, hasTap = false)
}
