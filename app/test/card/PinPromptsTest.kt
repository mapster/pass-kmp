package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PinPromptsTest {
    private val prompts = PinPrompts()
    private val request = PinRequest(PinPurpose.DECRYPT, lastKnownRetriesLeft = 2)

    private fun pin(digits: String = "123456") = Pin(digits.toCharArray())

    private fun assertWiped(pin: Pin) = assertTrue(pin.chars.all { it == '\u0000' }, "the PIN must be wiped")

    @Test
    fun `a request shows a prompt until it is answered`() = runTest {
        assertNull(prompts.pending.value)
        val answer = async { prompts.requestPin(request) }
        runCurrent()

        val prompt = assertNotNull(prompts.pending.value)
        assertEquals(request, prompt.request)
        val pin = pin()
        prompt.submit(pin)

        // The requester owns the PIN now.
        assertSame(pin.chars, answer.await()?.chars)
        assertContentEquals("123456".toCharArray(), pin.chars)
        assertNull(prompts.pending.value)
    }

    @Test
    fun `cancelling the prompt answers null`() = runTest {
        val answer = async { prompts.requestPin(request) }
        runCurrent()

        assertNotNull(prompts.pending.value).cancel()

        assertNull(answer.await())
        assertNull(prompts.pending.value)
    }

    @Test
    fun `stopping answers null, also for what has begun but not asked yet, and not for what begins later`() = runTest {
        val begun = prompts.begin()
        val asked = async(begun) { prompts.requestPin(request) }
        runCurrent()
        assertNotNull(prompts.pending.value)

        prompts.stop()
        assertNull(asked.await())

        val early = pin()
        val answered = PromptSource { PinPrompt(it).apply { submit(early) } }
        assertNull(withContext(begun + answered) { prompts.requestPin(request) })
        assertWiped(early)
        val late = async(begun) { prompts.requestPin(request) }
        runCurrent()
        assertNull(prompts.pending.value)
        assertNull(late.await())

        val next = async(prompts.begin()) { prompts.requestPin(request) }
        runCurrent()
        assertNotNull(prompts.pending.value).cancel()
        assertNull(next.await())
    }

    @Test
    fun `when the request is cancelled the prompt disappears`() = runTest {
        val job = launch { val _ = prompts.requestPin(request) }
        runCurrent()
        assertNotNull(prompts.pending.value)

        job.cancelAndJoin()

        assertNull(prompts.pending.value)
    }

    @Test
    fun `a second answer is ignored and its PIN wiped`() = runTest {
        val answer = async { prompts.requestPin(request) }
        runCurrent()
        val prompt = assertNotNull(prompts.pending.value)
        val [first, second] = pin() to pin("654321")

        prompt.submit(first)
        prompt.submit(second)
        prompt.cancel()

        assertWiped(second)
        assertContentEquals("123456".toCharArray(), answer.await()?.chars)
    }

    @Test
    fun `a PIN after cancelling the prompt is wiped`() = runTest {
        val answer = async { prompts.requestPin(request) }
        runCurrent()
        val prompt = assertNotNull(prompts.pending.value)
        val pin = pin()

        prompt.cancel()
        prompt.submit(pin)

        assertWiped(pin)
        assertNull(answer.await())
    }

    @Test
    fun `an answer that comes after the request ended is wiped`() = runTest {
        val job = launch { val _ = prompts.requestPin(request) }
        runCurrent()
        val prompt = assertNotNull(prompts.pending.value)
        job.cancelAndJoin()
        val pin = pin()

        prompt.submit(pin)

        assertWiped(pin)
    }

    @Test
    fun `an answer that the cancelled request never got is wiped`() = runTest {
        val job = launch { val _ = prompts.requestPin(request) }
        runCurrent()
        val pin = pin()

        // The request is resumed with the PIN, but is cancelled before it runs.
        assertNotNull(prompts.pending.value).submit(pin)
        job.cancelAndJoin()

        assertWiped(pin)
        assertNull(prompts.pending.value)
    }

    @Test
    fun `of answers from several threads one wins and the others are wiped`() = runBlocking {
        repeat(50) {
            val answer = async(start = CoroutineStart.UNDISPATCHED) { prompts.requestPin(request) }
            val prompt = assertNotNull(prompts.pending.value)
            val pins = List(4) { pin() }

            withContext(Dispatchers.Default) { pins.map { async { prompt.submit(it) } }.awaitAll() }

            val won = assertNotNull(answer.await())
            assertContentEquals("123456".toCharArray(), won.chars)
            pins.filter { it.chars !== won.chars }.also { assertEquals(3, it.size) }.forEach(::assertWiped)
        }
    }

    @Test
    fun `a cachedOnly request is null and shows no prompt`() = runTest {
        val answer = async(start = CoroutineStart.UNDISPATCHED) { prompts.requestPin(request.copy(cachedOnly = true)) }

        assertNull(prompts.pending.value)
        assertNull(answer.await())
    }

    @Test
    fun `a prompt that is discarded wipes its PIN, before and after`() = runTest {
        val prompt = PinPrompt(request)
        val early = pin()
        prompt.submit(early)
        prompt.discard()
        assertWiped(early)

        val late = pin()
        prompt.submit(late)
        assertWiped(late)
        assertNull(prompt.await())
    }

    @Test
    fun `discarding doesn't wipe a PIN that is in use`() = runTest {
        val prompt = PinPrompt(request)
        val pin = pin()
        prompt.submit(pin)
        assertSame(pin.chars, prompt.await()?.chars)
        prompt.discard()
        assertContentEquals("123456".toCharArray(), pin.chars)
    }

    @Test
    fun `an answer that is there before the request is only for its own context`() = runTest {
        val prompt = PinPrompt(request)
        val pin = pin()
        prompt.submit(pin)
        val other = async { prompts.requestPin(request) }
        runCurrent()
        assertNotNull(prompts.pending.value)
        other.cancelAndJoin()

        val own = withContext(PromptSource { prompt }) { prompts.requestPin(request) }

        assertSame(pin.chars, own?.chars)
    }
}
