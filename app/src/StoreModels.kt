package no.rosbach.pass.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.SecretClipboard

/** What the screens of every app work with while the store is open. They share [usage] and [copier]. */
class StoreModels private constructor(val usage: UsageFile, val copier: EntryCopier, val main: MainModel) {
    companion object {
        /** Only once for a store. Everything runs in [scope]. Cancel and join it before closing [app]. */
        suspend fun create(
            ready: AppState.Ready,
            app: PassApp,
            secrets: SecretClipboard,
            scope: CoroutineScope,
        ): StoreModels {
            val usage = withContext(Dispatchers.IO) { UsageFile(app.paths) }
            val copier = EntryCopier(ready.store, app.card, secrets, usage, scope)
            val browser = Browser(ready.store, ready.sync, copier, app.card, scope)
            val main = MainModel(
                ready.store, ready.sync, browser, copier, app.settings, app.card, secrets, scope,
                app.associations.takeIf { app.card.phone?.fill != null },
            )
            return StoreModels(usage, copier, main)
        }
    }
}
