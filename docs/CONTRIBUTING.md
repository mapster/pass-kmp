# Building, testing and changing pass-kmp

This says how to build, run and test the project, where things are, and how to propose a change.
[AGENTS.md](../AGENTS.md) has the rules for the code, which count for people too. [design.md](./design.md) says how the
app works, and why. How to use it is in [the guide](./guide.md).

## What you need

**For the desktop app and most tests**, on x86_64. These are all the packages that a plain Ubuntu 26.04 needs for the
JVM tests, those of `quick` and those of the scripts:

```sh
sudo apt install git curl python3 libgl1 libfontconfig1 fonts-noto-core
```

- The `./kotlin` script downloads the build tool, Java and the libraries the first time. That takes some minutes and a
  few GB in `~/.cache` and `~/.konan`. You need no Java of your own, but to sign a release for Android.
- The font counts: some tests check that no text is cut off on a small screen, and other fonts have wider letters.
- `python3` must be 3.11 or later. Only the scripts use it.
- The locale must be one with UTF-8, or tests with letters such as `å` in the name of a file fail. A desktop has that
  already. In a container, run `export LANG=C.UTF-8`.

**To run the desktop app**, also `sudo apt install pcscd libxi6 libxrender1 libxtst6`. A desktop has the last three
already. `pcscd` is what the app reaches a YubiKey through. **To install it** with `scripts/install-local.sh`, also
`binutils`.

**For the tests that open windows**, also these. The tests run on a display of their own that nobody sees, whatever your
desktop is.

```sh
sudo apt install sway xwayland dbus xdotool grim wl-clipboard xclip foot waybar mako-notifier
```

