package no.rosbach.pass.phone.fill

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import no.rosbach.pass.app.fill.Filled
import no.rosbach.pass.app.fill.NewLogin
import no.rosbach.pass.app.fill.NewLoginState
import no.rosbach.pass.app.fill.NewLogins
import no.rosbach.pass.app.fill.packageName
import no.rosbach.pass.app.text.savedMessage
import no.rosbach.pass.phone.MainActivity
import no.rosbach.pass.phone.PhoneApplication
import no.rosbach.pass.ui.fill.NewLoginScreen
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Asks what to do with a login that isn't in the store yet, in a small window over whatever is there. It is opened with
 * a number, for what was typed in another app and is in [Handover]. Without one, as from the notification, it goes on
 * with the last draft that isn't saved, or opens the app when there is none. When the user quits the app, it shows one
 * that may be in use, and quits once that is saved or discarded, which may ask about the next. Leaving it ends that.
 *
 * When the user leaves this, the draft stays, and the notification leads back to it. It never fills in anything.
 */
class SaveActivity : SheetActivity() {
    private val save: OneSave by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val number = if (intent.hasExtra(NUMBER)) intent.getIntExtra(NUMBER, 0) else null
        val isNewWindow = savedInstanceState == null
        // When Android makes a window anew, the user had left it, and that ended the quitting.
        val isQuitting = isNewWindow && intent.getBooleanExtra(QUITTING, false)
        if (number == null && !save.isStarted && phone.newLogins.toShow(isQuitting) == null) {
            startActivity(MainActivity.opening(this))
            return finish()
        }
        save.start(application as PhoneApplication, number, isQuitting, isNewWindow)

        val _ = lifecycleScope.launch {
            val over = save.stage.first { it is SaveStage.Over } as SaveStage.Over
            if (over.isSaved) phone.onFilled(keys)
            over.message?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
            // Before this is gone, as Android then may not let the app open another window.
            if (save.isQuitting) phone.quit()
            finish()
        }
        showContent {
            val stage = save.stage.collectAsState().value
            if (stage is SaveStage.Shown) {
                NewLoginScreen(
                    stage.login, stage.appName, isFilling = false, hasUsernameField = false,
                    hasOldPasswordField = false, onDiscard = stage.login::close,
                )
            }
        }
    }

    override fun leave() = save.leave()

    internal companion object {
        private const val NUMBER = "number"
        private const val QUITTING = "quitting"

        /** For the last draft that isn't saved. */
        fun intent(context: Context): Intent = Intent(context, SaveActivity::class.java)

        /** For [PhoneApp.quit][no.rosbach.pass.phone.PhoneApp.quit]. Always a new window, whatever was left open. */
        fun quitting(context: Context): Intent = intent(context).putExtra(QUITTING, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)

        /** For what [Handover] keeps by [number]. The other app gets this from Android, and can start it once. */
        fun opening(context: Context, number: Int): PendingIntent = PendingIntent.getActivity(
            context, nextRequest.incrementAndGet(), intent(context).putExtra(NUMBER, number),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT,
        )

        /** As for the suggestions. */
        private val nextRequest = AtomicInteger(Random.nextInt())
    }
}

/** The one that a window without a number is for. */
private fun NewLogins.toShow(isQuitting: Boolean): NewLogin? = if (isQuitting) inUse else latest

/** How far a [OneSave] is. */
internal sealed interface SaveStage {
    data object Beginning : SaveStage
    class Shown(val login: NewLogin, val appName: String) : SaveStage

    /** With what to tell the user, if anything. */
    class Over(val message: String?, val isSaved: Boolean) : SaveStage
}

/** Outlives the activity when Android makes that anew. */
internal class OneSave : ViewModel() {
    private val mutableStage = MutableStateFlow<SaveStage>(SaveStage.Beginning)
    val stage: StateFlow<SaveStage> = mutableStage.asStateFlow()
    var isStarted = false
        private set

    /** Whether the app is to end once the user has said what to do with this. Not when they go to something else. */
    var isQuitting = false
        private set
    private var login: NewLogin? = null

    fun start(application: PhoneApplication, number: Int?, isQuitting: Boolean, isNewWindow: Boolean) {
        if (isStarted) return
        isStarted = true
        this.isQuitting = isQuitting
        val _ = viewModelScope.launch { mutableStage.value = run(application, number, isNewWindow) }
    }

    private suspend fun run(application: PhoneApplication, number: Int?, isNewWindow: Boolean): SaveStage.Over {
        val phone = application.phone
        val typed = number?.let(Handover::take)
        val login = when {
            typed != null -> phone.beginTyped(typed, application.packageManager).await()
            // Android has made the window anew, and it took that before.
            number == null || !isNewWindow -> phone.newLogins.toShow(isQuitting)
            else -> null
        } ?: return SaveStage.Over(NOT_SAVED.takeIf { number != null }, isSaved = false)
        this.login = login
        login.showIn(this)
        mutableStage.value = SaveStage.Shown(login, application.packageManager.nameOf(login.target.packageName))
        val filled = login.savedIn(this)
        if (login.window.value !== this) isQuitting = false
        return SaveStage.Over(filled?.savedMessage(), isSaved = filled != null)
    }

    fun leave() {
        isQuitting = false
        login?.takeIf { it.window.value === this }?.leave()
    }

    override fun onCleared() {
        login?.leaveForGood(this)
    }

    private companion object {
        const val NOT_SAVED = "The login wasn't saved, as this phone has it no more."
    }
}

/** Waits until it is saved. Null when the user doesn't want it, or when another window than [window] shows it. */
internal suspend fun NewLogin.savedIn(window: Any): Filled? {
    val end = combine(state, this.window, ::Pair).first { [state, shownIn] ->
        state is NewLoginState.Saved || state is NewLoginState.Discarded || shownIn !== window
    }
    return (end.first as? NewLoginState.Saved)?.filled
}

/**
 * That [window] is gone. What was saved is wiped, and a draft that nobody has seen too. Otherwise it stays, as the site
 * may have the password already.
 */
internal fun NewLogin.leaveForGood(window: Any) {
    if (this.window.value !== window) return
    when (state.value) {
        is NewLoginState.Saved, NewLoginState.Discarded -> close()
        is NewLoginState.Open, is NewLoginState.Sending -> if (mayBeInUse) leave() else close()
    }
}
