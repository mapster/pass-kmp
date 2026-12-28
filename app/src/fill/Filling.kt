package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.site.PublicSuffixes
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * What all fills from [store] share, with or without a screen. Only once for a store. What must outlive a fill runs in
 * [scope]. [suffixes] can still be on their way, and are waited for.
 */
class Filling(
    internal val store: StoreSession,
    internal val sync: StoreSync,
    internal val copier: EntryCopier,
    internal val card: CardAccess,
    internal val usage: UsageFile,
    internal val settings: SettingsFile,
    internal val associations: Associations,
    internal val kept: KeptSecrets,
    private val suffixes: Deferred<PublicSuffixes>,
    internal val scope: CoroutineScope,
) {
    internal val justFilled: JustFilled get() = kept.justFilled

    /** The entry that each target got last, since the app started. */
    private val lastFilled = ConcurrentHashMap<FillTarget, EntryName>()

    /** That the form of [target] got the values of [entry]. */
    internal fun filled(target: FillTarget, entry: EntryName) {
        lastFilled[target] = entry
    }

    /** The entry of the last fill for exactly this [target], which the user is most likely logged in with, or null. */
    internal fun lastFilled(target: FillTarget): EntryName? = lastFilled[target]

    /** Whether it is good for a key to stay at the phone after a fill, for [finishSync]. */
    val isSyncWanted: Boolean get() = sync.isWanted

    /** Syncs if that is due and the key is there, and waits for a sync that runs. Never asks for the PIN. */
    suspend fun finishSync() = sync.finishDue()

    /** The entries for [target], best first, by nothing but their names. See [EntryMatcher]. */
    suspend fun matches(target: FillTarget): List<FillMatch> {
        val matcher = matcher()
        val remembered = withContext(Dispatchers.IO) { associations.of(target) }
        return withContext(Dispatchers.Default) {
            matcher.match(
                target, store.listing.value.names, remembered, settings.current.value.activeProfile, usage::score,
            )
        }
    }

    /** What the user typed in [pages], see [typedLogin]. */
    suspend fun typedIn(pages: List<FillWish<*>>): TypedLogin? =
        typedLogin(pages, matcher()::isSameSite)

    /** Finds the entries for a site, and names for new ones. */
    internal suspend fun matcher() = EntryMatcher(suffixes.await())

    /** The entries of [matches], or none when they aren't found [within] that time. The search has them all. */
    suspend fun suggestions(target: FillTarget, within: Duration): List<EntryName> =
        withTimeoutOrNull(within) { matches(target).map { it.entry } }.orEmpty()
}

/**
 * What [form] in [app] is for. Only a browser that is trusted to say so gives a [FillTarget.Website].
 */
fun fillTarget(app: AppId, form: LoginForm<*>, browsers: Browsers): FillTarget {
    val host = form.host ?: return FillTarget.App(app)
    return if (browsers.isTrusted(app)) FillTarget.Website(host, form.isSecure, app)
    else FillTarget.Claimed(app, host, form.isSecure)
}
