# The key that signs the Android app

Android only takes an update of an app when it is signed with the same key as the app that is there. This makes that key,
puts it on a YubiKey, and keeps an encrypted copy. You do it, never an agent.

**Whoever loses both the YubiKey and the backup can never update the app.** They must uninstall it, which deletes what it
has on the phone, and set it up anew. The store isn't lost, as it is on the server, but changes that weren't pushed are.
Whoever else gets the key can make an app that your phone takes for an update of this one.

- **Part 1 is a rehearsal**, with the test YubiKey and a key that is thrown away. It needs no phone and no adapter.
- **Part 2 is the real one**, with your real YubiKey. Do it when part 1 has worked.

**None of the `ykman` commands here has been tried by whoever wrote this.** They were compared with
[Yubico's documentation](https://docs.yubico.com/software/yubikey/tools/ykman/PIV_Commands.html) and with ykman 5.8.0. What
was tried is `openssl`, and `scripts/build-apk.sh` with a file and with a simulated token, but not with `libykcs11.so`.

## Before you begin

A YubiKey has several applications that know nothing of each other. The keys of your store are in **OpenPGP**. This key goes
into **PIV**.

- **PIV has a PIN of its own**, and a PUK that unblocks it. They aren't the PIN and the admin PIN of OpenPGP, even where
  they are the same numbers from the factory: `123456` and `12345678`. Each allows 3 attempts.
- `ykman piv …` never touches the OpenPGP keys, not even `ykman piv reset`, which erases all that is in PIV and nothing
  else. **Never run `ykman openpgp reset`, `ykman config reset` or `scripts/setup-hw-test-card.sh` here.** The first and
  the last erase the keys of a store.
- `ykman piv info` changes nothing and costs no attempt. It shows how many are left for the PIN: `3` before firmware 5.3,
  and `3/3` from that on.

What your firmware can do, which `ykman info` shows:

| Firmware | The management key can be | Keys that fit in a slot |
|---|---|---|
| 4.3.7, the test YubiKey | TDES only | RSA up to 2048, ECC P-256 and P-384 |
| 5.0 to 5.3 | TDES only | the same |
| 5.4 to 5.6 | TDES from the factory, or AES | the same |
| 5.7 and later | AES-192 from the factory, or another | also RSA 3072 and 4096 |

RSA-2048 is on all of them, so that is what is used here. The command for the management key below names no type. Then
ykman keeps the type that the YubiKey has, which is right for each.

### Which YubiKey is it?

Every command that changes something names the serial number of the YubiKey. If another one is plugged in, ykman says
"Failed connecting to a YubiKey with serial", and does nothing. So set it once in each new terminal, and **plug in only
the YubiKey that the part is for**:

```sh
ykman list
```

It prints one line, with the serial number at the end. It is also printed on most YubiKeys. Compare it, and then
set it, with your number in place of this one:

```sh
KEY=12345678
```

The commands say `"${KEY:?}"`, so that they stop when you have forgotten this.

- *If ykman can't open the YubiKey:* gpg or pass-kmp may hold it. Quit pass-kmp from the tray, and run
  `gpgconf --kill scdaemon`.

### What is needed

- [x] `ykman`, and the packages `ykcs11` and `pcscd`: `sudo apt install yubikey-manager ykcs11 pcscd`
- [x] A JDK on the `PATH`, 17 or newer, `python3`, and the Android SDK with build-tools.

## Part 1: the rehearsal, with the test YubiKey

### 1.1 Look at it

- [x] Unplug your real YubiKey, and plug in the test one. Set `KEY` as above, to **the number of the test YubiKey**.
- [x] This only reads:

  ```sh
  ykman --device "${KEY:?}" piv info
  ```

  It says `PIN tries remaining:` and `3`, or `3/3`, and has no line that begins with `Slot 9C`.
  - *If there is a slot 9C:* something is there already, and importing a key **replaces it without asking**. Stop, unless
    you know that it is from an earlier rehearsal.
  - Firmware before 5.3 doesn't tell of a key that has no certificate. It also says `Private key type: EMPTY` for each
    slot, also when there is a key.

### 1.2 PIN, PUK and management key

Choose a PIN and a PUK of 6 to 8 digits, and write them down. All of these ask, and show nothing of what you type.

- [x] The PIN. The current one is `123456`, unless you have changed it.

  ```sh
  ykman --device "${KEY:?}" piv access change-pin
  ```

- [x] The PUK. The current one is `12345678`.

  ```sh
  ykman --device "${KEY:?}" piv access change-puk
  ```

  - *If one of them is refused:* it says how many tries are left. Stop, and find out which one is right. A blocked PIN is
    unblocked with the PUK: `ykman --device "${KEY:?}" piv access unblock-pin`. When both are blocked, only
    `ykman --device "${KEY:?}" piv reset` helps, which erases all of PIV.
- [x] The management key, which importing needs. This makes a random one that only the YubiKey has, behind the PIN. When it
  asks for the current one, press Enter for the default. Then it asks for the PIN.

  ```sh
  ykman --device "${KEY:?}" piv access change-management-key --protect
  ```

- [x] `ykman --device "${KEY:?}" piv info` now also says that the management key is stored on the YubiKey, protected by
  the PIN. It still has 3 tries.

### 1.3 A key

In the rehearsal, make it on this computer. The files are in the memory, and gone when the computer is turned off.

- [x] Think of a password for the backup. Then:

  ```sh
  mkdir -m 700 /dev/shm/signing && cd /dev/shm/signing && umask 077 &&
  openssl req -x509 -newkey rsa:2048 -sha256 -days 10000 -subj '/CN=rehearsal' -noenc \
      -keyout signing.key -out signing.crt &&
  openssl pkcs12 -export -inkey signing.key -in signing.crt -name pass-kmp -iter 1000000 -out signing.p12 &&
  openssl x509 -in signing.crt -noout -fingerprint -sha256
  ```

  openssl asks for the password twice. `signing.p12` has the key and the certificate, encrypted with it. The last line is
  the SHA-256 of the certificate. Write it down.
- [x] Check that the backup can be read. It asks for the password, and prints the same SHA-256:

  ```sh
  openssl pkcs12 -in /dev/shm/signing/signing.p12 -nokeys | openssl x509 -noout -fingerprint -sha256
  ```

### 1.4 Onto the YubiKey

- [x] Look once more which YubiKey is there: `ykman list`.
- [x] The key. It asks for the password of the file, and then for the PIN of PIV.

  ```sh
  ykman --device "${KEY:?}" piv keys import --pin-policy ONCE --touch-policy ALWAYS 9c /dev/shm/signing/signing.p12
  ```

  **Both options matter.** They can't be changed later without importing the key again. Without the first, slot 9c wants the
  PIN before each signature, which Java can't do.
- [x] The certificate, which Java finds the key by. This asks for the password of the file and for the PIN again, and from
  firmware 5.3 on for the PIN once more. With `--verify`, ykman then has the key sign something, so touch the YubiKey
  when it blinks.

  ```sh
  ykman --device "${KEY:?}" piv certificates import --verify 9c /dev/shm/signing/signing.p12
  ```

- [x] `ykman --device "${KEY:?}" piv info` has a slot 9C, whose fingerprint is the one that you wrote down, without
  the colons.

### 1.5 Build and sign

- [x] In the root of the repository:

  ```sh
  PASSKMP_SIGN=piv PASSKMP_SIGN_ALIAS='X.509 Certificate for Digital Signature' scripts/build-apk.sh ~/passkmp-rehearsal
  ```

  It first says which YubiKey has the key, with its serial number, and then builds for some minutes. Leave the YubiKey in.
  After the build it looks again, and stops when another one is there. Then it names the YubiKey once more, and asks for a
  "keystore password": that is the PIN of PIV. **If the number isn't the one in `KEY`, press Ctrl+C** in place of typing
  it. No PIN was sent then. After the PIN, touch the YubiKey each time it blinks, which should be three times.
  - *If it says that the PIN is wrong:* that cost one attempt. Don't guess again.
  - *If it says that there is no certificate with that name:* no PIN was sent. Run the command again without
    `PASSKMP_SIGN_ALIAS='…'`. It then lists the names, or uses the only one. Slot 9c is the one for "Digital Signature".
    Most YubiKeys also have one for "PIV Attestation", which is Yubico's.
  - *If it stops with an error after some seconds without a touch:* the YubiKey gave up waiting. Run it again.
  - *If it can't sign at all, though the PIN is right:* note what it says. Until that is solved,
    `PASSKMP_SIGN=/dev/shm/signing/signing.p12 scripts/build-apk.sh ~/passkmp-rehearsal` signs with the file. It is the same
    key, so the phone doesn't see a difference.
- [x] It prints the SHA-256 that you wrote down, and the name of the APK.

This APK is the one for part 3 of the [manual test](./manual-test-android.md).

### 1.6 The backup works, too

- [x] Sign the app with the file:

  ```sh
  PASSKMP_SIGN=/dev/shm/signing/signing.p12 scripts/build-apk.sh ~/passkmp-rehearsal
  ```

  It asks for the password of the file, and prints the same SHA-256.

### 1.7 Clean up

- [x] Delete the files of the rehearsal: `rm -r /dev/shm/signing`. The key stays on the test YubiKey, for part 3 of the
  manual test. To take it away after that, with **the test YubiKey** plugged in and its number in `KEY`:
  `ykman --device "${KEY:?}" piv reset`. It erases all of PIV on that YubiKey, and its PIN and PUK are those from the
  factory again.

## Part 2: the real key, with your real YubiKey

It is the same as part 1, but for what is here. Its APK can't replace one from part 1 on the phone: uninstall that first.
**It goes into another directory, `~/passkmp-apk`**, so that you can't mix them up. Write that in place of
`~/passkmp-rehearsal` wherever part 1 has it. First delete the APK of the rehearsal, once you are done with part 3 of the
manual test: `rm -r ~/passkmp-rehearsal`.

- [x] Unplug the test YubiKey, and plug in your real one. Open a **new terminal**, and set `KEY` to **the number of your
  real YubiKey**.
- [x] Do 1.1. **Here it matters**: if you use PIV for something else, such as logging in to a computer, what is in slot 9c
  would be replaced, and the PIN, PUK and management key are those that you chose for it. If you know a PIN for PIV, skip
  what is done already in 1.2. Never run `piv reset` on this YubiKey while you use PIV for something else.
- [x] Do 1.2, with another PIN and PUK than in the rehearsal, and than those of OpenPGP.
- [x] **Make the key on a computer without a network.** Best is one that was started from a USB stick with a live system,
  such as Debian's or Ubuntu's, with the cable unplugged and the Wi-Fi off. It has `openssl`, and forgets all when it is
  turned off. There, do 1.3 with a long password that you use nowhere else, and with `-subj '/CN=pass-kmp'`. Everybody who
  gets the APK can read that name, so don't write yours.
- [x] Copy **only `signing.p12`** to two USB sticks. Check each: take it out, put it in again, and run the second command of
  1.3 with the path of the file on the stick. Then turn the computer off.
- [x] On your usual computer, plug in one of the sticks. Do 1.4, with the path of the file on the stick in place of
  `/dev/shm/signing/signing.p12`. ykman reads the file from there, so don't copy it to the computer.
- [x] Do 1.5. Compare the SHA-256 with the one that you wrote down.
- [x] Have the script refuse any other key from now on, before it asks for the PIN. The SHA-256 is no secret, as every APK
  has the certificate. Put it in this file, and commit it:

  ```sh
  echo THE_SHA_256 > packaging/android-certificate
  ```

- [x] Do 1.6 with the file on the stick, once. With a file, another key is only noticed after signing, and nothing is
  made. Then keep the two sticks in different places, and the password in a third, **not only in the store that this app
  opens**. If you copied `signing.p12` anywhere else, delete that.

## Later

- **Each new version**: raise `packaging/version`, and `versionName` and `versionCode` in both `module.yaml` files, as
  `scripts/check-manifests.py` says. Then 1.5. The phone keeps what it has.
- **The YubiKey is lost or broken**: import the backup into another one, as in part 2. Or sign with the file on the stick.
- **The backup is lost**: the key can't be read from the YubiKey. Updates work for as long as that does, so think about
  changing to a new key while it is easy, which means uninstalling the app once.
