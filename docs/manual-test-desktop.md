# Manual test of the desktop app

What only a person with a YubiKey can check. It is for whoever makes a release, and for anyone who wants to try the app
with a YubiKey of their own. Everything else has automated tests. **Tick the boxes in a copy of this file**, so that
they are empty here for the next one.

- **Part A uses the test YubiKey** and a test repository. Its files are all in `~/passkmp-test`.
- **Part B uses your real YubiKey** and your real store, which it only reads.
- **Part C is for macOS**, where nothing has been tried yet.
- **Part D changes a store**: the test repository first, and then your real one. It ends with macOS and Windows, where
  nothing has been tried either.

**The test YubiKey** is a spare one, whose keys may be erased. If you have none, you can't do part A, nor D1 to D9. Then
don't let the app change your real store without a backup. Do part B, and then these of part D:

- of D1, only the block that makes `~/passkmp-versions.sh`, without its last line, which is for the test store.
- D10 from its second point on, which begins with the backup. Then D11.

On Ubuntu with Sway, parts A and B and D1 to D10 have been done with a YubiKey 4 and a YubiKey 5, but not the days of
use in B3 and D11.

Rules that keep this safe:

- Have only one YubiKey plugged in at a time: the test one in part A, the real one in part B.
- The only thing here that erases keys on a YubiKey is `scripts/setup-hw-test-card.sh`, in A1. Run it once for a test
  YubiKey, and never while another one is plugged in.
- Never choose the touch policy `fixed` in A7. It can't be turned off again.
- If the app says "1 attempt left before the PIN is blocked", stop, and check which YubiKey is plugged in.

When something differs and the text here doesn't help, note the step, what the window said, and what the app printed in
its terminal. The app prints no passwords, PINs or logins.

## Part A: the test YubiKey

Run the commands in bash or zsh, each block as a whole. Once A1 is done, a block that works on the test starts with
`source ~/passkmp-test/env`, so it can be pasted in any terminal, and does nothing outside `~/passkmp-test` when a step of
it fails. `scripts/` is in the root of this repository.

### A1. Preparations

- [ ] Unplug your real YubiKey, and plug in the test one. `ykman list` shows one line, with the test key's serial number.
- [ ] `ls ~/pass-kmp-hw-test` shows `test.asc` and `hw-test.env`. They are made when the test YubiKey is set up.
  - *If they aren't there*, as the first time: run `scripts/setup-hw-test-card.sh`. **It erases the OpenPGP keys of the
    YubiKey that is plugged in**, and asks first. Afterwards the PIN is `123456` and the admin PIN `12345678`.
- [ ] Make the directory for this test, and a file with its settings, with this block:

```sh
mkdir ~/passkmp-test && mkdir -m 700 ~/passkmp-test/gnupg &&
printf 'disable-ccid\npcsc-shared\n' > ~/passkmp-test/gnupg/scdaemon.conf &&
echo enable-ssh-support > ~/passkmp-test/gnupg/gpg-agent.conf &&
cat > ~/passkmp-test/env <<'END'
export PASSKMP_HOME="$HOME/passkmp-test/app"
export GNUPGHOME="$HOME/passkmp-test/gnupg"
export GPG_TTY="$(tty)"
gpgconf --launch gpg-agent
gpg-connect-agent updatestartuptty /bye > /dev/null
export GIT_SSH_COMMAND="ssh -F /dev/null -o IdentityAgent=$(gpgconf --list-dirs agent-ssh-socket)"
KEY="$(gpg --with-colons --show-keys ~/pass-kmp-hw-test/test.asc | awk -F: '/^fpr:/ {print $10; exit}')"
add() {
    mkdir -p "$(dirname "$HOME/passkmp-test/other/$1")" &&
    printf '%s\nlogin: alice\nurl: https://example.com\n' "$2" |
        gpg --batch --yes --trust-model always -r "$KEY" -o "$HOME/passkmp-test/other/$1.gpg" -e
}
END
```

- If `mkdir` says that the directory exists, nothing was changed. Look at what is in it: it may be from an earlier round.
- The file keeps the app, gpg and git away from your own setup. `add` makes an entry in the test repository.

Then:

- [ ] Open **two terminals**, one for the app and one for commands. When you type a command of your own in one of them, run
  `source ~/passkmp-test/env` there first.
- [ ] In the terminal for commands, let this gpg know the test key:

  ```sh
  source ~/passkmp-test/env && gpg --import ~/pass-kmp-hw-test/test.asc && gpg --card-status
  ```

  The last lines name `pass-kmp test <test@example.invalid>`.
  - *If gpg can't open the card:* your normal gpg may hold it. Run `env -u GNUPGHOME gpgconf --kill scdaemon`, which only
    makes that gpg let go, and try again.
- [ ] Install to the test directory, from the root of this repository. It takes a minute or two.

  ```sh
  scripts/install-local.sh ~/passkmp-test/install
  ```

### A2. The test repository

You need a private test repository, empty or used for this before, which accepts the test YubiKey's SSH key with write
access. This shows the key, if you must add it to the host as a deploy key:

```sh
source ~/passkmp-test/env && SSH_AUTH_SOCK="$(gpgconf --list-dirs agent-ssh-socket)" ssh-add -L
```

- [ ] Clone it as "another device". Use your repository's address in the first line.

  ```sh
  source ~/passkmp-test/env && git clone git@github.com:OWNER/TEST-STORE.git ~/passkmp-test/other &&
  cd ~/passkmp-test/other &&
  git config user.name 'pass-kmp test' && git config user.email test@example.invalid &&
  git config commit.gpgsign false && ls -A
  ```

  It ends with only `.git`, or a store that was made for tests. **If it is anything else, stop:** this is the wrong
  repository. If git reports an error, nothing after that was done.
- [ ] Put two entries in it. gpg asks for the PIN of the test YubiKey.

  ```sh
  source ~/passkmp-test/env && cd ~/passkmp-test/other &&
  mkdir -p .gpg-identities && cp ~/pass-kmp-hw-test/test.asc .gpg-identities/ && echo "$KEY" > .gpg-id &&
  add personal/example.com test-password-1 && add work/mail test-password-2 &&
  git add -A && git commit -m 'Test store' && git push origin HEAD
  ```

### A3. The first run

- [ ] In the terminal for the app, start it:

  ```sh
  source ~/passkmp-test/env && ~/passkmp-test/install/bin/passkmp
  ```

  A window opens with "Connect your YubiKey". A blue key is in waybar's tray. The terminal stays busy for as long as the
  app runs.
- [ ] Unplug the YubiKey, and choose **Use this YubiKey**. It says that there is no reader or card. Plug it in and choose it
  again: now it shows an SSH key, without asking for the PIN.
