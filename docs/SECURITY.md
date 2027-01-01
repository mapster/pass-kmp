# Security

What pass-kmp protects, what it doesn't, and how to report a hole. How it does that, and why, is in
[the design](./design.md#5-what-is-never-believed).

**Nobody outside the project has reviewed the security of this app.** Most of the code was written by AI agents
(Claude), directed and tested by its author. Keep a backup of your store.

## What it protects

- **The private keys stay on the YubiKey.** The YubiKey itself does what needs them. The app has no command for making,
  replacing or deleting a key there, and refuses a file with a secret key when you import a public one.
- **The app writes no password and no PIN to a file, a log or a notification.** Entries are only written encrypted. When
  the app fails in a way that it didn't expect, it logs that without the message, which could have something from an
  entry. On the phone there is an exception, which the app can't prevent: if a library fails in a thread of its own,
  Android logs the whole message. The names of entries are another matter, see [below](#what-it-doesnt-protect).
- **Whoever controls the git host can't read your entries**, and can't have new ones encrypted to a key that you haven't
  trusted. That list of keys is only on your device. Nor can they change a part of an entry unnoticed: the app refuses
  one that was damaged or changed after it was encrypted. They can replace a whole entry, though.
- **Nobody can take the place of your git host unnoticed**, once you have accepted its key. If the host shows another
  one, the app stops before it logs in, and has no button for accepting it. The keys of GitHub are built in. For any
  other host, compare the fingerprint the first time.
- **On the phone, the app fills in only a login that you have chosen or made there**, and only in the app whose form it
  is. It offers entries by the site that the browser names, and only believes that from browsers that it knows by their
  certificate. Fields of another site within the page are left out. It asks you when it isn't sure that an entry belongs
  there, and each time when the page isn't encrypted. A window for a new password only warns of such a page. **In the
  search, you can choose any entry for any site.** The app doesn't warn you that it is for another site, and may offer
  it there from then on.
- **On the phone, the windows of the app** can't be seen in screenshots or among the recent apps, and no other app can
  put something over them. Nothing is offered for filling in while the phone is locked.
- **The PIN is forgotten** at some time, and the app then also locks the YubiKey, if it can reach it. On the computer,
  that is after 15 minutes without use. **On the phone, there is no limit, unless you set one**: the PIN stays until you
  swipe its notification away. [Until then, nobody needs the PIN](#what-it-doesnt-protect). The guide has the details
  for [the computer](./guide.md#the-pin) and for [the phone](./guide.md#the-pin-on-the-phone).

## What it doesn't protect

**Entries aren't signed**, as in `pass`. Encrypting something to you only takes your public key, and that is in the
repository. So whoever controls the git host, or may push to it, can

- **put another entry, or an older one, in place of one of yours**, with a password or an address that they chose. The
  app opens it as any other, and nothing warns you. It shows only in the git history, as a commit that none of you made.
  The name in a commit can be anyone's.
- delete entries, or keep changes from you.
- read the names of the entries, which aren't encrypted, and see when each was changed and for whom it is encrypted.
- **choose among the keys that you have trusted**, by changing `.gpg-id`. They can add one of those keys to a folder, or
  leave yours out. The app doesn't warn you when you save there. [Store health](./guide.md#store-health) lists the
  entries that are encrypted for others than `.gpg-id` says.
- **undo that a key was revoked, or was given a date when it expires**, by putting back an older file of that key in
  `.gpg-identities/`. If you have trusted the key, the app encrypts to it again.

**So use a repository that only you can push to**, or those whom you share the store with.

It also doesn't help against

- **programs that run as you.** They can read the clipboard, and often the memory of the app and what you type. While
  the YubiKey is unlocked, they can use it too. A YubiKey that wants a touch for each use makes that harder.
- **a phone or a computer that somebody has taken over.**
- **clipboard managers** that keep what is copied. Sway doesn't tell them that it is a password. See
  [the guide](./guide.md#the-clipboard).
- **someone who has both the YubiKey and the PIN.**
- **someone who has the YubiKey and your unlocked computer or phone, while the PIN is remembered.** They don't need the
  PIN.
  - On the computer, that is until 15 minutes after the last use, or as the settings say. **Forget PIN**, quitting the
    app, sleep, and locking the session end it at once. **`swaylock` alone doesn't**, see [the
    guide](./guide.md#the-pin).
  - On the phone, it is without a limit. Swiping the notification away, **Forget PIN**, and a restart end it, and
    so does Android when it ends the app. **Locking the phone doesn't.** The settings can turn on a limit.

  So take the YubiKey with you.
- **someone who can read the disk of your computer.** The names of the entries are there, with how often you use each,
  and in the log if there is an error about one. The system may also write memory to the disk, when it runs short or
  hibernates, and a password can be in that. Encrypt the disk.

On the computer, a notification says which entry you have copied, by its name. On the phone, no notification has the
name of an entry. One about a key that expires says whose key it is, as `.gpg-id` does.

After a fill, the password is with the browser or the app that you filled it in to. pass-kmp can't take it back.

## Whom it talks to

**Only the git host of your store**, over SSH. For that, it looks up the address of the host, as every program does. It
sends nothing to its author or anybody else, and doesn't look for new versions.

This is about the app. Building it downloads the build tool, Java and the libraries.

## Check a download

Each release has a list of the SHA-256 of its files, `SHA256SUMS`, and a signature of that list, `SHA256SUMS.sig`. The
key is on a YubiKey of the developer, and also signs the Android app. Take the public key from this repository, and not
from the release:

```sh
curl -fsSLO https://raw.githubusercontent.com/mapster/pass-kmp/main/packaging/release-key.pem &&
openssl dgst -sha256 -verify release-key.pem -signature SHA256SUMS.sig SHA256SUMS &&
sha256sum --check --ignore-missing SHA256SUMS
```

**It must say `Verified OK`.** Otherwise it stops there, and the files aren't ours. Then it says `OK` after each file
that you have. The SHA-256 of the certificate, which `apksigner verify --print-certs` prints for the APK, is

```text
2e821a7d88d41e97b09ca9aa94bb1a8d8adf526cae016d08663956a5adacb0ac
```

**What it says** is that the developer released this file, and that GitHub built it from the source in this repository.
The developer's computer checks that before it signs. **What it doesn't say** is that somebody has looked into the file.
Whoever controls GitHub, its machines, or a library that the app is built with, could change what is signed. An old
release stays signed for ever, also when a hole was found in it, so look which version you take.

## Report a hole

**In private, at <https://github.com/mapster/pass-kmp/security/advisories/new>**, and not as an issue, which everybody
can read. Write

- what somebody could do with it, and what they need for that,
- how to see it, step by step, if you can,
- the version, as the settings show it under **About**, and the system.

**Leave out real passwords, names of entries, and addresses of stores.** An example with `personal/example.com` does as
well.

Only the newest version gets fixes. Nothing is promised about when you get an answer, or when a fix is there.
