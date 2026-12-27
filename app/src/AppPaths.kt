package no.rosbach.pass.app

import java.nio.file.Path

/** Where the app keeps its own files, all in [root]. Nothing needs to exist. */
class AppPaths(val root: Path) {
    /** See [SettingsFile]. */
    val settings: Path = root.resolve("settings.json")

    /** See [UsageFile]. */
    val usage: Path = root.resolve("usage.json")

    /** See [no.rosbach.pass.app.fill.Associations]. */
    val associations: Path = root.resolve("associations.json")

    /** The host keys the user trusts, in the format of OpenSSH's `known_hosts`. */
    val knownHosts: Path = root.resolve("known_hosts")

    /** The directory with the clone of the store. */
    val store: Path = root.resolve("store")

    /** Has a directory for each time that files which something else had changed were taken out of [store]. */
    val setAside: Path = root.resolve("set-aside")

    /** See [no.rosbach.pass.app.store.LocalKeys]. */
    val keys: Path = root.resolve("keys")

    /** Locked by the running app, so that only one runs at a time. */
    val lock: Path = root.resolve("lock")
}