- [ ] Enter the address of the test repository, and press Enter. It asks whether this is the right host. Compare the
  fingerprint with the one that the host publishes, and choose **Trust**.
  - GitHub's are in its documentation, under "GitHub's SSH key fingerprints".
- [ ] Give a **wrong PIN of 6 digits, once**. It says "Wrong PIN", and how many attempts are left: one fewer than before. That
  is 2, unless the YubiKey was set up with another number than 3. Choose **Clone** again, and give the right one.
  - *If it says that the host doesn't accept the key:* add the SSH key that the window shows at the host.
- [ ] It asks whether to trust the keys of the store. The fingerprint is the one that
  `source ~/passkmp-test/env && echo "$KEY"` prints, and it says "On this YubiKey". Choose **Trust these keys**. The main window lists the two entries.
- [ ] Open **Settings**, and choose **Forget PIN** at the bottom. Close the window. The icon is still in the tray.

### A4. The popup

- [ ] Give the popup a key, until Sway's config is loaded again. Choose one that you don't use:

  ```sh
  swaymsg "bindsym Mod4+Shift+p exec env PASSKMP_HOME=$HOME/passkmp-test/app $HOME/passkmp-test/install/bin/passkmp --quick"
  ```

- [ ] Press it, and type `exa` at once. The popup finds `personal/example.com`.
  - *If the first letter is missing:* what is typed in the first tenths of a second can be lost in the very first popup
    after the app has started, and in any popup when the computer is very busy. That is rare, and known. Press Esc and try
    ten times while the computer is idle: then it must not happen.
- [ ] Press Enter, type the PIN, and press Enter. The popup closes, and a notification says "Copied personal/example.com"
  with the seconds until it is cleared. Paste somewhere: `test-password-1`.
- [ ] After 45 seconds, `wl-paste` prints that nothing is copied.
- [ ] Again with the popup, now without a PIN: Shift+Enter copies the login (`alice`), and Ctrl+Enter the URL. Tab goes
  through the profiles `personal` and `work`. Esc closes it.
- [ ] Copy something, and copy something else in another program before the time is up. That stays on the clipboard.

### A5. The YubiKey comes and goes

- [ ] Choose **Forget** at the bottom of the popup. Unplug the YubiKey, open the popup, and press Enter on an entry. It asks
  for the YubiKey, not the PIN. Plug it in: it goes on by itself, and asks for the PIN.
- [ ] With the PIN remembered, unplug it, press Enter on an entry, and plug it in. It goes on, without asking for the PIN.
- [ ] Let gpg hold the card. In the terminal for commands:

  ```sh
  source ~/passkmp-test/env && echo disable-ccid > "$GNUPGHOME/scdaemon.conf" &&
  gpgconf --kill scdaemon && gpg --card-status
  ```

  Copy an entry in the popup. It says "gpg is holding your YubiKey", and what to run. Run this while the popup is open, and
  it goes on by itself:

  ```sh
  source ~/passkmp-test/env && printf 'disable-ccid\npcsc-shared\n' > "$GNUPGHOME/scdaemon.conf" &&
  gpgconf --kill scdaemon
  ```

  - *If the popup isn't stopped by gpg at all*, and copies as usual: gpg had let go. That is fine too.

### A6. Forget PIN locks the YubiKey

Firmware 5.6 and later has a command for this. `ykman info` shows the version. An older YubiKey is reset instead, as if it
were unplugged for a moment. That works on a YubiKey 4. The last check here shows it.

- [ ] First without forgetting. Copy an entry in the popup, with the PIN. Then run this twice:

  ```sh
  source ~/passkmp-test/env && gpg -d ~/passkmp-test/other/personal/example.com.gpg
  ```

  gpg asks for the PIN the first time at most, and not the second time.
- [ ] Copy an entry once more, and run the same command. gpg doesn't ask.
  - *If it does,* gpg asks each time that another program has used the card. Then the next steps can't show anything with
    gpg. Go by the check at the end.
- [ ] Choose **Forget PIN** in the tray's menu, wait a few seconds, and run it again. **Now gpg asks for the PIN**, or fails
  once and then asks. The popup asks for it too.
  - *If gpg shows the password without asking:* the YubiKey wasn't locked. That is a fault worth reporting.
- [ ] The same when the PIN's time runs out: in **Settings**, forget the PIN after 1 minute. Copy an entry, run the command
  until gpg doesn't ask, and use neither for 2 minutes. The popup and gpg both ask. Set it back to 15.
- [ ] To be sure, ask the YubiKey itself. This sends no PIN, and costs no attempt:

  ```sh
  scripts/check-card-lock.py
  ```

  1. Unplug the YubiKey, plug it in, and run it: `LOCKED`.
  2. Copy an entry, and run it: `UNLOCKED`.
  3. Copy an entry, choose **Forget PIN**, wait a few seconds, and run it: `LOCKED`.
  - *If 1 says `UNLOCKED`, or 2 says `LOCKED`:* the check can't tell on this YubiKey. Write down what it prints.
  - *If only 3 is wrong:* the YubiKey wasn't locked. That is a fault worth reporting.

### A7. Touch

- [ ] Have the YubiKey want a touch before it decrypts. Only the test YubiKey may be plugged in. `dec` is the slot, and the
  admin PIN is `12345678` if you haven't changed it. This changes no keys.

  ```sh
  source ~/passkmp-test/env && gpgconf --kill scdaemon && ykman openpgp keys set-touch dec on
  ```

- [ ] Copy an entry. The YubiKey blinks, and after a moment the popup says "Touch your YubiKey if it blinks." Touch it: the
  password is copied.
- [ ] Copy again, but **go to another window while it blinks**. The popup stays open behind it. Touch the YubiKey. The popup
  says "Ready to copy", as Sway only takes a copy from the window that has the focus. Click it: it closes, and the password
  can be pasted.
- [ ] Once more, but come back with the popup's key instead of a click. The popup is ready for a new search, and the
  password can be pasted.
  - If you come back before you have touched it and copy another entry, it takes two touches. The YubiKey can't drop what it
    waits for, so the first touch ends the copy that you left, which copies nothing. The second is for the new one.
- [ ] The same in the main window: choose **Copy password**, and go to another window while the YubiKey blinks. Touch it.
  There is no notification yet, and the main window says "Ready to copy from", with the entry, and "Click this window to
  finish." Click it: now it says "Copied", a notification does too, and the password can be pasted.
- [ ] Do that again, but instead of clicking the main window, copy a login in the popup. That can be pasted, and the main
  window no longer waits.
- [ ] Turn it off again:

  ```sh
  source ~/passkmp-test/env && gpgconf --kill scdaemon && ykman openpgp keys set-touch dec off
  ```

### A8. Sync

