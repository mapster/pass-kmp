package no.rosbach.pass.phone.fill

import android.app.KeyguardManager
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.AppState
import no.rosbach.pass.phone.PhoneApp
import no.rosbach.pass.phone.PhoneApplication
import no.rosbach.pass.phone.logFailure
import kotlin.time.Duration.Companion.seconds

/**
 * Offers entries at the login forms of other apps, by nothing but their names. It never asks for the PIN or the key:
 * that is for [FillActivity], once the user has chosen one.
 *
 * It says nothing when there is no store, on a locked phone, or for a form that it doesn't understand. Saving isn't
 * asked for yet.
 */
class PassAutofillService : AutofillService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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

    /** It never asks to save anything, so this isn't called. */
    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) = callback.onSuccess()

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

        /** Android gives up on an answer after 5 seconds in all, and then there isn't even the search. */
        val MATCHING_TIME = 1.seconds
    }
}
