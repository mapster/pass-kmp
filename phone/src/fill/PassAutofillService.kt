package no.rosbach.pass.phone.fill

import android.app.KeyguardManager
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.fill.TypedLogin
import no.rosbach.pass.phone.PhoneApp
import no.rosbach.pass.phone.PhoneApplication
import no.rosbach.pass.phone.logFailure
import kotlin.time.Duration.Companion.seconds

/**
 * Offers entries at the login forms of other apps, by nothing but their names. It never asks for the PIN or the key:
 * that is for [FillActivity], once the user has chosen one.
 *
 * It says nothing when there is no store, on a locked phone, or for a form that it doesn't understand.
 *
 * Android asks the user whether to save what they have typed, see [Suggestions]. After a yes, [SaveActivity] shows it.
 */
class PassAutofillService : AutofillService() {
    /** An exception that nobody expected ends no more than its answer, as the app may have a draft. */
    private val onUncaught = CoroutineExceptionHandler { _, e -> logFailure("An answer to Android failed", e) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onUncaught)
    private val application get() = getApplication() as PhoneApplication

    /** Before it is asked anything, so that the first answer is there soon too. */
    override fun onConnected() {
        super.onConnected()
        application.phone.prepareToFill()
    }

    override fun onFillRequest(request: FillRequest, cancellation: CancellationSignal, callback: FillCallback) {
        val phone = application.phone
        val answering = scope.launch {
            val response = try {
                answer(request, phone)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("There are no suggestions", e)
                null
            }
            callback.onSuccess(response)
        }
        cancellation.setOnCancelListener { answering.cancel() }
    }

    private suspend fun answer(request: FillRequest, phone: PhoneApp): FillResponse? {
        // Whoever has the phone then shouldn't see the names of the entries.
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked) return null
        val structure = request.fillContexts.last().structure
        val activity = structure.activityComponent
        if (application.isOurs(activity)) return null
        val wish = packageManager.readWish(structure, activity.packageName) ?: return null
        // Android may just have started the app for this.
        val state = withTimeoutOrNull(OPENING_TIME) { phone.state.first { it != AppState.Starting } }
        if (state !is AppState.Ready) return null
        val filling = phone.filling.value ?: return null
        val entries = filling.suggestions(wish.target, within = MATCHING_TIME)
        return Suggestions(this, phone.offers, wish, request.inlineSuggestionsRequest).response(entries)
    }

    /**
     * The user has said yes to Android's question. Nothing is saved yet, and nothing is said to be: [SaveActivity] asks
     * what to save it as.
     */
    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        val _ = scope.launch {
            val typed = try {
                typedIn(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("What was typed can't be read", e)
                null
            }
            if (typed != null) {
                val opening = SaveActivity.opening(this@PassAutofillService, Handover.put(typed))
                return@launch callback.onSuccess(opening.intentSender)
            }
            callback.onSuccess()
            withContext(Dispatchers.Main) {
                Toast.makeText(applicationContext, NOT_SAVED, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * What the user typed, on the screens of one login. Each is read by the same rules as for filling in, so what was
     * typed in the frame of another site is never taken for that of the page. What the form has is a `String`, see
     * [no.rosbach.pass.app.fill.LoginForm].
     */
    private suspend fun typedIn(request: SaveRequest): TypedLogin? {
        val pages = request.fillContexts.map { it.structure }
            .filter { !application.isOurs(it.activityComponent) }
            .mapNotNull { packageManager.readWish(it, it.activityComponent.packageName) }
        val phone = application.phone
        val state = withTimeoutOrNull(OPENING_TIME) { phone.state.first { it != AppState.Starting } }
        if (state !is AppState.Ready) return null
        return phone.filling.value?.typedIn(pages)
    }

    override fun onDisconnected() {
        scope.coroutineContext.job.cancelChildren()
        super.onDisconnected()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        val OPENING_TIME = 2.seconds
        const val NOT_SAVED = "The login couldn't be read, so it isn't saved."

        /** Android gives up on an answer after 5 seconds in all, and then there isn't even the search. */
        val MATCHING_TIME = 1.seconds
    }
}
