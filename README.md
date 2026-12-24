# Kotlin Multiplatform project

This project is targeting Android, Desktop (fast UI development with Compose Hot Reload), built with
the [Kotlin Toolchain](https://kotlin-toolchain.org/latest/).

- [/androidApp](./androidApp) contains the Android application.
- [/desktopApp](./desktopApp) contains the desktop (JVM) application.
- [/quick](./quick) contains the `passkmp` command for Linux, which opens the desktop app's windows without a delay.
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

### Installing on Linux

`scripts/install-local.sh` builds the desktop app and installs it in `~/.local`, or in the directory that you give it.
Run it again to update, and restart the app after that. The app needs no other Java.

In Sway's config, this opens the search popup with a key, and has the app ready from login:

    bindsym $mod+p exec passkmp --quick
    exec passkmp --background

If `~/.local/bin` isn't in the `PATH` that Sway has, write the whole path, as in `~/.local/bin/passkmp`.

`passkmp` without arguments opens the main window. When the app isn't running, the command starts it, and stays for as
long as the app runs. Otherwise it returns at once.

To remove it, quit the app and run `rm -r ~/.local/lib/passkmp ~/.local/bin/passkmp`. That leaves the app's files in
`~/.local/share/passkmp`.

On macOS the script installs the app without the `passkmp` command. That has never been tried.

### Testing

Run the project's tests with `./kotlin test`, or `./kotlin test -m <module>` for a single module.

---

Learn more
about [Kotlin Multiplatform](https://www.jetbrains.com/help/kotlin-multiplatform-dev/get-started.html), [Kotlin Toolchain](https://kotlin-toolchain.org/latest/), [Compose Multiplatform](https://kotlinlang.org/compose-multiplatform/), [Kotlin/Wasm](https://kotl.in/wasm/), [Ktor](https://ktor.io/).
