package no.rosbach.pass.app.fill

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class OffersTest {
    private val time = TestTimeSource()
    private val offers = Offers<String>(Clock.System, time)

    @Test
    fun `an offer is found by its number, also again`() {
        val [one, two] = List(2) { offers.add("offer $it") }
        repeat(2) { assertEquals("offer 0", offers.find(one)) }
        assertEquals("offer 1", offers.find(two))
        assertNull(offers.find(one xor two))
    }

    @Test
    fun `it is gone after 10 minutes, or 64 newer ones`() {
        val first = offers.add("first")
        val others = List(64) { offers.add("$it") }
        assertNull(offers.find(first))
        assertEquals("0", offers.find(others.first()))
        time += 10.minutes - 1.seconds
        assertEquals("63", offers.find(others.last()))
        time += 1.seconds
        assertNull(offers.find(others.last()))
    }
}
