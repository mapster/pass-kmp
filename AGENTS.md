# Instructions for Coding Agents

This project uses the [Kotlin Toolchain](https://kotlin-toolchain.org/) (a dedicated build tool for Kotlin) through
the `./kotlin` wrapper.
Run `./kotlin --help` to see the available commands, or `./kotlin <command> --help` to see command-specific options.

[docs/CONTRIBUTING.md](./docs/CONTRIBUTING.md) says how to build, run and test it all, and where things are.
[docs/design.md](./docs/design.md) says how the app works, and why. This file has the rules for changing it.

## UI Development

Use the Compose Hot Reload MCP server to develop and validate UI changes. It significantly shortens the feedback loop
and is much faster than running the app in an emulator or simulator.
It provides tools for interacting with the app, capturing screenshots, and inspecting the composable semantic tree.
Run `./kotlin compose-hot-reload-mcp-server --help` to learn how to configure the MCP server.
Prefer headless mode when available.
To use MCP server make sure that the app is running in `--compose-hot-reload` mode. Use `./kotlin run --help` to learn
more.

**Never open a window on the developer's desktop.** Run everything that has a window through `scripts/ui-session.sh`,
which gives it a private display that nobody sees, and ends with the command's exit code. It stops the command after
`UI_SESSION_TIMEOUT` seconds (default 60). Inside, `grim <file>` takes a screenshot. UI tests with `runComposeUiTest`
need no display; run them without `DISPLAY` and `WAYLAND_DISPLAY`.

Before making any changes in the UI code, start the app first in the background, through the script
(`UI_SESSION_TIMEOUT=3600 scripts/ui-session.sh ./kotlin run -m <compose-hot-reloadable-module> --compose-hot-reload`),
then immediately call the MCP `status` tool.
Repeat `status` until it reports `connected: true` (the first build can take minutes), and then `list_windows` until the
window is there, which can take a few seconds more. These are the only readiness signals: do NOT tail/grep the run log
or write sleep loops. If startup fails, check `lastError` in `status` and the MCP `get_logs` tool.

Once connected, edit the UI and apply changes with MCP `reload` (or `await_reload` if `buildContinuous: true`). A change
in `ui` takes about 20 seconds. Only have one such app running, since the MCP server connects to any it finds.

`desktopApp` uses the real store and card. Always run it with `PASSKMP_HOME` set to a temp directory, and with
`--jvm-args=-Dsun.security.smartcardio.library=/nonexistent`, which keeps it from finding a card. When it ends, it
locks the card if that has accepted a PIN from it.

`scripts/package-deb.sh <directory>` only builds a package. Give it a temp directory, and never install what it makes:
unpack it with `dpkg-deb -x`. `package-archive.sh` makes an archive. Both take `PASSKMP_IMAGE=<directory>`, with what
`build-image.sh` has made. `package-macos.sh`, `package-windows.ps1`, and all code for macOS and Windows, only run on
GitHub. Nobody has used the app there.

`scripts/try-app.py` sees that a packaged app starts, and `try-linux-packages.sh` does that in Docker. On this computer,
only run the first through `ui-session.sh`. `packaging/java` names the Java in all packages.

`scripts/sign-release.sh` checks the draft of a release and signs it, as `docs/releasing.md` says. **Only the developer
runs it**, and only they press the button, publish, or change what is on GitHub. An agent only runs its tests, in
`scripts/test/test_sign_release.py`, with a throwaway key in SoftHSM, never with `libykcs11`. They need `SOFTHSM2_LIB`,
`SOFTHSM2_UTIL`, and `PASSKMP_TEST_APK=<an unsigned APK>`, as `PASSKMP_SIGN=none scripts/build-apk.sh` makes it. What it
has in common with `build-apk.sh` is in `signing.sh`.

The workflows in `.github/workflows` have no secrets. Only the jobs `draft` and `submit` may write, and they check out
nothing and run nothing of ours. Name actions by their commit. Use only GitHub's standard machines, which are free for a
public repository, and keep artifacts for some days at most: `scripts/test/test_workflows.py` checks that.

`scripts/build-apk.sh <directory>` builds and signs the release of `androidApp`. Try it only with a throwaway key in a
temp directory, as `PASSKMP_SIGN=<file>`, or with `PASSKMP_SIGN=piv` and `PASSKMP_PKCS11` set to SoftHSM's library.
Never let it load `libykcs11`, which is its default, as the developer's YubiKey may be plugged in. Never run `ykman`.
`packaging/android-certificate` has the SHA-256 of the certificate that the developer of this project signs with, and
the script refuses every other key, so also a throwaway one. Move that file away for such a run, and put it back
afterwards.

It looks for the token with `scripts/list-tokens.py`, before the build and right before the PIN. That must never log in.
SoftHSM knows its slots from the start, but ykcs11 has none before `C_GetSlotList`, so what works with one may not with
the other.

A new version goes in `packaging/version`, in `VERSION` in `app/src/about/About.kt`, and in the `module.yaml` of both
Android apps. `scripts/check-manifests.py` says what is missing. What is new for users goes in `docs/changes.md`.

A new library goes in `packaging/licences/components.toml`, with the licence and the copyright lines that its own source
has, and never from memory. So does what a library brings inside it, and
`looked_into` says for which version somebody looked. `scripts/licences.py --write` makes the rest:
`packaging/copyright` and both `licences.json`, which nobody changes by hand. Without `--write` it says what is wrong,
and `package-deb.sh` and `build-apk.sh` do that before they build.

`scripts/install-local.sh` installs to `~/.local` when it gets no argument. Always give it a temp directory. An app
installed by it takes the option above from the environment, as
`JAVA_TOOL_OPTIONS=-Dsun.security.smartcardio.library=/nonexistent`.

## Modules & tests

- `core`: store model, `Outcome` and error values, and filesystem access. No Bouncy Castle, Compose or Android UI.
- `crypto`: OpenPGP encryption and decryption on Bouncy Castle. No Compose.
- `card`: OpenPGP smartcard (YubiKey) access: over `javax.smartcardio` on JVM, and over NFC and USB with yubikit on
  Android.
- `git`: git history and sync of a store with JGit and MINA SSHD, isolated from the user's git config. No Compose.
  JGit stays on 7.x, because JGit 8 needs Java 25 bytecode, which Android can't use.
- `app`: what the apps do, without how it looks. No Compose, AWT or `java.smartcardio`.
- `ui`: Compose UI shared by the apps. No `card` or AWT.
- `phone`: what the Android app does, for both Android apps. Kotlin only: the toolchain doesn't merge the manifest or
  `res` of a library, so both apps declare what is here by its full name. Files in `phone/resources` do get into both.
- `androidApp`, `desktopApp`: the application entry points.
- `quick`: the `passkmp` command, in Kotlin/Native for Linux. No dependencies. It finds the socket by the same rules as
  `DesktopPaths` and sends what `ipc/Commands.kt` reads, both in `desktopApp`: change them together.

No module outside `test/` may depend on one in it, except for its own tests. `scripts/check-manifests.py` checks that.

- `test/cardsim`: a software OpenPGP card simulator.
- `test/gitsim`: a git server over SSH, in the test's process. JVM only, so a module that is also for
  Android has it in `test-dependencies@jvm`.
- `test/androidTestApp`: `phone` with a simulated card, and the self-tests. Its manifest, `res` and `proguard-rules.pro`
  are those of `androidApp`: change them together. `scripts/check-manifests.py` fails otherwise, and says what may
  differ.
- `test/phoneServer`: starts the git server of `gitsim` for the self-tests, with a store and a test key.

Default test run: `./kotlin test -p jvm`. For `quick`, it's `./kotlin test -m quick -p linuxX64`. For `scripts`,
it's `python3 -m unittest discover -s scripts/test`. Those test a copy of the files that git knows, so `git add` a new
one first.

- Hardware tests carry `@Tag("hardware")` and `assumeTrue(System.getenv("PASSKMP_HW_TEST") == "1")`.
  `scripts/setup-hw-test-card.sh` turns a spare YubiKey into the test card (it erases that card's OpenPGP keys); a
  person runs it, never an agent.
- gpg-dependent tests carry `@Tag("gpg")` and assume `gpg` is on `PATH`.
- Tests that run the git command line carry `@Tag("git")` and assume `git` is on `PATH`. They run it with a cleared
  environment, and a home directory and config in a temp directory, never the developer's own.
- Tests that open a window carry `@Tag("sway")` and `assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")`. Run them
  with `scripts/ui-session.sh ./kotlin test -p jvm -m <module> --include-tag sway`, which sets it. All of those in
  `desktopApp` need `UI_SESSION_TIMEOUT=240`. `DesktopEndToEndTest` is the whole app, from setup to quitting.
- In those, `xdotool` types only ASCII reliably. After closing a window, wait until it is gone before asking for it again.
- What needs a real YubiKey, or a person, is in `docs/manual-test-desktop.md`, `docs/manual-test-android.md` and
  `docs/android-signing-key.md`. A person does it, never an agent. When a text of a screen changes, look for it there.
- Never use a real key or store in tests, fixtures or docs. Use test keys with
  `uid "pass-kmp test <test@example.invalid>"` and example entry names (`personal/example.com`).

## The Android app

- `scripts/android-selftest.sh [name…]` builds `androidTestApp`, and runs its self-tests on a virtual phone that it
  starts and ends: all of them, or those with a name that has one of the given texts. `--list` gives the names. Set
  `ANDROID_SDK_ROOT` to an SDK with `emulator`, `platform-tools` and a system image for x86_64.
  `SELFTEST_VARIANT=release` tests the release build and looks into that of `androidApp`.
  `SELFTEST_SCREENSHOTS=<directory>` gets the pictures that the tests take with `Screen.screenshot`; look at them after
  changing a screen.
- `scripts/android-session.sh <command…>` runs anything else with such a phone. In it, `android-selftest.sh` uses that
  phone, which saves starting it anew. **Agents use only this phone, and only `androidTestApp` on it.** Never a real
  phone, the developer's virtual one, or `adb kill-server`. Always `adb -s "$ANDROID_SERIAL"`. Never open Chrome or
  another app that asks to accept terms.
- To add a self-test, write a function of `TestPhone`, and name it in the list in `SelfTests.kt`. Each starts as after
  the app was installed, in a process of its own. It finds things by the texts that the user sees. One that ends the
  app needs `isOutside`, and finds nothing of the app in its memory. So does one about the app in the background, as
  Android never takes the process of a self-test for that.
- What a phone does otherwise than a computer is in `LocalDevice` of `ui`: the PIN pad, the request for the key, going
  back, and one thing at a time below 720 dp of width or 480 dp of height, so also when it is turned. The desktop has
  the wide layout at every size. Test a changed screen with `runPhoneTest` and `assertReachable`, also with large
  letters, and turned with a keyboard (`SMALL_TURNED`, `TURNED_KEYBOARD`).
- While the PIN pad or the request for the key is over a screen, Cancel and going back only stop what that is for, with
  `CardAccess.stopUse`, and never touch the screen under it. What can't be stopped then has no Cancel. Whatever begins
  something that may ask for the key says how it is stopped, in `CardAccess.begin` or `PromptSource`.
- `rememberSaveable` is written to the disk by Android: nothing secret in it, nor the name of an entry.
- The simulated key of `androidTestApp` isn't at the phone until something holds it there. A self-test does so with
  `tapKey(…)`, which waits until the app asks for it, and `move(…)`, which can also take it away too soon.
- Self-tests share one git server, so one that pushes must change an entry that no other reads. Android's clipboard
  outlives a test: `setUp` empties it. The phone drops keys now and then: type with `typeAll` what must be complete.
  Where a keyboard must come, close it with `hideKeyboard`, which waits for it, as a late one takes the next `back`;
  `hideKeyboardIfAny` is only for where there may be none.
- For a person, `androidTestApp` has a yellow strip above every `ProtectedActivity`, with buttons that hold the
  simulated key and take it away. It is hidden while a self-test runs. To try the app by hand on a virtual phone: start
  `./kotlin run -m phoneServer -- <empty directory>`, install the app, `adb push` the server's `key.asc` to
  `/sdcard/Android/data/no.rosbach.pass.test/files/`, and `adb reverse tcp:<port> tcp:<port>` for the port in `port`.
  The address of the store is in `url`, and the PIN is 123456.
- Every activity of ours is a `ProtectedActivity`: no screenshots, no windows of other apps over it, and no autofill in
  our own fields. For Compose, `importantForAutofill` alone does nothing. Nothing in the manifests is exported but the
  launcher activity and the autofill service. A field that can have secrets is `Unlearned`, as "Other lines" is.
- YubiKeys are only heard of while an activity of ours is in front: `KeyListener`, which every `ProtectedActivity` has,
  tells `CardSlot`. A virtual phone has neither NFC nor USB, so what can be decided without Android is in `app/src/card`,
  with JVM tests. yubikit logs whole commands, with the PIN, so no app may have a slf4j provider.
- What would be lost if Android ended the app is in `KeepAlive`, and `KeepAliveControl` (both in `app`) decides when the
  service runs and what its notification says. The PIN is only remembered without a limit while that notification shows
  it. Time limits on secrets also go by `TimeWithSleep`, as the usual running time stands still while the phone sleeps,
  and `PhoneApp.catchUp` does what is overdue. No notification, intent or channel has a secret or the name of an entry.
- `PhoneApp.hideSecrets` is for when the *main* activity is left. The end of another activity of ours isn't that.
- What nobody catches is logged by `withoutMessage()`, also on Android. Start work only in coroutines, not in threads of
  your own, as Android logs those with the message.
- To fill in other apps, `PassAutofillService` only offers names, and `FillActivity` does all that needs the user, with
  `FillModel` of `app`. Its answer goes to `callingPackage`, so it ends when the form is said to be of another app,
  and a suggestion's `PendingIntent` only has a number. The one place where a password leaves is `FillActivity.dataset`.
- A fill never fails or waits for getting changes. Only what isn't pushed may hold it up, for at most 10 seconds and
  while the key is there (`FillModel`). A fill that is left asks for nothing any more: `FillModel.leave`.
- `QuickPhase.isElsewhere` tells a prompt of this window from that of another. Say what a prompt is for only when it is
  this window's own.
- `FormReader` only trusts the host that a *field* has itself, never that of the page around it, as a frame of another
  site is within that. `app/test/fill/Forms.kt` has what Android really gives; record more there, rather than guess.
- A login that isn't in the store yet is a `NewLogin` of `app`: a new password in `FillActivity`, or what was typed, in
  `SaveActivity`. Its draft outlives the window. `PhoneApp.newLogins` has all of them, `KeepAlive` follows them, and
  the notification leads back, by `SaveActivity` without a number. Both activities are a `SheetActivity`.
- Nothing is filled in before it is saved, and nothing is said to be saved before that. Whoever changes `NewLogin` must
  keep the draft through every failure. An update always decrypts the entry first, for its `EntryVersion`.
- When it is known whom a password is for, an update never puts it in the entry of another user, or of nobody, without
  `SaveProblem.OtherUser`. An entry that is only a guess is never chosen beforehand, and `SaveProblem.Unsure` asks
  first. Quit asks about every login in `NewLogins.inUse`, one after the other.
- What stays decrypted after a fill is in `KeptSecrets`, which wipes all of it together: the entry for the next page, and
  the password that an update has replaced, in case the site refuses the new one. Add new ones there.
- What was typed goes from `onSaveRequest` to `SaveActivity` through `Handover`, and the intent only has a number.
  Android gives what is typed in `onSaveRequest` alone, never for a fill. It only asks when the *password* isn't what we
  filled in, as that is the only field in `Suggestions.saveInfo`.
- For the self-tests, `NativeFormActivity` and `WebFormActivity` stand for other apps, in a process and in tasks of
  their own. Open them with `openForm`, which gives an empty form each time.
  `FormServer` has their pages. `PhoneApplication.isOurs` says no for them, and only for those of the test app.
- Hosts are only compared as `normalizedHost()` gives them, and which entry belongs to a site is only decided in
  `EntryMatcher`. `scripts/update-fill-data.sh` updates the Public Suffix List and the certificates in `Browsers.kt`.
  Never change either by hand.

## Changing a store

- Every change goes through `PassService`, and in the apps through `StoreSync.change`, which also tells the rest of the
  app about it. What keeps a change and a sync from touching the files at the same time is `StoreHistory.exclusive`, the
  lock of the repository. The mutex in `StoreSync` only keeps syncs apart.
- `StoreHistory.Scope.change` makes the commit first, and the files follow. So after a `GitIoFailure` the change **was
  made**. Nothing ever commits what happens to be in the working tree.
- A change to an entry that exists takes the `EntryVersion` that the user saw.
- Secrets never go to a file, a log or a notification. `DesktopEndToEndTest` searches all of them: add new ones there.

## Kotlin style & errors

See [KEEP-0462: Rich errors](https://github.com/Kotlin/KEEP/blob/main/proposals/KEEP-0462-rich-errors.md).

- **Positional destructuring uses square brackets**: `val [key, value] = pair`, `for ([i, line] in lines.withIndex())`,
  `{ [name, ring] -> … }`. Not parentheses.
- **Kotlin style: idiomatic Kotlin, with expected errors as values, shaped for KEEP-0462 rich errors**
  (`T | E` unions). Every rule below exists so the later migration is mechanical:
  - Expected, recoverable failures are **returned** as `Outcome<T, E>`, never thrown. Value type first, as in
    `T | E`.
  - **Error leaves** are `data class` / `data object` types:
    - no superclass, no generics, never `Throwable`, never nullable inside `Outcome`
    - they implement **only** member-less `sealed interface` *error sets*
    - all are declared in `no.rosbach.pass.core.errors`
  - **Error sets** are member-less `sealed interface`s, each with a KDoc line `Future: typealias X = A | B | C`. A set
    may extend another set, which models alias composition. Handle them with exhaustive `when`, no `else` branch.
  - **Propagation** is `val x = call().ifError { return it.err() }`. This mirrors the KEEP's
    `call().ifError { return it }`.
  - **Chaining** is `map` / `andThen`, standing in for the KEEP's `|.`.
  - **Exceptions remain for:**
    - programmer errors (`require`, `check`, `error`)
    - `CancellationException` (always rethrow; never swallow it in a broad `catch`)
    - truly unexpected bugs
  - **Library exceptions are caught at the boundary** and translated right where we call the library: java.nio
    `IOException` → `StoreIoFailure`, Bouncy Castle `PGPException`/`IOException` on parse → `MalformedMessage`,
    `javax.smartcardio.CardException` → `CardUnavailable`. Catch the narrowest type.
  - **`throwIfError()` is only for tests**, and for what is in `test/`. No other code calls it, in any module.
  - **"Absent" is not an error.** Lookups like `PublicKeyring.resolve` return `T?`.
  - `-Xreturn-value-checker=full` is enabled in `core`/`crypto`/`card`/`git`/`app`, so ignored results are
    warnings. Don't ignore or suppress them.

## Semantic types

Wrap bytes and strings that must not be mixed up in a `value class`:

- `Plaintext`, `Ciphertext` and `Fingerprint` (in `no.rosbach.pass.core.crypto`), and `Pin` (in
  `no.rosbach.pass.crypto.pin`). Pass these between functions, not the `ByteArray`, `CharArray` or `String` inside.
- Unwrap (`.bytes`, `.chars`, `.hex`) only where the content is used: calling Bouncy Castle, file and card I/O, parsing.
- `Plaintext` and `Pin` are secrets that wipe themselves. Their owner closes them, preferably with `use`.
- `==` on a wrapped array compares identity. Compare `.bytes` or `.chars` with `contentEquals`/`assertContentEquals`.
- Raw protocol data (APDUs, TLV, OpenPGP packets) stays `ByteArray`.
