# The guide

All that pass-kmp does, and what to do when something fails. How to get it and what the first start asks is in the
[README](../README.md). What it protects, and what it doesn't, is in [SECURITY.md](./SECURITY.md).

- On the computer: [Sway, hotkeys and starting at login](#sway-hotkeys-and-starting-at-login) ·
  [the PIN](#the-pin) · [the clipboard](#the-clipboard) · [a Debian package](#a-debian-package)
- The store: [the public keys in the store](#the-public-keys-in-the-store) · [keys that expire](#keys-that-expire) ·
  [entries](#entries) · [sync](#sync) · [conflicts](#conflicts) ·
  [keys that you trust, and sharing](#keys-that-you-trust-and-sharing-a-store) · [store health](#store-health) ·
  [an old password](#an-old-password)
- [The phone](#the-phone): building and installing it, filling in, and the PIN there
- The rest: [gpg and pass beside the app](#gpg-and-pass-beside-the-app) ·
  [where the files are](#where-the-files-are) · [removing it](#removing-it) ·
  [when something fails](#when-something-fails) · [macOS and Windows](#macos-and-windows) ·
  [known limits](#known-limits)

**Before you use it for your real store, make a backup**, with the whole history. This makes one that nothing changes
afterwards:

```sh
git clone --mirror "$(pass git remote get-url origin)" ~/pass-backup.git
```

## Sway, hotkeys and starting at login

On Linux, the app was tried on Ubuntu with Sway, and on no other desktop. In Sway's config, this opens the popup with a
key, and has the app ready from login:

```
bindsym $mod+p exec passkmp --quick
exec passkmp --background
```

If Sway doesn't find the command, `~/.local/bin` isn't in its `PATH`. Then write `~/.local/bin/passkmp`.

- `passkmp` opens the main window, `passkmp --quick` the popup, and `passkmp --background` nothing.
- When the app isn't running, the command starts it, and stays for as long as the app runs. Otherwise it returns at
  once.
- **On other desktops**, the settings have a switch, **Start at login**. Set the key for `passkmp --quick` in the
  settings of the desktop. Neither has been tried.
- **The icon in the tray** opens the popup with a click. Its menu has **Open popup**, **Open passkmp**, **Sync now**,
  **Quit**, and, while the PIN is remembered, **Forget PIN**.

Beside the keys in the [README](../README.md#every-day), the popup also takes Ctrl+N and Ctrl+P, or Ctrl+J and Ctrl+K,
to go down and up. The entries that you use most come first.

## The PIN

The app asks for the PIN when it needs the YubiKey, and remembers it until you haven't used it for 15 minutes. The
settings can change that. Only the memory of the app has it.

It is forgotten at once, and the YubiKey is locked, when

- you choose **Forget PIN**, in the tray or in the settings, or quit the app,
- the computer sleeps,
- the session is locked, if logind is told so.

**`swaylock` alone tells nobody**, so the app doesn't notice it. Let your lock key run `loginctl lock-session`, and have
swayidle start swaylock:

```
exec swayidle -w lock 'swaylock -f' before-sleep 'loginctl lock-session'
bindsym $mod+l exec loginctl lock-session
```

If the YubiKey isn't connected then, there is nothing to lock. If something stops the app by force, the YubiKey can stay
unlocked until you unplug it.

**Three wrong PINs block the YubiKey.** The app says how many attempts are left, and never tries a refused one again.

## The clipboard

What you copy is cleared after 45 seconds, and also when the computer sleeps or is locked, and when you quit the app.
The settings can change the time. The app only clears what it has copied itself. If something stops the app by force,
the password stays there.

**Clipboard managers under Sway keep the passwords that you copy**, in their history. The app marks them as secret, but
Sway doesn't pass that on. This shows whether one runs:

```sh
pgrep -af 'wl-paste|cliphist|clipman'
```

Look for `wl-paste --watch`, `cliphist` or `clipman`. If there is one, stop it, or clear its history afterwards.

## A Debian package

In place of `scripts/install-local.sh`, you can build a package for Debian or Ubuntu, on x86-64. It is for the release
that you build it on, or a later one. It also needs `python3`, 3.11 or later, and `dpkg-dev`.

```sh
scripts/package-deb.sh ~/passkmp-package
sudo apt install ~/passkmp-package/passkmp_*.deb
```

The app is then in the menu of the desktop too. It was tried on Ubuntu, but only started with the command, and not from
the menu. If you write a relative path for the package, begin it with `./`. If you have the app in `~/.local` as well,
[remove that one](#removing-it) first, as its `passkmp` may be the one that starts.

## The public keys in the store

The app has no keys from gpg. It takes the public keys from the folder `.gpg-identities` in the store, from all files
that end in `.asc` or `.gpg`. Their names don't matter otherwise. It needs the key of **everybody that a `.gpg-id`
names**. Where one is missing, nothing can be saved, though the setup may go through. The commands in the
[README](../README.md#the-first-start) put them there.

**When gpg exports nothing,** it doesn't have that key, or knows it by another name. Ask whoever has the key for a file
with the public one, and put that in `.gpg-identities`. If nobody uses the key any more, take it out of `.gpg-id`.

**When `.gpg-id` has a form that the app doesn't know.** gpg and pass take more of them than the app does:

| In `.gpg-id` | |
|---|---|
| a fingerprint, 40 digits | works, and is best |
| a long key ID, 16 digits | works |
| an e-mail address | works if the key has it as `Alice <alice@example.com>`. An address without `<` and `>` in the key isn't found. |
| a name, a short key ID of 8 digits, or anything else | isn't found |

Put the fingerprint there in place of what isn't found, or when gpg shows more than one key for a line. It is the long
number that `gpg --show-keys` shows below `pub`. `pass init` writes the file anew, so give the fingerprints of **all**
that are in it, with a space between them. This is for the `.gpg-id` at the top of the store, and for one in the folder
`work`:

```sh
pass init FINGERPRINT
pass init -p work FINGERPRINT OTHER_FINGERPRINT
pass git push
```

It makes the commit itself. When the keys are the same as before, it leaves the entries alone. Otherwise it encrypts
them again, and needs the YubiKey for that.

## Keys that expire

If a key has a date when it expires, the app warns 60 days before: in a notification, and at the top of the main window.
The settings can change the number of days. It warns about the keys of others in the store too.

**When you save to a key that has expired,** the app asks. **Encrypt anyway** does it, and the app doesn't ask again
until it is restarted. **Cancel** saves nothing. What is encrypted already can still be opened.

**When you have renewed a key with gpg, export it again and push it.** The app goes by the file in the store, and warns
until that is new. Renew the subkeys too, as they have dates of their own. Put what `.gpg-id` says about the key in
place of the address:

```sh
cd ~/.password-store
KEY=alice@example.com
gpg --yes --armor --output ".gpg-identities/$KEY.asc" --export "$KEY" &&
gpg --show-keys ".gpg-identities/$KEY.asc" &&
git add .gpg-identities &&
git commit -m 'Renew a public key' &&
git push
```

If gpg says "nothing exported", it doesn't know the key by that. Nothing is committed then, and
`git restore .gpg-identities` brings the old file back.

The new date is after `expires:`. Then sync the app. You needn't trust the key again, as its fingerprint is the same.
With a new key in place of the old one, that is different, see [below](#keys-that-you-trust-and-sharing-a-store).

If the file in the store says that a key was revoked, the app doesn't encrypt to it. Then the store needs a new key.

## Entries

An entry is as `pass` makes it. The first line is the password. The app also knows lines such as `login: alice` and
`url: https://example.com`, for copying and filling in. `username:`, `user:` and `email:` do for the login too.

**Name an entry after its site**, such as `personal/example.com`, or `personal/example.com/alice` when you have several
there. The phone finds the entry for a site by its name alone. The folder at the top is a profile, which you can choose
in the search.

In the main window:

- **New entry**, or Ctrl+N, makes one. **Edit**, **Rename** and **Delete** change the one that you have chosen. Ctrl+S
  saves.
- **Unlock** shows what is in an entry, with the password hidden until you choose **Show**. It is locked again after a
  minute, and when you close or minimise the window.
- Each change is a commit of its own, as `pass` makes them. So the earlier versions stay in the git history.
- If an entry was changed elsewhere while you were editing it, the app asks: **Replace it with mine** or **Discard
  mine**. The version that you replace stays in the git history. To keep both, copy what you need from yours first. If
  the entry was deleted or renamed elsewhere, the choice is **Save as a new entry** or **Discard mine**.

**The generator** makes a password with **Generate**. You choose the length, from 4 to 128, the kinds of characters, how
many of each there must be at least, and which symbols. It remembers what you chose last. It has no rules for single
sites yet.

**Save a new password before you leave the page of the site**, and log in with it once before you close that page.

## Sync

The app has a clone of its own, and gets and sends changes over SSH with the YubiKey.

- **Sync now** does it when you ask. It asks for the PIN if it has to.
- It also syncs by itself, but only when the PIN is remembered and the YubiKey is there: right after a change, and when
  you use the app and the last time is more than 10 minutes ago. It never asks for the PIN then.
- "Synced … ago" and "… commits not pushed yet" say how it stands. **What isn't pushed is only on this device.**
- The app never forces a push. If the history on the server was replaced, it syncs nothing, and says so.

**When something else has changed files in the app's clone**, nothing is synced. **Put the files back** moves the
changed ones to a folder named `set-aside`, beside the clone, and gets the others back. To keep such a change, commit it
with git. The app pushes commits that you make there.

## Conflicts

When two devices have changed the same entry, the sync stops, and nothing is lost. The app never chooses for you.

1. Choose **Choose which to keep**.
2. **Show** opens both versions, with the YubiKey. Take **This device** or **Other device** for each entry.
3. Choose **Keep the chosen versions**. The others stay in the [git history](#an-old-password).

If you aren't sure which password a site takes, try to log in before you choose. When one device has renamed an entry
that the other has changed, the app says what each choice keeps.

## Keys that you trust, and sharing a store

`.gpg-id` in the store says for whom its entries are encrypted, and `.gpg-identities/` has the public keys. Whoever can
push to the repository can change both. So the app has a list of its own: **it only encrypts to keys that you have
trusted**, by their fingerprint. That list is on each device, and never in the store. The settings show it under
**Trusted keys**.

In `.gpg-id`, a fingerprint is best, as nobody else can have the same. [Not all that gpg
takes](#the-public-keys-in-the-store) works in the app.

**To share the store, or a folder of it, with somebody:**

1. Put their public key in `.gpg-identities/`, in a file that ends in `.asc`, and their fingerprint in the `.gpg-id` of
   the folder. Commit and push both. On a computer with `pass`, `pass init` with the fingerprints of all of you, and
   `-p <folder>` for a folder, writes `.gpg-id` and also encrypts the entries that are there again.
2. Sync the app. It says that you haven't trusted the key. Choose **Trust…**, and compare the fingerprint with them, by
   phone or when you meet. Then choose **Trust this key**. Do this on each of your devices.

If the store doesn't have their public key, **Import key…** takes it from a file, for this device only. Until you trust
the key, nothing can be saved where it is needed.

**When `.gpg-id` changes, the app doesn't encrypt old entries again.** Each follows when you edit it, and
[store health](#store-health) lists those that haven't.

**When somebody leaves**, take them out of `.gpg-id`. They can still read all that they could before, as they may have a
copy, and the history has it. So change those passwords at the sites too.

**Only let people push whom you trust.** [SECURITY.md](./SECURITY.md) says what they can do.

### Take back the trust in a key

The app has no button for that yet. On the computer:

1. Quit the app, as it would write its own version over yours.
2. In `~/.local/share/passkmp/settings.json`, delete the line with the fingerprint from the list `trustedKeys`. If it
   was the last one in the list, also delete the comma at the end of the line before it. This is what takes back the
   trust.
3. If there is a file `~/.local/share/passkmp/keys/<fingerprint>.asc`, delete it.

`python3 -m json.tool ~/.local/share/passkmp/settings.json` prints the file if it is still in order. On the phone, the
only way is to uninstall the app and set it up anew. Sync it first.

## Store health

**Settings**, **Store health** lists the entries that something is wrong with. It changes nothing until you say so.

- **Not protected:** old versions of gpg could write entries without protection against tampering. The app doesn't open
  those. Choose **Check** and **Show**, and compare it with what you know. **It looks right** encrypts it anew, with
  protection. **Skip** it if anything looks wrong, as somebody may have changed it.
- **Damaged** and **Not readable:** get an [earlier version](#an-old-password) from the git history.
- **For other recipients:** the entry is encrypted for others than `.gpg-id` says. Edit and save it to change that.
- **Not checked:** the app couldn't look at it.

An entry that somebody has replaced isn't in this list, as the app [can't see
that](./SECURITY.md#what-it-doesnt-protect).

## An old password

All versions of an entry are in the git history. The app can't show that yet, but a computer with `pass` can. Sync the
app first. This lists the changes to an entry, the latest first:

```sh
pass git pull
pass git log --oneline -- personal/example.com.gpg
```

Take the number at the beginning of the line that you want, put it in place of the zeros, and look at the entry as it
was then:

```sh
COMMIT=0000000
pass git show "${COMMIT:?}:personal/example.com.gpg" | gpg -d
```

If that is the right one, this brings all of its lines back:

```sh
pass git checkout "${COMMIT:?}" -- personal/example.com.gpg
pass git commit -m 'Go back to the old password'
pass git push
```

## The phone

The app is named **pass**. It needs Android 13 or later. It was tried on one phone, with Android 17, over NFC and in the
USB port, and with Chrome and Firefox.

**There is no app to download.** Android takes an update only when it is signed with the same key as the app that is
there. So you build the app, and sign it with a key of your own.

### Build and install it

You need a computer with Linux, the [Android SDK](https://developer.android.com/studio) with build-tools and
platform-tools, a JDK, 17 or newer, and `python3`, 3.11 or later. Accept the licences of the SDK, and set both
`ANDROID_HOME` and `ANDROID_SDK_ROOT` to its directory.

1. **Make the key.** [The key that signs the Android app](./android-signing-key.md) has all the steps. It puts the key
   on a YubiKey, and keeps an encrypted backup. **If you lose both, you can never update the app**, only uninstall it.
2. **Have the script accept your key.** The file `packaging/android-certificate` has the SHA-256 of the certificate that
   the developer of this project signs with. While it is there, the script refuses every other key, also yours. Delete
   it, or put the SHA-256 of your own certificate in it. The same document says how, under [Whose key this repository
   expects](./android-signing-key.md#whose-key-this-repository-expects).
3. **Build it,** in the directory of the repository. With the key on a YubiKey:

   ```sh
   PASSKMP_SIGN=piv PASSKMP_SIGN_ALIAS='X.509 Certificate for Digital Signature' scripts/build-apk.sh ~/passkmp-apk
   ```

   With the key in a file, write its path in place of `piv`, and leave out `PASSKMP_SIGN_ALIAS='…'`.
4. **Install it.** Turn on USB debugging on the phone, and connect it. `adb devices` shows its serial number, which goes
   in place of the one here:

   ```sh
   adb devices
   adb -s 0123456789 install --user 0 -r ~/passkmp-apk/passkmp_"$(cat packaging/version)".apk
   ```

   Without `--user 0`, the app also lands in a work profile, if you have one.

**To update it,** run `git pull`, and do 3 and 4 again with the same key. If you have changed
`packaging/android-certificate`, git may want you to commit that first, in your own copy. The phone keeps what it has.

**Uninstalling the app deletes its copy of the store**, and with it all changes that aren't pushed.

### The first start

It asks the same as [on the computer](../README.md#the-first-start). When it wants the YubiKey, hold it to the back of
the phone, or plug it in. If your git server is at home, Android should also ask whether the app may reach devices on
the local network. That has not been tried.

The list has your entries, and a button beside each that copies the password. At the bottom are **Sync** and
**Details**, which says what isn't pushed.

<img src="pictures/phone-list.png" width="270" alt="The list of entries on the phone">

### Fill in logins

1. In the settings of the app, under **Fill passwords in other apps**, choose **Turn on**.
2. **In Chrome:** Settings, **Autofill Services**, **Autofill using another service**. Chrome restarts.
3. **In Firefox:** Settings, **Passwords**. Turn off **Autofill in Firefox**, and choose **Never save** under **Save
   passwords**. Otherwise both offer something.

Then tap the field for the user name or the password. The entry of the site is offered by its name. Tap it, and hold the
YubiKey to the phone.

- **If the right entry isn't offered,** choose **Search in pass…**. The app remembers what you chose for that site. The
  settings list those choices, and **Forget** takes one back.
- **The app asks first** when an entry is only a guess, as in most apps that aren't browsers. It also asks, each time,
  when the page isn't encrypted.
- **When the password is on a page of its own,** choose the entry again there. That takes no second tap of the YubiKey
  if it is soon enough.
- **When a change of this phone isn't pushed yet,** a fill sends it first, for at most 10 seconds. **Fill now** doesn't
  wait.
- Nothing is offered while the phone is locked.

### New passwords

**A new account:** tap the field for the new password, and choose **New password…**. The app suggests a name for the
entry and a password. **Save and fill** saves it first, and then fills it in.

**A new password for an account that you have:** also choose **New password…**. Then look at the button:

- **Update and fill:** the app has chosen an entry, and says which. Look at the name. When you have several logins at
  the site, it may be another than the one that the page shows: the app doesn't compare them. **Save as another** goes
  back to a new entry.
- **Save and fill:** the app isn't sure, and would make a **new** entry. Choose yours below "Or replace the password of
  an entry:" first. The button is then **Update and fill**. If yours isn't there, choose **Cancel**, and change it with
  **Edit** in the app itself.

**Update and fill** saves the new password and fills it in, with the old one if the form asks for that too.

**If the site refuses the new password,** choose **New password…** there again. For 10 minutes, the app still has the
password from before, and asks which one the site wants as the old one. It loses that when the PIN is forgotten, and
when you leave the main window of the app. Then get it from the [git history](#an-old-password).

**When you have typed a login yourself,** Android asks whether to save it. Yes opens the app, with what you typed. If
you leave without saving, a notification leads back to it when you tap it. While the PIN is remembered, that is the one
named **YubiKey PIN remembered**, which then also says "A password isn't saved yet." **Don't swipe that away**, as this
forgets the PIN. Otherwise it is named **Unsaved password**.

### The PIN on the phone

The PIN stays remembered until you swipe the notification **YubiKey PIN remembered** away, or choose **Forget PIN**. If
you turn off "Remember the PIN until you forget it" in the settings, it is forgotten after a time without use, as on the
computer. That is also so when Android doesn't let the app show the notification.

It is also forgotten when Android ends the app, or the phone restarts. If that happens often, look at what the phone's
settings say about the battery use of the app.

### The clipboard on the phone

What you copy is cleared after 45 seconds. While the app is in the background, Android doesn't let it see what is on the
clipboard. So it **clears whatever is there** then, also what you have copied elsewhere since. If the app is stopped by
force, nothing is cleared.

The panel that Android shows after a copy has a button for sharing, which shows the password. No app can prevent that.
Filling in doesn't use the clipboard.

## gpg and pass beside the app

You can go on using `pass`. Both have a clone of their own, and meet at the git host: run `pass git push` after a change
in `pass`, and `pass git pull` after one in the app.

**If the app says that gpg is holding your YubiKey,** run this and try again:

```sh
gpgconf --kill scdaemon
```

gpg takes it back the next time it needs it. To let both use it, put these two lines in `~/.gnupg/scdaemon.conf`, and
run the command once more:

```
disable-ccid
pcsc-shared
```

## Where the files are

On Linux, all is in `~/.local/share/passkmp`, or in `passkmp` in `$XDG_DATA_HOME` if you have set that:

| What | |
|---|---|
| `store/` | the clone of the store |
| `settings.json` | the settings, with the keys that you trust. Nothing in it is secret. |
| `usage.json` | how often you use each entry, by its name |
| `associations.json` | which entry you chose for a site or an app, on the phone |
| `known_hosts` | the keys of the git hosts that you trust |
| `keys/` | public keys that you have imported |
| `set-aside/` | files that something else had changed in the clone |

No password and no PIN is in any of them, but for the entries, which are encrypted. On Android, no other app can read
them, and they aren't in the phone's backup. If `PASSKMP_HOME` is set, the app uses that directory instead.

**To set up the app anew,** quit it, and move that directory away. If you delete it, what wasn't pushed is gone.

## Removing it

Sync first. Then quit the app, and run this:

```sh
rm -r ~/.local/lib/passkmp ~/.local/bin/passkmp
```

For the Debian package it is `sudo apt remove passkmp`. Both leave the [app's files](#where-the-files-are), which you
can delete once all is pushed. Also take the lines out of Sway's config, or turn off **Start at login** before you
remove the app. What the build has downloaded is in `~/.cache/JetBrains/Kotlin` and `~/.konan`, which other Kotlin
projects use too.

On the phone, uninstall the app as any other, after a sync.

Your store at the git host, the YubiKey and your other devices stay as they are.

## When something fails

| What it says | What to do |
|---|---|
| "The store has no key for …" in the setup | Either the public key isn't in the store, or `.gpg-id` names it in a way that the app doesn't know. [The public keys in the store](#the-public-keys-in-the-store) says what to do about both. Push that, choose **Start over**, and give the address again. **Try again** doesn't get anything new from the server. |
| "gpg is holding your YubiKey." | Run `gpgconf --kill scdaemon`, see [above](#gpg-and-pass-beside-the-app). |
| "No smart-card service is running" | `pcscd` is missing: `sudo apt install pcscd`. |
| "No smart-card reader found." | Connect the YubiKey. If it is there, pull it out and connect it again. |
| "The PIN is blocked." | Unblock it with the reset code or the admin PIN, for example with `gpg --card-edit`. |
| "… doesn't accept the SSH key on this YubiKey." | Add the key to your account at the git host. The settings show it under **SSH key of your YubiKey**. |
| "… has another key than before" | Somebody may be between you and the host. Ask whoever runs it, in another way. Only if they have changed the key, quit the app, and delete the line of that host in [`known_hosts`](#where-the-files-are). The app then asks again. |
| "… stopped waiting for the login." | The host gives you about two minutes. Try again, and be quicker with the PIN. |
| "The server's history was replaced" | Find out who did that, and why. Nothing on this device has changed. |
| "This entry was damaged or changed after it was encrypted." | Get an [earlier version](#an-old-password). |
| "This entry isn't protected against tampering" | See [store health](#store-health). |

If a YubiKey wants a touch, it blinks, and the app says so. It gives up after some seconds without one.

**On the phone:**

- *Nothing is offered:* close the keyboard, and tap the field again. Another keyboard may help.
- *Chrome offers its own passwords:* Chrome hasn't been told to use another service, or hasn't restarted.
- *The form stays empty after a fill:* try once more. Android sometimes drops one.
- *"The YubiKey was gone too soon."* Hold it still a little longer. You needn't type the PIN again.
- *The phone doesn't notice the YubiKey:* turn NFC on, and take bank cards out of the case. They also get in the way of
  a YubiKey in the USB port.

If that doesn't help, [open an issue](https://github.com/mapster/pass-kmp/issues). **Leave out passwords, the names of
your entries, and the address of your store.**

## macOS and Windows

**Nobody has used the app on either.** GitHub runs the tests there, builds the packages, and sees that the app starts,
and that is all. If you try it, use a YubiKey and a store that you can do without, and tell how it went. The [manual
test](./manual-test-desktop.md) has parts for both. This is what it should do:

- **Installing:** `scripts/install-local.sh` installs the app on macOS, without the `passkmp` command.
  `scripts/package-macos.sh <directory>` builds a disk image. On Windows,
  `powershell -ExecutionPolicy Bypass -File scripts\package-windows.ps1 <directory>` builds an installer, and needs
  Python 3.11.4 or later and the WiX Toolset. Neither package is signed, so both systems warn about them.
- **A hotkey** opens the popup from any program: ⌥⌘P on macOS, and Ctrl+Alt+P on Windows. The settings can change it or
  turn it off, and say so when the system refuses it. On macOS, the app may take a hotkey from another program without
  notice. There, it is also a place on a US keyboard, so with another layout it can be another letter.
- **The PIN** is forgotten when the computer sleeps, and on Windows when you lock the session. **On macOS, locking the
  screen does that only when the display sleeps too**, or when you switch to another user. Otherwise, use **Forget
  PIN**.
- **Start at login** is a switch in the settings. It doesn't notice when you turn that off in the system's own settings.
- **Names with accents:** on macOS, an entry whose name has an accent as a character of its own, which some programs
  write, can't be used. The app then says that files were changed outside of it. Rename the entry on another system.
- **The files** are in `~/Library/Application Support/passkmp` on macOS, and in `%LOCALAPPDATA%\passkmp` on Windows.

## Known limits

- It is new. It was tried by hand, also with a real store, but not over weeks of use, nor for a whole day on the phone.
- The keys on the YubiKey must be RSA. A YubiKey that wants the PIN hashed (KDF) is refused, and so are messages in
  gpg's newer format (AEAD).
- The address of the store must be one for SSH. HTTPS doesn't work.
- The app makes no one-time codes (TOTP), and has no rules for the passwords of single sites.
- The very first popup after a start can lose the first letters that you type.
- Which entry you chose for a site is remembered on each device by itself, and forgotten when another device renames the
  entry.
- A fill over NFC gets no changes from the server. If you only fill in, open the app now and then.
- On the phone, a YubiKey that stays in the USB port isn't locked when the PIN is forgotten while another app is in
  front.

[The design](./design.md#11-known-limits) has all of them. What may come is in the [wanted
features](./wanted-features.md).
