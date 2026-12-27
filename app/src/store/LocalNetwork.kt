package no.rosbach.pass.app.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.LocalNetworkBlocked
import no.rosbach.pass.core.ok
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.isOnLocalNetwork
import java.net.InetAddress
import java.net.UnknownHostException

/** Whether the user lets the app use the local network, on a system that asks. */
interface LocalNetworkPermission {
    val isGiven: Boolean

    /** Asks the user, if the system lets the app do that, and returns whether it is given afterwards. */
    suspend fun ask(): Boolean
}

/**
 * For a git server at home, which Android keeps the app from without the [permission]. A connection would only run out
 * of time then, without a reason.
 */
class LocalNetwork(
    private val permission: LocalNetworkPermission,
    private val lookUp: (String) -> List<InetAddress> = ::addressesOf,
) {
    /** Asks for the permission if [remote] takes it, but only when the user [has started this][mayAsk]. */
    internal suspend fun permit(remote: RemoteUrl, mayAsk: Boolean): Outcome<Unit, LocalNetworkBlocked> {
        if (permission.isGiven || !withContext(Dispatchers.IO) { remote.isOnLocalNetwork(lookUp) }) return Unit.ok()
        return if (mayAsk && permission.ask()) Unit.ok() else LocalNetworkBlocked.err()
    }
}

/** None when it isn't found, which connecting to it will tell. */
private fun addressesOf(host: String): List<InetAddress> = try {
    InetAddress.getAllByName(host).toList()
} catch (_: UnknownHostException) {
    emptyList()
}
