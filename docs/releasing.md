# Making a release

For the developer of this project. GitHub tests and builds everything, and a key on a YubiKey signs it, here. Whoever
builds the app only for themselves needs [CONTRIBUTING.md](./CONTRIBUTING.md#a-new-library-and-a-new-version) instead.

1. [Raise the version](#1-raise-the-version), and say what is new.
2. [Press the button](#2-press-the-button). GitHub makes a draft, in about half an hour.
3. [Sign the draft](#3-sign-the-draft), with one PIN and four touches.
4. [Look at it, and publish it](#4-publish-it).

## Once, before the first release

- [ ] On GitHub, in the settings of the repository:
  - under **Advanced Security**, turn on private vulnerability reporting, the dependency graph and Dependabot alerts.
  - under **General**, turn on immutable releases, so that nobody can change one that is published.
  - under **Rules**, a rule for the branch `main` and one for the tags `v*`, against deletion and force pushes.
  - under **Actions**, **General**: the token of workflows may only read, unless one asks for more.
- [ ] Log in with an account that may write to the repository: `gh auth login`. No other sees a draft.
- [ ] With the signing YubiKey plugged in, and no other:

  ```sh
  scripts/sign-release.sh --write-key
  ```

  It needs no PIN. It writes `packaging/release-certificate.pem` and `packaging/release-key.pem`, which is what a
  download is checked with. Commit both, and get them on `main`.

**It costs nothing.** In a public repository, GitHub's ordinary machines are free, and the workflows use no others. The
files between the jobs are gone after a day. `scripts/test/test_workflows.py` checks both. In a private repository,
all this would count, and the machines for macOS cost ten times as much as those for Linux.

## 1. Raise the version

In [the four places](./CONTRIBUTING.md#a-new-library-and-a-new-version), and write a part for it in
[changes.md](./changes.md), for the users of the app. The draft shows it. Get
that on `main`. The rules there may want a pull request for it.

**Nothing has to be tried by hand.** When a change might affect what only a person can check, this helps to choose, at
best with the signed files of the draft:

| Changed | Worth trying |
|---|---|
| `card`, `crypto`, the PIN | [Desktop](./manual-test-desktop.md) A5 to A7, [Android](./manual-test-android.md) parts 3 and 4 |
| `git`, or how the store is changed | Desktop A8, and part D up to D8 |
| The Android app, or `ui` | All self-tests: `scripts/android-selftest.sh`, in half an hour, or the button of **Phone** |
| Filling in on the phone | Android 1.6 to 1.8, and part 5 |
| Windows, tray, popup | Desktop A4, A9 and A10 |
| Packaging or signing | Install the `.deb` or the APK over the last version |
| Bouncy Castle, JGit, MINA, yubikit, Compose or Java | The row of what uses it |

## 2. Press the button

On GitHub: **Actions**, **Release**, **Run workflow**, on `main`. Or `gh workflow run release.yml --ref main`. It runs
the tests, but not on macOS, builds all packages, sees that the apps start, and makes a draft. **Of the self-tests of the
Android app, it only runs one.** All of them are for you to start, when that app has changed. It stops when

- **the version is released already**, or **there is a draft of it**. Delete the draft if it isn't wanted any more.
- **there is a newer Java.** Put its version and its checksums in `packaging/java`: `scripts/java.py` says where they
  are.
- **`changes.md` says nothing of the version.**
- **a test fails.** Its log says which. Most get a second try by themselves, and are only a warning if that passes. If
  nothing is wrong with the code, **Re-run failed jobs** tries again.
- **GitHub has no free machine with macOS**, which happens. It asks four times, for 15 minutes each, and the run is red
  after the first, also when there is a draft in the end. If there is none, **Re-run failed jobs**, later the same day,
  as the packages are only kept for a day. After that, press the button anew.

The tests on macOS run after every push to `main`, in **Check**. They don't hold up a release, so look there whether they
passed for this commit.

## 3. Sign the draft

**First look at the commit**, as the signature says that it is yours. Then check out that very commit, with nothing
changed, plug in the signing YubiKey, and no other:

```sh
git switch main && git pull
scripts/sign-release.sh
```

It downloads the files and checks that GitHub built each of them from this commit, on `main`. Then it asks for the PIN
of the PIV application, once. Touch the YubiKey each time it blinks. It signs the Android app, and a list with the
checksum of every file, and uploads both. **It never publishes.** At the end it downloads the draft
again, to check what is there. If it stops halfway, run it again. For a draft that is signed, that only checks it.

Before it asks for the PIN, it refuses

- **an account that may not write**: `gh auth switch`, or log in with the right one.
- **changes that aren't committed.**
- **a draft of another commit.** It names both. Check out the one of the draft, or delete the draft and press the button
  again.
- **missing or unknown files.** Nobody should have added any: look who did, delete the draft, and make another.
- **a file without proof.** Either GitHub couldn't be asked, and trying again helps, or the file isn't what was built.
  **Don't sign then**: delete the draft, and find out how it got there.
- **another YubiKey, or several.** It looks again right before it sends the PIN, both times.
- **a PIN that can't be one**, which costs no attempt.

A wrong PIN costs one attempt, and it stops there. [The key that signs the Android app](./android-signing-key.md) says
more about the PIN, and what to do when the key is lost.

## 4. Publish it

Open the address that the script prints. The draft has eight files. Check them as a user would, as
[SECURITY.md](./SECURITY.md#check-a-download) says, and press **Publish release**. That also makes the tag.

**A published release is never changed.** If something is wrong with it, say so in its text, and release another
version. The signature of the old one stays valid for ever.

## What else runs on GitHub

| Workflow | When | |
|---|---|---|
| `check.yml` | every change | the JVM tests on Linux, macOS and Windows, those of `quick` and the scripts, and the Android app |
| `slow.yml` | by hand, and for a release | the tests that open windows |
| `phone.yml` | by hand, and for a release only one of them | the self-tests of the Android app. On GitHub, the virtual phone sometimes has no home screen, and then those that go there fail |
| `packages.yml` | by hand, and for a release | the packages, which are seen to start |
| `package-macos.yml` | only for `packages.yml` | the package for macOS |
| `release.yml` | the button | all of these but the tests on macOS, and the draft |
| `libraries.yml` | pushes to `main` | tells GitHub which libraries the apps have, for its alerts |
| `java.yml` | on Mondays | fails when there is a newer Java, and GitHub sends a mail |
