package no.rosbach.pass.phone.fill

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.service.autofill.Dataset
import android.service.autofill.Field
import android.service.autofill.FillResponse
import android.service.autofill.InlinePresentation
import android.service.autofill.Presentations
import android.view.autofill.AutofillId
import android.view.inputmethod.InlineSuggestionsRequest
import android.widget.RemoteViews
import android.widget.inline.InlinePresentationSpec
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.v1.InlineSuggestionUi
import no.rosbach.pass.app.fill.FillOffer
import no.rosbach.pass.app.fill.FillWish
import no.rosbach.pass.app.fill.Offers
import no.rosbach.pass.app.text.SEARCH_IN_PASS
import no.rosbach.pass.app.text.suggestionText
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.phone.MainActivity
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * What Android shows at a field: some entries, and the search. All it gets are the names of entries, which are no
 * secrets, and a number for each in [offers]. Nothing is decrypted before the user has chosen one, in [FillActivity].
 *
 * With [inline], they are shown by the keyboard, where that can, and else in a menu at the field.
 */
internal class Suggestions(
    private val context: Context,
    private val offers: Offers<FillOffer<AutofillId>>,
    private val wish: FillWish<AutofillId>,
    private val inline: InlineSuggestionsRequest?,
) {
    /** For the best of [entries], which come first, and then the search. */
    fun response(entries: List<EntryName>): FillResponse {
        // The search always has its place.
        val room = (inline?.maxSuggestionCount ?: Int.MAX_VALUE).coerceAtLeast(1) - 1
        val shown: List<EntryName?> = entries.take(MOST.coerceAtMost(room)) + null
        val response = FillResponse.Builder()
        for ([i, entry] in shown.withIndex()) response.addDataset(suggestion(i, entry))
        return response.build()
    }

    private fun suggestion(index: Int, entry: EntryName?): Dataset {
        val text = entry?.suggestionText()
        val [title, login] = (text?.title ?: SEARCH_IN_PASS) to text?.login
        val menu = RemoteViews(context.packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, listOfNotNull(title, login).joinToString("\n"))
        }
        val presentations = Presentations.Builder().setMenuPresentation(menu)
        inline?.inlinePresentationSpecs?.let { specs -> specs.getOrNull(index) ?: specs.lastOrNull() }
            ?.let { inlined(it, title, login) }?.let(presentations::setInlinePresentation)
        val dataset = Dataset.Builder(presentations.build())
        // Without a value, as it isn't known yet.
        for (field in listOfNotNull(wish.form.username, wish.form.password)) dataset.setField(field, null)
        return dataset.setAuthentication(opening(offers.add(FillOffer(wish, entry))).intentSender).build()
    }

    /** Null when the keyboard wants something else than this knows of. */
    // What it has is for other apps too, although it doesn't say so.
    @SuppressLint("RestrictedApi")
    private fun inlined(spec: InlinePresentationSpec, title: String, login: String?): InlinePresentation? {
        if (UiVersions.INLINE_UI_VERSION_1 !in UiVersions.getVersions(spec.style)) return null
        // A long press opens the app. Android adds nothing to this one.
        val about = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val content = InlineSuggestionUi.newContentBuilder(about).setTitle(title).setContentDescription(
            listOfNotNull(title, login).joinToString(", "),
        )
        if (login != null) content.setSubtitle(login)
        return InlinePresentation(content.build().slice, spec, false)
    }

    /** Mutable, since Android adds what is on the screen by then. It can only ever open [FillActivity]. */
    private fun opening(number: Long): PendingIntent = PendingIntent.getActivity(
        context, nextRequest.incrementAndGet(), FillActivity.intent(context, number),
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
    )

    private companion object {
        const val MOST = 4

        /**
         * Two with the same number would be one for Android, and the older one would do nothing any more. It also knows
         * those of a process that has ended, which may still be on the screen. So this doesn't begin at the same number
         * each time.
         */
        val nextRequest = AtomicInteger(Random.nextInt())
    }
}
