# How pass-kmp works, and why

This is for whoever wants to change the app, or to know whether to trust it with their passwords. It says what the app
does, why it does it that way, and which class to look at. The comments there have the details. How to build and test it
is in [CONTRIBUTING.md](./CONTRIBUTING.md). What users should know is in [the guide](./guide.md) and in
[SECURITY.md](./SECURITY.md).

The app opens the store of [pass](https://www.passwordstore.org/), whose key is on a YubiKey. Each entry is a file that
is encrypted to that key, and the store is a git repository that several devices share. The app does the encryption, the
talk with the YubiKey and the sync itself.

## 1. What the app may never do

A change that breaks one of these is wrong, whatever else it brings.

- **Write a secret where it stays.** No password, no other line of an entry and no PIN goes to a file, a log or a
  notification. The names of the entries aren't secret in that sense: they are file names in the store, as with `pass`,
  and the app also notes how often each is used, and where it was filled in. On Android, no notification has one, as
  others may see the phone.
- **Have a private key.** Those stay on the YubiKey. A file with a secret key is refused when a key is imported
  (`LocalKeys`).
- **Change the keys on a YubiKey.** The app has no command for making, moving or deleting one (`OpenPgpCard`).
- **Encrypt to somebody whom the user hasn't trusted**, or to a key that is revoked in the store as it is now, see
  section 5. A key that has expired there is only used after a question (`PassEncryptor`).
- **Open an entry without protection against tampering**, except to show it for a repair that the user has asked for
  (`PassDecryptor`, `StoreHealth`).
- **Force a push, or change what has been pushed** (`GitSync`).
- **Log in to a git host whose key the user hasn't accepted** (`KnownHosts`). GitHub's keys are built in.
- **Fill in a password that the user hasn't chosen**, or say that one is saved before it is (`FillModel`, `NewLogin`).
- **Let others look on.** On Android, no window of the app can be seen in a screenshot or among the recent apps, or be
  covered by another app's (`ProtectedActivity`).

## 2. The parts

**On the computer** there is one app, `desktopApp`, which stays when its windows are closed. It has the tray icon, the
main window, and the popup for a quick search. It stays since the PIN can only be remembered by something that runs, and
so that the popup opens at once.

The `passkmp` command (`quick`) is small and separate, as starting Java for each press of a key would take too long. It
tells the app that runs to open a window, through a socket, and ends. When none runs, it becomes the app. A lock makes
sure that there is only one (`SingleInstance`), as two would each remember a PIN and change the same files.

**On the phone** there is also one app, in one process:

- `MainActivity` has the same as the main window. It shares its screens with the desktop (`ui`), and all that they do
  (`app`).
- `PassAutofillService` offers names of entries when another app shows a login form. `FillActivity` and `SaveActivity`
  are the small windows over that app, where the user gives the PIN and the key.
- `KeepAliveService` keeps the process alive while the PIN is remembered, a draft isn't saved, or something copied is
  still to be cleared. Its notification says which. Swiping it away forgets the PIN, or clears the clipboard if it is
  there for that. It never touches a draft.

Which module has what is in [CONTRIBUTING.md](./CONTRIBUTING.md#where-things-are).

## 3. The store

The format is that of `pass`, so both can use the same store, and nobody is tied to this app. An entry is `<name>.gpg`.
Its first line is the password, and the others are what the user likes. The app knows lines such as `login: alice` and
`url: https://example.com`. An edit keeps every byte that wasn't edited (`Entry`).

**Its own clone.** The app has a clone of its own, and never touches `~/.password-store`. So `pass` can be used next to
it, and neither finds the other's half-made changes.

**Who can read an entry** is in the file `.gpg-id` that is nearest above it, as with `pass` (`PasswordStore`). The
public keys come from `.gpg-identities/` in the store, or from a file that the user imports.

**Trusted keys** are the app's own addition. Both `.gpg-id` and `.gpg-identities/` are in the repository, so whoever can
push could put a key of their own there, and get to read all that is saved afterwards. So the app only encrypts to keys
that the user has accepted by their fingerprint. That list is on the device, and never in the repository. When a key in
`.gpg-id` isn't on it, saving fails and says why, rather than leaving somebody out. `pass` can have `.gpg-id` signed
instead. The app neither checks nor makes such signatures.

**Names that differ only in case**, as `Example.com` and `example.com`, are two files on Linux and one on macOS and
Windows. There, one would silently replace the other. So the app refuses to make the second one, on every system
(`findSimilar`). It does the same for letters that Unicode can write in two ways.

## 4. Changes and sync

**The commit comes first, and the files follow** (`OwnChange`, `InterruptedIntegration`). A change is made as a commit
from the last commit and what is to change, and recorded. Then the files and the branch are brought there. If the app is
stopped on the way, the next start finishes it. The other way around, a crash could leave a new password in a file that
git knows nothing of, and the next sync couldn't tell it from a change by something else. The app also never commits
"whatever is in the folder". So a folder that was wiped by accident can't become deletions on all devices.

**A change is for the version that the user saw** (`EntryVersion`). If a sync has brought another one meanwhile, the
save is refused, and the user decides.

**Two versions of an entry are never merged for the user** (`Integrator`). Changes to different entries go together
without a question. But when an entry was changed on both sides, the sync stops with everything as it was, and the user
sees both versions and chooses. Entries are encrypted, so git can't merge them by line, and picking the newest could
throw away the only password that a site accepts. The version that isn't chosen stays in the history.

**History isn't rewritten** (`GitSync`). Commits that aren't pushed yet are put on top of those from the host, or merged
when that would lose something. What was pushed stays as it is. The app never forces a push, and pushes only if the host
still has what it fetched. If the host's history was rewritten, the sync stops and says so. The history is the backup:
every password that was ever saved is in it, also after a wrong choice.

**Files that something else has changed** stop a sync before it begins. The app can put the files back. It first moves
the changed ones to a folder beside the store, and deletes none (`OutsideChanges`). Whoever wants to keep such a change
commits it with git, and the app pushes that commit.

**A sync in the background** only runs when the PIN is remembered and the YubiKey is there. It never asks for anything
(`StoreSync.inBackground`).

## 5. What is never believed

### The git host

Whoever runs the host, or can push to the repository, is taken for a possible attacker. What they **can't** do:

- read an entry, as they have no private key.
- have new passwords encrypted to a key that the user hasn't trusted. With one in `.gpg-id`, saving fails.
- change a byte in an encrypted entry unnoticed. The app refuses what fails the integrity check, and looks at nothing in
  it before that is over (`PassDecryptor`). It also refuses entries that have no such check, as old versions of gpg made
  them.
- take the place of another host. Its key is compared with the one that the user has accepted, before the YubiKey signs
  anything (`SshConnection`). The app has no way to accept a changed key.
- reach files outside the store, or run anything: links become plain files, and there are no hooks and no filters
  (`GitStoreRepository`).

What they **can** do:

- **Replace an entry**, by an older version of it, by another entry, or by one that they have made. Encrypting to
  somebody only takes their public key, and that is in the repository. **`pass` doesn't sign entries, and neither does
  this app.** The integrity check only shows that a message is as it was made, not who made it. So the app opens such an
  entry as any other, and nothing warns of it. Only the history shows the change, as a commit that none of you made, and
  the name in a commit can be anyone's.
- delete entries, or keep back changes. A deletion is in the history too.
- see the names of the entries, when each was changed, and to whom they are encrypted.
- **Undo that a key was revoked**, by putting back its file in `.gpg-identities/` from before that. The app goes by the
  file that is there now, and remembers no revocation that it has seen. So it encrypts to that key again, if the user
  has trusted it. The same goes for when a key expires. Only a key that was imported on this device keeps what the
  imported file said.
- **Choose to whom passwords are encrypted from then on**, among the keys that the user has trusted, by changing
  `.gpg-id`. They can add such a key, or leave one out, also the user's own. Saving doesn't warn of that. A rename to
  where `.gpg-id` names other keys is refused, and entries that are there stay as they are. Store health lists those
  that are for others than `.gpg-id` says. If `.gpg-id` is gone, or names a key that isn't found, saving fails.

So use a repository that only you, or those you share the store with, can push to.

### A public key

An address in a key is only text that somebody wrote. An e-mail address in `.gpg-id` matches a key only when that key
has signed the address as its own. The same goes for its subkeys, when it expires, and whether it is revoked: only what
the key itself has signed counts (`KeyInspector`). That doesn't show *who* has the key, so the user compares the
fingerprint. Nor does it show that the file is the newest one, see what the git host can do.

### A web page or an app

- **Which site a page is of** is only believed from known browsers. Any app can say that it shows `example.com`. A
  browser is known by its name and its certificate, as anyone can take the name (`Browsers`). For all others, the user
  is asked.
- **On a page, each field must say its own site.** A page can contain a frame of another site. A field that says none is
  left out, whatever is around it (`FormReader`).
- **An answer goes only to the app whose form it is.** The other app has the offer too, and could start `FillActivity`
  with a form that isn't its own. So that is compared with who Android says is asking.
- **A page that isn't encrypted** can be read and changed on the way. Before an entry is filled in there, the user is
  asked each time. The window for a new password only warns, and doesn't ask: saving fills it in.

### Another program on the computer

- The socket of the app takes two words, which open a window. Nothing can be read or copied through it, and only the
  same user can connect (`CommandServer`).
- The app reads neither the user's git and SSH settings nor their environment for git, so nothing in there can make it
  run something (`GitEnvironment`, `SshConnection`).
- **That is where it ends.** A program that runs as the same user can read the clipboard, and on many systems also what
  is typed, or the memory of the app. And while the YubiKey is unlocked, every program that reaches it can use it. The
  app can't prevent that. A YubiKey that wants a touch for each use does help.

## 6. The PIN and the YubiKey

**The PIN comes first, and then the YubiKey** (`CardSession`). On a phone, a key that is held to it is there for a
moment only, and not while somebody types. So the app asks for the PIN, then for one tap, and does all it has to in
that. If the key was gone too soon, the next tap goes on, without the PIN.

**An attempt is precious**, as three wrong PINs block the YubiKey. So:

- before the PIN is sent, the app reads how many attempts are left, and whether the YubiKey has the key that is needed.
- a PIN that was refused is wiped, and never sent again. If the YubiKey was lost before it answered, its count of
  attempts tells whether the PIN was wrong.
- **a remembered PIN is only for the YubiKey that accepted it**, by its serial number (`CachingPinProvider`). For
  another one, the user is asked, also when it has the same keys. If a YubiKey tells no serial number, its PIN isn't
  remembered.

**The PIN is forgotten**

- after 15 minutes without use on a computer, or as the settings say. What goes on in the background doesn't count as
  use.
- on a phone, when the user swipes the notification away. The PIN stays until then, as nobody wants to type it for each
  login, but only while the notification can show it. Otherwise, or if the user prefers that, a time limit holds there
  too (`KeepAlive`).
- when the computer sleeps, or logind says that the session is locked (`DbusSleepWatcher`). macOS and Windows have their
  own (`watchAway`), which nobody has tried.
- with Forget PIN, when the app ends, and when another YubiKey is chosen.

**The YubiKey is locked with that** (`OpenPgpCard.lock`). A YubiKey stays unlocked by itself until it is unplugged, for
every program. From firmware 5.6 there is a command for locking it. An older one is reset, as if it were unplugged for a
moment. This happens as soon as the YubiKey is free. If it isn't there then, there is nothing to lock. When the app
ends, it only locks a YubiKey that has accepted a PIN from it, and waits 2 seconds at most (`PassApp.close`). An app
that is killed locks nothing, and the YubiKey can stay unlocked until it is unplugged.

**With gpg.** The app shares the YubiKey with others. gpg doesn't, unless it is told to. The app then says so, and what
to run. It never ends gpg's processes itself.

## 7. What is in memory, and for how long

| What | Until | Class |
|---|---|---|
| The PIN | see above | `CachingPinProvider` |
| An entry that is open in the main window | 60 seconds, or the window is left | `Browser` |
| A version in a conflict, or an entry that is being repaired | the same | `ConflictResolver`, `StoreHealth` |
| An entry that is copied | it is copied | `EntryCopier` |
| The clipboard | 45 seconds, or as the settings say | `SecretClipboard` |
| An entry whose user name was filled in, for the password on the next page | 2 minutes, one more fill, or the PIN is forgotten | `JustFilled` |
| A password that was just replaced, see section 9 | 10 minutes, or the PIN is forgotten | `JustReplaced` |
| A login typed in another app, until `SaveActivity` has it | 1 minute | `TypedLogin` |
| An entry that is opened to update its password | it is saved, or that fails. While the app asks something about it, there is no time limit, until the user answers or leaves | `NewLogin` |
| A draft of an entry | it is saved or discarded, or the app ends | `EntryEditor`, `NewLogin` |

- The window is left when it is closed or minimised, or on the phone when the user goes to another app.
- The clipboard is only cleared if it still has what the app copied. But on a phone, while the app is in the background,
  Android doesn't let it see whose text is there, so it clears whatever there is. The clipboard is also cleared when the
  app ends, unless it is stopped by force, and when a computer sleeps or is locked.
- What is kept after a fill also goes when the user leaves the main window of the app (`KeptSecrets`).
- When the computer sleeps or is locked, all of this goes but the draft. That is only hidden, as its password may
  already be in use at a site, and losing it would be worse.
- The limits count the time that the device sleeps too. What is overdue is done when it wakes.
- The PIN and passwords are held in arrays that are overwritten afterwards. **The other lines of an entry are ordinary
  text, which Java can't wipe.** So is what the clipboard and Android are given, and what is typed in some fields. It is
  gone when Java needs the room. The comments about "String exposure" say where.
- The system may write memory to the disk, when it runs short or hibernates. Only an encrypted disk helps against that.

## 8. Which entry belongs to a site

`EntryMatcher` decides that by the **names** of the entries alone. Looking inside would take the YubiKey for each. So an
entry is best called after its site, as `personal/example.com` or `personal/example.com/alice`.

From most to least certain, an entry is offered since

1. the user has chosen it there before. That is remembered on this device, for exactly that site, or for that app with
   its certificate (`Associations`).
2. it is named after the site, or the site is under it: `example.com` for `login.example.com`.
3. it is named after another host of the same domain, as `login.example.com` for `www.example.com`. Where a domain ends
   is in the Public Suffix List. `alice.github.io` and `bob.github.io` belong to different people, and the list knows
   that.
4. it may be the one that is meant. That is a guess, and **the user is asked** whether it is right. A yes is remembered,
   unless it is for an app that can't be told from others.

It is only a guess when

- it is for an app. `com.example.app` is only a name that somebody gave it.
- the app isn't a known browser, but says which site it shows.
- the name can be meant in two ways. Many names and file endings are also ends of domains, so
  `personal/example.com/jane.kim` can be a person's login or another site. `personal/example.com/alice.smith` is
  certain, as no domain ends in `smith`.
- the folder at the top looks like a site. That is usually a profile, as `personal`. So in a store without profiles,
  `example.com/alice` is a guess until the user has said yes once.
- the name is one word, as `wifi`. In a strange network, any computer can be called that.

Hosts are compared in one form only, `normalizedHost`, so that no two spellings of a name pass for different sites, or
the other way around.

## 9. Filling in and saving on the phone

**Nothing is decrypted to make an offer.** `PassAutofillService` gives Android the names of entries, and nothing on a
locked phone. The other app takes part in showing the offer, so what goes with it is only a random number (`Offers`).
When the user takes one, `FillActivity` reads the form again, asks for the PIN if it has to, and for the key. Apart from
the clipboard, that is the only place where a password leaves the app.

**No fill waits for the git host to get changes.** That would make each one slower, and stop them all without a network.
Only changes that were made on this phone and aren't pushed may hold one up, for at most 10 seconds and while the key is
there (`Sending`). Until they are pushed, this phone is the only place that has them.

**A new password is saved before it is filled in** (`NewLogin`). A site takes a password at once. If the app filled it
in first and then failed to save, the account would have a password that nobody knows. The other way around, there
is usually no more than an entry with a password that the site hasn't taken, and the one from before is in the history.
It is worse when `.gpg-id` leaves out the user's own key. Then the password is saved and filled in, and they can't open
it, see [what whoever can push can do](#the-git-host).

- Making an entry needs neither PIN nor key, only the public keys. An update opens the entry first, to change only the
  password in it.
- An update asks first when the entry is only a guess. It also does when the user has typed whom the password is for, in
  the other app or in our window, and the entry is for another user, or doesn't say for whom. The user name that a form
  shows when a new password is made isn't compared.
- Sites refuse new passwords for being too long, or for a symbol. They then want the old one again. So it is kept for 10
  minutes.
- When the user has typed a login by hand, Android asks whether to save it. The app then shows it as a draft.

## 10. The tools

**No gpg, git or ssh.** A phone has none of them. On a computer they would come with the user's own settings, hooks and
agents, and gpg keeps the YubiKey for itself. With libraries, the app does the same everywhere: Bouncy Castle for
OpenPGP, JGit for git, and Apache MINA SSHD for SSH. The formats are the usual ones, and tests compare with the real gpg
and git.

**JGit stays on 7.x.** JGit 8 needs Java 25, in a form that Android can't run. Even 7.x uses functions that Android only
has from version 13 on, which is why the app needs that.

**Errors are values** (`Outcome`). A wrong PIN, a lost card or a conflict isn't a surprise, but something that a screen
has to show. As return values, they are part of what a function says about itself, and the compiler finds the screen
that has forgotten one. They are made so that they can become Kotlin's own union types for errors, once those are there.
Exceptions are for faults in the program. Their messages could have something secret, so they are logged without
(`withoutMessage`).

**The release for Android isn't optimised**, only made smaller. Optimising it took more than 9 minutes for each build.
The names in it are as in the source, as the source is public, and an error in the log then says where it was.

**The tests have a simulated card** (`test/cardsim`). It answers the same commands as a YubiKey, with real keys. A real
one needs a person, and blocks after three wrong PINs, which is just what must be tested. In the same way, `test/gitsim`
is a git server over SSH. What only a real YubiKey can show is in the manual tests for the
[desktop](./manual-test-desktop.md) and for [Android](./manual-test-android.md).

## 11. Known limits

**Of the YubiKey and the keys**

- The keys on the YubiKey must be RSA.
- Two newer things are refused: messages with AEAD, which gpg 2.4 can make for keys that ask for it, and a YubiKey that
  wants the PIN hashed (KDF).
- Trust is in a key, not in one of its addresses. Somebody whose key you trust can put your friend's address in their
  own key, and be taken for that friend in `.gpg-id`. With fingerprints there, that can't happen.
- The app can't take back the trust in a key. [The guide](./guide.md#take-back-the-trust-in-a-key) says how to do
  that by hand.
- On Android, a YubiKey that stays in the USB port isn't locked when the PIN is forgotten while the app isn't in front.
- An NFC card in the case of the phone hides a YubiKey in its USB port.

**Of the store**

- When `.gpg-id` changes, the entries that are there aren't encrypted again. Each one follows when it is edited. Store
  health lists them. It also lists a new entry that was made just when `.gpg-id` was changed elsewhere.
- When an entry was renamed on one device and edited on another, the app doesn't combine the two. It says what each
  choice keeps.
- A rename that only changes the case takes two.
- `.gitattributes` that change line endings can stop a sync, and nothing is saved in a git submodule.
- One-time passwords (TOTP) aren't made.
- A sync gives up when logging in to the host takes more than 120 seconds, also when the user is typing the PIN.

**Of the desktop**

- `swaylock` alone tells nobody that it locks the screen, so the PIN stays. `loginctl lock-session` does tell.
- **Clipboard managers under Sway keep passwords.** The app marks them as secret, but Sway doesn't pass that on.
- The very first popup after a start can lose the first letters that are typed.
- **Nobody has used the app on macOS or Windows.** GitHub runs the JVM tests there, and sees that the packaged app
  starts. The hotkeys, what happens with sleep, and a real YubiKey were never tried.
- On macOS, Java gives a name with an accent as a character of its own in another form than git has it. So such an entry
  counts as changed from outside. On Windows, JGit may leave an old pack until a later tidying, as it still has it open.
- On Linux, it has been tried on Ubuntu with Sway, and on no other desktop.

**Of Android**

- One phone has been tried, with Android 17, and only Chrome and Firefox.
- Fills over NFC get no changes from the host. Who only fills in, and never opens the app, gets them late.
- An entry such as `personal/google/jane.kim` is offered at `jane.kim`. Its name shows before it is taken.
- Which entry was chosen for a site is remembered on each device by itself, and forgotten when another device renames
  the entry.
- Nothing is offered at a site whose address is an IPv6 address.
- When the app is stopped by force, what was copied stays on the clipboard.
- The panel that Android shows after a copy has a button for sharing, which shows the password. No app can prevent that.
- When Android gets new settings for autofill, it can drop a fill. The form stays empty, and a second try works.
