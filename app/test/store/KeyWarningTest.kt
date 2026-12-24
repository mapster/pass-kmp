package no.rosbach.pass.app.store

import no.rosbach.pass.app.store.KeyWarning.Expired
import no.rosbach.pass.app.store.KeyWarning.ExpiresSoon
import no.rosbach.pass.app.store.KeyWarning.NotFound
import no.rosbach.pass.app.store.KeyWarning.Revoked
import no.rosbach.pass.app.store.KeyWarning.Untrusted
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.crypto.keys.SubkeyUsage.AUTHENTICATION
import no.rosbach.pass.crypto.keys.SubkeyUsage.ENCRYPTION
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class KeyWarningTest {
    private val now = Instant.fromEpochSeconds(1_800_000_000)
    private val trusted = Fingerprint("AA".repeat(20))
    private val other = Fingerprint("BB".repeat(20))
    private val valid = SubkeyState.Valid("01", null)

    private fun soon(days: Int) = SubkeyState.ExpiringSoon("01", now + days.days, days)

    private fun expired(daysAgo: Int) = SubkeyState.Expired("01", now - daysAgo.days)

    private fun health(
        recipient: String,
        encryption: SubkeyState = valid,
        authentication: SubkeyState = valid,
        fingerprint: Fingerprint? = trusted,
    ) = KeyHealth(recipient, fingerprint, encryption, authentication)

    private fun warnings(vararg health: KeyHealth) = keyWarnings(health.toList(), setOf(trusted))

    @Test
    fun `the most urgent comes first, whatever the order of the keys`() {
        val health = listOf(
            health("a", encryption = soon(20), authentication = soon(3)),
            health("b", encryption = soon(10), authentication = soon(10)),
            health("c", encryption = expired(1), authentication = expired(9)),
            health("d", encryption = expired(5)),
            health("e", encryption = SubkeyState.Revoked("01"), authentication = SubkeyState.Revoked("02")),
            health("f", fingerprint = other),
            health("g", SubkeyState.Missing, SubkeyState.Missing, fingerprint = null),
        )
        val expected = listOf(
            NotFound("g"),
            Untrusted("f", other),
            Revoked("e", ENCRYPTION),
            Revoked("e", AUTHENTICATION),
            Expired("d", ENCRYPTION, now - 5.days),
            Expired("c", ENCRYPTION, now - 1.days),
            Expired("c", AUTHENTICATION, now - 9.days),
            ExpiresSoon("a", AUTHENTICATION, now + 3.days, 3),
            ExpiresSoon("b", ENCRYPTION, now + 10.days, 10),
            ExpiresSoon("b", AUTHENTICATION, now + 10.days, 10),
            ExpiresSoon("a", ENCRYPTION, now + 20.days, 20),
        )

        assertEquals(expected, warnings(*health.toTypedArray()))
        assertEquals(expected, warnings(*health.reversed().toTypedArray()))
    }

    @Test
    fun `a key that can't encrypt is as good as absent, but one that can't authenticate is fine`() {
        val warnings = warnings(
            health("a", encryption = SubkeyState.Missing),
            health("b", authentication = SubkeyState.Missing),
        )

        assertEquals(listOf<KeyWarning>(NotFound("a")), warnings)
    }

    @Test
    fun `an untrusted key also has its other warnings`() {
        val warnings = warnings(health("a", encryption = expired(1), fingerprint = other))

        assertEquals(listOf(Untrusted("a", other), Expired("a", ENCRYPTION, now - 1.days)), warnings)
    }
}
