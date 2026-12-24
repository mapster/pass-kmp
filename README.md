# Kotlin Multiplatform project

This project is targeting Android, Desktop (fast UI development with Compose Hot Reload), built with
the [Kotlin Toolchain](https://kotlin-toolchain.org/latest/).

- [/androidApp](./androidApp) contains the Android application.
- [/desktopApp](./desktopApp) contains the desktop (JVM) application.
- [/ui](./ui) holds the Compose UI that the applications share. [src](./ui/src) is for common code; a sibling
  `src@<platform>` folder (for example `src@android`) holds code compiled only for the platform named in the folder.
- [/app](./app) holds what the applications do, without any UI.
- [/core](./core), [/crypto](./crypto), [/card](./card) and [/git](./git) hold the store, OpenPGP, smartcards, and
  history and sync. [/cardsim](./cardsim) and [/gitsim](./gitsim) stand in for a card and a git server in tests.

The `kotlin` (macOS/Linux) and `kotlin.bat` (Windows) scripts in the project root are self-bootstrapping wrappers for
the Kotlin Toolchain: they download the pinned toolchain version on first use, so no separate installation is required.
Build the whole project with `./kotlin build`.

### Running

Run each module from the command line:

- Android app: `./kotlin run -m androidApp`
- Desktop app: `./kotlin run -m desktopApp`

The desktop app stays running when its window is closed. Ctrl+Q ends it. Started again, it asks the one that runs to
open its window, or the search popup with `./kotlin run -m desktopApp -- --quick`. With `-- --background`, it opens
nothing.

Its files are in `~/.local/share/passkmp` on Linux. Set `PASSKMP_HOME` to a directory of its own when you try something
out, so that it leaves your own setup alone.

### Testing

Run the project's tests with `./kotlin test`, or `./kotlin test -m <module>` for a single module.

---

Learn more
about [Kotlin Multiplatform](https://www.jetbrains.com/help/kotlin-multiplatform-dev/get-started.html), [Kotlin Toolchain](https://kotlin-toolchain.org/latest/), [Compose Multiplatform](https://kotlinlang.org/compose-multiplatform/), [Kotlin/Wasm](https://kotl.in/wasm/), [Ktor](https://ktor.io/).
