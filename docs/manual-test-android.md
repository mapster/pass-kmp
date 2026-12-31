# Manual test of the Android app

What only a person with a phone and a YubiKey can check. It is for whoever makes a release, and for anyone who wants to
try the app with a phone and a YubiKey of their own. Everything else has automated tests, on a virtual phone with a
simulated key. **Tick the boxes in a copy of this file**, so that they are empty here for the next one.

Parts 1 to 5 have been done with a YubiKey 4 and a YubiKey 5, on one phone, with Android 17. Nobody has done part 6, or
tried another phone or another browser than Chrome and Firefox.

**The test YubiKey** is a spare one, whose keys may be erased. `scripts/setup-hw-test-card.sh` sets it up, as in A1 of
the [manual test of the desktop app](./manual-test-desktop.md). Without one, do part 1, and read the beginning of part 4
before you go on.

Each part can be done on its own. They are in the order of what they need:

| Part | Needs | Uses |
|---|---|---|
| 1. The test app | the phone and a cable | a simulated key, and a store on your computer |
| 2. The signing key | the computer and the test YubiKey | nothing on the phone |
| 3. USB | a USB-C adapter and the test YubiKey | the test repository |
| 4. NFC | your real YubiKey | **your real store** |
| 5. Chrome and Firefox | part 4 | your real store |
| 6. A day of use | part 4 | your real store |

Rules that keep this safe:

- **Only one YubiKey at a time**: the test one in parts 2 and 3, the real one from part 4 on. Put the other one away.
- **In part 4 you type the PIN once. If it is refused, stop.** Never try a second time to see whether it was a typing error.
- `adb` may see several devices, such as a virtual phone. So every command here names yours, and stops when `PHONE` isn't
  set.
