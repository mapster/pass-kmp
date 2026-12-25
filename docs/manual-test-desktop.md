# Manual test of the desktop app

What only a person with a YubiKey can check. Tick the boxes as you go. Everything else has automated tests.

- **Part A uses the test YubiKey** and a test repository. Its files are all in `~/passkmp-test`.
- **Part B uses your real YubiKey** and your real store, which this version only reads.
- **Part C is for macOS**, where nothing has been tried yet.

Rules that keep this safe:

- Have only one YubiKey plugged in at a time: the test one in part A, the real one in part B.
- The only thing here that erases keys on a YubiKey is `scripts/setup-hw-test-card.sh`, in A1, and most likely you don't
  need it.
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
- [ ] `ls ~/pass-kmp-hw-test` shows `test.asc` and `hw-test.env`. They were made when the test YubiKey was set up.
  - *If they aren't there:* run `scripts/setup-hw-test-card.sh`. **It erases the OpenPGP keys of the YubiKey that is plugged
    in**, and asks first. Afterwards the PIN is `123456` and the admin PIN `12345678`.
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

You need a private, empty or earlier used test repository, which accepts the test YubiKey's SSH key with write access. The
one from the hardware tests of the git sync will do. This shows the key, if you must add it to the host as a deploy key:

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
- [ ] Give a **wrong PIN, once**. It says "Wrong PIN", and how many attempts are left: one fewer than before. That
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

This only works on YubiKeys with firmware 5.6 or later. `ykman info` shows it. On an older one, the YubiKey stays unlocked
until it is unplugged, and you can skip the rest of A6.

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
  source ~/passkmp-test/env && gpg-connect-agent --hex 'scd serialno openpgp' 'scd apdu 00 20 00 82' /bye
  ```

  The `D[0000]` line ends with `90 00` while the YubiKey is unlocked, and with something else, such as `63 C3`, when it is
  locked. Run it right after a copy, and again after Forget PIN.
  - *If it isn't `90 00` right after a copy:* asking locks this YubiKey, so this check can't show anything.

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

- [ ] Import a key. This makes one for somebody else, in a gpg of its own, and puts them in `.gpg-id` without their key:

  ```sh
  source ~/passkmp-test/env && mkdir -m 700 ~/passkmp-test/friend &&
  GNUPGHOME=~/passkmp-test/friend gpg --batch --passphrase '' --quick-gen-key 'pass-kmp test <friend@example.invalid>' \
    rsa2048 default never &&
  GNUPGHOME=~/passkmp-test/friend gpg --armor --export friend@example.invalid > ~/passkmp-test/friend.asc &&
  cd ~/passkmp-test/other && git pull && echo friend@example.invalid >> .gpg-id && git commit -am 'Add a friend' &&
  git push origin HEAD
  ```

  Choose **Sync now**. The main window says that the store has no key for `friend@example.invalid`.
  - Choose **Import key…**. The system's own file dialog opens. Cancel it: nothing has changed.
  - Choose **Import key…** again, and `friend.asc` in `~/passkmp-test`. The question has the fingerprint that
    `GNUPGHOME=~/passkmp-test/friend gpg --fingerprint` prints. Enter does nothing. Choose **Trust this key**: the
    warning is gone, and a new entry can be saved.
- [ ] Take the friend out again, and choose **Sync now**:

  ```sh
  source ~/passkmp-test/env && cd ~/passkmp-test/other && git pull && sed -i '/^friend@/d' .gpg-id &&
  git commit -am 'Remove the friend' && git push origin HEAD
  GNUPGHOME=~/passkmp-test/friend gpgconf --kill gpg-agent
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

This version never writes an entry, and never commits or pushes a change to a file. It makes its own clone in
`~/.local/share/passkmp`, syncs only that, and leaves `~/.password-store` alone. `pass` keeps working beside it.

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
- [ ] A login restarts it: the icon is in the tray, and no window opened.
- [ ] After those days, **the store is unchanged**. In a terminal:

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

  There is no `passkmp` command on macOS.
  - *If the script finds no JDK 25:* set `JAVA_HOME` to one.
- [ ] The setup works as in A3.
- [ ] The icon is in the menu bar. Its menu has the same items as in A9, and **Open popup** opens a popup that takes typing.
- [ ] Copy a password with the popup, and paste it. After 45 seconds it is gone.
- [ ] If you use a clipboard manager, look at its history: it shouldn't have kept the password, as the app marks it as
  secret (`org.nspasteboard.ConcealedType`). Whether the mark works isn't known, so note what you see.
- [ ] **Unlock an entry in the main window, choose Show, and minimise the window. Restore it from the Dock.** The entry is
  locked, and the password can't be seen, not even for a moment. The Dock's small picture of the window may still show it:
  note if it does.
- [ ] With another program in front, ⌥⌘P opens the popup, and it takes typing at once. Change the hotkey in the settings: only
  the new one works. Leave it empty: none does.
- [ ] Have the PIN remembered, and let the computer sleep. The PIN is forgotten, and an unlocked entry is locked. The same
  goes for switching to another user. Locking only the screen isn't expected to do that. Use Forget PIN.
- [ ] ⌘Enter in the popup copies the URL.
