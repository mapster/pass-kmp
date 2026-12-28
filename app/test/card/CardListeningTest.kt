package no.rosbach.pass.app.card

import kotlin.test.Test
import kotlin.test.assertEquals

class CardListeningTest {
    private val log = mutableListOf<String>()

    private inner class Screen(val name: String) : CardListening {
        override fun start() {
            log += "+$name"
        }

        override fun stop() {
            log += "-$name"
        }

        override fun linger() {
            log += "~$name"
        }
    }

    private val front = FrontScreen()
    private val main = Screen("main")
    private val fill = Screen("fill")

    private fun logged(): List<String> = log.toList().also { log.clear() }

    @Test
    fun `the screen in front listens`() {
        front.came(main)
        front.left(main)
        front.came(main)
        assertEquals(listOf("+main", "-main", "+main"), logged())
    }

    @Test
    fun `another screen takes over, whichever of the two is told first`() {
        front.came(main)
        front.left(main)
        front.came(fill)
        assertEquals(listOf("+main", "-main", "+fill"), logged())
        front.left(fill)
        front.came(main)
        assertEquals(listOf("-fill", "+main"), logged())

        front.came(fill)
        assertEquals(listOf("-main", "+fill"), logged())
        assertEquals(listOf(false, true), listOf(main, fill).map(front::isInFront))
        front.left(main)
        assertEquals(emptyList(), logged(), "the one in front goes on")
        front.left(fill)
        assertEquals(listOf("-fill"), logged())
    }

    @Test
    fun `a screen that is still there goes on when the one over it goes`() {
        front.came(main)
        front.came(fill)
        front.left(fill)
        assertEquals(listOf("+main", "-main", "+fill", "-fill", "+main"), logged())
    }

    @Test
    fun `hearing the same twice changes nothing`() {
        front.left(main)
        front.came(main)
        front.came(main)
        front.left(main)
        front.left(main)
        assertEquals(listOf("+main", "-main"), logged())
    }

    @Test
    fun `what is plugged in stays for a while after a screen that asked for it`() {
        front.came(fill)
        front.letLinger(fill)
        front.left(fill)
        assertEquals(listOf("+fill", "~fill"), logged())
        front.endLingering(main)
        assertEquals(emptyList(), logged(), "that is another one")
        front.endLingering(fill)
        front.endLingering(fill)
        assertEquals(listOf("-fill"), logged())

        // It was only for once, and not when it is over before the screen goes.
        front.came(fill)
        front.left(fill)
        front.came(fill)
        front.letLinger(fill)
        front.endLingering(fill)
        front.left(fill)
        assertEquals(listOf("+fill", "-fill", "+fill", "-fill"), logged())
    }

    @Test
    fun `it goes before the next screen listens, and at the end of the app`() {
        fun linger() {
            front.came(fill)
            front.letLinger(fill)
            front.left(fill)
        }
        linger()
        front.came(main)
        front.endLingering(fill)
        assertEquals(listOf("+fill", "~fill", "-fill", "+main"), logged())

        // With another one still there, that listens by itself.
        linger()
        assertEquals(listOf("-main", "+fill", "-fill", "+main"), logged())
        front.left(main)
        linger()
        front.came(fill)
        assertEquals(listOf("-main", "+fill", "~fill", "-fill", "+fill"), logged())
        front.letLinger(fill)
        front.left(fill)
        front.end()
        assertEquals(listOf("~fill", "-fill"), logged())
    }

    @Test
    fun `at the end the one in front stops, and none starts any more`() {
        front.came(main)
        front.came(fill)
        front.end()
        assertEquals(listOf("+main", "-main", "+fill", "-fill"), logged())
        front.left(fill)
        front.left(main)
        front.came(main)
        assertEquals(emptyList(), logged())
        assertEquals(false, front.isInFront(main))
    }
}