- [ ] In the terminal for commands, as the other device:

  ```sh
  source ~/passkmp-test/env && cd ~/passkmp-test/other && add personal/new.example test-password-3 &&
  git add -A && git commit -m 'Add an entry' && git push origin HEAD
  ```

  Choose **Sync now** in the tray. A notification says "Synced" and "Pulled 1 commit". The popup finds `new`.
- [ ] Without a network, choose **Sync now**. A notification says "Not synced", and why. Copying still works.
- [ ] With the network back, delete a file in the app's own copy of the store, as something else on the computer might:

  ```sh
  rm ~/passkmp-test/app/store/work/mail.gpg
  ```

  Choose **Sync now**. A notification says "Sync needs you", and that files in the app's copy of the store were changed
  outside the app, with the name of the file and the directory. The main window says the same. Nothing was synced: the
  repository at the host still has `work/mail.gpg`.
- [ ] Undo it, and choose **Sync now** again. It says "Synced", and `work/mail` can be copied.

  ```sh
  git -C ~/passkmp-test/app/store restore .
  ```

### A9. The tray, with the mouse

- [ ] Point at the icon. The tooltip says whether the PIN is remembered, and nothing from the store.
- [ ] A left click opens the popup, which takes typing.
- [ ] A right click opens the menu: Open popup, Open passkmp, Sync now, Forget PIN, Quit. Try each. Forget PIN is only there
  while the PIN is remembered, and the icon then has a green dot.
- [ ] With **Open passkmp**, unlock an entry, and close the window. Open it again: the entry is locked.

### A10. Sleep and lock

- [ ] First, check that logind knows your session:

  ```sh
  loginctl show-session "$XDG_SESSION_ID" -p Type -p State
  ```

  It says `Type=wayland` and `State=active`.
  - *If not,* or if the app printed "logind has no session for this process", locking isn't noticed. Sleep still is.
- [ ] Unlock an entry in the main window, and copy one in the popup. Then `systemctl suspend`. Wait a minute before waking
  the computer. After that:
  - the popup asks for the PIN. **This is what shows that the app noticed**, as the others happen with time, too,
  - the entry in the main window is locked,
  - `wl-paste` has nothing, a second or two after waking up at the latest.
- [ ] Copy an entry again, with the PIN, and unlock one. Then run this at once:

  ```sh
  loginctl lock-session; sleep 2; wl-paste
  ```

  If something locks your screen then, unlock it within half a minute. The clipboard is empty already, long before its 45
  seconds are over, the entry is locked, and the popup asks for the PIN.
- [ ] Open the popup, press Enter on an entry, and type half of the PIN. Lock the session from another terminal, with
  `sleep 5; loginctl lock-session` started just before. The popup is gone, and what you typed too: opened again, it starts
  with an empty search, and with an empty PIN field after Enter.
- [ ] Copy an entry, and run `swaylock` alone. After unlocking, **the popup doesn't ask for the PIN**, as swaylock tells
  nobody. Go by the PIN: an unlocked entry is hidden after a minute, and the clipboard is emptied after 45 seconds, in any
  case. To have your lock key forget the PIN too, let it run `loginctl lock-session`, and have swayidle start swaylock. For
  example, in Sway's config:

  ```
  exec swayidle -w lock 'swaylock -f' before-sleep 'loginctl lock-session'
  bindsym $mod+l exec loginctl lock-session
  ```

### A11. The end

- [ ] Copy an entry, and press Ctrl+Q in the main window at once. The app ends within a few seconds, `wl-paste` has nothing,
  and the icon is gone. The terminal is free again.
- [ ] The passwords and the login aren't in the app's files. This prints nothing:

  ```sh
  grep -rlaE 'test-password|alice' ~/passkmp-test/app
  ```

- [ ] Clean up, in the terminal for commands. The first line loads Sway's own keys again. The rest stops the gpg of the
  test, never your own, and removes only what this test made.

  ```sh
  swaymsg reload
  cd && source ~/passkmp-test/env && [ "$GNUPGHOME" = "$HOME/passkmp-test/gnupg" ] &&
  gpgconf --kill all && gpgconf --remove-socketdir && rm -rf ~/passkmp-test
  ```

  - *If something fails:* the directory is still there. Look at what the last message says, and try again.

  Close both terminals, as they still have the settings of the test.

## Part B: your real YubiKey and store

The app makes its own clone in `~/.local/share/passkmp`, syncs only that, and leaves `~/.password-store` alone. `pass`
keeps working beside it. **Change nothing in the app in this part**: no entry is made, edited, renamed, deleted or
repaired before D10, which begins with a backup.

### B1. Installing

- [ ] Unplug the test YubiKey, and plug in your real one. Open a **new** terminal, and check that nothing is left from
  part A: `echo "$PASSKMP_HOME$GNUPGHOME"` prints an empty line.
- [ ] Go to this repository, and install:

  ```sh
  scripts/install-local.sh
  ```

  - *If it says that something is there that it didn't make:* nothing was changed. Look at what that is.
- [ ] Put this in Sway's config. If `$mod+p` is taken by your old launcher, move that to another key, so that you can still
  use it.

  ```
  bindsym $mod+p exec passkmp --quick
  exec passkmp --background
  ```

  Then run `swaymsg reload`. The app itself starts at the next login, or when you press the key.
  - *If nothing happens:* Sway may not have `~/.local/bin` in its `PATH`. Write `~/.local/bin/passkmp` in both lines.

- [ ] Check whether a clipboard manager runs:

  ```sh
  pgrep -af 'wl-paste|cliphist|clipman'
  ```

  - *If it shows `wl-paste --watch`, `cliphist` or `clipman`:* that **keeps the passwords that you copy** in its history,
    also after the app has emptied the clipboard. The app marks them as secret, but Sway doesn't pass the mark on. Stop the
    clipboard manager, or delete what you copied from its history.

### B2. The first run

- [ ] Press `$mod+p`. As there is no store yet, the main window opens. Go through the setup as in A3, with the address of
  your real store. No wrong PIN this time.
- [ ] Compare the fingerprint of the key with `gpg --list-keys`, before you trust it.
- [ ] The entries are the ones that `pass ls` shows.
- [ ] If the store warns about a key that has expired or will soon, check that against `gpg --list-keys`.
- [ ] Copy a password, and compare it with the one from `pass show`.
  - *If the popup says that gpg is holding your YubiKey:* gpg keeps the card after it has used it, also for SSH. Run
    `gpgconf --kill scdaemon` each time, or have gpg share it for good: put the lines `disable-ccid` and `pcsc-shared` in
    `~/.gnupg/scdaemon.conf`, and run that command once.

### B3. Day to day

Use it for some days instead of your old launcher.

- [ ] `$mod+p` opens the popup without a delay that bothers you, and takes the first letter each time. It may lose one,
  rarely, in the very first popup after a start, or when the computer is very busy.