- When something differs and the text here doesn't help, note the step, what the screen said, and
  [the log](#the-log).

## The commands

Use bash or zsh, in the root of this repository. In **each new terminal**, first:

```sh
export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
adb devices -l
```

It lists the devices, each with its serial number first and `model:` further on. Then set the serial
number of the line with your phone, not one that begins with `emulator-`:

```sh
PHONE=0000000000
adb -s "${PHONE:?}" shell getprop ro.product.model
```

The last command must print the model of your phone.

- *If the phone isn't listed:* in the phone's settings, About phone, tap **Build number** seven times. Then turn on **USB
  debugging** under System, Developer options, connect the cable, and allow this computer on the phone.
- *If it says `unauthorized`:* the question is on the phone's screen.
- Turn USB debugging off again when you are done with all of this.
- **If the phone has a work profile:** `--user 0` in the commands that install keeps the app out of it. Without that, adb
  installs in every profile. To see whether a profile has the app, look at the tab for work in the list of apps. To remove
  it from there and nowhere else, take the number of the profile from the first command, often 10, for the second. The
  test app is `no.rosbach.pass.test`, and the real one `no.rosbach.pass`:

  ```sh
  adb -s "${PHONE:?}" shell pm list users
  adb -s "${PHONE:?}" shell pm uninstall --user 10 no.rosbach.pass.test
  ```

## Part 1: the test app, without a YubiKey

`pass test` is the real app with three differences: its YubiKey is simulated, a yellow strip above each screen holds that key
to the phone, and it is another app for Android. So it never touches the real one, if that is there. The store is made up,
and a program on your computer serves it. The phone reaches it through the cable, so **the cable stays connected**.

**The PIN is `123456`.** All logins are `alice`, and the password of an entry is `pw-` and its name, such as
`pw-personal/example.com`.

### 1.1 Write down what to put back

- [ ] In the phone's settings, open **Passwords, passkeys & accounts**. Write down what is under **Preferred service**, and
  which additional services are on. The names differ a little between phones.
- [ ] In Chrome, open Settings, **Autofill Services**. Write down which of the choices is on.
- [ ] In Firefox, open Settings, **Passwords**. Write down what **Save passwords** says, and whether **Autofill in
  Firefox** is on.
- [ ] Write down what this prints, too:

  ```sh
  adb -s "${PHONE:?}" shell settings get secure autofill_service
  ```

### 1.2 The server and the app

- [ ] Start the server, in a terminal of its own. It is ready when the file `port` is there, which can take minutes the first
  time.

  ```sh
  rm -rf ~/passkmp-phone && mkdir ~/passkmp-phone && ./kotlin run -m phoneServer -- ~/passkmp-phone
  ```

  That directory is only for this test. Each start makes another key. So when you have to start the server again, also do the
  next point again.
- [ ] In another terminal, with `PHONE` set: build and install the app, and give it the key and the way to the server.

  ```sh
  ./kotlin build -m androidTestApp &&
  adb -s "${PHONE:?}" install --user 0 -r build/tasks/_androidTestApp_buildAndroidDebug/gradle-project-debug.apk &&
  adb -s "${PHONE:?}" shell pm clear no.rosbach.pass.test &&
  adb -s "${PHONE:?}" shell mkdir -p /sdcard/Android/data/no.rosbach.pass.test/files &&
  adb -s "${PHONE:?}" push ~/passkmp-phone/key.asc /sdcard/Android/data/no.rosbach.pass.test/files/ &&
  adb -s "${PHONE:?}" reverse "tcp:$(cat ~/passkmp-phone/port)" "tcp:$(cat ~/passkmp-phone/port)"
  ```

  - *If `install` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`:* an app from another build is there.
    `adb -s "${PHONE:?}" uninstall no.rosbach.pass.test`, and again.
  - *If the cable was out:* only the last line is needed again.

### 1.3 The first run

- [ ] Open **pass test**. The strip says "TEST APP with a simulated key", with **Too short** and **Hold key**.
  - *If it says that `key.asc` is missing:* do the last point of 1.2 again, and open the app again.
- [ ] Choose **Use this YubiKey**. It asks to hold the YubiKey to the phone. Tap **Hold key** in the strip: the phone
  vibrates, and an address is asked for. Tap **Take key away**.
- [ ] Tap the field for the address, and have the computer type it:

  ```sh
  adb -s "${PHONE:?}" shell input text "$(printf %q "$(cat ~/passkmp-phone/url)")"
  ```

  Choose **Clone**, and **Trust** for the host. It is your own computer.
- [ ] The PIN pad comes. Type a **wrong** PIN once, such as `111111`, then **Hold key**. It says "Wrong PIN. 2 attempts
  left.", and the pad is there again. Take the key away, type `123456`, and hold it again.
  - *If it fails after several wrong PINs, or after a long wait:* the server gives 120 seconds to log in, and typing PINs
    counts towards that. Choose **Clone** again.
- [ ] Choose **Trust these keys**. Five entries are listed. When Android asks whether the app may notify you, allow it.

### 1.4 The screens

- [ ] Open `example.com`, choose **Unlock**, and tap **Too short**. It says "The YubiKey was gone too soon. Hold it a little
  longer.", and doesn't ask for the PIN again. **Hold key** shows the login.
- [ ] Leave the app and come back: the entry is locked, and the PIN is still known.
- [ ] Go back with a swipe from the edge, from an entry, from the settings, from the PIN pad and from the request for the
  key. Each goes back by one, and nothing is lost that you typed without a question.
- [ ] Make an entry with **New entry** and **Generate**, and save it. **Details** says that a commit isn't pushed. **Sync
  now** and **Hold key** push it.
- [ ] Turn the phone while you type in that form, and at the PIN pad. What you typed stays. On a turned phone, **Cancel** and
  "Use the keyboard" at the pad need scrolling. That is known.
- [ ] Nothing is under the camera or cut off, in the light and the dark theme, and with the largest letters. On a very
  small screen, some buttons need scrolling, such as **Trust this key**. That is known.
- [ ] The app can't be seen among the recent apps, and a screenshot of it is refused or black.
- [ ] If another app draws over the screen, such as a chat bubble or a filter for the light, it goes away while this app is
  in front. That is on purpose.
- [ ] If you can, turn TalkBack on, and type the PIN on the pad with it.

### 1.5 The notification and the clipboard

- [ ] While the PIN is remembered, there is a notification "YubiKey PIN remembered". Swipe it away. The app then asks for
  the PIN.
  - *If it can't be swiped away, or comes back by itself:* a fault worth reporting.
- [ ] Unlock again. In the notification, **Forget PIN** does the same.
- [ ] Unlock again, begin a **New entry**, type a name and a password, and go home without saving. The notification,
  opened up, has one more line: "A password isn't saved yet. Tap to open it." Swipe it away: the PIN is forgotten, and a
  notification "Unsaved password" is left. Tap that. What you typed is still there. Discard it.
- [ ] Copy a password from the list, and paste it in another app. After 45 seconds it can't be pasted.
- [ ] Copy one, turn the screen off, and wait for 2 minutes. Turn it on, unlock, and paste: it is gone. It may only have
  been cleared as the screen went on, since the phone sleeps. That is known.
- [ ] When you copy, Android shows a small panel. The password in it is dots. **Its share button shows the password.** No
  app can prevent that, as far as we know. So don't use that button with a real one.

### 1.6 Pages to fill in

- [ ] Make some pages, in a third terminal with `PHONE` set. Your computer serves them, and nobody else can reach them.

```sh
mkdir -p ~/passkmp-pages && cd ~/passkmp-pages &&
page() { printf '<!DOCTYPE html><meta name=viewport content="width=device-width"><title>%s</title><h1>%s</h1>%s\n' \
    "$1" "$1" "$2" > "$1.html"; } &&
page login '<form action=welcome.html><input name=user autocomplete=username placeholder="User name"><br>
<input name=password type=password autocomplete=current-password placeholder=Password><br><button>Log in</button></form>' &&
page user '<form action=password.html><input name=user autocomplete=username placeholder="User name"><br>
<button>Next</button></form>' &&
page password '<form action=welcome.html><input name=password type=password autocomplete=current-password
placeholder=Password><br><button>Log in</button></form>' &&
page signup '<form action=welcome.html><input name=user autocomplete=username placeholder="User name"><br>
<input name=p1 type=password autocomplete=new-password placeholder="New password"><br>
<input name=p2 type=password autocomplete=new-password placeholder=Again><br><button>Sign up</button></form>' &&
change='<input name=old type=password autocomplete=current-password placeholder="Old password"><br>
<input name=p1 type=password autocomplete=new-password placeholder="New password"><br>
<input name=p2 type=password autocomplete=new-password placeholder=Again><br><button>Change</button></form>' &&
page change "<form action=refused.html>$change" &&
page refused "<p>That password is too long. Your password was not changed.</p><form action=welcome.html>$change" &&
page welcome '<p>Welcome</p>' &&
adb -s "${PHONE:?}" reverse tcp:8765 tcp:8765 && python3 -m http.server 8765 --bind 127.0.0.1
```

  The pages are at `http://localhost:8765/` in the phone's browser. What you send is in the address of the next page, so
  **never type a real password there**. `change.html` refuses the first try, whatever you send, as many sites do with a
  password that is too long or has the wrong symbols.

### 1.7 Chrome

The names in Chrome are as in
[Google's description](https://android-developers.googleblog.com/2024/10/chrome-3p-autofill-services.html).

- [ ] In **pass test**, open **Settings**, and under "Fill passwords in other apps" choose **Turn on**. Android asks whether
  you want this app: say yes. Back in the app it says "This is on."
  - *If Android's question doesn't come:* choose **pass test** as the preferred service, where you looked in 1.1.
- [ ] In Chrome: Settings, **Autofill Services**, **Autofill using another service**. Chrome wants to restart.
- [ ] Open `http://localhost:8765/login.html` in Chrome, and tap **User name**. Above the keyboard, **Search in pass…** is
  offered.
  - *If nothing is offered:* close the keyboard and tap the field again. Then try another keyboard, such as Gboard, or
    look for a menu at the field, which offers the same. Note which of them helped.
  - *If Chrome offers passwords of its own:* the choice in Chrome isn't on, or Chrome hasn't restarted.
- [ ] Tap it, choose `example.com`, and read the question: it says that this page isn't encrypted, which is true. Choose
  **Fill in anyway**. Give the PIN if it asks, and **Hold key**. Both fields are filled in: `alice`, and a password.
- [ ] Load the page again. `personal/example.com` is now offered by name. Choose it, and **Fill in anyway**, which is asked
  each time on a page that isn't encrypted. It takes the key once, and no PIN.
- [ ] `user.html`: choose the entry, hold the key, tap **Next**, and choose it on the next page. That takes no key.
- [ ] `signup.html`: tap **New password** and then **New password…**. Give it a name, such as `personal/made-in-chrome`, and
  choose **Save and fill**. All three fields are filled in, and Android doesn't ask to save it when you send the form.
- [ ] `change.html`: tap a field for the new password, and **New password…**. The sheet is for replacing the password of
  `personal/made-in-chrome`, which was filled in there last. If it names none, choose it below, and if it names another
  one, choose **Save as another** first. It says that the old password is filled in too. **Update and fill**, with the key:
  both are then in the form.
- [ ] Send it. The site refuses that password. On the page that says so, tap **New password…** again. The sheet now has a
  choice for the old password, with **The one from before** chosen, and says why. **Update and fill**, with the key. Send
  it: this time it says "Welcome". Look at what comes after `old=` in the address of that page. It is the
  same as in the address of the page that refused, so the one from before was sent, and not the one that was refused.
  - *If there is no choice:* more than 10 minutes have passed, or you have left the main window of the app since, swiped
    its notification away, or used **Forget PIN**. Each of these wipes the password from before.
- [ ] `login.html`: type a user name and a password by hand, and send it. Android asks whether to save it. Say yes: the app
  opens with what you typed, as a new entry. It has no **Generate**. Below, it offers the entries of this site.
- [ ] There, choose `personal/example.com`, unless the user name that you typed is `alice`. The sheet says which user
  the password is for. **Update**, with the key: it asks, as that entry is for `alice`. **Save as another** goes back
  to the new entry, and nothing was replaced. **Update anyway** would do it.
- [ ] Go home without saving, open the app, and choose **Settings**, **Quit**. It shows that login first. Discard it:
  **Cancel**, then **Discard**. The app ends.
- [ ] On `login.html` again, tap **Search in pass…** and choose an entry. It asks for the PIN, as Quit has ended the app.
  Go home while it asks for the key. Nothing asks for it any more, also not in the app.
- [ ] Lock the phone while `login.html` is open and its field is chosen. Nothing is offered while it is locked. Unlock it,
  and tap the field: the entry is offered again.
- [ ] *If you use a private space or a work profile:* the app outside isn't offered in there. It would have to be
  installed there too, with a setup of its own.

### 1.8 Firefox

- [ ] In Firefox: Settings, **Passwords**. Turn off **Autofill in Firefox**, and choose **Never save** under **Save
  passwords**. Otherwise Firefox and this app both offer something.
- [ ] Do the points of 1.7 from `login.html` on, with another name for the new entry. The entry you chose in Chrome is
  offered at once here, as it is remembered for the site.
  - *If nothing is offered:* note the version of Firefox.

### 1.9 Put everything back

- [ ] In the phone's settings, choose the preferred service and the additional ones that you wrote down in 1.1. This
  prints what it did then:

  ```sh
  adb -s "${PHONE:?}" shell settings get secure autofill_service
  ```

  If you go on with part 4 today, you can leave Chrome and Firefox as they are. Otherwise put them back, too.
- [ ] Remove the app, with all that it has, and the ways to your computer:

  ```sh
  adb -s "${PHONE:?}" uninstall no.rosbach.pass.test
  adb -s "${PHONE:?}" reverse --list
  adb -s "${PHONE:?}" reverse --remove "tcp:$(cat ~/passkmp-phone/port)"
  adb -s "${PHONE:?}" reverse --remove tcp:8765
  ```

  Only remove those two. If the list has others, they aren't from here.
- [ ] Press Ctrl+C in the terminals of the server and of the pages. Then `rm -r ~/passkmp-phone ~/passkmp-pages`.

## Part 2: the signing key, with the test YubiKey

- [ ] Go through part 1 of [the key that signs the Android app](./android-signing-key.md), on the computer. It is a rehearsal
  with a key that is thrown away. It has nothing to do with the PIN of your store.

The APK that it makes, in `~/passkmp-rehearsal`, is for part 3. Before part 4, go through its part 2.

## Part 3: USB, with the test YubiKey

Here the app talks to a real YubiKey, but what goes wrong costs nothing: the PIN of the test YubiKey is `123456`, and it
can be set up anew.

You need the test repository from part A of the [manual test of the desktop app](./manual-test-desktop.md), which knows
the SSH key of the test YubiKey and has `personal/example.com`. The YubiKey takes the phone's only port, so the cable is
only in for the installation.

### 3.1 Install

- [ ] Put your real YubiKey away.
- [ ] Connect the cable, and set `PHONE`. Install the APK from part 2:

  ```sh
  adb -s "${PHONE:?}" install --user 0 -r ~/passkmp-rehearsal/passkmp_"$(cat packaging/version)".apk
  ```

  - *If you haven't done part 2:* `./kotlin build -m androidApp`, and install
    `build/tasks/_androidApp_buildAndroidDebug/gradle-project-debug.apk` in the same way.
  - *If it fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`:* the app on the phone is signed with another key. **If it has
    your real store**, open it and see that Details has nothing that isn't pushed. Then `adb -s "${PHONE:?}" uninstall
    no.rosbach.pass`, and again.
  - Without a cable: copy the APK to the phone and open it there. Android asks you to allow that for the app that opens
    it. Take that back afterwards.
- [ ] Unplug the cable.

### 3.2 The first run

- [ ] **Which YubiKey is it?** Read the number on the one in your hand: it is the test one. On the computer, `ykman list`
  says the same.
- [ ] With the app closed, plug it in. No app and no web page opens.
- [ ] Open **pass**, and choose **Use this YubiKey**. Android asks once whether the app may use the device. Say **no**
  first: it doesn't ask again. Pull the YubiKey out and plug it in: it asks again. Say yes.
- [ ] Give the address of the test repository, and trust the host after comparing its fingerprint.
- [ ] Type a **wrong PIN, once**: `111111`. It says "Wrong PIN. 2 attempts left." Then the right one. That sets the count
  back to 3.
- [ ] Compare the fingerprint of the key, and choose **Trust these keys**. The entries are there.
- [ ] *If the app asks for the file of a key*, with **Import key…**: when Android ends the app while you choose the file, the
  choice is lost. Choose it again. That is known.

### 3.3 Use it

- [ ] Unlock and copy an entry, make one and sync. Each works with the YubiKey plugged in, without holding anything.
- [ ] Pull it out while it works, as soon as you have tapped **Unlock**. It says that the YubiKey was gone too soon. Plug
  it in: it goes on, **without the PIN**.
  - *If it asks for the PIN, or stops with an error:* note what it says.
- [ ] Choose **Forget PIN** in the settings, with the YubiKey plugged in. Unlock an entry: it asks for the PIN.
  - *If it shows the entry without asking:* the YubiKey wasn't locked. That is a fault worth reporting.
  - Known: when you swipe the notification away while the app isn't in front, a YubiKey that stays plugged in isn't locked.
    The app asks for the PIN all the same, and Android lets no other app use the YubiKey without asking you.
- [ ] *If it says "The YubiKey doesn't answer. Pull it out and plug it in again.":* do that. It must help. Note what you
  did before.
- [ ] With a touch: on the computer, **with only the test YubiKey plugged in**, and its number in `KEY` as in the signing
  guide:

  ```sh
  ykman --device "${KEY:?}" openpgp keys set-touch dec on
  ```

  It asks for the admin PIN, `12345678`. On the phone, unlock an entry: the YubiKey blinks. Wait for 10 seconds, and touch
  it. Turn it off again on the computer, with `off` in place of `on`. **Never choose `fixed`.**
- [ ] Hold a bank card to the back of the phone while the YubiKey is plugged in and the app asks for the key. It may say
  that this isn't a YubiKey with your keys. When the card is away, the YubiKey is used. A card in the case of the phone
  does the same, so take the phone out of it.

### 3.4 The end

- [ ] Remove the app, before part 4: `adb -s "${PHONE:?}" uninstall no.rosbach.pass`. The test repository stays as it is.

## Part 4: NFC, with your real YubiKey

**It is safest after part 3**, which shows with a YubiKey that may break that the app works on your phone. If you do
this part without that, what you risk is **at most one of your 3 attempts at the PIN**, if you follow it. The app reads
how many attempts are left before it sends a PIN. **A PIN that was refused is never sent again**, also when the YubiKey
was taken away before it could answer: then the count tells. The right PIN is remembered, and sent again at each tap.
That costs nothing, as it sets the count back to 3. The app has no command that could erase or change a key.

### 4.1 Before

- [ ] You have made a backup of your store, as in D10 of the [manual test of the desktop app](./manual-test-desktop.md).
- [ ] Put the test YubiKey away. On the computer, **with only your real YubiKey plugged in**, compare its number, and look at
  it. This costs no attempt and needs no PIN:

  ```sh
  ykman list
  ykman openpgp info
  ```

  It says `PIN tries remaining: 3`. `gpg --card-status` says the same as the first number of "PIN retry counter".
  - *If it is less than 3:* first use the right PIN on the computer, such as with `pass show`. That sets it back to 3.
- [ ] `ykman info` shows that OpenPGP is enabled over NFC. Then unplug the YubiKey.
- [ ] Connect the cable, set `PHONE`, and install the APK that is signed with your real key, from part 2 of the signing
  guide. It is in another directory than that of the rehearsal:

  ```sh
  adb -s "${PHONE:?}" install --user 0 -r ~/passkmp-apk/passkmp_"$(cat packaging/version)".apk
  ```

  What can go wrong is in 3.1. With the APK of the rehearsal, you would have to uninstall the app for the first real one,
  and set it up again. Then unplug the cable.
- [ ] Turn NFC on. Take the phone out of its case if there is a card in it.

### 4.2 Only the public key

- [ ] Open **pass**, and choose **Use this YubiKey**. Hold the YubiKey flat to the back of the phone, below the camera,
  until it no longer says "Reading the YubiKey. Keep it there." **It doesn't ask for a PIN.**
  - *If it asks for a PIN here:* choose Cancel, and stop. That is a fault.
  - *If nothing happens:* move it slowly up and down. The place differs between phones, and is often in the upper half
    of the back.
  - *If it says "This phone's NFC can't do this. Plug the YubiKey in.":* NFC won't work on this phone. Go on with the
    adapter, and leave out what is about NFC.
- [ ] The SSH key that it shows is the one that your git host has. So the app reads the right card.
- [ ] No web page has opened, now that you take the YubiKey away.

### 4.3 The PIN, once

- [ ] Give the address of your real store, and trust the host after comparing its fingerprint.
- [ ] The PIN pad comes. **Type the PIN of OpenPGP slowly**, look at the number of dots, and choose OK. Hold the YubiKey
  to the phone, and keep it there until it no longer says "Reading the YubiKey. Keep it there."
  - ***If it says "Wrong PIN":* stop.** The pad comes again, with the attempts that are left. **Don't type anything.** Choose
    Cancel, and close the app. On the computer, look with `ykman openpgp info` how many are left, and use the
    right PIN there once, which sets it back to 3. Then find out what differed before you try again on the phone.
  - *If it says that it was gone too soon:* hold it again. It doesn't ask for the PIN again. If the PIN was right, this
    costs no attempt. If it was wrong, it now says so, without sending it a second time.
  - *If the clone fails after a long wait:* the server gives 120 seconds to log in, and typing the PIN counts towards
    that. Look at the attempts on the computer, and then choose **Clone** again.
  - *If it fails in another way:* look at the attempts on the computer before you do anything else.
- [ ] On the computer, `ykman openpgp info` still says 3. Unplug the YubiKey again.
- [ ] Compare the fingerprint of each key with `gpg --list-keys`, before you choose **Trust these keys**.
- [ ] The entries are those that `pass ls` shows.

### 4.4 Use it

- [ ] Copy a password. It takes one tap, and the phone vibrates when it finds the YubiKey, and when it is done.
  Paste it, and compare it with `pass show`.
- [ ] Tap **too short**: only touch the phone with the YubiKey. It says "Hold it a little longer." The next tap goes on
  without the PIN.
- [ ] Choose **Forget PIN**, and unlock an entry. While the PIN pad is there, hold the YubiKey to the phone and take it
  away again. Type the PIN. It now asks for the YubiKey, without saying that it was gone too soon.
- [ ] Copy another, and **leave the YubiKey at the phone**. Go home, open another app, and lock the phone. Yubico's web
  page doesn't open.
  - *If it does:* note what you did. It is annoying, but no secret is in it.
- [ ] With the YubiKey still there, choose **Quit** in the settings. No web page opens.
- [ ] Turn the phone while the YubiKey lies there. It may have to be lifted once before the app sees it again. Note
  whether that bothers you.
- [ ] Choose **Forget PIN** while the YubiKey lies there, and unlock an entry. It asks for the PIN.
- [ ] Turn NFC off, and unlock an entry. The app says that NFC is off, with a button to the settings. Turn it on there, and
  come back: a tap works. Do it again with the quick settings, without leaving the app.
- [ ] Hold a bank card to the phone when it asks for the key. It says "That isn't a YubiKey with your keys. Try the right
  one." The YubiKey works after that.
- [ ] If your YubiKey wants a touch: it blinks while you hold it. Touch it, and keep it there. Another time, go home while
  it blinks, without taking it away. Yubico's page doesn't open.
- [ ] **USB and NFC at once**, if it can be plugged in to the phone: do that with NFC turned on, and allow it. Unlock an
  entry. Then hold the phone so that the YubiKey is near its back too, as far as the adapter lets you, and unlock another.
  Each works, or asks for the key once more, without the PIN.

## Part 5: Chrome and Firefox, with your real store

- [ ] Write down the settings as in 1.1, unless you have done that. Then turn **pass** on as in 1.7 and 1.8, for Android,
  Chrome and Firefox.
- [ ] In Chrome, log in to a site that you use and that isn't important. The entry with its name is offered. It asks for
  the key, and both fields are right. An encrypted page of a site that the entry is named after comes without a question.
- [ ] The same in Firefox.
- [ ] In an app with a login of its own. The first time, it asks whether the entry is for that app. The next time, it
  doesn't.
- [ ] After a fill, **leave the YubiKey at the phone**. The browser doesn't open Yubico's page.
- [ ] A site that asks for the user name first and the password on the next page takes one tap of the YubiKey.
- [ ] **A new account**, on the pages of 1.6, not on a real site. Set up the pages, open `signup.html`, and let
  **New password…** make an entry `test/phone`. On the computer, `pass git pull` and `pass show test/phone` give the same
  password as the page got.
  - *If the app says that it isn't pushed, or the computer doesn't have it:* that is as it should be. It is sent with the
    next tap. If that is for a fill, it may say "Sending your changes to the server. Keep the key there." for up to 10
    seconds. **Fill now** doesn't wait for it. In a USB port, the YubiKey may work for up to 30 seconds after a fill.
- [ ] **Change it**, on `change.html`, with **Update and fill**, and send it. The page refuses that. Change it again there,
  with **The one from before** as the old password. On the computer, after `pass git pull`, `pass show test/phone` has the
  newest one.
- [ ] Practise [getting an old password back](#an-old-password-from-the-git-history) with `test/phone`, before you need it.
- [ ] When you are done with `test/phone`, delete it in the app, and sync. Remove the way to the pages as in 1.9.

Only then change the password of a real account, and log in with the new one right away, to see that the site has taken it.

### An old password, from the git history

When a site refuses a new password, the entry has it already. The app keeps the one from before for 10 minutes, for another
try with **New password…** at the same site. **It only has that in memory:** it is gone when you forget the PIN, swipe the
notification away, leave the main window of the app or quit it, and when Android ends the app. If you chose the wrong one of
the two, the other may be gone from the phone, too. All of them stay in the git history. The phone can't show that, but a
computer with `pass` can:

- [ ] Sync the phone, and get the changes. Then list those of the entry, the latest first:

  ```sh
  pass git pull
  pass git log --oneline -- test/phone.gpg
  ```

- [ ] Take the number at the beginning of the line **below** the change that you want to go back from, put it in place of
  the zeros, and look at what the entry was then. It needs the YubiKey.

  ```sh
  COMMIT=0000000
  pass git show "${COMMIT:?}:test/phone.gpg" | gpg -d
  ```

- [ ] If that is the password that the site takes, make it the one of the entry again, and sync the phone:

  ```sh
  pass git checkout "${COMMIT:?}" -- test/phone.gpg && pass git commit -m "Go back to the old password" && pass git push
  ```

  This puts back all lines of the entry as they were then.

### What is known

So that it doesn't surprise you:

- When you type wrong PINs during a sync, that counts towards the 120 seconds that the server gives to log in. A sync that
  fails for that has lost nothing. Start it again.
- **A fill gets no changes from the server** over NFC. If you only fill in and never open the app, open it now and then.
- An entry whose last folder or name looks like a site is offered there, even if it isn't one: `personal/google/jane.kim`
  at `jane.kim`. You see its name before you tap it, and it asks the first time when it can't be sure.
- An entry that is renamed on another device loses the sites that were remembered for it.
- Nothing is offered on a site whose address is an IPv6 address.
- When Android gets new settings from Google while you fill in, the form stays empty. Tap again.

## Part 6: a day of use

- [ ] Type the PIN in the morning, and use the app some times through the day. Hours later, a fill takes only the tap, and
  the notification is still there.
  - *If the PIN is gone and the notification too:* Android ended the app. Note how long it took, and what the phone's
    settings say under Apps, pass, about its battery use. "Restricted" always does that.
- [ ] In the evening, look at how much of the battery the app has used. More than a few percent is worth reporting.
- [ ] Swipe the notification away. The next fill asks for the PIN.
- [ ] In the settings, turn off "Remember the PIN until you forget it", and set "Forget the PIN after" to 10 minutes. Type
  the PIN, and let the phone sleep for longer than that. The PIN is forgotten when it wakes. Set it back.
- [ ] Restart the phone. The PIN is forgotten, there is no notification, and filling in works again without opening the
  app first.
- [ ] Swipe the app away from the recent apps. The notification and the PIN stay.
- [ ] If your git server is at home: sync there. Android asks about devices on the local network, and yes makes it work,
  also by a name that ends in `.local`. A server with an IPv6 address was never tried: if yours has one, note whether it
  works. Away from home, a sync fails after a while, and filling in works as before.

Also known: when you force the app to stop, or block all its notifications, Android ends it at once. The PIN is gone then,
but **a password that you had copied stays on the clipboard**. Copy something else. And a sync that waits for a tap gives up
after 2 minutes.

## Go back

- [ ] In the app, Details says that nothing waits to be pushed. **What isn't pushed is lost when you uninstall it.** If you
  can't sync, don't uninstall it.
- [ ] Put the preferred service back, and the settings of Chrome and Firefox, to what you wrote down in 1.1.
- [ ] `adb -s "${PHONE:?}" uninstall no.rosbach.pass`. The store on the server, the YubiKey and the other devices stay as
  they are.

## The log

It has no passwords, logins or PINs of the app, and only what the app itself logged. Read it before you pass it on, all the
same: it can have the names of entries. For the test app, the first line is `APP=no.rosbach.pass.test`.

```sh
APP=no.rosbach.pass
adb -s "${PHONE:?}" logcat -d --uid="$(adb -s "${PHONE:?}" shell cmd package list packages -U "$APP" |
    sed -n "s/^package:$APP uid://p" | tr -d '\r')" > ~/passkmp-log.txt
```
