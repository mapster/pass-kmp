package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class RemoteUrlTest {
    @Test
    fun `SSH remotes parse in both forms`() {
        val expected = mapOf(
            "git@github.com:owner/store.git" to RemoteUrl("git", "github.com", 22, "owner/store.git"),
            "ssh://git@example.com:2222/srv/store.git" to RemoteUrl("git", "example.com", 2222, "/srv/store.git"),
            "example.com:store.git" to RemoteUrl("git", "example.com", 22, "store.git"),
            "ssh://example.com/srv/store.git" to RemoteUrl("git", "example.com", 22, "/srv/store.git"),
            "alice@example.com:/srv/store.git" to RemoteUrl("alice", "example.com", 22, "/srv/store.git"),
            "git@example.com:owner/store@2.git" to RemoteUrl("git", "example.com", 22, "owner/store@2.git"),
            "example.com:2222/store.git" to RemoteUrl("git", "example.com", 22, "2222/store.git"),
        )
        for ([url, remote] in expected) assertEquals(remote.ok(), RemoteUrl.parse(url), url)
    }

    @Test
    fun `host names are lowercased, as they are compared with known hosts`() {
        assertEquals(RemoteUrl("git", "github.com", 22, "Owner/Store").ok(), RemoteUrl.parse("GitHub.com:Owner/Store"))
    }

    @Test
    fun `percent encoding and home directories in an ssh URL are resolved as git does`() {
        assertEquals(
            RemoteUrl("git", "example.com", 22, "/srv/my store+1.git").ok(),
            RemoteUrl.parse("ssh://example.com/srv/my%20store+1.git"),
        )
        assertEquals(
            RemoteUrl("git", "example.com", 22, "~/store.git").ok(),
            RemoteUrl.parse("ssh://example.com/~/store.git"),
        )
        assertEquals(RemoteUrl("git", "example.com", 22, "a%20b").ok(), RemoteUrl.parse("example.com:a%20b"))
    }

    @Test
    fun `other remotes are UnsupportedRemote`() {
        val unsupported = listOf(
            "https://example.com/owner/store.git",
            "file:///srv/store.git",
            "/srv/store.git",
            "./srv:store.git",
            "store.git",
            "C:\\store",
            "C:/store",
            "",
            " ",
            "-oProxyCommand=x:store.git",
            "git@-oProxyCommand=x:store.git",
            "ssh://-oProxyCommand=x/store.git",
            "-x@example.com:store.git",
            "@example.com:store.git",
            "example.com:",
            "ssh://example.com",
            "ssh://example.com/",
            "ssh:///srv/store.git",
            "ssh://example.com:0/store.git",
            "ssh://example.com:65536/store.git",
            "ssh://example.com:port/store.git",
            "ssh://example.com/store%2",
            "ssh://example.com/store%0A.git",
            "example.com:store\n.git",
            // Git refuses these too, as the server could take the path for an option.
            "example.com:-store.git",
            "example.com:--upload-pack=x",
        )
        for (url in unsupported) {
            assertIs<UnsupportedRemote>(assertIs<Outcome.Err<*>>(RemoteUrl.parse(url), url).error, url)
        }
    }

    @Test
    fun `a password is refused and not repeated`() {
        val urls = listOf(
            "ssh://git:hunter2@example.com/srv/store.git",
            "ssh://git:x@hunter2@example.com/srv/store.git",
            "ssh://git:x/hunter2@example.com/srv/store.git",
            "ssh://git%3Ahunter2@example.com/srv/store.git",
            "https://git:hunter2@example.com/store.git",
            "git:hunter2@example.com:store.git",
            "git:hunter2@example.com/store.git",
            "git:x@hunter2@example.com:store.git",
            "git:x/hunter2@example.com/store.git",
        )
        for (url in urls) {
            val error = assertIs<UnsupportedRemote>(assertIs<Outcome.Err<*>>(RemoteUrl.parse(url), url).error, url)
            assertFalse("hunter2" in error.toString(), error.reason)
        }
    }

    @Test
    fun `a remote written as a URL parses to itself`() {
        val urls = listOf(
            "git@github.com:owner/store.git",
            "example.com:a%20b+c",
            "example.com:2222/store.git",
            "example.com:/~alice/store.git",
            "example.com:~alice/store.git",
            "ssh://alice@example.com:2222/srv/it's%20a%20st%C3%B8re%25+1.git",
            "ssh://example.com:2222/~alice/store.git",
            "ssh://example.com//srv/store%20",
            "ssh://al%25i%23ce@example.com/srv/?store#1.git",
        )
        for (url in urls) {
            val remote = RemoteUrl.parse(url).throwIfError()
            assertEquals(remote.ok(), RemoteUrl.parse(remote.toUrl()), "$url as ${remote.toUrl()}")
        }
    }
}
