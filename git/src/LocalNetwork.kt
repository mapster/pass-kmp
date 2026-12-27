package no.rosbach.pass.git

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Whether [address] is one that is given out within a network at home or at work: site-local, link-local, or unique
 * local. Android keeps apps from those that are on the same network, unless the user allows it. This device itself
 * isn't one.
 */
fun isLocalNetwork(address: InetAddress): Boolean =
    address.isSiteLocalAddress || address.isLinkLocalAddress || address is Inet6Address && address.isUniqueLocal

/** `fc00::/7`, which has taken the place of the site-local ones. */
private val Inet6Address.isUniqueLocal: Boolean get() = address[0].toInt() and 0xFE == 0xFC

/**
 * Whether [RemoteUrl.host] is on the local network, as far as its name or the addresses that [lookUp] finds for it
 * tell. A name that ends in `.local` always is, and isn't looked up, as Android doesn't find it before the user allows
 * that.
 */
fun RemoteUrl.isOnLocalNetwork(lookUp: (String) -> List<InetAddress>): Boolean {
    val name = host.removeSuffix(".")
    return name.endsWith(".local") || lookUp(name).any(::isLocalNetwork)
}
