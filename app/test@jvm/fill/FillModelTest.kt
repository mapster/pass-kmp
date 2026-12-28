package no.rosbach.pass.app.fill

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.AuthenticationRejected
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
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** On a phone: the user brings the card when it is asked for. */
@Timeout(60)
class FillModelTest {
    @TempDir
    lateinit var directory: Path

    private val phone = ManualTap()
    private val clone by lazy { ClonedStore(directory, phone) }
    private lateinit var usage: UsageFile
    private lateinit var justFilled: JustFilled
    private lateinit var copier: EntryCopier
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
        copier = EntryCopier(clone.store, clone.card, clipboard, usage, clone.scope)
        filling = filling(suffixes)
    }

    private fun filling(suffixes: CompletableDeferred<PublicSuffixes>) = Filling(
        clone.store, clone.sync, copier, clone.card, usage, clone.settings, clone.associations, justFilled, suffixes,
        clone.scope,
    )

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
        assertEquals(listOf(SHOP, BANK), assertIs<FillState.Choosing>(state).hits?.map { it.name.path })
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

    /** Another one, as for a form in a second app. */
    private suspend fun withOther(block: suspend (FillModel) -> Unit) {
        val other = FillModel(filling, APP, FormKind.LOGIN, start = null)
        other.use { block(it) }
    }

    @Test
    fun `one that is left asks for nothing any more, and nobody else is asked for it`() = runBlocking {
        start()
        fill()
        untilTap()
        withOther { other ->
            clone.until { other.phase.value is QuickPhase.Tap }
            model.leave()
            clone.until { state == FillState.Cancelled && other.phase.value == QuickPhase.Searching }
            clone.until { clone.card.wanted.value == null }
        }

        // One from the search is there again as it was.
        fill(start = null)
        untilChoosing()
        model.choose(clone.name(SHOP))
        untilTap()
        model.leave()
        untilChoosing()
        clone.until { clone.card.wanted.value == null }

        clone.forgetPin()
        fill()
        clone.until { model.phase.value is QuickPhase.Pin }
        model.leave()
        clone.until { state == FillState.Cancelled && model.phase.value == QuickPhase.Searching }
    }

    @Test
    fun `one that is left before it asks never does`() = runBlocking {
        start()
        // Behind another.
        fill()
        untilTap()
        FillModel(filling, SITE, FormKind.LOGIN, clone.name(SHOP)).use { second ->
            clone.until { (second.phase.value as? QuickPhase.Tap)?.isElsewhere == true }
            second.leave()
            clone.until { second.state.value == FillState.Cancelled }
            model.leave()
            clone.until { clone.card.wanted.value == null }
            assertEquals(QuickPhase.Searching, second.phase.value)
        }

        // While the site list is on its way.
        val suffixes = CompletableDeferred<PublicSuffixes>()
        filling = filling(suffixes)
        fill()
        model.leave()
        assertEquals(FillState.Cancelled, state)
        assertTrue(suffixes.complete(PublicSuffixes.parse(sequenceOf("com", "example"))))
        delay(200)
        assertEquals(FillState.Cancelled, state)
        assertNull(clone.card.wanted.value)
    }

    @Test
    fun `leaving a wrong PIN ends it, but a question, the search and an error stay`() = runBlocking {
        start()
        fill(INSECURE)
        val _ = question()
        model.leave()
        assertIs<FillState.Confirming>(state)

        fill(start = null)
        untilChoosing()
        model.leave()
        untilChoosing()

        val file = clone.paths.store.resolve("$SHOP.gpg").toFile()
        val content = file.readBytes()
        file.writeBytes(byteArrayOf(1, 2, 3))
        fill()
        clone.until { state is FillState.Failed }
        model.leave()
        assertIs<FillState.Failed>(state)
        file.writeBytes(content)

        clone.forgetPin()
        fill()
        clone.until { model.phase.value is QuickPhase.Pin }
        assertIs<QuickPhase.Pin>(model.phase.value).prompt.submit(Pin("999999".toCharArray()))
        untilTap()
        phone.hold(checkNotNull(clone.reader.card))
        clone.until { (model.phase.value as? QuickPhase.Pin)?.error != null }
        model.leave()
        clone.until { state == FillState.Cancelled && model.phase.value == QuickPhase.Searching }
    }

    @Test
    fun `what is asked for elsewhere is told apart, also when both are fills`() = runBlocking {
        start()
        fill()
        untilTap()
        withOther { other ->
            clone.until { other.phase.value is QuickPhase.Tap }
            assertEquals(QuickPhase.Tap(clone.name(SHOP), null, isElsewhere = true), other.phase.value)
            assertEquals(QuickPhase.Tap(clone.name(SHOP), null), model.phase.value)
        }
        clone.forgetPin()
        clone.until { clone.card.wanted.value == null }
        val sync = clone.scope.launch { val _ = clone.sync.now() }
        clone.until { clone.card.prompt.value != null }
        fill()
        clone.until { (model.phase.value as? QuickPhase.Pin)?.isElsewhere == true }
        model.stopAsked()
        clone.until { (model.phase.value as? QuickPhase.Pin)?.isElsewhere == false }
        sync.join()
    }

    @Test
    fun `the order doesn't change once the entries show`() = runBlocking {
        val suffixes = CompletableDeferred<PublicSuffixes>()
        start(suffixes)
        fill(start = null)
        // It isn't known yet, so neither is it said that there is nothing.
        assertEquals(FillState.Choosing(null, ""), state)
        untilChoosing()
        val shown = assertIs<FillState.Choosing>(state).hits
        assertTrue(suffixes.complete(PublicSuffixes.parse(sequenceOf("com", "example"))))
        delay(300)
        assertEquals(shown, assertIs<FillState.Choosing>(state).hits)

        // What is typed has no order to wait for.
        filling = filling(CompletableDeferred())
        fill(start = null)
        model.search("bank")
        withTimeout(900.milliseconds) { untilChoosing(hits = 1) }
    }

    @Test
    fun `closing it while the entries are looked for leaves alone what was kept`() = runBlocking {
        start()
        fill(form = FormKind.USERNAME_ONLY)
        tap()
        val _ = done()
        val suffixes = CompletableDeferred<PublicSuffixes>()
        filling = filling(suffixes)
        repeat(20) {
            // They race: whoever comes second must not take it.
            fill()
            val _ = suffixes.complete(PublicSuffixes.parse(sequenceOf("com", "example")))
            model.close()
            model.confirm()
            model.choose(clone.name(SHOP))
            val filled = (state as? FillState.Done)?.filled
            if (filled != null) {
                assertTrue(checkNotNull(filled.password).all { it == '\u0000' })
                return@runBlocking
            }
        }
        val kept = assertNotNull(justFilled.take(SITE, clone.name(SHOP)))
        kept.clear()
    }

    @Test
    fun `nothing can be done with one that is closed`() = runBlocking {
        start()
        fill(start = null)
        untilChoosing()
        model.close()
        model.choose(clone.name(SHOP))
        fill(INSECURE)
        val _ = question()
        model.close()
        model.confirm()
        assertIs<FillState.Confirming>(state)
        assertNull(clone.card.wanted.value)
        assertEquals(0, clone.card.uses.value)
    }

    /** Makes an entry here that the server doesn't have. */
    private suspend fun make(name: String) {
        val entry = Entry.parse(Plaintext("new".encodeToByteArray()))
        clone.sync.change { it.create(clone.name(name), entry) }.throwIfError()
        assertTrue(checkNotNull(clone.unpushed) > 0)
    }

    private fun isPushed(name: String) = name in clone.pushed()

    /** Brings the card, and leaves it there. */
    private suspend fun bring() {
        untilTap()
        phone.hold(checkNotNull(clone.reader.card))
    }

    private suspend fun untilSending() {
        clone.until { state is FillState.Sending }
        assertEquals(clone.name(SHOP), assertIs<FillState.Sending>(state).entry)
    }

    /** Has the server not answer until what this returns is counted down. */
    private fun hang(): CountDownLatch {
        val latch = CountDownLatch(1)
        clone.server.beforeCommand = { latch.await() }
        return latch
    }

    private suspend fun untilSyncEnds() =
        clone.until { clone.store.sync?.state?.value?.running == false }

    @Test
    fun `what the server doesn't have goes out before the fill, while the card is there`() = runBlocking {
        start()
        make("new/one")
        val server = hang()
        fill()
        bring()
        untilSending()
        assertEquals(QuickPhase.Searching, model.phase.value)
        delay(1.seconds)
        assertIs<FillState.Sending>(state)
        server.countDown()
        assertFilled("alice", "pw", done())
        assertTrue(isPushed("new/one"))
        assertEquals(0, clone.unpushed)
        assertNull(clone.card.prompt.value)
    }

    @Test
    fun `the fill goes out at once when the user wants it to, and the sync goes on`() = runBlocking {
        start()
        val ways = listOf<() -> Unit>(
            { model.fillNow() }, { assertTrue(model.back()) }, { model.stopAsked() }, { model.leave() },
        )
        for ([i, way] in ways.withIndex()) {
            make("new/$i")
            val server = hang()
            fill()
            bring()
            untilSending()
            way()
            assertFilled("alice", "pw", assertIs<FillState.Done>(state).filled)
            assertFalse(isPushed("new/$i"))
            server.countDown()
            clone.until { isPushed("new/$i") && clone.unpushed == 0 }
            untilSyncEnds()
            phone.remove()
        }
    }

    @Test
    fun `the fill goes out when the card is taken away, and the store is as after a failed sync`() = runBlocking {
        start()
        make("new/one")
        val server = hang()
        fill()
        bring()
        untilSending()
        phone.remove()
        withTimeout(2.seconds) { assertFilled("alice", "pw", done()) }
        server.countDown()
        untilSyncEnds()
        // What had begun with the card may have worked without it. Otherwise it is as it was.
        assertEquals(if (isPushed("new/one")) 0 else 1, clone.unpushed)
        assertEquals("new/one" in clone.listed, true)

        phone.hold(checkNotNull(clone.reader.card))
        clone.syncNow()
        assertTrue(isPushed("new/one"))
    }

    @Test
    fun `the fill goes out after an error, and the next doesn't wait for the same again`() = runBlocking {
        start()
        make("new/one")
        val key = clone.server.acceptedKey
        clone.server.acceptedKey = null
        fill()
        bring()
        assertFilled("alice", "pw", done())
        untilSyncEnds()
        assertIs<AuthenticationRejected>(clone.store.sync?.state?.value?.lastError)
        assertEquals(1, clone.unpushed)
        clone.server.acceptedKey = key
        phone.remove()

        val connections = clone.server.connections
        fill()
        tap()
        assertEquals(connections, clone.server.connections)
        // It is tried again when a sync is due.
        clone.clock.time += 11.minutes
        phone.hold(checkNotNull(clone.reader.card))
        clone.answersPrompts = true
        clone.rememberPin()
        clone.answersPrompts = false
        phone.remove()
        fill()
        bring()
        val _ = done()
        assertTrue(isPushed("new/one"))
    }

    @Test
    fun `the fill goes out after 10 seconds, whatever the server does`() = runBlocking {
        start()
        make("new/one")
        val server = hang()
        fill()
        bring()
        untilSending()
        val shown = TimeSource.Monotonic.markNow()
        withTimeout(15.seconds) { while (state !is FillState.Done) delay(10) }
        assertTrue(shown.elapsedNow() in 8.seconds..11.seconds, "${shown.elapsedNow()}")
        assertFilled("alice", "pw", done())
        server.countDown()
        clone.until { isPushed("new/one") }
    }

    @Test
    fun `nothing waits when the card is gone, or when there is nothing to send`() = runBlocking {
        start()
        val seen = mutableListOf<FillState>()
        suspend fun watched(block: suspend () -> Unit) {
            fill()
            val watching = clone.scope.launch { model.state.collect { synchronized(seen) { seen += it } } }
            block()
            watching.cancelAndJoin()
        }
        val server = hang()
        // To get changes is no reason to wait.
        watched { tap() }
        assertNull(clone.store.sync?.state?.value?.lastSynced)
        untilSyncEnds()

        make("new/one")
        phone.afterCommand = { if (it[1] == DECIPHER) removeSoon() }
        watched {
            bring()
            val _ = done()
        }
        phone.afterCommand = {}
        assertEquals(emptyList(), seen.filterIsInstance<FillState.Sending>())
        server.countDown()
        untilSyncEnds()
        assertFalse(isPushed("new/one"))
    }

    /** Once the entry is decrypted, but before anything else can have the card. */
    private fun removeSoon() {
        val _ = clone.scope.launch {
            while (clone.card.busySince.value != null) delay(1)
            phone.remove()
        }
    }

    private suspend fun FillModel.confirmWhenAsked() {
        clone.until { state.value is FillState.Confirming }
        confirm()
    }

    private companion object {
        const val SHOP = "personal/example.com"
        const val BANK = "work/bank"

        /** The instruction that decrypts. The one for the server is another. */
        const val DECIPHER: Byte = 0x2A
        val SITE = FillTarget.Website("example.com", isSecure = true, AppId("com.android.chrome", "a".repeat(64)))
        val INSECURE = SITE.copy(isSecure = false)
        val APP_ID = AppId("com.example.android", "b".repeat(64))
        val APP = FillTarget.App(APP_ID)
    }
}
