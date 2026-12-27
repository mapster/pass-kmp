package no.rosbach.pass.git

import no.rosbach.pass.core.throwIfError
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalNetworkTest {
    /** None of these is looked up, as they are addresses already. */
    private fun isLocal(address: String) = isLocalNetwork(InetAddress.getByName(address))

    @Test
    fun `addresses that are given out at home are local`() {
        val local = listOf(
            "10.0.0.1", "10.255.255.254", "172.16.0.1", "172.31.255.254", "192.168.0.1", "192.168.255.254",
            "169.254.1.1", "100.64.0.0", "100.100.1.2", "100.127.255.255", "fe80::1", "febf::1", "fc00::1",
            "fd12:3456:789a::1", "fdff::1",
            // An IPv4 address in the form of an IPv6 one.
            "::ffff:192.168.1.2",
        )
        assertEquals(local, local.filter(::isLocal))
    }

    @Test
    fun `other addresses aren't, nor is this device`() {
        val others = listOf(
            "8.8.8.8", "9.255.255.255", "11.0.0.1", "172.15.255.255", "172.32.0.1", "192.167.1.1", "192.169.1.1",
            "169.253.1.1", "100.63.255.255", "100.128.0.0", "101.64.0.1", "127.0.0.1", "0.0.0.0", "::1", "::",
            "2001:db8::1", "fbff::1", "fe00::1", "ff02::1",
        )
        assertEquals(emptyList(), others.filter(::isLocal))
    }

    private fun remote(host: String) = RemoteUrl.parse("ssh://git@$host/store.git").throwIfError()

    @Test
    fun `a name that ends in local is, without being looked up`() {
        for (host in listOf("nas.local", "NAS.Local", "nas.local.", "a.b.local")) {
            assertTrue(remote(host).isOnLocalNetwork { error("$it was looked up") }, host)
        }
        for (host in listOf("local", "local.example.com", "notlocal")) {
            assertFalse(remote(host).isOnLocalNetwork { emptyList() }, host)
        }
    }

    @Test
    fun `another name is when one of its addresses is`() {
        val names = mapOf(
            "nas" to listOf("2001:db8::1", "192.168.1.2"), "git.example.com" to listOf("192.0.2.1"), "gone" to emptyList(),
        )
        val local = names.keys.filter { name ->
            remote(name).isOnLocalNetwork { names.getValue(it).map(InetAddress::getByName) }
        }
        assertEquals(listOf("nas"), local)
    }
}
