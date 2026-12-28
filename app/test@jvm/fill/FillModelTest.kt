package no.rosbach.pass.app.fill

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.ClonedStore
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.text
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.site.PublicSuffixes
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.pin.Pin
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** On a phone: the user brings the card when it is asked for. */
@Timeout(60)
class FillModelTest {
    @TempDir
    lateinit var directory: Path

    private val phone = ManualTap()
    private val clone by lazy { ClonedStore(directory, phone) }
    private lateinit var usage: UsageFile
    private lateinit var justFilled: JustFilled
    private lateinit var filling: Filling
    private lateinit var model: FillModel

    /** With the PIN remembered, and the card taken away again. */
    private suspend fun start(
        suffixes: CompletableDeferred<PublicSuffixes> =
            CompletableDeferred(PublicSuffixes.parse(sequenceOf("com", "example"))),
    ) {
        clone.start(SHOP to "pw\nlogin: alice\n", BANK to "b")
        clone.answersPrompts = false
        phone.remove()
        usage = UsageFile(clone.paths, clone.clock)
        justFilled = JustFilled(clone.clock, clone.scope)
        clone.card.onForgotten(justFilled::clear)
        val clipboard = SecretClipboard(FakeClipboard(), clone.settings.current, clone.scope, clone.clock)
        val copier = EntryCopier(clone.store, clone.card, clipboard, usage, clone.scope)
        filling = Filling(
            clone.store, copier, clone.card, usage, clone.settings, clone.associations, justFilled,
            suffixes, clone.scope,
        )
    }

    @AfterTest
    fun stop() {
        if (::model.isInitialized) model.close()
        clone.close()
    }

    @IgnorableReturnValue
    private fun fill(
        target: FillTarget = SITE,
        form: FormKind = FormKind.LOGIN,
        start: String? = SHOP,
    ): FillModel {
        if (::model.isInitialized) model.close()
        return FillModel(filling, target, form, start?.let(clone::name)).also { model = it }
    }

    private val state get() = model.state.value
    private val opens get() = phone.opens

    private suspend fun untilTap() = clone.until { model.phase.value is QuickPhase.Tap }

    private suspend fun untilChoosing(hits: Int = 2) =
        clone.until { (state as? FillState.Choosing)?.hits?.size == hits }

    private suspend fun question(): FillQuestion {
        clone.until { state is FillState.Confirming }
        return assertIs<FillState.Confirming>(state).question
    }

    /** Brings the card, and takes it away once there is a result. */
    private suspend fun tap() {
        untilTap()
        phone.hold(checkNotNull(clone.reader.card))
        clone.until { state is FillState.Done || state is FillState.Failed }
        phone.remove()
    }

    private suspend fun done(): Filled {
        clone.until { state is FillState.Done }
        return assertIs<FillState.Done>(state).filled
    }

    private fun assertFilled(username: String?, password: String?, filled: Filled) =
        assertEquals(username to password, filled.username to filled.password?.concatToString())

    @Test
    fun `an entry for the site is filled with one tap, and counts as a use`() = runBlocking {
        start()
        fill()
        tap()
        val filled = done()
        assertFilled("alice", "pw", filled)
        assertFalse(filled.isRemembered)
        assertNull(filled.message(SITE, "Chrome", hasUsernameField = true))
        clone.until { usage.score(clone.name(SHOP)) > 0 }
        assertEquals(emptyList(), clone.associations.of(SITE))
        // For the sync while the card is there.
        clone.until { clone.card.uses.value == 1 }

        val password = assertNotNull(filled.password)
        model.close()
        assertTrue(password.all { it == '\u0000' })
        assertFalse("alice" in "$filled")
    }

    @Test
    fun `what is suggested doesn't wait for a list that takes too long`() = runBlocking {
        val suffixes = CompletableDeferred<PublicSuffixes>()
        start(suffixes)
        val none = withTimeout(10.seconds) { filling.suggestions(SITE, within = 100.milliseconds) }
        assertEquals(emptyList(), none)
        // It wasn't cancelled, and is there for the next one.
        assertTrue(suffixes.complete(PublicSuffixes.parse(sequenceOf("com", "example"))))
        assertEquals(listOf(clone.name(SHOP)), filling.suggestions(SITE, within = 10.seconds))
    }