- [ ] The entries that you use most come first after a few days.
- [ ] A password that you add with `pass` on this or another computer, and push, is found by the popup after a sync. One
  starts by itself after a copy, when the last one is older than 10 minutes.
- [ ] After sleep, or when the session is locked, the PIN is asked for again, and the clipboard is empty.
- [ ] **Forget PIN** locks your own YubiKey too. Copy an entry, choose it in the tray's menu, wait a few seconds, and run
  `scripts/check-card-lock.py`: it says `LOCKED`. It sends no PIN, and costs no attempt. If your key wants a touch to
  decrypt, it may blink: leave it.
- [ ] A login restarts it: the icon is in the tray, and no window opened.
- [ ] After those days, if you have changed nothing in the app, **the store is unchanged by it**. In a terminal:

  ```sh
  git -C ~/.local/share/passkmp/store status
  git -C ~/.local/share/passkmp/store log --oneline HEAD --not --remotes
  git -C ~/.local/share/passkmp/store log --no-merges -20
  ```

  The first says that there is nothing to commit. The second prints nothing. In the third, every commit is one that you made
  yourself, with `pass` or by hand. (git may warn about `core.fsyncObjectFiles`, which is harmless.)
  - *If there is anything else:* **quit the app, don't delete anything**, and report what these commands print. It has entry
    names, but no passwords.

If a sync ever says that files in the app's copy of the store were changed outside the app, something else has changed files
in `~/.local/share/passkmp/store`. Nothing was synced, and the git host still has what it had. `git status` there, as above,
shows which files. When you know that nothing in them is needed, `git -C ~/.local/share/passkmp/store restore .` brings back
those that were changed or deleted. Files that were added have to be moved away by hand.

To go back, quit the app, remove the lines from Sway's config, and run
`rm -r ~/.local/lib/passkmp ~/.local/bin/passkmp`. The app's own files are in `~/.local/share/passkmp`.

## Part C: macOS

Nothing here has ever been tried, so expect to find faults. It can be done with either YubiKey. With the test one, set
`PASSKMP_HOME` first, as in the first command. Leave that out to set it up for real.

- [ ] Install, and start it. The script prints where the app is; that is `<prefix>/lib/passkmp/passkmp-app.app`.

  ```sh
  export PASSKMP_HOME=~/passkmp-test/app &&
  scripts/install-local.sh ~/passkmp-test/install &&
  ~/passkmp-test/install/lib/passkmp/passkmp-app.app/Contents/MacOS/passkmp-app
  ```

  There is no `passkmp` command on macOS. The global shortcut is in D12.
  - *If the script finds no JDK 25:* set `JAVA_HOME` to one.
- [ ] The setup works as in A3.
- [ ] The icon is in the menu bar. Its menu has the same items as in A9, and **Open popup** opens a popup that takes typing.
- [ ] Copy a password with the popup, and paste it. After 45 seconds it is gone.
- [ ] If you use a clipboard manager, look at its history: it shouldn't have kept the password, as the app marks it as
  secret (`org.nspasteboard.ConcealedType`). Whether the mark works isn't known, so note what you see.
- [ ] **Unlock an entry in the main window, choose Show, and minimise the window. Restore it from the Dock.** The entry is
  locked, and the password can't be seen, not even for a moment. The Dock's small picture of the window may still show it:
  note if it does.
- [ ] ⌘Enter in the popup copies the URL.

## Part D: changing the store

**D1 to D9 use the test YubiKey and the test repository, and D12 and D13 do too. Nothing here touches your real store
before D10. Don't begin on D10 until every box in D1 to D8 is ticked.** Only if you have no test YubiKey, do what the
beginning of this file says instead.

**If a password seems to be lost: stop, and don't delete anything.** Every version that was ever saved is in the git
history, as the app never rewrites that. The script that you make in D1, `~/passkmp-versions.sh`, prints all of them,
for the test store and for the real one: also a version that you didn't choose in a conflict, those from before a
rename, and those of an entry that was deleted. To get one back, make or edit the entry in the app, and give it that
password. Then write down which step it was, and what the window said.

### D1. Preparations

- [ ] If you have set up the app for your real store, quit it from the tray. Otherwise there are two icons that look the
  same, and both use the YubiKey that is plugged in. It isn't started again until you use its own shortcut.
- [ ] You need what A1 to A3 made: `~/passkmp-test`, with two entries in the app. If A11 has removed it, do A1 to A3
  again, from this version of the repository. Also give the popup its key again, with the first point of A4, as that is
  gone too. Use that key for the popup in this part, not the one for your real store. Only the test YubiKey is plugged in.
- [ ] Quit the test's app from the tray. If you didn't just install this version in A1, install it to the test
  directory, from the root of this repository. Then start it in the terminal for the app:

  ```sh
  scripts/install-local.sh ~/passkmp-test/install
  source ~/passkmp-test/env && ~/passkmp-test/install/bin/passkmp
  ```

- [ ] Make a file with some commands for this part. They work on the clone of the "other device" from A2.

```sh
cat > ~/passkmp-test/env-d <<'END'
source ~/passkmp-test/env
other() { git -C "$HOME/passkmp-test/other" "$@"; }
put() {
    mkdir -p "$(dirname "$HOME/passkmp-test/other/$1")" &&
    gpg --batch --yes --trust-model always -r "$KEY" -o "$HOME/passkmp-test/other/$1.gpg" -e
}
send() { other add -A && other commit -qm "$1" && other push -q origin HEAD; }
show() { other pull -q --ff-only origin HEAD && gpg -qd "$HOME/passkmp-test/other/$1.gpg"; }
END
source ~/passkmp-test/env-d && show personal/example.com
```

  It ends with `test-password-1` and its login and URL.
  - `put` writes an entry on the other device, and `send` commits and pushes. `show` fetches what the app has pushed,
    and prints an entry as another computer reads it.
  - gpg asks for the PIN now and then, and the app does too. That is because both use the same YubiKey.
- [ ] Make the script that finds old versions. It isn't in `~/passkmp-test`, as you need it for your real store too. It
  only reads.

