package no.rosbach.pass.app

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class AppPathsTest {
    @Test
    fun `everything is in the root`() {
        val root = Path.of("example")
        val paths = AppPaths(root)

        assertEquals(
            listOf("settings.json", "usage.json", "associations.json", "known_hosts", "store", "set-aside", "keys", "lock")
                .map(root::resolve),
            listOf(
                paths.settings, paths.usage, paths.associations, paths.knownHosts, paths.store, paths.setAside, paths.keys,
                paths.lock,
            ),
        )
    }
}