**For the Android app**, also an Android SDK, which [Android Studio](https://developer.android.com/studio) brings. You
must have accepted its licences. Set both `ANDROID_HOME` and `ANDROID_SDK_ROOT` to its directory. For the self-tests it
must have the emulator, platform-tools and a system image for x86_64, and the computer must have KVM. To sign a release,
it needs build-tools, and `java` and `keytool` must be on the `PATH`, from a JDK, 17 or newer.

## Try it without your own store or YubiKey

**The desktop app**, with a directory of its own, and without a way to find a card:

```sh
PASSKMP_HOME="$(mktemp -d)" ./kotlin run -m desktopApp \
    --jvm-args=-Dsun.security.smartcardio.library=/nonexistent
```

**Never leave out `PASSKMP_HOME`** when you try something. Otherwise the app uses the store that you may have set up for
yourself, and changes that. Without a YubiKey, the app stops at the first step of the setup. To see all of it, use the
Android app below, or a spare YubiKey and the [manual test](./manual-test-desktop.md).

**All of it with a simulated YubiKey** is `androidTestApp`, on a virtual phone. It is the real Android app with a
simulated key, which you hold to the phone with a button. `phoneServer` is a git server on your computer, with a made-up
store. Start a virtual phone with Android 13 or later in Android Studio, and do 1.2 to 1.6 of the [manual test of the
Android app](./manual-test-android.md#12-the-server-and-the-app), with the serial number of the virtual phone in
`PHONE`. The PIN is `123456`.

## Test it

| What | Command |
|---|---|
| Nearly everything, on the JVM | `./kotlin test -p jvm` |
| One module | `./kotlin test -p jvm -m core` |
| The `passkmp` command | `./kotlin test -m quick -p linuxX64` |
| The scripts | `python3 -m unittest discover -s scripts/test` |
| Windows, such as those of `desktopApp` | see below |
| The Android app on a virtual phone, in half an hour | `scripts/android-selftest.sh` |
| A part of that, by name. `--list` has the names | `scripts/android-selftest.sh autofill` |

```sh
UI_SESSION_TIMEOUT=240 scripts/ui-session.sh ./kotlin test -p jvm -m desktopApp --include-tag sway
```

Some tests have a tag, as they need more. Without that, they are skipped, and the others still run.

| Tag | Needs |
|---|---|
| `gpg` | `gpg` on the `PATH` |
| `git` | `git` on the `PATH` |
| `sway` | `scripts/ui-session.sh`, as above |
| `hardware` | a spare YubiKey, and `PASSKMP_HW_TEST=1`. **`scripts/setup-hw-test-card.sh` erases its OpenPGP keys** |

What only a person can check is in the manual tests for the [desktop app](./manual-test-desktop.md) and the [Android
app](./manual-test-android.md). Nobody expects you to do them for a change. Say which part you did, if you did.

## Where things are

| Module | What it has |
|---|---|
| `core` | the store, its entries and their names, and all errors |
| `crypto` | OpenPGP, the commands for the YubiKey, and the PIN |
| `card` | the way to a YubiKey: PC/SC on a computer, NFC and USB on Android |
| `git` | changes, history, and sync over SSH |
| `app` | what the apps do, without how it looks |
| `ui` | the screens that the apps share |
| `phone` | what is only for Android: activities, autofill, the notification |
| `desktopApp` | the desktop app: windows, tray, clipboard |
| `androidApp` | the Android app, which is `phone` with its manifest |
| `quick` | the `passkmp` command, for Linux |
| `test/cardsim` | the simulated YubiKey |
| `test/gitsim` | a git server for the tests |
| `test/androidTestApp` | the Android app with a simulated YubiKey, and its self-tests |
| `test/phoneServer` | the git server for that app |

They only depend on each other in this direction, and never back:

- `core` uses no other module.
- `crypto` uses `core`.
- `card` and `git` use `crypto`.
- `app` uses `git`, `crypto` and `core`, and `ui` uses `app`.
- `phone` uses `ui`, `app` and `card`, and `androidApp` uses `phone`.
- `desktopApp` uses `ui` and `card`.

`quick` uses none of them, and none outside `test/` uses one in it, but for its own tests. Other than the modules,
`scripts/` has what builds, installs and checks, and `packaging/` what the packages need.

## What is from others in this repository

- `kotlin` and `kotlin.bat` are the wrappers of the [Kotlin Toolchain](https://kotlin-toolchain.org/), by JetBrains,
  under the Apache License 2.0.
- `phone/resources/no/rosbach/pass/phone/public_suffix_list.dat` is the [Public Suffix List](https://publicsuffix.org/),
  by Mozilla and contributors, under the Mozilla Public License 2.0. Don't change it. `scripts/update-fill-data.sh` gets
  a new one.
- The certificates of the browsers in `app/src/fill/Browsers.kt` are from [a list by
  Google](https://www.gstatic.com/gpm-passkeys-privileged-apps/apps.json). The same script gets them.
- `core/test/site/PublicSuffixesTest.kt` has the list's own test data, which is in the public domain.
- `packaging/licences/texts` has the licences of the libraries.

The keys in `crypto/testResources/gpg` are throwaway ones. The secret one is public, so never encrypt anything real to
it.

## A new library, and a new version

**A library** goes in `libs.versions.toml` with its exact version, and in `packaging/licences/components.toml` with its
licence and the lines about its copyright. Take those from its own source. So does what it brings with it. Then run

```sh
scripts/licences.py --write
```

which says what is missing, and makes the lists that the apps show. Without `--write` it only checks. It needs `python3`
on the `PATH`, and asks `./kotlin` which libraries the apps get. Ask in an issue first: the app has few libraries on
purpose, as each of them sees what the app sees.

For Skiko, Kotlin and MINA SSHD, `components.toml` also says which version somebody has looked into, for what is inside
it. A newer one must be looked into again.

**A version** is in four places: `packaging/version`, `VERSION` in `app/src/about/About.kt`, and the `module.yaml` of
`androidApp` and of `test/androidTestApp`, which also have a `versionCode` to raise. `scripts/check-manifests.py` says
what doesn't fit.

These build the packages, each in the directory that you give:

- `scripts/package-deb.sh` for Debian and Ubuntu. It also needs `dpkg-dev`.
- `scripts/build-apk.sh` for Android, signed with a key of your own. [The key that signs the Android
  app](./android-signing-key.md) says how, and what to do about the fingerprint that is in this repository.
- `scripts/package-archive.sh` for any Linux, as an archive that can be unpacked anywhere.
- `scripts/package-macos.sh` and `scripts\package-windows.ps1`, each on its own system. GitHub builds both, and sees
  that the app starts. Nobody has used what they make.

They all have the Java that `packaging/java` names, which `scripts/java.py` downloads. `scripts/try-app.py` sees that an
app starts, and `scripts/try-linux-packages.sh` does so for the packages for Linux, in containers.

GitHub runs the tests for each change, on Linux, macOS and Windows. [Making a release](./releasing.md) says what else
runs there, and how the developer makes a release. The self-tests of the Android app don't run for a change, so run
those yourself. The machines are free, as the repository is public: use no others.

## Propose a change

- **Open an issue first for anything large**, so that you don't work on something that won't be taken. The
  [wanted features](./wanted-features.md) are a good place to begin.
- **A security hole is reported in private**, as [SECURITY.md](./SECURITY.md#report-a-hole) says.
- A change comes with its tests, and the tests that were there pass.
- It is under the same licence as the project, the [Apache License 2.0](../LICENSE).
- **Never put anything real in it**: no names of your entries, no address of your store, no key, serial number or
  password. That goes for issues, screenshots and logs too. Use `personal/example.com`, and a key for `pass-kmp test
  <test@example.invalid>`.

Issues and changes are both welcome. Nothing is promised about when somebody looks at them.