```sh
cat > ~/passkmp-versions.sh <<'END'
# Prints every version of an entry that is in the git history, with the oldest first. It changes nothing.
# Usage: bash ~/passkmp-versions.sh <entry> [clone]
# Without a clone it is the app's own, which also has what isn't pushed yet.
clone="${2:-${PASSKMP_HOME:-$HOME/.local/share/passkmp}/store}"
in_clone() { git -C "$clone" --literal-pathspecs -c core.quotePath=false "$@"; }
in_clone rev-parse --git-dir > /dev/null || exit 1

# Also by the names that it had before.
names=("$1.gpg")
declare -A known=(["$1.gpg"]=1) printed=()
renames="$(in_clone log --all --full-history -M100% --diff-filter=R --name-status --format=)"
for ((i = 0; i < ${#names[@]}; i++)); do
    while IFS=$'\t' read -r _ old new; do
        if [[ "$new" == "${names[i]}" && -z "${known[$old]-}" ]]; then names+=("$old"); known[$old]=1; fi
    done <<< "$renames"
done

# On every branch, and on both sides of a conflict.
current="$(in_clone rev-parse -q --verify "HEAD:$1.gpg")"
for commit in $(in_clone log --all --full-history --date-order --reverse --format=%H -- "${names[@]}"); do
    for name in "${names[@]}"; do
        blob="$(in_clone rev-parse -q --verify "$commit:$name")" || continue
        [[ -z "${printed[$blob]-}" ]] || continue
        printed[$blob]=1
        echo "== ${name%.gpg}, $(in_clone log -1 --date=iso --format='%ad: %s' "$commit")"
        [[ "$blob" != "$current" ]] || echo '== This is the one in the store now:'
        in_clone cat-file blob "$blob" | gpg -qd
        echo
    done
done
[[ ${#printed[@]} -gt 0 ]] || echo "== There has never been an entry $1 here."
[[ -n "$current" ]] || echo "== $1 isn't in the store now."
END
source ~/passkmp-test/env-d && bash ~/passkmp-versions.sh personal/example.com
```

  It prints one version, with `test-password-1`. If you have used this test repository before, there are more: what
  counts is that the one in the store now has `test-password-1`. After `source ~/passkmp-test/env-d` it reads the test store, and in a
  new terminal the real one.
  - Give the last name that the entry had. With an earlier one, you only get the versions from before it was renamed.
    If the first version that it prints says "Rename … to …", look by the older name too: `pass mv` has then encrypted
    the entry anew.

When the PIN is remembered, the app syncs by itself right after a change. Otherwise the main window says "1 commit not
pushed yet", and you choose **Sync now**. Wait for "Synced" before each `show`.

### D2. A new entry

- [ ] Choose **New entry** in the main window, and name it `personal/made.example`. Choose **Generate**, a length of 30,
  and **New password**. The password changes each time that you press it. Give it the login `alice`.
- [ ] Before saving, choose **Show**, and then **Copy** under the password, and paste it in a text editor. Keep it
  there: it is what you compare with. If the window says "Click this window to finish", do that first.
- [ ] Choose **Save**. The entry is selected in the list. Once it is synced, this prints **exactly the password in the
  editor**, and then `login: alice`:

  ```sh
  source ~/passkmp-test/env-d && show personal/made.example && other log -1
  ```

  The commit says "Add given password for personal/made.example to store."
  - *If the password differs, even in one character:* that is the worst fault this app can have. Stop here, and report
    it.
  - *If `show` says that there is no such file:* it isn't pushed. The main window says why at the bottom.
- [ ] Copy it with the popup, and paste it below the one in the editor. They are the same.
- [ ] Choose **New entry** and **Generate** again: the length is still 30. Choose **Cancel**.
- [ ] Try to make another entry called `personal/made.example`, and one called `personal/Made.example`. Both are
  refused, with a reason. Nothing is replaced.

### D3. Editing

- [ ] As the other device, add an entry with more in it, and choose **Sync now**:

  ```sh
  source ~/passkmp-test/env-d && other pull -q --ff-only origin HEAD &&
  printf 'test-password-4\nlogin: alice\nurl: https://example.com\nrecovery: 1111-2222\n\nblåbær\n' |
      put personal/more.example && send 'Add an entry with more lines'
  ```

- [ ] Select it, and choose **Unlock** and then **Edit**. Change only the login, to `bob`, and press Ctrl+S. After the
  sync, `source ~/passkmp-test/env-d && show personal/more.example` prints the same six lines, **with only the login
  changed**.
  - *If any other line is missing or different:* stop, and report it. The script from D1 has the old one, as in the next
    step.
- [ ] Edit it again: give it the password `test-password-5`, and save. The one before it is still in the history. This
  prints three versions, or more if you have used this test repository before. The last three are those from this step,
  and `test-password-5` is the one in the store now:

  ```sh
  source ~/passkmp-test/env-d && bash ~/passkmp-versions.sh personal/more.example
  ```

- [ ] An entry that changes under you. Choose **Unlock** and **Edit**, and type another password, but don't save. Then,
  as the other device:

  ```sh
  source ~/passkmp-test/env-d && other pull -q --ff-only origin HEAD &&
  printf 'test-password-6\nlogin: carol\n' | put personal/more.example && send 'Change it elsewhere'
  ```

  Choose **Sync now** in the app, with the form still open, and then **Save**. It says that the entry was changed on
  another device, and that nothing was changed. Choose **Discard mine**. `show` prints `test-password-6`.

### D4. A draft isn't lost, and isn't left open

- [ ] Choose **New entry**, name it `personal/draft.example`, type the password `test-draft-7`, and show it. Close the
  window, and open it from the tray. The draft is there, and **its password is hidden**.
- [ ] Show it again, and run `loginctl lock-session`. The password is hidden, and the draft is there.
- [ ] Press Ctrl+Q. It asks whether to discard your changes. Choose **Keep editing**: the app goes on, with the draft.
- [ ] Choose **Cancel**, and then **Discard**. The draft is gone, and there is no `personal/draft.example`.

### D5. Renaming and deleting

- [ ] Select `personal/made.example`, choose **Rename**, and call it `work/made.example`. After the sync, this prints
  the password that is in your editor. The second command says that there is no such file.

  ```sh
  source ~/passkmp-test/env-d && show work/made.example
  ls ~/passkmp-test/other/personal/made.example.gpg
  ```

- [ ] Rename it to `personal/example.com`, which is there already. It is refused, and both entries are as they were.
  Choose **Cancel**.
- [ ] Choose **Delete**. Enter does nothing, so press the **Delete** in the question. The entry is gone from the list,
  and after the sync from the other device too.
- [ ] The password is still in the history, although the entry was renamed and then deleted. This prints it under the
  name `personal/made.example`, which it had when it was saved, and says that `work/made.example` isn't in the store
  now:

  ```sh
  source ~/passkmp-test/env-d && bash ~/passkmp-versions.sh work/made.example
  ```

- [ ] Get the entry back as it was, from another computer. This finds the commit that deleted it, and takes the file
  from the one before that:

  ```sh
  source ~/passkmp-test/env-d && other pull -q --ff-only origin HEAD &&
  gone="$(other rev-list -1 HEAD -- work/made.example.gpg)" &&
  other checkout "$gone^" -- work/made.example.gpg && send 'Bring it back' && show work/made.example
  ```

  It prints the password in your editor again, and the app has the entry after a sync.

### D6. A conflict

