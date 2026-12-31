# pass-kmp

An app for the password stores of [pass](https://www.passwordstore.org/), "the standard unix password manager", with the
key on your YubiKey. It needs no gpg, git or ssh. Install it, connect the YubiKey, and give it the address of your
repository.

<p>
  <img src="docs/pictures/popup.png" height="300"
    alt="The popup on the computer: a search field, and the entries that it found">
  <img src="docs/pictures/phone-fill.png" height="300"
    alt="A login that is filled in on the phone: the app offers an entry, and then asks for the YubiKey">
</p>

## Is it for you?

You need a store of pass in a git repository that you reach over SSH, and a YubiKey with RSA keys for encryption and
authentication.

| System | |
|---|---|
| Linux (x86-64) | Works. Tried by hand on Ubuntu with Sway. |
| Android 13 or later | Works. Tried by hand on one phone, with Android 17. |
| macOS, Windows | Not yet. The code is there, but has never run. |

It is new, and nobody outside the project has reviewed its security. Most of the code was written by AI agents (Claude),
directed and tested by its author. Keep a backup of your store.

## Get it

There is nothing to download yet: you build it yourself. **On Linux** you need `git`, `curl`, `binutils`, and
`pcscd`, which the app reaches the YubiKey through. On Ubuntu, this gets them:

```sh
sudo apt install git curl binutils pcscd
```

Then:

```sh
git clone https://github.com/mapster/pass-kmp.git
cd pass-kmp
scripts/install-local.sh
```

This takes some minutes the first time, and a few GB in `~/.cache` and `~/.konan`, as it also downloads what the build
needs. It installs the app in `~/.local`, for you only, with the command `passkmp`.

**To update it,** run `git pull` and `scripts/install-local.sh` again. Then quit the app and start it anew.

**As a package for Debian or Ubuntu** instead: the guide says [how to build one](./docs/guide.md#a-debian-package).

**On the phone,** you build the app and sign it with a key of your own. Android only takes an update that is signed with
the same key, so that key matters, and making it takes a while. The guide has [all the
steps](./docs/guide.md#the-phone).

## The first start

**Your public key must be in the store,** in a folder named `.gpg-identities`. `pass` doesn't put it there, so most
stores don't have it. Do this once, on a computer where you use `pass`:

```sh
cd ~/.password-store
mkdir -p .gpg-identities
gpg --armor --export "$(head -n 1 .gpg-id)" > .gpg-identities/me.asc
git add .gpg-identities
git commit -m 'Add my public key'
git push
```

Then run `passkmp`. It asks three things:

1. **Which YubiKey?** Connect it, and choose **Use this YubiKey**. The app shows its SSH key. Your git host must know
   that key, so add it there if it doesn't.
2. **Where is the store?** Give the address of the repository, such as `git@example.com:store.git`, and your PIN. If the
   app doesn't know the host, it shows the fingerprint of the host's key. Compare that before you choose **Trust**.
3. **Whose keys do you trust?** It shows those that the store is encrypted to. Yours says "On this YubiKey". New
   passwords are only encrypted to keys that you have trusted.

The app makes a clone of its own, and leaves `~/.password-store` alone. You can go on using `pass` beside it.

## Every day

**The popup** finds an entry as you type. `passkmp --quick` opens it, and so does a click on the icon in the tray.

| Key | What it does |
|---|---|
| Enter | copies the password |
| Shift+Enter | copies the login |
| Ctrl+Enter | copies the URL |
| Up, Down | goes to another entry |
| Tab | goes to the next profile, which is a folder at the top of the store |
| Esc | goes back, or closes the popup |

The clipboard is emptied after 45 seconds. The PIN is forgotten after 15 minutes without use.

**With Sway,** put this in its config. The first line opens the popup with a key, and the second has the app ready from
login:

```
bindsym $mod+p exec passkmp --quick
exec passkmp --background
```

**The main window** opens with `passkmp`. There you look through the store, add and change entries, choose what to keep
when two devices have changed the same one, and find the settings. The app stays when you close the window. Ctrl+Q
quits.

<img src="docs/pictures/main-window.png" width="640"
  alt="The main window: the list of entries, and one that is unlocked, with its password hidden">

**The phone** has the same store. It also fills in logins in browsers and other apps: tap the entry that it offers, and
hold the YubiKey to the phone.

## More

- [The guide](./docs/guide.md): all that the app does, and what to do when something fails.
- [Security](./docs/SECURITY.md): what the app protects, what it doesn't, and how to report a hole.
- [Wanted features](./docs/wanted-features.md): what it can't do yet.
- [Building, testing and changing it](./docs/CONTRIBUTING.md), and [how it works, and why](./docs/design.md).

## Licence

Copyright 2026 Alexander Hoem Rosbach. The project is under the [Apache License 2.0](./LICENSE).
[packaging/copyright](./packaging/copyright) lists what the package for Linux contains from others.

pass-kmp is independent of the authors of pass, and of Yubico.
