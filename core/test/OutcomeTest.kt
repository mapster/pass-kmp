package no.rosbach.pass.core

import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.ReadEntryError
import no.rosbach.pass.core.errors.StoreAccessError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

class OutcomeTest {
    @Test
    fun `map transforms an Ok value`() {
        assertEquals(Outcome.Ok(2), 1.ok().map { it + 1 })
    }

    @Test
    fun `Err passes through map unchanged without invoking the transform`() {
        val err: Outcome<Int, MalformedMessage> = MalformedMessage("bad").err()
        val mapped = err.map<Int, Int, MalformedMessage> { fail("transform must not be invoked") }
        assertEquals(Outcome.Err(MalformedMessage("bad")), mapped)
    }

    @Test
    fun `Err passes through andThen unchanged without invoking the transform`() {
        val err: Outcome<Int, MalformedMessage> = MalformedMessage("bad").err()
        val chained = err.andThen<Int, Int, MalformedMessage> { fail("transform must not be invoked") }
        assertEquals(Outcome.Err(MalformedMessage("bad")), chained)
    }

    @Test
    fun `andThen chains an Ok value`() {
        val ok: Outcome<Int, MalformedMessage> = 1.ok()
        assertEquals(Outcome.Ok("2"), ok.andThen { (it + 1).toString().ok() })
        assertEquals(Outcome.Err(MalformedMessage("x")), ok.andThen { MalformedMessage("x").err() })
    }

    @Test
    fun `ifError returns the value for Ok`() {
        val ok: Outcome<Int, MalformedMessage> = 7.ok()
        assertEquals(7, ok.ifError { -1 })
    }

    @Test
    fun `ifError returns the lambda result for Err`() {
        val err: Outcome<Int, MalformedMessage> = MalformedMessage("bad").err()
        assertEquals(-1, err.ifError { -1 })
    }

    @Test
    fun `onError runs the action only for Err and returns the receiver`() {
        val seen = mutableListOf<MalformedMessage>()
        val err: Outcome<Int, MalformedMessage> = MalformedMessage("bad").err()
        val ok: Outcome<Int, MalformedMessage> = 1.ok()
        assertEquals(err, err.onError { seen += it })
        assertEquals(ok, ok.onError { seen += it })
        assertEquals(listOf(MalformedMessage("bad")), seen)
    }

    private fun failing(): Outcome<Int, MalformedMessage> = MalformedMessage("early").err()

    private fun propagates(): Outcome<String, MalformedMessage> {
        val x = failing().ifError { return it.err() }
        fail("must have returned early, got $x")
    }

    @Test
    fun `ifError with return propagates the same error early`() {
        assertEquals(Outcome.Err(MalformedMessage("early")), propagates())
    }

    @Test
    fun `throwIfError returns the value for Ok`() {
        assertEquals(3, 3.ok().throwIfError())
    }

    @Test
    fun `throwIfError on Err throws UnhandledErrorException naming only the error class`() {
        val err: Outcome<Int, PinBlocked> = PinBlocked.err()
        val e = assertFailsWith<UnhandledErrorException> { err.throwIfError() }
        assertEquals("PinBlocked", e.message)
        assertEquals(PinBlocked, e.error)
    }

    @Test
    fun `throwIfError message omits error properties`() {
        val err: Outcome<Int, EntryNotFound> = EntryNotFound("personal/example.com").err()
        val e = assertFailsWith<UnhandledErrorException> { err.throwIfError() }
        assertEquals("EntryNotFound", e.message)
    }

    private fun decryptOutcome(): Outcome<Int, DecryptError> = MalformedMessage("x").err()
    private fun accessOutcome(): Outcome<Int, StoreAccessError> = EntryNotFound("personal/example.com").err()

    private fun readEntry(decrypt: Boolean): Outcome<Int, ReadEntryError> =
        if (decrypt) decryptOutcome() else accessOutcome()

    @Test
    fun `narrower error sets widen to ReadEntryError`() {
        assertEquals(Outcome.Err(MalformedMessage("x")), readEntry(decrypt = true))
        assertEquals(Outcome.Err(EntryNotFound("personal/example.com")), readEntry(decrypt = false))
    }
}