- [ ] Have both devices change the same entry. In the app, unlock `work/mail`, choose **Edit**, and type the password
  `test-mine-8`. Choose **Forget PIN** in the tray's menu, so that the app doesn't sync by itself, and then **Save**.
  The window says "1 commit not pushed yet". Then, as the other device:

  ```sh
  source ~/passkmp-test/env-d && other pull -q --ff-only origin HEAD &&
  printf 'test-theirs-9\nlogin: alice\n' | put work/mail && send 'Change it here too'
  ```

- [ ] Choose **Sync now**, and give the PIN. It says "Sync stopped: 1 conflict". Until you have chosen, each device has
  its own version, and nothing is lost.
- [ ] Choose **Choose which to keep**. Nothing is chosen from the start. Choose **Show** under each side, and **Show**
  next to the password: **This device** has `test-mine-8`, and **Other device** has `test-theirs-9`.
  - *If they are the other way around:* stop, and report it. You would throw away the wrong one.
- [ ] Choose **Other device**, and **Keep the chosen versions**. After the sync, `show work/mail` prints
  `test-theirs-9`.
- [ ] **The version that you didn't keep is still in the history.** This prints both `test-mine-8` and `test-theirs-9`,
  and says that the second is the one in the store now:

  ```sh
  source ~/passkmp-test/env-d && bash ~/passkmp-versions.sh work/mail
  ```

- [ ] Do it all once more, with other passwords, and keep **This device**. `show` prints the one that you typed in the
  app.
- [ ] **An entry that is renamed on one device, and gets a new password on the other.** Choose **Forget PIN**, and rename
  `work/mail` to `work/renamed.example` in the app. Then, as the other device:

  ```sh
  source ~/passkmp-test/env-d && other pull -q --ff-only origin HEAD &&
  printf 'test-theirs-12\nlogin: alice\n' | put work/mail && send 'Change it, and not its name'
  ```

  Choose **Sync now**, and then **Choose which to keep**. **This device** says "Renamed to work/renamed.example", and that
  it has the password from before the change on the other device. Choose it, but don't go on: now it says that the newer
  password will then only be in the git history, and that **Other device** keeps both entries.
  - *If it says "Deleted" instead:* stop, and report it.
- [ ] Choose **Other device**, and **Keep the chosen versions**. After the sync, both entries are there, and nothing was
  put together for you. The first of these prints `test-theirs-12`, and the second the older password:

  ```sh
  source ~/passkmp-test/env-d && show work/mail && show work/renamed.example
  ```

- [ ] The other way around. Choose **Forget PIN**, and give `work/mail` the password `test-mine-13` in the app. Then, as
  the other device:

  ```sh
  source ~/passkmp-test/env-d && other pull -q --ff-only origin HEAD &&
  other mv work/mail.gpg work/moved.example.gpg && send 'Rename it'
  ```

  After **Sync now**, it is **Other device** that says "Renamed to work/moved.example". Keep **This device**. After the
  sync, `show work/mail` prints `test-mine-13`, and `show work/moved.example` prints `test-theirs-12`.

### D7. Files that something else has changed

- [ ] Delete one file in the app's own clone, and add another:

  ```sh
  rm ~/passkmp-test/app/store/work/mail.gpg && echo test > ~/passkmp-test/app/store/personal/notes.txt
  ```

- [ ] Choose **Sync now**. The main window names both, and nothing is synced. Choose **Put the files back**, and then
  the same in the question. It syncs, and says that 1 file was moved, where to, and that 1 was put back.
- [ ] `work/mail` can be copied again, and the added file wasn't deleted, only moved. This prints where it is:

  ```sh
  find ~/passkmp-test/app/set-aside -type f
  ```

### D8. Repairing an entry, and other people's keys

Old versions of gpg could write entries without protection against tampering. Your real store may have some. The app
doesn't open those before you have looked at them.

- [ ] Make one, and choose **Sync now**. gpg warns that this is dangerous, which is the point here.

  ```sh
  source ~/passkmp-test/env-d && other pull -q --ff-only origin HEAD &&
  printf 'test-old-10\nlogin: alice\n' | gpg --batch --yes --rfc2440 --trust-model always -r "$KEY" \
      -o ~/passkmp-test/other/personal/old.example.gpg -e && send 'Add an old entry'
  ```

- [ ] Copy it with the popup. Nothing is copied: it says that the entry isn't protected, and where to repair it.
- [ ] In **Settings**, choose **Store health**. `personal/old.example` is under **Not protected**. Choose **Check**
  beside it, and **Show**. The password is `test-old-10` and the login `alice`. Choose **It looks right**.
  - With a real entry, **Skip** it if anything looks wrong. Someone may have changed it.
- [ ] After the sync, `source ~/passkmp-test/env-d && show personal/old.example` prints the same, without a warning. The
  popup copies it.

Next, a key of somebody else. Whoever has a key that you trust can read what you save afterwards.

- [ ] Make a friend with a gpg of their own, and add them to `.gpg-id` without their key:

  ```sh
  source ~/passkmp-test/env-d && mkdir -m 700 ~/passkmp-test/friend &&
  GNUPGHOME=~/passkmp-test/friend gpg --batch --passphrase '' --quick-gen-key 'pass-kmp test <friend@example.invalid>' \
      default default never &&
  GNUPGHOME=~/passkmp-test/friend gpg --armor --export friend@example.invalid > ~/passkmp-test/friend.asc &&
  other pull -q --ff-only origin HEAD && echo friend@example.invalid >> ~/passkmp-test/other/.gpg-id && send 'Add a friend'
  ```

- [ ] Choose **Sync now**. The main window says that the store has no key for `friend@example.invalid`. Making a new
  entry fails, and says why, rather than leaving the friend out.
- [ ] Choose **Import key…**. The system's own file dialog opens. Cancel it: nothing has changed. Choose **Import key…**
  again, and `friend.asc` in `~/passkmp-test`. The question has the fingerprint that this prints:

  ```sh
  GNUPGHOME=~/passkmp-test/friend gpg --fingerprint friend@example.invalid
  ```

  Enter does nothing. Choose **Trust this key**. The warning is gone.
- [ ] Make the entry `personal/shared.example` with the password `test-shared-11`. After the sync, both of you can read
  it. The second line is the friend, who needs no YubiKey:

  ```sh
  source ~/passkmp-test/env-d && show personal/shared.example
  GNUPGHOME=~/passkmp-test/friend gpg -qd ~/passkmp-test/other/personal/shared.example.gpg
  ```

- [ ] Take the friend out again, and choose **Sync now**:

  ```sh
  source ~/passkmp-test/env-d && other pull -q --ff-only origin HEAD &&
  sed -i '/^friend@/d' ~/passkmp-test/other/.gpg-id && send 'Remove the friend'
  ```

  **Store health** now has `personal/shared.example` under **For other recipients**, as the friend can still read it.
  Edit it, give it another password, and save: then it is no longer there, and the friend can't read the new one. The
  old password is in the history, and the friend can always read that. So with a real one, change the password at the
  site too.
