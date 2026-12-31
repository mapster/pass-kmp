package no.rosbach.pass.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.HotkeyStatus
import no.rosbach.pass.app.about.About
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.main.MainScreen
import no.rosbach.pass.ui.setup.SetupScreen
import java.nio.file.Path

/** For the settings: how the app can start when the user logs in. */
sealed interface StartAtLogin {
    /** By a line that the user adds to Sway's config. */
    data object InSwayConfig : StartAtLogin

    /**
     * By a switch. [isOn] gives null when that can't be told. [set] is finished also when its caller is cancelled. Both
     * can be called on the UI thread, and don't block it.
     */
    class Switch(
        val isOn: suspend () -> Boolean?,
        val set: suspend (Boolean) -> Outcome<Unit, AppFileUnusable>,
    ) : StartAtLogin
}

/**
 * Shows whatever [app] is doing: starting, setting up, ready or broken. It fills its window, which can be as small as
 * 720x480 dp.
 *
 * [main] is made by the caller once [app] is [AppState.Ready]. Until then it is null, and the app seems to be starting.
 * When the window is closed or minimised, the caller hides what is in `main`: the `browser`, `conflicts`, `health` and
 * `editor`.
 * [card] and [clipboard] are the ones of the app; [clipboard] is null until the settings have been read. The setup
 * works in [scope], so that it goes on when the window is closed; cancel and join it before closing the app.
 * [about] is what the app contains from others, for the settings.
 * [waitingCopy] is what was copied, when other programs only get it once this window has the focus.
 *
 * [onQuit] ends the app. For quitting that is chosen elsewhere, the caller sets [isQuitWanted] while there is a changed
 * draft. The user is asked here, and either [onQuit] or [onStay] is called.
 *
 * [chooseFile] has the user choose a file with a key, and gives null when they don't. Without it, keys can't be
 * imported. With [discardFile], what it gives is a copy, and goes there once it isn't needed any more. That one is only
 * looked at when the store is opened.
 *
 * [hotkey] is null on Linux, where the settings show how to bind a key in Sway instead. [startAtLogin] is null when the
 * app can't do that, and then the settings don't mention it.
 */
@Composable
fun AppScreen(
    app: AppState,
    main: MainModel?,
    card: CardAccess,
    clipboard: SecretClipboard?,
    scope: CoroutineScope,
    about: About,
    waitingCopy: Copied? = null,
    isQuitWanted: Boolean = false,
    onStay: () -> Unit = {},
    chooseFile: (suspend () -> Path?)? = null,
    discardFile: (suspend (Path) -> Unit)? = null,
    hotkey: HotkeyStatus? = null,
    startAtLogin: StartAtLogin? = null,
    onQuit: () -> Unit,
) = Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
    when (app) {
        AppState.Starting -> Starting()
        is AppState.SettingUp -> if (clipboard == null) Starting() else SetupScreen(app.setup, card, clipboard, scope)
        is AppState.Ready ->
            if (main == null) Starting()
            else MainScreen(
                main, waitingCopy, isQuitWanted, onStay, chooseFile, discardFile, hotkey, startAtLogin, about,
                onQuit,
            )
        is AppState.Broken -> Centered {
            ErrorText(app.error.message())
            OutlinedButton(onQuit) { Text("Quit") }
        }
    }
}

@Composable
private fun Starting() = Centered { PlainText("Starting…") }

@Composable
private fun Centered(content: @Composable () -> Unit) = Box(
    modifier = Modifier.fillMaxSize().safeDrawingPadding(),
    contentAlignment = Alignment.Center,
) {
    Column(
        modifier = Modifier.padding(24.dp).widthIn(max = 560.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) { content() }
}