    @Test
    fun `the PIN is asked for first, and again after a wrong one`() = runBlocking {
        start()
        clone.forgetPin()
        fill()
        clone.until { model.phase.value is QuickPhase.Pin }
        assertIs<QuickPhase.Pin>(model.phase.value).prompt.submit(Pin("999999".toCharArray()))
        untilTap()
        phone.hold(checkNotNull(clone.reader.card))
        clone.until { (model.phase.value as? QuickPhase.Pin)?.error != null }
        val second = assertIs<QuickPhase.Pin>(model.phase.value)
        assertEquals(WrongPin(2), second.error)
        assertIs<FillState.Opening>(state)
        second.prompt.submit(Pin("123456".toCharArray()))
        assertFilled("alice", "pw", done())
    }

    @Test
    fun `nothing is decrypted before the user has chosen`() = runBlocking {
        start()
        val before = opens
        fill(start = null)
        // The one for the site comes first, although nothing was used yet.
        untilChoosing()
        assertEquals(listOf(SHOP, BANK), assertIs<FillState.Choosing>(state).hits.map { it.name.path })
        fill(target = APP)
        val _ = question()
        fill(target = INSECURE)
        val _ = question()
        assertEquals(before, opens)
        assertEquals(QuickPhase.Searching, model.phase.value)
        assertNull(clone.card.wanted.value)
        assertNull(clone.card.prompt.value)
    }

    @Test
    fun `a guess is asked about once, and remembered with the certificate`() = runBlocking {
        start()
        val claimed = FillTarget.Claimed(APP_ID, "example.com", isSecure = true)
        fill(claimed)
        assertEquals(
            "Fill the password for example.com in \"Shop\" (com.example.android)?", question().text("Shop"),
        )
        model.confirm()
        tap()
        val filled = done()
        assertTrue(filled.isRemembered)
        assertEquals(
            "Remembered for example.com in \"Shop\" (com.example.android).",
            filled.message(claimed, "Shop", hasUsernameField = true),
        )
        clone.until { clone.associations.of(claimed).isNotEmpty() }

        fill(claimed)
        untilTap()
        // Another app with the same name is another one.
        fill(claimed.copy(id = APP_ID.copy(certificate = "c".repeat(64))))
        val _ = question()
    }

    @Test
    fun `an app whose certificate isn't known is asked about each time`() = runBlocking {
        start()
        val unknown = FillTarget.App(AppId("com.example.android", AppId.UNKNOWN))
        repeat(2) {
            fill(unknown)
            assertEquals(
                "Fill the password for personal/example.com in \"Shop\" (com.example.android)?",
                question().text("Shop"),
            )
            assertFalse(model.remembersChoice)
            model.confirm()
            tap()
            assertFalse(done().isRemembered)
        }
    }

    @Test
    fun `a page that isn't encrypted is asked about each time`() = runBlocking {
        start()
        repeat(2) {
            fill(INSECURE)
            assertEquals(
                "This page isn't encrypted. Others on the network can read what you fill in.",
                question().text("Chrome"),
            )
            model.confirm()
            tap()
            // Also when it was chosen for this site before.
            val _ = clone.associations.remember(INSECURE, clone.name(SHOP)).throwIfError()
        }
        // And when it is chosen now.
        fill(INSECURE, start = null)
        untilChoosing()
        model.choose(clone.name(SHOP))
        assertFalse(question().isGuess)
        assertTrue(model.back())
        assertIs<FillState.Choosing>(state)
        assertFalse(model.back())
    }

    @Test
    fun `what is chosen in the search is remembered without a question`() = runBlocking {
        start()
        fill(APP, start = null)
        assertTrue(model.remembersChoice)
        untilChoosing()
        model.search("bank")
        untilChoosing(hits = 1)
        model.choose(clone.name(BANK))
        tap()
        val filled = done()
        assertEquals(
            "The entry has no login, so only the password was filled in. " +
                "Remembered for \"Shop\" (com.example.android).",
            filled.message(APP, "Shop", hasUsernameField = true),
        )
        clone.until { clone.associations.of(APP) == listOf(clone.name(BANK)) }
        assertEquals(clone.name(BANK), filling.matches(APP).first().entry)
    }

    @Test
    fun `an entry without a login fills only the password, and says so`() = runBlocking {
        start()
        fill(start = BANK)
        assertTrue(question().isGuess)
        model.confirm()
        tap()
        val filled = done()
        assertFilled(null, "b", filled)
        assertEquals(
            "The entry has no login, so only the password was filled in. Remembered for example.com.",
            filled.message(SITE, "Chrome", hasUsernameField = true),
        )
        assertEquals("Remembered for example.com.", filled.message(SITE, "Chrome", hasUsernameField = false))
        clone.until { clone.associations.of(SITE).isNotEmpty() }

        // There is nothing else to fill in here.
        fill(form = FormKind.USERNAME_ONLY, start = BANK)
        tap()
        assertEquals(FieldMissing("login"), assertIs<FillState.Failed>(state).error)
        model.chooseAnother()
        untilChoosing()
    }

