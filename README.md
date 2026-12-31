# pass-kmp

An app for the stores of [pass](https://www.passwordstore.org/), "the standard unix password manager", whose key is on a
YubiKey. It needs no gpg, git or ssh: it talks to the YubiKey and to the git host by itself. There is one for the
computer, and one for the phone.

It is under development, and is written in Kotlin Multiplatform with Compose.

## What works

On **Linux**, with Sway in mind:

- A popup that finds an entry as you type, with the ones you use most first. Enter copies the password, Shift+Enter the
  login, and Ctrl+Enter the URL.
- The clipboard is emptied after 45 seconds, when the computer sleeps or logind locks the session, and when the app quits.
- A main window to look through the store, unlock an entry, and change the settings.
- Adding, editing, renaming and deleting entries, with a password generator. Every change is a commit of its own, as
  `pass` makes them, so earlier versions stay in the git history. An entry that was changed elsewhere since you opened
  it isn't replaced without asking.
- When two devices have changed the same entry, you look at both versions and choose which to keep. The other one stays
  in the history.
- Store health, in the settings, finds entries that aren't protected against tampering, and repairs them once you have
  looked at them. It also finds those that are encrypted to others than `.gpg-id` says.
- Importing the public key of somebody that the store is shared with, and trusting it. New passwords are only encrypted
  to keys that you have trusted.
- A setup that clones the store over SSH with the YubiKey's authentication key, and asks which keys to trust.
- Sync with the git host, in the background when the PIN is remembered, or when you ask for it. Only the app's own copy
  of the store is synced. If something else has changed files there, a sync does nothing, and says so. The app can put
  them back, and moves what was changed to a folder beside the store. Commits that you make there yourself with git are
  pushed.
- The PIN is remembered for 15 minutes without use. When the computer sleeps, or logind locks the session, it is forgotten,
  and whatever the app is doing for you ends: PIN prompts, copies and unlocked entries.
- A tray icon, and warnings before a key expires.

The YubiKey must have RSA keys for encryption and authentication in its OpenPGP application, and `pcscd` must be running.

On **Android** 13 or later, with the YubiKey over NFC or in the USB port, but [so far](#what-doesnt-yet) only tried with a
simulated one:

- The same store and history, with adding, editing, conflicts and sync, on screens made for a phone.
- Filling in logins in browsers and other apps. An entry is offered by the name of the site or app, and a tap of the
  YubiKey fills it in.
- New passwords for new accounts, and new ones for those you have. Each is saved before it is filled in. When you have
  typed a login yourself, Android asks whether to save it.
- The PIN is remembered until you swipe its notification away, or for as long as you choose.

## What doesn't, yet

- **It is new, and changes to a store have only been tried with simulated YubiKeys, and by automated tests.** Before you
  use it for your real store, make a backup, and go through part D of the [manual test](./docs/manual-test-desktop.md).
- Taking back the trust in a key. That takes two files, which the manual test names under D8.
- Encrypting a whole folder again when its `.gpg-id` changes. Each entry follows when you edit it.
- Rules for generated passwords for each site.
- **macOS and Windows are untested.** The code for them is there, but has never run on either. That goes for the hotkey, and
  for forgetting the PIN, too. See [below](#macos-and-windows).
- **The Android app has never been used with a real YubiKey, or in Chrome or Firefox**, only on a virtual phone with a
  simulated key. The [manual test](./docs/manual-test-android.md) begins with what can't harm anything.
- One-time passwords, and YubiKeys whose keys aren't RSA.
- `swaylock` alone doesn't make the app forget the PIN. `loginctl lock-session` does.
- **Clipboard managers under Sway keep the passwords that you copy** in their history. The app marks them as secret, but
  Sway doesn't pass that on. `pgrep -af 'wl-paste|cliphist|clipman'` shows whether one runs: look for `wl-paste --watch`,
  `cliphist` or `clipman`.

## Getting started

`scripts/install-local.sh` builds the desktop app and installs it in `~/.local`, or in the directory that you give it. It
downloads what the build needs. The app needs no other Java. Run the script again to update, and restart the app after that.

Then run `passkmp`. The first time, it asks for:

1. your YubiKey. It shows the SSH key of that, which your git host must know.
2. the address of the repository, such as `git@example.com:store.git`, and your PIN.
3. whether the git host's fingerprint is the right one, and whether you trust the keys that the store is encrypted to.

It keeps a clone of its own in `~/.local/share/passkmp`, and leaves `~/.password-store` alone.

In Sway's config, this opens the popup with a key, and has the app ready from login:

    bindsym $mod+p exec passkmp --quick
    exec passkmp --background

On desktops other than Sway, the settings have a switch for starting at login instead.

If `~/.local/bin` isn't in the `PATH` that Sway has, write the whole path, as in `~/.local/bin/passkmp`.

`passkmp` without arguments opens the main window. When the app isn't running, the command starts it, and stays for as
long as the app runs. Otherwise it returns at once. The app stays running when its window is closed. Ctrl+Q ends it.

If it says that gpg is holding your YubiKey, run `gpgconf --kill scdaemon`. To let both use it, put `disable-ccid` and
`pcsc-shared` in `~/.gnupg/scdaemon.conf`, each on a line of its own.

To remove that installation, quit the app and run `rm -r ~/.local/lib/passkmp ~/.local/bin/passkmp`. That leaves its
files in `~/.local/share/passkmp`.

On macOS the script installs the app without the `passkmp` command.

### A package

`scripts/package-deb.sh <directory>` builds a Debian package instead, and puts it in that directory. It is for x86_64,
and for the release of Debian or Ubuntu that it is built on, or a later one. Install it with
`sudo apt install <directory>/passkmp_*.deb`, with a `./` in front if the directory is a relative one. The app is then in
the menu of the desktop too. `sudo apt remove passkmp` removes it. If the app is in `~/.local` as well, remove it there
first, as that `passkmp` may be the one that starts.

**The packages are for your own computers.** The project has no licence yet, and [packaging/copyright](./packaging/copyright)
lists what the packages contain from others, which has conditions for passing it on.

### On the phone

`scripts/build-apk.sh <directory>` builds the Android app and signs it with a key of your own, on a YubiKey or in a file.
[docs/android-signing-key.md](./docs/android-signing-key.md) says how to make that key. It needs an Android SDK with
build-tools, and a JDK. Then connect the phone, with USB debugging turned on, and run
`adb -s <serial number> install -r <directory>/passkmp_<version>.apk`. `adb devices` shows the number. The first start
asks for the same as on the computer. To have it fill in logins, use the switch in its settings, and choose another
autofill service in the settings of Chrome.

An update must be signed with the same key. Uninstalling the app deletes its copy of the store, and with it all changes
that weren't pushed. The APK is for your own phones, too: [docs/dependencies-android.md](./docs/dependencies-android.md)
says what it contains.

### macOS and Windows

None of this has ever run there.

- A hotkey opens the popup from any program: Ctrl+Alt+P on Windows, and ⌥⌘P on macOS. The settings of the app can change it,
  or turn it off, and say so when the system refuses it. That should be when another program has it, but on macOS the app
  may take it from that program instead: Apple's documentation is unclear. There, a hotkey is also a place on the keyboard,
  named after a US one. So where a keyboard has that letter elsewhere, it is on another key.
- When the computer sleeps, the app forgets the PIN and hides what is unlocked. On Windows, it also does when the session
  is locked. **On macOS, locking the screen does that only when the display sleeps**, or the computer does, or you switch to
  another user. Otherwise, use Forget PIN.
- The settings have a switch for starting at login. It doesn't know about it when you turn that off in the settings of the
  system.
- `scripts/package-macos.sh <directory>` should build a disk image, and `scripts\package-windows.ps1 <directory>` an
  installer for one user, which needs a JDK 25 and the WiX Toolset. Their first lines say more. Neither package is signed,
  so both systems warn about them.

## Development

The project is built with the [Kotlin Toolchain](https://kotlin-toolchain.org/latest/).

- [/desktopApp](./desktopApp) contains the desktop (JVM) application.
- [/quick](./quick) contains the `passkmp` command for Linux, which opens the desktop app's windows without a delay.
- [/androidApp](./androidApp) contains the Android application, and [/phone](./phone) what it does.
- [/ui](./ui) holds the Compose UI that the applications share. [src](./ui/src) is for common code; a sibling
  `src@<platform>` folder (for example `src@android`) holds code compiled only for the platform named in the folder.
- [/app](./app) holds what the applications do, without any UI.
- [/core](./core), [/crypto](./crypto), [/card](./card) and [/git](./git) hold the store, OpenPGP, smartcards, and
  history and sync.
- [/test](./test) has what is only for tests. [/test/cardsim](./test/cardsim) and [/test/gitsim](./test/gitsim) stand in
  for a card and a git server. [/test/androidTestApp](./test/androidTestApp) is the Android application with a simulated
  YubiKey, and with the tests that run on a phone. [/test/phoneServer](./test/phoneServer) is the git server for it.

The `kotlin` (macOS/Linux) and `kotlin.bat` (Windows) scripts in the project root are self-bootstrapping wrappers for
the Kotlin Toolchain: they download the pinned toolchain version on first use, so no separate installation is required.
Build the whole project with `./kotlin build`.

The version of the packages is in [packaging/version](./packaging/version). The Android apps have it in their
`module.yaml` too, and `scripts/check-manifests.py` checks that it is the same.

### Running

The desktop app runs with `./kotlin run -m desktopApp`.

Started again, the desktop app asks the one that runs to open its window, or the popup with
`./kotlin run -m desktopApp -- --quick`. With `-- --background`, it opens nothing.

Set `PASSKMP_HOME` to a directory of its own when you try something out, so that it leaves your own setup alone.

### Testing

Run the project's tests with `./kotlin test`, or `./kotlin test -m <module>` for a single module. [AGENTS.md](./AGENTS.md)
says how to run those that need a private display. `scripts/android-selftest.sh` tests the Android app on a virtual phone
that it starts and ends, and needs an SDK with an emulator in `ANDROID_SDK_ROOT`. What takes a person with a YubiKey is in
[docs/manual-test-desktop.md](./docs/manual-test-desktop.md) and
[docs/manual-test-android.md](./docs/manual-test-android.md).
