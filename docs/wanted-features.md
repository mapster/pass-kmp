# Wanted features

What the app can't do yet, and what would be good to have. "Next" is what comes first, and the rest is in no order. None
of it is a promise. "Tried by nobody" means that it may work already.

If you want one of these, or miss something, [open an issue](https://github.com/mapster/pass-kmp/issues). If you want to
make one, also begin with an issue, as [CONTRIBUTING.md](./CONTRIBUTING.md#propose-a-change) says.

## Next

- Setting up the app with an ordinary store of `pass`. The app takes the public keys from `.gpg-identities/` in the
  store, which `pass` doesn't make. So today you [put them there](../README.md#the-first-start) yourself, or the setup
  can't be finished. It should let you import them from files. The main window already does that, for a key that is
  missing later.
- A warning when a `.gpg-id` leaves out your own key, by mistake or because [somebody else](./design.md#the-git-host)
  changed it. Today the app says nothing when you save a password there, and your YubiKey can't open it afterwards.

## Keys and smartcards

- Keys in a file, for encryption and for the git host.
- Other OpenPGP smartcards than the YubiKey. Tried by nobody.
- Setting up a new smartcard, by making keys on it or loading those that you have.
- Elliptic-curve keys. Today the keys must be RSA.
- Post-quantum encryption, when smartcards and gpg have it.
- Cards that want the PIN hashed (KDF).
- A key in the phone, as a second way in.
- Unlocking with a fingerprint, and other rules for how long the PIN is remembered.
- Taking back the trust in a key, in the app. Today you do that [by hand](./guide.md#take-back-the-trust-in-a-key).

## Entries and the store

- The git history of an entry, to look at and to bring back.
- One-time codes (TOTP).
- Rules for generated passwords for each site, with a maximum length, and Apple's list of known rules.
- Tags.
- Remembered sites and rules that follow you to your other devices.
- Encrypting a folder or the whole store anew when its keys change.
- Help with changing many passwords, one by one.
- More than one store, and choosing what a device shows.
- Messages in gpg's newer format (AEAD).

## Git

- FIDO2 keys (`ed25519-sk`), and tokens over HTTPS, for the git host.
- An SSH agent for other programs, so that git and ssh in a terminal need no gpg either.
- Signed commits.

## Systems

- macOS and Windows, tried by people. The code is there, but has never run.
- Signed packages, and package managers.
- A hotkey on Linux desktops other than Sway.
- Linux on ARM.

## Not planned

- iOS.
- Browser extensions.