    @Test
    fun `the password after the user name needs no tap`() = runBlocking {
        start()
        fill(form = FormKind.USERNAME_ONLY)
        tap()
        assertFilled("alice", null, done())
        val before = opens

        // Another site, and another entry, get nothing from it.
        fill(SITE.copy(host = "login.example.com"))
        untilTap()
        fill(start = BANK)
        model.confirmWhenAsked()
        untilTap()

        fill()
        assertFilled("alice", "pw", done())
        assertEquals(before, opens)
        // A second one does.
        fill()
        untilTap()
    }

    @Test
    fun `the page after the user name is asked about too when it isn't encrypted`() = runBlocking {
        start()
        fill(INSECURE, FormKind.USERNAME_ONLY)
        model.confirmWhenAsked()
        tap()
        fill(INSECURE)
        model.confirmWhenAsked()
        assertFilled("alice", "pw", done())
    }

    @Test
    fun `any other fill ends what was kept, and so does forgetting the PIN`() = runBlocking {
        start()
        val keep = suspend {
            fill(form = FormKind.USERNAME_ONLY)
            tap()
            val _ = done()
        }
        keep()
        fill(SITE.copy(host = "www.example.com"))
        tap()
        val _ = done()
        assertNull(justFilled.take(SITE, clone.name(SHOP)))

        keep()
        clone.forgetPin()
        assertNull(justFilled.take(SITE, clone.name(SHOP)))
        fill()
        clone.until { model.phase.value is QuickPhase.Pin }
    }

    @Test
    fun `closing the screen doesn't end what was kept`() = runBlocking {
        start()
        fill(form = FormKind.USERNAME_ONLY)
        tap()
        model.close()
        val kept = assertNotNull(justFilled.take(SITE, clone.name(SHOP)))
        assertEquals("pw", kept.password.concatToString())
        kept.clear()
    }

    @Test
    fun `cancelling the PIN or the tap ends a suggested one, and goes back to the search for another`() = runBlocking {
        start()
        fill()
        untilTap()
        model.stopAsked()
        clone.until { state == FillState.Cancelled }

        clone.forgetPin()
        fill(start = null)
        untilChoosing()
        model.choose(clone.name(SHOP))
        clone.until { model.phase.value is QuickPhase.Pin }
        model.stopAsked()
        untilChoosing()
        assertEquals(QuickPhase.Searching, model.phase.value)
    }

    @Test
    fun `closing it while the card is waited for ends that`() = runBlocking {
        start()
        fill()
        untilTap()
        model.close()
        clone.until { clone.card.wanted.value == null }
    }

    @Test
    fun `what else in the app waits for the user comes first`() = runBlocking {
        start()
        clone.forgetPin()
        val sync = clone.scope.launch { val _ = clone.sync.now() }
        clone.until { clone.card.prompt.value != null }
        fill()
        clone.until { (model.phase.value as? QuickPhase.Pin)?.entry == null && state is FillState.Opening }
        // Cancelling that isn't about the fill, which then asks for itself.
        model.stopAsked()
        clone.until { (model.phase.value as? QuickPhase.Pin)?.entry == clone.name(SHOP) }
        sync.join()
    }

    @Test
    fun `a suggestion whose entry is gone opens the search`() = runBlocking {
        start()
        fill(start = "personal/gone.example")
        untilChoosing()
    }

    @Test
    fun `after an error it can be tried again`() = runBlocking {
        start()
        val file = clone.paths.store.resolve("$SHOP.gpg").toFile()
        val content = file.readBytes()
        file.writeBytes(byteArrayOf(1, 2, 3))
        fill()
        clone.until { state is FillState.Failed }
        file.writeBytes(content)
        model.confirm()
        tap()
        assertFilled("alice", "pw", done())
    }

    private suspend fun FillModel.confirmWhenAsked() {
        clone.until { state.value is FillState.Confirming }
        confirm()
    }

    private companion object {
        const val SHOP = "personal/example.com"
        const val BANK = "work/bank"
        val SITE = FillTarget.Website("example.com", isSecure = true, AppId("com.android.chrome", "a".repeat(64)))
        val INSECURE = SITE.copy(isSecure = false)
        val APP_ID = AppId("com.example.android", "b".repeat(64))
        val APP = FillTarget.App(APP_ID)
    }
}
