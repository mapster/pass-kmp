# What the Android app contains from others

What is in the APK that `scripts/build-apk.sh` makes, beside our own code, with its licence. The versions are in
`libs.versions.toml`, and `./kotlin show dependencies -m androidApp --scope=runtime` lists all that they bring. What the
desktop app contains is in [packaging/copyright](../packaging/copyright), with the texts of the licences.

**The APK is for your own phones.** Our own code has no licence yet. So nobody has been given the right to pass the APK
on, and it doesn't carry all that it would need for that. What is missing is [below](#before-it-is-passed-on).

## Only in the Android app

| What | From | Licence | What for |
|---|---|---|---|
| `com.yubico.yubikit:android`, `core` | Yubico | Apache-2.0 | Talks to a YubiKey over NFC and USB. Its activities, which we don't use, are taken out of the manifest |
| `androidx.autofill:autofill` | The Android Open Source Project | Apache-2.0 | Suggestions above the keyboard |
| `public_suffix_list.dat` | Mozilla and contributors | **MPL-2.0** | Where one site ends and another begins. It is there whole and unchanged, from [publicsuffix.org](https://publicsuffix.org/list/) |
| `androidx.activity:activity-compose`, and what it and Compose need of `androidx.*` | The Android Open Source Project | Apache-2.0 | Screens |
| `kotlinx-coroutines-android` | JetBrains and contributors | Apache-2.0 | Work outside the main thread |
| `com.google.guava:listenablefuture` | Google | Apache-2.0 | One interface, which `androidx` needs |

yubikit writes the commands to the YubiKey to a log, with the PIN, when a library is there that logs. So the APK must not
have a slf4j provider, and `scripts/check-manifests.py --apk` fails if it does.

## Also in the desktop app

| What | Licence |
|---|---|
| The Kotlin library, coroutines and serialization, and Compose, by JetBrains, with `androidx` in it | Apache-2.0 |
| Bouncy Castle: `bcpg`, `bcprov`, `bcutil` | MIT. `bcpg` also has code for bzip2, under Apache-2.0 |
| JGit | BSD-3-Clause (Eclipse) |
| Apache MINA SSHD: `sshd-common`, `sshd-core` | Apache-2.0, with a notice |
| Apache Commons Codec | Apache-2.0, with a notice |
| JavaEWAH, JSpecify, `jcl-over-slf4j` | Apache-2.0 |
| `slf4j-api` | MIT |

Skiko, logback, dbus-java and Java itself are only in the desktop app. Android draws and logs by itself.

## Before it is passed on

As soon as anyone else gets the APK, it must carry these, best on a screen of its own:

- the text of the Apache License 2.0, and the notices of Apache MINA SSHD and Apache Commons Codec. The build leaves the
  notices out, as several libraries have files of the same name;
- the licences of Bouncy Castle, slf4j and JGit, whole and with their copyright lines. `packaging/copyright` has the
  texts;
- for the Public Suffix List, that it is under the MPL 2.0, and where its source is. The file says both at its top, and is
  in the APK as it was published, so it is its own source. The user must be told of it, too. A change to the list would
  have to be published under the MPL.

And our own code needs a licence first.
