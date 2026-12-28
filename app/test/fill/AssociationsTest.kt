package no.rosbach.pass.app.fill

import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.notExists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssociationsTest {
    @TempDir
    lateinit var directory: Path

    private val paths get() = AppPaths(directory.resolve("app"))
    private val id = AppId("com.example.android", "a".repeat(64))
    private val browser = AppId("com.example.browser", "c".repeat(64))
    private val website = FillTarget.Website("example.com", isSecure = true, browser)
    private val mail = name("personal/mail")
    private val shop = name("personal/shop")

    private fun name(path: String) = EntryName.parse(path).throwIfError()
    private fun open() = Associations(paths)
    private fun Associations.add(target: FillTarget, entry: EntryName) = remember(target, entry).throwIfError()

    @Test
    fun `nothing is created before something is remembered`() {
        val associations = open()
        assertEquals(emptyList(), associations.of(website))
        associations.forget(mail)
        associations.renamed(mail, shop)

        assertTrue(paths.root.notExists())
        assertNull(associations.problem.value)
    }

    @Test
    fun `what is remembered survives a restart, the last one first`() {
        val associations = open()
        associations.add(website, mail)
        associations.add(website, shop)
        assertEquals(listOf(shop, mail), associations.of(website))
        associations.add(website, mail)

        assertEquals(listOf(mail, shop), associations.of(website))
        assertEquals(listOf(mail, shop), open().of(website))
    }

    @Test
    fun `a site is the same in every browser, and only that host`() {
        val associations = open()
        associations.add(website, mail)

        assertEquals(listOf(mail), associations.of(website.copy(isSecure = false, browser = id)))
        assertEquals(emptyList(), associations.of(website.copy(host = "www.example.com")))
    }

    @Test
    fun `an app, a site and a site that an app claims are apart`() {
        val targets = listOf(website, FillTarget.App(id), FillTarget.Claimed(id, "example.com", isSecure = true))
        for (target in targets) {
            val associations = open()
            associations.add(target, mail)
            for (reopened in listOf(associations, open())) {
                assertEquals(listOf(target), targets.filter { reopened.of(it).isNotEmpty() })
            }
            associations.forget(mail)
        }
    }

    @Test
    fun `an app with the same name and another certificate is another app`() {
        val associations = open()
        val other = id.copy(certificate = "b".repeat(64))
        associations.add(FillTarget.App(id), mail)
        associations.add(FillTarget.Claimed(id, "example.com", isSecure = true), mail)

        assertEquals(emptyList(), associations.of(FillTarget.App(other)))
        assertEquals(emptyList(), associations.of(FillTarget.Claimed(other, "example.com", isSecure = true)))
        assertEquals(emptyList(), associations.of(FillTarget.App(id.copy(packageName = "com.example.other"))))
    }

    @Test
    fun `an app whose certificate can't be read is never remembered`() {
        val associations = open()
        val unknown = AppId(id.packageName, AppId.UNKNOWN)
        for (target in listOf(FillTarget.App(unknown), FillTarget.Claimed(unknown, "example.com", isSecure = true))) {
            associations.add(target, mail)
            assertEquals(emptyList(), associations.of(target))
        }
        assertTrue(paths.associations.notExists())
    }

    @Test
    fun `a renamed entry is followed, and a deleted one is forgotten`() {
        val associations = open()
        associations.add(website, mail)
        associations.add(website, shop)
        associations.add(FillTarget.App(id), mail)

        associations.renamed(mail, name("work/mail"))
        for (it in listOf(associations, open())) {
            assertEquals(listOf(shop, name("work/mail")), it.of(website))
            assertEquals(listOf(name("work/mail")), it.of(FillTarget.App(id)))
        }

        associations.forget(name("work/mail"))
        for (it in listOf(associations, open())) {
            assertEquals(listOf(shop), it.of(website))
            assertEquals(emptyList(), it.of(FillTarget.App(id)))
        }
        assertFalse("mail" in paths.associations.readText())
    }

    @Test
    fun `an entry that gets the name of one that is gone doesn't get its sites`() {
        val associations = open()
        associations.add(website, shop)
        associations.add(FillTarget.App(id), mail)

        // Another device had deleted the shop.
        associations.renamed(mail, shop)

        assertEquals(emptyList(), associations.of(website))
        assertEquals(listOf(shop), associations.of(FillTarget.App(id)))
    }

    @Test
    fun `a damaged file is reported and gives none, and the next choice starts over`() {
        val certificate = "a".repeat(64)
        val texts = listOf(
            "", "[1]", "{}",
            """[{"host":"example.com"}]""",
            """[{"entries":["personal/mail"]}]""",
            """[{"host":"example.com","entries":["/personal"]}]""",
            """[{"host":"Example.com","entries":["personal/mail"]}]""",
            """[{"packageName":"com.example.android","entries":["personal/mail"]}]""",
            """[{"host":"example.com","certificate":"$certificate","entries":["a/b"]}]""",
            """[{"packageName":"com.example.android","certificate":"","entries":["personal/mail"]}]""",
        )
        for (text in texts) {
            paths.root.createDirectories()
            paths.associations.writeText(text)

            val associations = open()
            assertEquals(emptyList(), associations.of(website), text)
            val problem = AppFileUnusable(paths.associations.toString(), "not valid choices")
            assertEquals(problem, associations.problem.value, text)
            associations.forget(mail)
            assertEquals(text, paths.associations.readText(), "only a choice replaces it")

            associations.add(website, shop)
            assertNull(associations.problem.value)
            assertEquals(listOf(shop), open().of(website), text)
        }
        paths.associations.writeBytes(byteArrayOf(-1))
        assertEquals(emptyList(), open().of(website))
    }

    @Test
    fun `a file that can't be read is tried again, and never replaced`() {
        paths.associations.createDirectories()
        val associations = open()

        assertEquals(emptyList(), associations.of(website))
        assertNotNull(associations.problem.value)
        assertIs<AppFileUnusable>(assertIs<Outcome.Err<*>>(associations.remember(website, mail)).error)

        paths.associations.deleteExisting()
        associations.add(website, mail)
        assertNull(associations.problem.value)
        assertEquals(listOf(mail), associations.of(website))
    }

    @Test
    fun `what can't be saved isn't remembered, but is forgotten`() {
        val associations = open()
        associations.add(website, mail)
        paths.associations.deleteExisting()
        paths.associations.createDirectories()

        assertIs<Outcome.Err<*>>(associations.remember(website, shop))
        assertEquals(listOf(mail), associations.of(website))

        associations.forget(mail)
        assertNotNull(associations.problem.value)
        assertEquals(emptyList(), associations.of(website))
    }

    @Test
    fun `a rename and a deletion while the file can't be read are made after that`() {
        val before = open()
        before.add(website, mail)
        before.add(website, shop)
        val content = paths.associations.readText()
        paths.associations.deleteExisting()
        paths.associations.createDirectories()

        val associations = open()
        associations.renamed(mail, name("work/mail"))
        associations.forget(shop)
        assertNotNull(associations.problem.value)
        assertEquals(emptyList(), associations.of(website))
        assertNotNull(associations.problem.value)

        paths.associations.deleteExisting()
        paths.associations.writeText(content)
        assertEquals(listOf(name("work/mail")), associations.of(website))
        assertNull(associations.problem.value)
        assertEquals(listOf(name("work/mail")), open().of(website))
        // Only once: another entry can have the old name by now.
        associations.add(website, shop)
        assertEquals(listOf(shop, name("work/mail")), associations.of(website))
    }

    @Test
    fun `a deletion that can't be written is written later, and is a problem until then`() {
        val associations = open()
        associations.add(website, mail)
        associations.add(website, shop)
        paths.associations.deleteExisting()
        paths.associations.createDirectories()
        associations.forget(mail)
        assertEquals(listOf(shop), associations.of(website))
        assertNotNull(associations.problem.value)

        paths.associations.deleteExisting()
        assertEquals(listOf(shop), associations.of(website))
        assertNull(associations.problem.value)
        assertEquals(listOf(shop), open().of(website))
    }

    @Test
    fun `choices made at the same time are all kept`() {
        val associations = open()

        List(8) { i -> thread { repeat(5) { associations.add(website, name("a/$i-$it")) } } }.forEach { it.join() }

        assertEquals(40, open().of(website).size)
    }

    @Test
    fun `the user can see all choices and forget each`() {
        val associations = open()
        val app = FillTarget.App(id)
        associations.add(website, mail)
        associations.add(website, shop)
        associations.add(app, shop)
        val site = "example.com"
        assertEquals(
            listOf(
                RememberedChoice(site, null, shop), RememberedChoice(site, null, mail),
                RememberedChoice(null, id, shop),
            ),
            associations.choices.value,
        )
        associations.forget(RememberedChoice(site, null, shop))
        assertEquals(listOf(mail), associations.of(website))
        assertEquals(listOf(shop), associations.of(app))

        // Another start knows them only once the file was read.
        val later = open()
        assertEquals(emptyList(), later.choices.value)
        later.look()
        assertEquals(
            listOf(RememberedChoice(site, null, mail), RememberedChoice(null, id, shop)), later.choices.value,
        )
    }

    @Test
    fun `nothing can be remembered for an app whose certificate isn't known`() {
        val associations = open()
        assertTrue(associations.canRemember(website))
        assertTrue(associations.canRemember(FillTarget.App(id)))
        assertFalse(associations.canRemember(FillTarget.App(AppId("com.example.android", AppId.UNKNOWN))))
    }

    @Test
    fun `Chrome has a setting of its own since version 135`() {
        assertTrue(isNewChrome("135.0.7049.38"))
        assertTrue(isNewChrome("201.1"))
        for (other in listOf("134.0.6998.135", "", "beta", null)) assertFalse(isNewChrome(other), other)
    }
}
