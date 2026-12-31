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
authentication. The store must also have the public keys that it is encrypted to, which `pass` doesn't put there. [The
first start](#the-first-start) says how you do.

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
needs. It installs the app in `~/.local`, for you only, with the command `passkmp`. For another place, give the script a
directory.

**To update it,** run `git pull` and `scripts/install-local.sh` again. Then quit the app and start it anew.

**As a package for Debian or Ubuntu** instead: the guide says [how to build one](./docs/guide.md#a-debian-package).

**On the phone,** you build the app and sign it with a key of your own. Android only takes an update that is signed with
the same key, so that key matters, and making it takes a while. The guide has [all the
steps](./docs/guide.md#the-phone).

## The first start

**The public keys must be in the store,** in a folder named `.gpg-identities`: yours, and those of everybody that a
`.gpg-id` names, also in a folder. On a computer where you use `pass`, this puts them there:

```sh
cd ~/.password-store
mkdir -p .gpg-identities
find . -name .gpg-id -exec sed 's/ *#.*//' {} + | sort -u | while read -r key; do
    [ -n "$key" ] || continue
    echo "== $key"
    file=".gpg-identities/$key.asc"
    gpg --yes --armor --output "$file.new" --export "$key" && mv -f "$file.new" "$file" && gpg --show-keys "$file"
done
```

**Look at what it shows.** After each `==` comes what a `.gpg-id` says, and below it must be the one key that is meant.
"Nothing exported" means that gpg doesn't have that key. A file from before then stays as it is. The app knows a key by
its fingerprint (40 digits), its long ID (16 digits), or an e-mail address that the key has between `<` and `>`. If a
`.gpg-id` has something else, such as a name or a shorter ID, or if a key is missing, see [the
guide](./docs/guide.md#the-public-keys-in-the-store) first. Then:

```sh
git add .gpg-identities
git commit -m 'Add the public keys'
git push
```

Now run `passkmp`. If the terminal doesn't find it, run `~/.local/bin/passkmp`, or log out and in. If the app says that
gpg is holding your YubiKey, run `gpgconf --kill scdaemon`, see [the
guide](./docs/guide.md#gpg-and-pass-beside-the-app). It asks three things:

1. **Which YubiKey?** Connect it, and choose **Use this YubiKey**. The app shows its SSH key. Your git host must know
   that key, so add it there if it doesn't.
2. **Where is the store?** Give the address of the repository, such as `git@example.com:store.git`, and your PIN. If the
   app doesn't know the host, it shows the fingerprint of the host's key. Compare that before you choose **Trust**.
3. **Whose keys do you trust?** It shows those that the store is encrypted to. Yours says "On this YubiKey". Compare
   each fingerprint, as **Trust these keys** takes all of them. If you don't know one, stop there: whoever has that key
   could read your new passwords.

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