- [ ] **Take back the trust in the friend's key.** The app has no button for that, but two files. Quit the app first, as
  it would write its own version over yours. This prints the friend's fingerprint, and where it is:

  ```sh
  source ~/passkmp-test/env-d &&
  friend="$(gpg --with-colons --show-keys ~/passkmp-test/friend.asc | awk -F: '/^fpr:/ {print $10; exit}')" &&
  grep -n "$friend" "$PASSKMP_HOME/settings.json"; ls "$PASSKMP_HOME/keys/$friend.asc"
  ```

  1. In `settings.json`, delete that line from the list `trustedKeys`. If it was the last one in the list, also delete
     the comma at the end of the line before it. **This is what takes back the trust.**
  2. Delete the file in `keys`, so that the app doesn't have the key either.

  `python3 -m json.tool ~/passkmp-test/app/settings.json` prints the file if it is still in order. Start the app: the
  friend's fingerprint isn't under **Trusted keys** in the settings, and yours is.
  - *If the app says that it can't use its file:* probably a comma is wrong. The app changes nothing until it is right.
  - For your real store, the files are in `~/.local/share/passkmp`. A key in `.gpg-identities/` in the store isn't
    trusted because it is there, so only `settings.json` counts for that.
- [ ] Stop the friend's gpg: `GNUPGHOME=~/passkmp-test/friend gpgconf --kill gpg-agent`.

### D9. The package, and the end of the test

The package is for Debian and Ubuntu. It installs to `/usr`, and leaves `~/.local` alone. If you don't want it, skip to
the last three boxes.

- [ ] Quit the app. Build the package, and look at what is in it. Every path but the first, `./`, starts with `./usr/`.

  ```sh
  scripts/package-deb.sh ~/passkmp-test/package
  dpkg-deb -c ~/passkmp-test/package/passkmp_*.deb | less
  ```

- [ ] Install it, and start it **from the terminal, with the test's settings**:

  ```sh
  sudo apt install ~/passkmp-test/package/passkmp_*.deb
  source ~/passkmp-test/env && /usr/bin/passkmp
  ```

  apt may end with a notice that the download was "performed unsandboxed". That is harmless. The second line starts the
  app, so the terminal stays busy without printing anything, until the app is quit.

  It opens with the entries of the test, and copies one. **Don't start it from the desktop's menu yet**, as it would use
  your real setup there. But look at its icon in the menu.
- [ ] Quit it. Keep it if you want to use it in D10 rather than `~/.local`. Otherwise run `sudo apt remove passkmp`, and
  `which passkmp` no longer prints `/usr/bin/passkmp`.
- [ ] Look for passwords in the app's files: those that you typed, also in the draft that was never saved, and the one
  that was generated in D2. The first command prints that one, and the others print nothing.

  ```sh
  source ~/passkmp-test/env-d && made="$(show work/made.example | head -n 1)" && echo "$made"
  grep -rlaF -e "${made:?}" ~/passkmp-test/app
  grep -rlaE 'test-(password|draft|mine|theirs|old|shared)' ~/passkmp-test/app
  ```

  This doesn't see into the files where git keeps the history, as those are compressed. An automated test does.
- [ ] Look back: is every box in D1 to D8 ticked? If not, keep `~/passkmp-test`, and don't go on to your real store.
- [ ] If you are going to do D12 or D13, **keep `~/passkmp-test`**, as those need it on this computer. Otherwise clean
  up as in A11. That leaves `~/passkmp-versions.sh`, which D10 needs. Close both terminals in any case.

### D10. Your real store: a backup, and one entry

- [ ] Unplug the test YubiKey, and plug in your real one. Open a **new** terminal. `echo "$PASSKMP_HOME$GNUPGHOME"`
  prints an empty line.
- [ ] Have `pass` push and fetch what there is, so that everything is at the git host. The last command prints nothing:

  ```sh
  pass git pull && pass git push && pass git status --short
  ```

- [ ] **Make a backup of the whole store, with its history.** Nothing in this test changes it, nor does the app.

  ```sh
  git clone --mirror "$(pass git remote get-url origin)" ~/pass-backup.git &&
  git -C ~/pass-backup.git fsck && git -C ~/pass-backup.git log -1 --format=%H && pass git log -1 --format=%H
  ```

  The last two lines are the same. If they aren't, or if there is an error, stop: you don't have a backup.
- [ ] See that you can get a password out of it. Use the name of any entry:

  ```sh
  git -C ~/pass-backup.git show HEAD:NAME.gpg | gpg -d
  ```

- [ ] Quit the app if it runs, and install this version. With the package from D9 you can skip this, but then remove the
  one in `~/.local`, as the end of part B says. If you haven't set up the app for your real store yet, do B1 and B2
  first.

  ```sh
  scripts/install-local.sh
  ```

- [ ] Start it, and choose **Sync now**. **Before you change anything, see that you can find old versions.** Take an
  entry whose password you have changed at some time. This prints its versions, and says which one is in the store now.
  That one is what `pass show` prints:

  ```sh
  bash ~/passkmp-versions.sh NAME
  ```

  It reads the app's own clone. The backup can be searched too: `bash ~/passkmp-versions.sh NAME ~/pass-backup.git`.
- [ ] Make **one entry for this test**, `passkmp-test/one.example`, with a generated password. Copy it to a text editor
  before you save. After the sync, `pass` has exactly the same:

  ```sh
  pass git pull && pass show passkmp-test/one.example
  ```

  - *If it differs, or `pass` can't read it:* stop using the app for changes, and report it. Nothing else was changed.
- [ ] Edit it, and look again with the same command. Then rename it to `passkmp-test/two.example`, and look at that.
  Then change it with `pass edit passkmp-test/two.example`, run `pass git push`, and sync the app: it has the change.
- [ ] Delete it in the app. **Now the store is what it was before.** The first line lists the changes since the backup:
  those of this test, and any that you have made yourself meanwhile. The second lists the files that differ from the
  backup. That is nothing, or only those that you have changed yourself:

  ```sh
  git -C ~/.local/share/passkmp/store log --oneline "$(git -C ~/pass-backup.git rev-parse HEAD)..HEAD"
  git -C ~/.local/share/passkmp/store diff --stat "$(git -C ~/pass-backup.git rev-parse HEAD)" HEAD
  ```

  - *If it has an entry that you didn't touch:* quit the app, and don't delete anything. Report the names of the files.
    Your backup and the history have the entry as it was.
- [ ] `bash ~/passkmp-versions.sh passkmp-test/two.example` prints each password that the entry has had, also those from
  before the rename, and says that it isn't in the store now.

