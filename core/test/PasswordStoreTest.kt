package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.StoreIoFailure
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.io.path.ExperimentalPathApi
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class PasswordStoreTest {
    private val root: Path = createTempDirectory("passkmp-store")
    private val outside: Path = createTempDirectory("passkmp-outside")
    private val store = PasswordStore(root)

    @AfterTest
    fun cleanup() {
        root.toFile().setReadableRecursively()
        root.deleteRecursively()
        outside.deleteRecursively()
    }

    private fun java.io.File.setReadableRecursively() {
        walkTopDown().forEach { it.setReadable(true) }
    }

    private fun isWindows() = System.getProperty("os.name").lowercase().startsWith("windows")

    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun file(relative: String, content: String = "x") {
        val path = root.resolve(relative)
        path.parent.createDirectories()
        path.writeText(content)
    }

    @Test
    fun `list returns entries and ignores hidden paths, non-gpg files and outside symlinks`() {
        file("personal/example.com.gpg")
        file("work/mail.example/alice.gpg")
        file("root-entry.gpg")
        if (!isWindows()) file("personal/example.com:8080.gpg")
        file(".git/x.gpg")
        file(".passkmp/tags.json")
        file(".gpg-identities/k.asc")
        file("notes.txt")
        val target = outside.resolve("evil.gpg")
        target.writeText("x")
        Files.createSymbolicLink(root.resolve("evil.gpg"), target)
        Files.createSymbolicLink(root.resolve("linkdir"), outside)

        val names = store.list().throwIfError().names.map { it.path }

        val withPort = "personal/example.com:8080".takeUnless { isWindows() }
        assertEquals(listOfNotNull("personal/example.com", withPort, "root-entry", "work/mail.example/alice"), names)
    }

    @Test
    fun `list skips names with control characters`() {
        assumeFalse(isWindows())
        for (path in listOf("a.gpg", "a\nb.gpg", "a\u2028b.gpg", "\u001B[31m/b.gpg")) file(path)

        assertEquals(listOf(name("a")), store.list().throwIfError().names)
    }

    /** Runs [block] while [path] has these POSIX [permissions]. Skips the test where they aren't enforced. */
    private fun withPermissions(path: Path, permissions: String, block: () -> Unit) {
        assumeFalse(isWindows(), "POSIX permissions only")
        val before = Files.getPosixFilePermissions(path)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
        try {
            assumeFalse(Files.isReadable(path) && Files.isExecutable(path), "not enforced (running as root?)")
            block()
        } finally {
            Files.setPosixFilePermissions(path, before)
        }
    }

    @Test
    fun `an unreadable directory is reported and the rest is listed`() {
        file("personal/example.com.gpg")
        file("work/locked/a.gpg")
        file("work/mail.gpg")

        withPermissions(root.resolve("work/locked"), "---------") {
            assertEquals(
                StoreListing(listOf(name("personal/example.com"), name("work/mail")), listOf("work/locked")).ok(),
                store.list(),
            )
        }
    }

    @Test
    fun `a directory that can be listed but not entered is reported once`() {
        file("personal/example.com.gpg")
        file("work/a.gpg")
        file("work/b.gpg")

        withPermissions(root.resolve("work"), "r--------") {
            assertEquals(StoreListing(listOf(name("personal/example.com")), listOf("work")).ok(), store.list())
        }
    }

    @Test
    fun `an unreadable hidden directory is ignored`() {
        file("a.gpg")
        file(".gpg-id", "ROOT\n")
        file(".git/config")

        withPermissions(root.resolve(".git"), "---------") {
            assertEquals(StoreListing(listOf(name("a")), emptyList()).ok(), store.list())
            assertEquals(listOf(listOf("ROOT")).ok(), store.allRecipientSets())
        }
    }

    @Test
    fun `an unreadable root is an error`() {
        file(".password-store/a.gpg")
        val hiddenRoot = root.resolve(".password-store") // as the usual root, which isn't skipped for its dot

        for (permissions in listOf("---------", "r--------")) {
            withPermissions(hiddenRoot, permissions) { assertIoFailure(PasswordStore(hiddenRoot).list()) }
        }
        assertIoFailure(PasswordStore(root.resolve("absent")).list())
    }

    @Test
    fun `allRecipientSets is an error when a gpg-id may be out of reach`() {
        file(".gpg-id", "ROOT\n")
        file("work/.gpg-id", "SUB\n")

        for (permissions in listOf("---------", "r--------")) {
            withPermissions(root.resolve("work"), permissions) { assertIoFailure(store.allRecipientSets()) }
        }
        withPermissions(root.resolve("work/.gpg-id"), "---------") { assertIoFailure(store.allRecipientSets()) }
    }

    // A power loss can't be tested, only which directories are synced to disk, and that it is after the change.

    private val synced = mutableListOf<String>()

    /** Notes each directory that is synced, relative to the root, with the names in it at the time. */
    private val syncingStore = PasswordStore(root) { directory ->
        val names = directory.toFile().list().orEmpty().filterNot { ".tmp-" in it }.sorted()
        synced += "${directory.relativeTo(root).invariantSeparatorsPathString}: ${names.joinToString()}"
    }

    private fun assertSynced(vararg expected: String) {
        assertEquals(expected.toList(), synced)
        synced.clear()
    }

    @Test
    fun `write syncs the directory, and those that have a new one in them`() {
        syncingStore.write(name("a/b/x"), Ciphertext(byteArrayOf(1))).throwIfError()
        assertSynced(": a", "a: b", "a/b: x.gpg")

        syncingStore.write(name("a/b/y"), Ciphertext(byteArrayOf(1))).throwIfError()
        assertSynced("a/b: x.gpg, y.gpg")
    }

    @Test
    fun `delete syncs the directory that is left`() {
        file("a/b/x.gpg")
        file("a/b/y.gpg")
        file("z.gpg")

        syncingStore.delete(name("a/b/x")).throwIfError()
        assertSynced("a/b: y.gpg")
        syncingStore.delete(name("a/b/y")).throwIfError()
        assertSynced(": z.gpg")
    }

    @Test
    fun `move syncs both directories`() {
        file("a/b/x.gpg")
        file("a/y.gpg")

        syncingStore.move(name("a/b/x"), name("c/x")).throwIfError()

        // The new place first, as the entry should rather be in both than in none.
        assertSynced(": a, c", "c: x.gpg", "a: y.gpg")
    }

    @Test
    fun `unicode and space names round-trip through write, list and read`() {
        val withPort = "personal/example.com:8080".takeUnless { isWindows() }
        val names = listOfNotNull("personal/ærøy.no", "personal/my bank #2", withPort).map(::name)
        names.forEachIndexed { i, n -> store.write(n, Ciphertext(byteArrayOf(i.toByte(), 42))).throwIfError() }

        assertEquals(names.sorted(), store.list().throwIfError().names)
        names.forEachIndexed { i, n ->
            assertContentEquals(byteArrayOf(i.toByte(), 42), store.read(n).throwIfError().bytes)
            assertTrue(store.exists(n))
        }
    }

    @Test
    fun `write replaces existing content`() {
        val n = name("personal/example.com")
        store.write(n, Ciphertext(byteArrayOf(1))).throwIfError()
        store.write(n, Ciphertext(byteArrayOf(2, 3))).throwIfError()
        assertContentEquals(byteArrayOf(2, 3), root.resolve("personal/example.com.gpg").readBytes())
    }

    @Test
    fun `recipientsFor uses the nearest gpg-id upward`() {
        file(".gpg-id", "ROOT1\nROOT2\n")
        file("work/.gpg-id", "SUB\n")

        assertEquals(listOf("SUB"), store.recipientsFor(name("work/a")).throwIfError())
        assertEquals(listOf("SUB"), store.recipientsFor(name("work/deeper/a")).throwIfError())
        assertEquals(listOf("ROOT1", "ROOT2"), store.recipientsFor(name("personal/a")).throwIfError())
        assertEquals(listOf("ROOT1", "ROOT2"), store.recipientsFor(name("top")).throwIfError())
    }

    @Test
    fun `gpg-id parsing trims whitespace and skips blank and comment lines`() {
        file(".gpg-id", "# owner key\n  KEY1  \n\n   \n\tKEY2\n#KEY3\n")
        assertEquals(listOf("KEY1", "KEY2"), store.recipientsFor(name("personal/a")).throwIfError())
    }

    @Test
    fun `gpg-id parsing strips trailing comments`() {
        file(".gpg-id", "KEY1 # alice\nKEY2# bob\n  # only a comment\n#\nKEY3\n")
        assertEquals(listOf("KEY1", "KEY2", "KEY3"), store.recipientsFor(name("personal/a")).throwIfError())
        assertEquals(listOf(listOf("KEY1", "KEY2", "KEY3")), store.allRecipientSets().throwIfError())
    }

    @Test
    fun `recipientsFor without any gpg-id is NoGpgId`() {
        assertEquals(Outcome.Err(NoGpgId("personal/a")), store.recipientsFor(name("personal/a")))
    }

    @Test
    fun `allRecipientSets returns every distinct gpg-id set`() {
        file(".gpg-id", "ROOT\n")
        file("work/.gpg-id", "SUB\n")
        file("other/.gpg-id", "# same as root\nROOT\n")
        file(".git/.gpg-id", "IGNORED\n")

        assertEquals(listOf(listOf("ROOT"), listOf("SUB")), store.allRecipientSets().throwIfError())
    }

    @Test
    fun `write leaves no temp files behind`() {
        store.write(name("personal/example.com"), Ciphertext(byteArrayOf(1))).throwIfError()
        store.write(name("personal/example.com"), Ciphertext(byteArrayOf(2))).throwIfError()
        assertEquals(listOf("example.com.gpg"), root.resolve("personal").listDirectoryEntries().map { it.name })
    }

    @Test
    fun `delete removes now-empty parents but never the root`() {
        store.write(name("a/b/c"), Ciphertext(byteArrayOf(1))).throwIfError()
        store.write(name("a/keep"), Ciphertext(byteArrayOf(1))).throwIfError()

        store.delete(name("a/b/c")).throwIfError()
        assertFalse(root.resolve("a/b").exists())
        assertTrue(root.resolve("a").isDirectory())

        store.delete(name("a/keep")).throwIfError()
        assertFalse(root.resolve("a").exists())

        store.write(name("solo"), Ciphertext(byteArrayOf(1))).throwIfError()
        store.delete(name("solo")).throwIfError()
        assertTrue(root.isDirectory())
        assertFalse(store.exists(name("solo")))
    }

    @Test
    fun `move renames an entry`() {
        store.write(name("personal/example.com"), Ciphertext(byteArrayOf(7))).throwIfError()
        store.move(name("personal/example.com"), name("work/example.com")).throwIfError()

        assertFalse(store.exists(name("personal/example.com")))
        assertContentEquals(byteArrayOf(7), store.read(name("work/example.com")).throwIfError().bytes)
    }

    @Test
    fun `move onto an existing name is EntryAlreadyExists`() {
        store.write(name("a"), Ciphertext(byteArrayOf(1))).throwIfError()
        store.write(name("b"), Ciphertext(byteArrayOf(2))).throwIfError()

        assertEquals(Outcome.Err(EntryAlreadyExists("b")), store.move(name("a"), name("b")))
        assertContentEquals(byteArrayOf(1), store.read(name("a")).throwIfError().bytes)
        assertContentEquals(byteArrayOf(2), store.read(name("b")).throwIfError().bytes)
    }

    @Test
    fun `read, delete and move of a missing name are EntryNotFound`() {
        val missing = name("personal/missing")
        assertEquals(Outcome.Err(EntryNotFound("personal/missing")), store.read(missing))
        assertEquals(Outcome.Err(EntryNotFound("personal/missing")), store.delete(missing))
        assertEquals(Outcome.Err(EntryNotFound("personal/missing")), store.move(missing, name("other")))
        assertFalse(store.exists(missing))
    }

    @Test
    fun `read of an unreadable file is StoreIoFailure`() {
        assumeFalse(isWindows(), "POSIX permissions only")
        file("personal/locked.gpg")
        val path = root.resolve("personal/locked.gpg")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("-w-------"))
        assumeFalse(Files.isReadable(path), "permissions are not enforced (running as root?)")

        val result = store.read(name("personal/locked"))

        assertTrue(result is Outcome.Err && result.error is StoreIoFailure, "got $result")
    }

    @Test
    fun `a symlinked store root lists its entries and recipient sets`() {
        file(".gpg-id", "ROOT\n")
        file("personal/example.com.gpg")
        file("work/.gpg-id", "SUB\n")
        file("work/mail.gpg")
        val link = outside.resolve("store-link")
        Files.createSymbolicLink(link, root)
        val linked = PasswordStore(link)

        assertEquals(listOf("personal/example.com", "work/mail"), linked.list().throwIfError().names.map { it.path })
        assertEquals(listOf(listOf("ROOT"), listOf("SUB")), linked.allRecipientSets().throwIfError())
    }

    @Test
    fun `delete and move succeed when empty-parent cleanup is not permitted`() {
        assumeFalse(isWindows(), "POSIX permissions only")
        store.write(name("a/b/c"), Ciphertext(byteArrayOf(1))).throwIfError()
        store.write(name("a/b/d"), Ciphertext(byteArrayOf(2))).throwIfError()
        val a = root.resolve("a")
        Files.setPosixFilePermissions(a, PosixFilePermissions.fromString("r-x------"))
        try {
            assumeFalse(Files.isWritable(a), "permissions are not enforced (running as root?)")

            assertEquals(Outcome.Ok(Unit), store.delete(name("a/b/c")))
            assertFalse(store.exists(name("a/b/c")))

            assertEquals(Outcome.Ok(Unit), store.move(name("a/b/d"), name("moved")))
            assertFalse(store.exists(name("a/b/d")))
            assertContentEquals(byteArrayOf(2), store.read(name("moved")).throwIfError().bytes)
            assertTrue(root.resolve("a/b").isDirectory()) // cleanup was refused, and that's fine
        } finally {
            Files.setPosixFilePermissions(a, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `the containment guard rejects paths that escape the root`() {
        assertEquals(root.resolve("personal/example.com.gpg"), resolveInside(root, "personal/example.com.gpg"))
        assertEquals(null, resolveInside(root, "../outside.gpg"))
        assertEquals(null, resolveInside(root, "personal/../../outside.gpg"))
        assertEquals(null, resolveInside(root, outside.resolve("x.gpg").toString())) // absolute: resolve returns it
        assertEquals(null, resolveInside(root, "a\u0000b.gpg")) // InvalidPathException
    }

    @Test
    fun `publicKeyFiles lists gpg-identities asc and gpg files sorted`() {
        file(".gpg-identities/b.asc")
        file(".gpg-identities/a.asc")
        file(".gpg-identities/c.gpg")
        file(".gpg-identities/readme.txt")

        assertEquals(
            listOf("a.asc", "b.asc", "c.gpg"),
            store.publicKeyFiles().throwIfError().map { it.name },
        )
        assertTrue(store.publicKeyFiles().throwIfError().all { it.parent == root.resolve(".gpg-identities") })
    }

    @Test
    fun `publicKeyFiles is empty without a gpg-identities directory`() {
        assertEquals(emptyList<Path>(), store.publicKeyFiles().throwIfError())
    }

    private fun assertIoFailure(result: Outcome<*, *>) =
        assertTrue(result is Outcome.Err && result.error is StoreIoFailure, "got $result")

    /** The files and directories under [outside], with the files' content. */
    private fun outsideContent(): Map<String, String?> = outside.toFile().walkTopDown()
        .associate { it.relativeTo(outside.toFile()).path to if (it.isFile) it.readText() else null }

    /** `<root>/link` pointing to the directory `outside`, which holds one entry. */
    private fun linkOutside() {
        outside.resolve("entry.gpg").writeText("untouched")
        Files.createSymbolicLink(root.resolve("link"), outside)
    }

    @Test
    fun `read through a symlinked directory that leads outside is refused`() {
        linkOutside()

        assertIoFailure(store.read(name("link/entry")))
        assertIoFailure(store.read(name("link/missing")))
    }

    @Test
    fun `write through a symlinked directory that leads outside is refused`() {
        linkOutside()
        val before = outsideContent()

        assertIoFailure(store.write(name("link/entry"), Ciphertext(byteArrayOf(1))))
        assertIoFailure(store.write(name("link/new"), Ciphertext(byteArrayOf(1))))
        assertIoFailure(store.write(name("link/deeper/new"), Ciphertext(byteArrayOf(1))))

        assertEquals(before, outsideContent())
    }

    @Test
    fun `delete through a symlinked directory that leads outside is refused`() {
        linkOutside()
        val before = outsideContent()

        assertIoFailure(store.delete(name("link/entry")))

        assertEquals(before, outsideContent())
        assertTrue(Files.isSymbolicLink(root.resolve("link")))
    }

    @Test
    fun `exists is false through a symlinked directory that leads outside`() {
        linkOutside()

        assertFalse(store.exists(name("link/entry")))
    }

    @Test
    fun `move through a symlinked directory that leads outside is refused in both directions`() {
        linkOutside()
        store.write(name("inside"), Ciphertext(byteArrayOf(1))).throwIfError()
        val before = outsideContent()

        assertIoFailure(store.move(name("link/entry"), name("stolen")))
        assertIoFailure(store.move(name("inside"), name("link/moved")))

        assertEquals(before, outsideContent())
        assertTrue(store.exists(name("inside")))
        assertFalse(store.exists(name("stolen")))
    }

    @Test
    fun `a dangling symlinked directory is refused`() {
        Files.createSymbolicLink(root.resolve("link"), outside.resolve("absent"))

        assertIoFailure(store.write(name("link/new"), Ciphertext(byteArrayOf(1))))

        assertFalse(outside.resolve("absent").exists())
    }

    @Test
    fun `a symlinked directory that stays inside the store works`() {
        store.write(name("work/a"), Ciphertext(byteArrayOf(1))).throwIfError()
        Files.createSymbolicLink(root.resolve("link"), root.resolve("work"))

        assertContentEquals(byteArrayOf(1), store.read(name("link/a")).throwIfError().bytes)
        store.write(name("link/b"), Ciphertext(byteArrayOf(2))).throwIfError()

        assertContentEquals(byteArrayOf(2), store.read(name("work/b")).throwIfError().bytes)
    }

    @Test
    fun `deleting or moving the last entry through a symlinked directory keeps the link`() {
        root.resolve("work").createDirectories()
        val link = root.resolve("link")
        Files.createSymbolicLink(link, root.resolve("work"))

        store.write(name("link/a"), Ciphertext(byteArrayOf(1))).throwIfError()
        store.delete(name("link/a")).throwIfError()
        assertTrue(Files.isSymbolicLink(link), "after delete")

        store.write(name("link/sub/b"), Ciphertext(byteArrayOf(2))).throwIfError()
        store.move(name("link/sub/b"), name("moved")).throwIfError()
        assertTrue(Files.isSymbolicLink(link), "after move")
        assertFalse(root.resolve("work/sub").exists())
        assertTrue(root.resolve("work").isDirectory())
    }

    @Test
    fun `a symlinked entry file pointing outside is not read, and writing replaces only the link`() {
        val target = outside.resolve("secret.gpg")
        target.writeText("untouched")
        Files.createSymbolicLink(root.resolve("evil.gpg"), target)

        assertFalse(store.exists(name("evil")))
        assertIoFailure(store.read(name("evil")))

        store.write(name("evil"), Ciphertext(byteArrayOf(7))).throwIfError()
        assertContentEquals(byteArrayOf(7), store.read(name("evil")).throwIfError().bytes)
        assertEquals("untouched", target.toFile().readText())
    }

    @Test
    fun `a symlinked store root can be written, read, moved in and deleted from`() {
        val link = outside.resolve("store-link")
        Files.createSymbolicLink(link, root)
        val linked = PasswordStore(link)

        linked.write(name("top"), Ciphertext(byteArrayOf(1))).throwIfError()
        linked.write(name("a/b"), Ciphertext(byteArrayOf(2))).throwIfError()
        assertContentEquals(byteArrayOf(1), linked.read(name("top")).throwIfError().bytes)
        assertTrue(linked.exists(name("a/b")))
        linked.move(name("a/b"), name("c/d")).throwIfError()
        linked.delete(name("c/d")).throwIfError()

        assertEquals(listOf("top"), store.list().throwIfError().names.map { it.path })
    }

    @Test
    fun `a store root that does not exist yet is created by the first write`() {
        val fresh = PasswordStore(root.resolve("fresh"))

        assertEquals(Outcome.Err(EntryNotFound("a/b")), fresh.read(name("a/b")))
        fresh.write(name("a/b"), Ciphertext(byteArrayOf(1))).throwIfError()

        assertContentEquals(byteArrayOf(1), fresh.read(name("a/b")).throwIfError().bytes)
    }

    private fun permissions(relative: String): String =
        PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve(relative)))

    @Test
    fun `new entries and directories are private to the owner`() {
        assumeTrue("posix" in root.fileSystem.supportedFileAttributeViews(), "POSIX permissions only")

        store.write(name("a/b/c"), Ciphertext(byteArrayOf(1))).throwIfError()
        store.move(name("a/b/c"), name("x/y/z")).throwIfError()
        store.write(name("a/b/c"), Ciphertext(byteArrayOf(1))).throwIfError()

        for (dir in listOf("a", "a/b", "x", "x/y")) assertEquals("rwx------", permissions(dir), dir)
        for (entry in listOf("a/b/c.gpg", "x/y/z.gpg")) assertEquals("rw-------", permissions(entry), entry)
    }

    @Test
    fun `overwriting makes an entry private but leaves existing directories alone`() {
        assumeTrue("posix" in root.fileSystem.supportedFileAttributeViews(), "POSIX permissions only")
        file("personal/example.com.gpg")
        val entry = root.resolve("personal/example.com.gpg")
        Files.setPosixFilePermissions(entry, PosixFilePermissions.fromString("rw-r--r--"))
        Files.setPosixFilePermissions(entry.parent, PosixFilePermissions.fromString("rwxr-xr-x"))

        store.write(name("personal/example.com"), Ciphertext(byteArrayOf(1))).throwIfError()

        assertEquals("rw-------", permissions("personal/example.com.gpg"))
        assertEquals("rwxr-xr-x", permissions("personal"))
    }
}
