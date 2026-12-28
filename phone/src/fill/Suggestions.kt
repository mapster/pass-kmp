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
import android.service.autofill.SaveInfo
import android.service.autofill.SaveInfo.SAVE_DATA_TYPE_PASSWORD
import android.service.autofill.SaveInfo.SAVE_DATA_TYPE_USERNAME
import android.view.autofill.AutofillId
import android.view.inputmethod.InlineSuggestionsRequest
import android.widget.RemoteViews
import android.widget.inline.InlinePresentationSpec
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.v1.InlineSuggestionUi
import no.rosbach.pass.app.fill.FillOffer
import no.rosbach.pass.app.fill.FillWish
import no.rosbach.pass.app.fill.FormKind.CHANGE_PASSWORD
import no.rosbach.pass.app.fill.FormKind.LOGIN
import no.rosbach.pass.app.fill.FormKind.NEW_PASSWORD
import no.rosbach.pass.app.fill.FormKind.USERNAME_ONLY
import no.rosbach.pass.app.fill.Offers
import no.rosbach.pass.app.text.NEW_PASSWORD as NEW_PASSWORD_TEXT
import no.rosbach.pass.app.text.SEARCH_IN_PASS
import no.rosbach.pass.app.text.suggestionText
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.phone.MainActivity
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * What Android shows at a field: some entries, and the search, and before them a new password where a form wants one.
 * All it gets are the names of entries, which are no secrets, and a number for each in [offers]. Nothing is decrypted
 * before the user has chosen one, in [FillActivity].
 *
 * With [inline], they are shown by the keyboard, where that can, and else in a menu at the field.
 */
internal class Suggestions(
    private val context: Context,
    private val offers: Offers<FillOffer<AutofillId>>,
    private val wish: FillWish<AutofillId>,
    private val inline: InlineSuggestionsRequest?,
) {
    private val form = wish.form

    /** Without the fields for a new password, when there is one for the old, as an entry has that. */
    private val fieldsForEntry =
        listOfNotNull(form.username, form.password) + form.newPasswords.takeIf { form.kind == NEW_PASSWORD }.orEmpty()

    /** For the best of [entries], and then the search. */
    fun response(entries: List<EntryName>): FillResponse {
        val new = FillOffer(wish, entry = null, isNew = true).takeIf { form.newPasswords.isNotEmpty() }
        // That and the search always have their place.
        val room = (inline?.maxSuggestionCount ?: Int.MAX_VALUE) - 1 - (if (new == null) 0 else 1)
        val others = entries.take(MOST.coerceAtMost(room).coerceAtLeast(0)) + null
        val offers = listOfNotNull(new) + others.map { FillOffer(wish, it) }.filter { fieldsForEntry.isNotEmpty() }
        val response = FillResponse.Builder()
        for ([i, offer] in offers.withIndex()) response.addDataset(suggestion(i, offer))
        saveInfo()?.let(response::setSaveInfo)
        return response.build()
    }

    /**
     * Has Android ask whether to save what the user has typed, once the form is gone. It only looks at the password
     * then: when that is what was filled in, there is nothing to ask. One changed letter is something else.
     *
     * A user name without a password is kept for the next page, and nothing is asked about it alone.
     */
    private fun saveInfo(): SaveInfo? {
        val [field, type] = when (form.kind) {
            LOGIN -> form.password to SAVE_DATA_TYPE_USERNAME.or(SAVE_DATA_TYPE_PASSWORD)
            NEW_PASSWORD, CHANGE_PASSWORD ->
                form.newPasswords.firstOrNull() to SAVE_DATA_TYPE_USERNAME.or(SAVE_DATA_TYPE_PASSWORD)
            USERNAME_ONLY -> form.username to SAVE_DATA_TYPE_USERNAME
        }
        if (field == null) return null
        val delay = if (form.kind == USERNAME_ONLY) SaveInfo.FLAG_DELAY_SAVE else 0
        // An app may show the next screen in the same activity. A web view tells Android itself when a form is sent.
        val ending = if (wish.target is FillTarget.App) SaveInfo.FLAG_SAVE_ON_ALL_VIEWS_INVISIBLE else 0
        return SaveInfo.Builder(type, arrayOf(field)).setFlags(delay or ending).build()
    }

    private fun suggestion(index: Int, offer: FillOffer<AutofillId>): Dataset {
        val text = offer.entry?.suggestionText()
        val [title, login] = (text?.title ?: if (offer.isNew) NEW_PASSWORD_TEXT else SEARCH_IN_PASS) to text?.login
        val menu = RemoteViews(context.packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, listOfNotNull(title, login).joinToString("\n"))
        }
        val presentations = Presentations.Builder().setMenuPresentation(menu)
        inline?.inlinePresentationSpecs?.let { specs -> specs.getOrNull(index) ?: specs.lastOrNull() }
            ?.let { inlined(it, title, login) }?.let(presentations::setInlinePresentation)
        val dataset = Dataset.Builder(presentations.build())
        // Without a value, as it isn't known yet.
        val fields = if (offer.isNew) listOfNotNull(form.username, form.password) + form.newPasswords
        else fieldsForEntry
        for (field in fields) dataset.setField(field, null)
        return dataset.setAuthentication(opening(offers.add(offer)).intentSender).build()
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
