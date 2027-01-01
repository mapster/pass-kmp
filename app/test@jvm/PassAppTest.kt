package no.rosbach.pass.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.card.PinPrompts
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.git.ssh.CardSshIdentity
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Repository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.measureTime

@Timeout(30)
class PassAppTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(Dispatchers.Default)
    private val clock = object : Clock {
        @Volatile
        var time = Clock.System.now()

        override fun now(): Instant = time
    }
    private val paths by lazy { AppPaths(directory) }
    private val yubiKey = SoftwareOpenPgpCard(testKey)
    private lateinit var app: PassApp

    @AfterEach
    fun close() {
        if (::app.isInitialized) app.close()
        scope.cancel()
    }

    @IgnorableReturnValue
    private suspend fun start(connector: CardConnector = SimCardConnector(yubiKey)): AppState {
        app = PassApp(paths, connector, scope, clock)
        return app.state.first { it != AppState.Starting }
    }

    /** What setup leaves, but without a server to have cloned from. */
    private fun setUp(change: (Settings) -> Settings = { it }) {
        paths.store.createDirectories().resolve("example.gpg").writeText("not encrypted")
        Git.init().setInitialBranch("main").setDirectory(paths.store.toFile()).call().use { git ->
            git.repository.config.setString("remote", "origin", "url", "ssh://git@example.invalid/store.git")
            git.repository.config.save()
            val _ = git.add().addFilepattern(".").call()
            val _ = git.commit().setMessage("Add").setAuthor("test", "test@example.invalid")
                .setCommitter("test", "test@example.invalid").setSign(false).call()
        }
        SettingsFile.open(paths).throwIfError()
            .update { change(it.copy(cardIdentity = "not a key", trustedKeys = setOf(testKey.recipient))) }
            .throwIfError()
    }

    /** Uses the card with the PIN, which is cached then. */
    private suspend fun unlock() {
        val answering = scope.launch { app.card.prompt.first { it != null }?.submit(Pin("123456".toCharArray())) }
        app.card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }.throwIfError()
        answering.join()
        assertTrue(app.card.pinCached.value)
    }

    @Test
    fun `damaged settings make it Broken and are left alone`() = runBlocking {
        paths.settings.writeText("{ damaged")

        val error = assertIs<AppFileUnusable>(assertIs<AppState.Broken>(start()).error)

        assertEquals("${paths.settings}", error.file)
        assertEquals("{ damaged", paths.settings.readText())
        assertEquals(listOf(paths.settings), directory.listDirectoryEntries())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows has other permissions")
    fun `a store that can't be read makes it Broken`() = runBlocking<Unit> {
        assumeFalse(System.getProperty("user.name") == "root")
        setUp()
        paths.store.setPosixFilePermissions(emptySet())
        try {
            assertIs<StoreIoFailure>(assertIs<AppState.Broken>(start()).error)
        } finally {
            paths.store.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `a saved card that can't be parsed doesn't send a finished setup back`() = runBlocking {
        setUp()

        val ready = assertIs<AppState.Ready>(start())

        assertEquals(listOf("example"), ready.store.listing.value.names.map { it.path })
        assertNotNull(ready.store.sync)
        assertEquals("not a key", app.settings.current.value.cardIdentity)
    }

    @Test
    fun `what was chosen for a site is forgotten with its entry`() = runBlocking {
        setUp()
        val ready = assertIs<AppState.Ready>(start())
        val site = FillTarget.Website("example.com", isSecure = true, AppId("com.example.browser", AppId.UNKNOWN))
        val name = ready.store.listing.value.names.single()
        app.associations.remember(site, name).throwIfError()

        ready.sync.delete(name, ready.store.passwords.versionOf(name).throwIfError()).throwIfError()

        assertEquals(emptyList(), app.associations.of(site))
    }

    @Test
    fun `the PIN is kept for as long as the settings say, also when they change`() = runBlocking {
        setUp { it.copy(pinIdleMinutes = 30) }
        start()
        unlock()

        clock.time += 20.minutes
        app.card.isPresent().throwIfError()
        assertTrue(app.card.pinCached.value)

        app.settings.update { it.copy(pinIdleMinutes = 5) }.throwIfError()
        assertFalse(app.card.pinCached.first { !it })
    }

    @Test
    fun `closing wipes the cached PIN and closes the repository`() = runBlocking {
        setUp()
        val store = assertIs<AppState.Ready>(start()).store
        unlock()
        val repository = jgitRepository(checkNotNull(store.repository))
        assertEquals(1, useCount(repository))

        app.close()

        assertFalse(app.card.pinCached.value)
        // Told to forget the PIN, and then asked whether it did.
        assertEquals(listOf("0020ff82", "00200082"), yubiKey.transmitted.takeLast(2).map { it.toHexString() })
        assertEquals(0, useCount(repository))
        assertTrue(scope.isActive)

        val sent = yubiKey.transmitted.size
        app.close()
        assertEquals(sent, yubiKey.transmitted.size)
        assertEquals(0, useCount(repository))
    }

    @Test
    fun `closing leaves a card alone that got no PIN`() = runBlocking {
        setUp()
        start()
        app.card.isPresent().throwIfError()
        val sent = yubiKey.transmitted.size

        app.close()

        assertEquals(sent, yubiKey.transmitted.size)
    }

    @Test
    fun `closing doesn't wait for the user`() = runBlocking {
        setUp()
        start()
        val waiting = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            app.card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }
        }
        app.card.prompt.first { it != null }

        assertTrue(measureTime { app.close() } < 1.5.seconds)

        assertEquals(PinEntryCancelled.err(), waiting.await())
    }

    @Test
    fun `closing waits two seconds for a card that hangs, and closes the repository`() = runBlocking {
        setUp()
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connector = CardConnector {
            reached.countDown()
            release.await()
            SimCardConnector(yubiKey).open()
        }
        val store = assertIs<AppState.Ready>(start(connector)).store
        val hanging = async(Dispatchers.Default) { app.card.isPresent() }
        reached.await()
        try {
            val repository = jgitRepository(checkNotNull(store.repository))

            assertTrue(measureTime { app.close() } in 1.9.seconds..5.seconds)

            assertEquals(0, useCount(repository))
        } finally {
            release.countDown()
        }
        hanging.await().throwIfError()
    }

    @Test
    fun `closing waits no longer for a card that never answers while the app starts`() = runBlocking {
        val session = CardSession(SimCardConnector(SoftwareOpenPgpCard(testKey)), PinPrompts())
        val identity = CardSshIdentity.read(session).throwIfError()
        setUp { it.copy(cardIdentity = identity.toLine(), trustedKeys = emptySet()) }
        paths.store.resolve(".gpg-id").writeText(testKey.recipient + "\n")
        val reached = CountDownLatch(1)
        val never = CountDownLatch(1)
        app = PassApp(paths, { reached.countDown(); never.await(); SimCardConnector(yubiKey).open() }, scope, clock)
        reached.await()
        try {
            assertTrue(measureTime { app.close() } in 1.9.seconds..5.seconds)
            assertEquals(AppState.Starting, app.state.value)
        } finally {
            // Only so that the thread doesn't outlive the test.
            never.countDown()
        }
    }

    @Test
    fun `closing while it starts leaves no store behind`() = runBlocking {
        setUp()
        app = PassApp(paths, SimCardConnector(yubiKey), scope, clock)

        app.close()

        val state = app.state.value
        if (state is AppState.Ready) assertEquals(0, useCount(jgitRepository(checkNotNull(state.store.repository))))
        else assertEquals(AppState.Starting, state)
    }

    private companion object {
        val testKey = TestKeys.rsa(bits = 1024)

        /** The repository inside, to see whether it is closed. JGit shows it nowhere. */
        fun jgitRepository(clone: Any): Repository =
            clone.javaClass.getDeclaredField("repository").apply { isAccessible = true }.get(clone) as Repository

        fun useCount(repository: Repository): Int = Repository::class.java.getDeclaredField("useCnt")
            .apply { isAccessible = true }.get(repository).let { (it as AtomicInteger).get() }
    }
}