### D11. Your real store: day to day

- [ ] Open **Store health**. It only reads, until you accept an entry. If it lists some that aren't protected, begin
  with **one that you could do without**: compare what it shows with what you know, accept it, and run `pass git pull`
  and `pass show` for it. Do the others when that went well.
- [ ] When you change a password at a site, **save it in the app before you leave the site's page**, and log in with the
  saved one before you close it. Do that at least for the first week.
- [ ] After some days, with changes from both `pass` and the app, `pass git log -20` has each change once, and no entry
  is missing from `pass ls`.
- [ ] Only outside Sway: in **Settings**, turn on **Start at login**, and log out and in. The icon is there, and no
  window. Turn it off, and log out and in: it isn't there. With the package, start the app from the desktop's menu once.
- [ ] Keep `~/pass-backup.git` and `~/passkmp-versions.sh` until you trust the app. **If you ever choose the wrong
  version in a conflict, or a password is missing,** `bash ~/passkmp-versions.sh NAME` prints all that the entry has
  had.

### D12. macOS

**None of this has ever run on a Mac.** Do it with the test YubiKey and the test repository, and with `~/passkmp-test`
on the Linux computer, from A1, A2 and D1. Do part C first.

- [ ] With another program in front, ⌥⌘P opens the popup, and it takes typing at once. Change the hotkey in the
  settings: only the new one works. Leave it empty: none does.
- [ ] Choose a hotkey that another program has. Note which happens: the settings say that it doesn't work, or it opens
  the popup and the other program no longer gets it. In the second case, quit the app: the other program gets it again.
- [ ] Have the PIN remembered and an entry unlocked, lock the screen, and wait until the display is off. The PIN is
  forgotten, and the entry is locked. The same goes for the computer's sleep, and for switching to another user. If the
  display stays on, the PIN is expected to stay.
- [ ] Do D2 and D3, with ⌘ in place of Ctrl, and with other names for the entries. Run their commands on the Linux
  computer, which is the other device here: `show` prints what the Mac has pushed. For the script, name the clone there,
  after a `show`: `bash ~/passkmp-versions.sh NAME ~/passkmp-test/other`.
- [ ] Quit the app, and run `scripts/package-macos.sh ~/passkmp-test/package`. Open the disk image that it made, and
  drag the app to Applications. As it isn't signed, macOS may refuse to open it. Allow it in System Settings, under
  Privacy & Security. Start it with the test's settings:

  ```sh
  PASSKMP_HOME=~/passkmp-test/app /Applications/passkmp-app.app/Contents/MacOS/passkmp-app
  ```

- [ ] In that app, turn on **Start at login**, and log out and in: the icon is in the menu bar, and there is no window.
  The app uses its ordinary directory then, so it isn't set up. Turn it off there, and log out and in: it doesn't start.
- [ ] Clean up on the Mac. Quit the app, and drag it from Applications to the Bin. The first line lists the app's
  ordinary directory, which the last step has made. **Delete that only if you haven't set up the app there**, so if
  there is no `store` in it. Then the others remove it, and the test:

  ```sh
  ls ~/Library/Application\ Support/passkmp
  [ -e ~/Library/Application\ Support/passkmp/store ] || rm -rf ~/Library/Application\ Support/passkmp
  rm -rf ~/passkmp-test
  ```

- [ ] If you aren't going to do D13, also clean up on the Linux computer, as in A11.

### D13. Windows

**None of this has ever run on Windows**, so expect to find faults. Use the test YubiKey and the test repository, and
`~/passkmp-test` on the Linux computer, as in D12. You need a JDK 25, with `JAVA_HOME` set to it, and the WiX Toolset.

- [ ] In PowerShell, from the root of this repository, build the installer and run it. It needs no administrator.

  ```powershell
  powershell -ExecutionPolicy Bypass -File scripts\package-windows.ps1 "$HOME\passkmp-test\package"
  Start-Process (Get-Item "$HOME\passkmp-test\package\passkmp-*.msi").FullName
  ```

  - *If the script fails at once:* note what PowerShell says. It has never even been read by one.
- [ ] Find where it was installed. It should be `%LOCALAPPDATA%\Programs\passkmp`, and **not**
  `%LOCALAPPDATA%\passkmp`, where the app has its data. Start it with the test's settings:

  ```powershell
  $env:PASSKMP_HOME = "$HOME\passkmp-test\app"
  & "$env:LOCALAPPDATA\Programs\passkmp\passkmp.exe"
  ```

  The setup works as in A3, and the icon is in the notification area.
- [ ] Copy a password, and paste it. After 45 seconds it is gone. Press Win+V: the clipboard history hasn't kept it.
  Whether that works isn't known.
- [ ] With another program in front, Ctrl+Alt+P opens the popup, and it takes typing at once. Note it if you have to
  click it first. Change the hotkey in the settings: only the new one works. Leave it empty: none does.
- [ ] Choose a hotkey that another program has. The settings say that it doesn't work, and the other program still gets
  it.
- [ ] Have the PIN remembered and an entry unlocked, and press Win+L. After you log in again, the PIN is forgotten and
  the entry is locked. The same goes for the computer's sleep.
- [ ] Do D2 and D3, with the Linux computer as the other device, as D12 says.
- [ ] Turn on **Start at login**, and log out and in: the app runs without a window. It isn't set up then, as it uses
  its ordinary directory. Turn it off, and log out and in: it doesn't start. If you can, do this too as a user whose
  name has a letter such as ø: the switch still shows that it is on when the settings are opened again.
- [ ] See that removing the app leaves its data alone. The app has made its ordinary directory by now,
  `%LOCALAPPDATA%\passkmp`. Put a file there, and quit the app. Remove it in Windows' settings, and look:

  ```powershell
  Set-Content "$env:LOCALAPPDATA\passkmp\mine.txt" 'test'
  # After removing the app:
  Test-Path "$env:LOCALAPPDATA\passkmp\mine.txt", "$HOME\passkmp-test", "$env:LOCALAPPDATA\Programs\passkmp"
  ```

  It prints `True`, `True` and `False`.
  - *If the first is `False`:* **don't set up the app for your real store on Windows**, and report it. Removing or
    updating it would then take away changes that aren't pushed yet.
- [ ] Clean up on the Windows computer. **Delete the ordinary directory only if you haven't set up the app there**, so if
  there is no `store` in it. The first command does nothing if there is:

  ```powershell
  if (-not (Test-Path "$env:LOCALAPPDATA\passkmp\store")) { Remove-Item -Recurse -Force "$env:LOCALAPPDATA\passkmp" }
  Remove-Item -Recurse -Force "$HOME\passkmp-test"
  ```

  Close PowerShell, as it still has the settings of the test.
- [ ] Clean up on the Linux computer, as in A11.
