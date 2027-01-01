"""sign-release.sh, with a token of SoftHSM, a throwaway key, and a stand-in for `gh`. It never gets a real key.

They need SoftHSM, whose library is named by SOFTHSM2_LIB or is where Debian has it, softhsm2-util (or SOFTHSM2_UTIL),
pkcs11-tool and openssl. PASSKMP_TEST_APK names the unsigned APK, which takes minutes to build. Without them they are
skipped.
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from project_copy import ROOT, copy_project

LIBRARY = os.environ.get("SOFTHSM2_LIB", "/usr/lib/softhsm/libsofthsm2.so")
UTIL = os.environ.get("SOFTHSM2_UTIL") or shutil.which("softhsm2-util") or ""
APK = os.environ.get("PASSKMP_TEST_APK", "")
HAS_ALL = all([Path(LIBRARY).is_file(), UTIL, shutil.which("pkcs11-tool"), shutil.which("openssl"), Path(APK).is_file()])

PIN = "123456"
VERSION = (ROOT / "packaging/version").read_text().strip()
SOURCE = "OpenJDK25U-jdk-sources_25.0.5.1_2.tar.gz"
UNSIGNED = f"passkmp-{VERSION}-unsigned.apk"
DESKTOP = [
    SOURCE, f"passkmp-{VERSION}-linux-x64.tar.gz", f"passkmp-{VERSION}-macos-arm64-preview.dmg",
    f"passkmp-{VERSION}-windows-x64-preview.msi", f"passkmp_{VERSION}_amd64.deb",
]
UNSIGNED_NAMES = sorted([*DESKTOP, UNSIGNED])
SIGNED_NAMES = sorted([*DESKTOP, f"passkmp_{VERSION}.apk", "SHA256SUMS", "SHA256SUMS.sig"])

# It has the draft in a directory, and writes down what it was asked.
GH = '''#!@PYTHON@ -I
import json, shutil, sys
from pathlib import Path
state = Path("@STATE@")
arguments = sys.argv[1:]
with (state / "calls").open("a") as calls:
    print(*arguments, file=calls)
settings = json.loads((state / "settings.json").read_text())
assets = state / "assets"
if arguments[:2] == ["api", "user"]:
    print(json.dumps({"login": "someone"}))
elif arguments[0] == "api":
    print(json.dumps({"permissions": {"push": settings["push"]}}))
elif arguments[:2] == ["attestation", "verify"]:
    if arguments[2] == settings["unproven"] or not Path(arguments[2]).is_file():
        sys.exit("no attestations found")
elif arguments[0] == "release":
    command, tag = arguments[1:3]
    if settings["draft"] is None or tag != settings["tag"]:
        sys.exit("release not found")
    if command == "view":
        names = sorted(file.name for file in assets.iterdir())
        print(json.dumps({"isDraft": settings["draft"], "targetCommitish": settings["commit"],
                          "url": "https://github.com/draft", "assets": [{"name": name} for name in names]}))
    elif command == "download":
        directory = Path(arguments[arguments.index("--dir") + 1])
        for name in [arguments[i + 1] for i, word in enumerate(arguments) if word == "--pattern"]:
            shutil.copy(assets / name, directory)
    elif command == "upload":
        for file in map(Path, [word for word in arguments[3:] if word.startswith("/")]):
            if file.name == settings["refused"]:
                sys.exit("the network is gone")
            shutil.copy(file, assets)
            if file.name == settings["spoils"]:
                # Somebody else does this at the same time.
                next(assets.glob("*.deb")).write_text("another")
    elif command == "delete-asset":
        (assets / arguments[3]).unlink()
    else:
        sys.exit(f"this must not be asked: {arguments}")
else:
    sys.exit(f"this must not be asked: {arguments}")
'''


@unittest.skipUnless(HAS_ALL, "needs SoftHSM, pkcs11-tool, openssl, and an APK in PASSKMP_TEST_APK")
class SignReleaseTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        self.project, self.state = self.directory / "project", self.directory / "state"
        self.assets, self.bin, self.temp = self.state / "assets", self.directory / "bin", self.directory / "temp"
        for made in (self.assets, self.bin, self.temp, self.directory / "tokens"):
            made.mkdir(parents=True)
        (self.directory / "softhsm2.conf").write_text(
            f"directories.tokendir = {self.directory}/tokens\nobjectstore.backend = file\nlog.level = ERROR\n")
        # Git and Java run as they are, and nothing else of the developer's gets in.
        self.environment = {
            "PATH": f"{self.bin}:{os.environ['PATH']}", "HOME": str(self.directory), "TMPDIR": str(self.temp),
            "SOFTHSM2_CONF": str(self.directory / "softhsm2.conf"), "PASSKMP_PKCS11": LIBRARY, "LANG": "C.UTF-8",
            "ANDROID_SDK_ROOT": os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME", ""),
            "GIT_CONFIG_NOSYSTEM": "1",
        }
        # Not by what is on the PATH, which may be a script that finds Java by the home directory.
        said = subprocess.run(["java", "-XshowSettings:properties", "-version"], capture_output=True, text=True).stderr
        self.java = re.search(r"java\.home = (.*)", said)[1] + "/bin/java"
        self.add_token("first", self.directory / "first")

        copy_project(self.project)
        packaging = self.project / "packaging"
        source = b"the source of Java\n"
        (packaging / "java").write_text(f"version 25.0.5.1+2\nsource {hashlib.sha256(source).hexdigest()}\n")
        self.write_key("first")
        self.run_it("git", "init", "-q", "-b", "main")
        self.commit_all()

        for name in DESKTOP:
            (self.assets / name).write_bytes(source if name == SOURCE else name.encode())
        shutil.copy(APK, self.assets / UNSIGNED)
        self.settings = {"push": True, "draft": True, "tag": f"v{VERSION}", "commit": self.commit, "unproven": "",
                         "refused": "", "spoils": ""}
        self.stand_in("gh", GH)
        # What java is asked, to see how often a PIN is sent.
        self.stand_in("java", '#!/bin/sh\necho "$*" >> "@STATE@/java"\nenv >> "@STATE@/environment"\nexec "@JAVA@" "$@"\n')

    def stand_in(self, name, text):
        text = text.replace("@STATE@", str(self.state)).replace("@PYTHON@", sys.executable)
        (self.bin / name).write_text(text.replace("@JAVA@", self.java))
        (self.bin / name).chmod(0o755)

    def run_it(self, *command, **options):
        done = subprocess.run(command, cwd=options.pop("cwd", self.project), env=self.environment, capture_output=True,
                              text=True, **options)
        self.assertEqual(0, done.returncode, f"{command}: {done.stdout}{done.stderr}")
        return done.stdout

    def add_token(self, label, directory):
        """A token with a key that was made for this test, and its certificate."""
        directory.mkdir()
        at = {"cwd": directory}
        self.run_it(UTIL, "--module", LIBRARY, "--init-token", "--free", "--label", label, "--so-pin", "12345678",
                    "--pin", PIN, **at)
        self.run_it("openssl", "req", "-x509", "-newkey", "rsa:2048", "-sha256", "-days", "2", "-subj", "/CN=test",
                    "-noenc", "-keyout", "key.pem", "-out", "certificate.pem", **at)
        self.run_it("openssl", "pkcs8", "-topk8", "-nocrypt", "-in", "key.pem", "-outform", "DER", "-out", "key", **at)
        self.run_it("openssl", "x509", "-in", "certificate.pem", "-outform", "DER", "-out", "certificate", **at)
        for file, kind in (("key", "privkey"), ("certificate", "cert")):
            self.run_it("pkcs11-tool", "--module", LIBRARY, "--login", "--pin", PIN, "--token-label", label,
                        "--write-object", file, "--type", kind, "--id", "02", "--label", "Signature", **at)

    def write_key(self, label):
        """Makes the key of a token the one that the project signs with."""
        packaging, directory = self.project / "packaging", self.directory / label
        digest = hashlib.sha256((directory / "certificate").read_bytes()).hexdigest()
        (packaging / "android-certificate").write_text(digest + "\n")
        shutil.copy(directory / "certificate.pem", packaging / "release-certificate.pem")
        (packaging / "release-key.pem").write_text(
            self.run_it("openssl", "x509", "-in", "certificate.pem", "-pubkey", "-noout", cwd=directory))

    def commit_all(self):
        self.run_it("git", "add", "-A")
        self.run_it("git", "-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-q", "-m", "test")
        self.commit = self.run_it("git", "rev-parse", "HEAD").strip()

    def sign(self, *arguments, pin=PIN, end="\n", **settings):
        (self.state / "settings.json").write_text(json.dumps({**self.settings, **settings}))
        for log in ("calls", "java", "environment"):
            (self.state / log).unlink(missing_ok=True)
        return subprocess.run([self.project / "scripts/sign-release.sh", *arguments], cwd=self.directory,
                              env=self.environment, input=pin + end, capture_output=True, text=True, timeout=120)

    def swap_token_at(self, look):
        """From this look at the token on, another one is plugged in."""
        scripts = self.project / "scripts"
        (scripts / "list-tokens.py").rename(scripts / "real.py")
        (scripts / "list-tokens.py").write_text(f"""import subprocess, sys
from pathlib import Path
looks = Path("{self.state}/looks")
count = int(looks.read_text()) + 1 if looks.exists() else 1
looks.write_text(str(count))
done = subprocess.run([sys.executable, Path(__file__).with_name("real.py"), *sys.argv[1:]], capture_output=True, text=True)
print(done.stdout.replace("serial number", "serial number 9" if count >= {look} else "serial number"), end="")
sys.exit(done.returncode)
""")
        self.commit_all()
        self.settings["commit"] = self.commit

    def draft_names(self):
        return sorted(file.name for file in self.assets.iterdir())

    def draft_files(self):
        return {file.name: file.read_bytes() for file in self.assets.iterdir()}

    def calls(self):
        log = self.state / "calls"
        return log.read_text() if log.exists() else ""

    def pins(self):
        """How often a program got the PIN."""
        log = self.state / "java"
        lines = log.read_text().splitlines() if log.exists() else []
        return sum("--ks-pass" in line or "SignFile.java" in line for line in lines)

    def assert_checks_out(self):
        """With what SECURITY.md tells a user to do."""
        key = self.project / "packaging/release-key.pem"
        self.run_it("openssl", "dgst", "-sha256", "-verify", key, "-signature", "SHA256SUMS.sig", "SHA256SUMS",
                    cwd=self.assets)
        checked = self.run_it("sha256sum", "--check", "SHA256SUMS", cwd=self.assets)
        names = [name for name in SIGNED_NAMES if not name.startswith("SHA256SUMS")]
        self.assertEqual([f"{name}: OK" for name in names], sorted(checked.splitlines()))

    def assert_refused(self, *texts, pins=0, before=None, **options):
        before = before or self.draft_files()
        done = self.sign(**options)
        self.assertEqual(1, done.returncode, done.stdout + done.stderr)
        for text in texts:
            self.assertIn(text, done.stderr)
        self.assertEqual(pins, self.pins())
        self.assertEqual(before, self.draft_files())
        self.assertNotIn(PIN, done.stdout + done.stderr)
        self.assertEqual([], list(self.temp.iterdir()))

    def test_a_draft_is_signed(self):
        done = self.sign()

        self.assertEqual(0, done.returncode, done.stdout + done.stderr)
        self.assertEqual(SIGNED_NAMES, self.draft_names())
        self.assert_checks_out()
        self.assertEqual(2, self.pins())
        # It never publishes: nothing but these is asked of a release.
        asked = {line.split()[1] for line in self.calls().splitlines() if line.startswith("release ")}
        self.assertEqual({"view", "download", "upload", "delete-asset"}, asked)
        self.assertIn(self.commit, done.stdout)
        self.assertIn("https://github.com/draft", done.stdout)
        # Nowhere: not in what it says, in what a program was called with, or in a file.
        self.assertNotIn(PIN, done.stdout + done.stderr + self.calls() + (self.state / "java").read_text())
        self.assertEqual([], list(self.temp.iterdir()))

    def test_the_key_can_be_named(self):
        self.environment["PASSKMP_SIGN_ALIAS"] = "Nothing"
        self.assert_refused("no certificate called Nothing")

        self.environment["PASSKMP_SIGN_ALIAS"] = "Signature"
        done = self.sign()
        self.assertEqual(0, done.returncode, done.stdout + done.stderr)
        self.assertIn("--ks-key-alias Signature", (self.state / "java").read_text())
        self.assert_checks_out()

    def test_it_asks_for_proof_of_this_commit(self):
        self.sign()

        for name in UNSIGNED_NAMES:
            self.assertIn(f"attestation verify {name} --repo mapster/pass-kmp "
                          "--signer-workflow mapster/pass-kmp/.github/workflows/release.yml "
                          f"--source-ref refs/heads/main --source-digest {self.commit} --deny-self-hosted-runners",
                          self.calls())

    def test_changes_that_are_not_committed(self):
        (self.project / "new").write_text("new")
        self.assert_refused("isn't committed")

    def test_a_draft_of_another_commit_names_both(self):
        other = "1" * 40
        self.assert_refused(other, self.commit, commit=other)

    def test_a_version_that_is_published(self):
        self.assert_refused("published", draft=False)

    def test_no_draft(self):
        self.assert_refused("no draft", "release not found", draft=None)

    def test_a_missing_file(self):
        (self.assets / DESKTOP[1]).unlink()
        self.assert_refused(DESKTOP[1])

    def test_a_file_too_many(self):
        (self.assets / "extra.sh").write_text("extra")
        self.assert_refused("extra.sh")

    def test_a_file_without_proof(self):
        self.assert_refused(DESKTOP[4], "no attestations found", unproven=DESKTOP[4])

    def test_a_java_source_with_another_checksum(self):
        (self.assets / SOURCE).write_text("something else")
        self.assert_refused(SOURCE, "packaging/java")

    def test_an_app_that_is_another(self):
        shutil.copy(self.assets / DESKTOP[1], self.assets / UNSIGNED)
        self.assert_refused("")

    def test_another_certificate_on_the_token(self):
        self.add_token("second", self.directory / "second")
        self.write_key("second")
        self.commit_all()
        self.settings["commit"] = self.commit
        self.run_it(UTIL, "--module", LIBRARY, "--delete-token", "--token", "second")
        self.assert_refused("packaging/android-certificate")

    def test_two_tokens(self):
        self.add_token("second", self.directory / "second")
        self.assert_refused("Several are plugged in")

    def test_an_account_that_cannot_write_is_named(self):
        self.assert_refused("someone", push=False)
        self.assertNotIn("release", self.calls().replace("release.yml", ""))

    def test_no_release_key_yet(self):
        for name in ("release-certificate.pem", "release-key.pem"):
            (self.project / "packaging" / name).unlink()
        self.commit_all()
        self.assert_refused("--write-key", commit=self.commit)

    def test_a_pin_that_cannot_be_one_is_not_sent(self):
        # apksigner would try the first in two encodings, which costs two attempts.
        for pin in ("12345ø", "12345", "123456789", "12345\t"):
            with self.subTest(pin):
                self.assert_refused("6 to 8", pin=pin)

    def test_a_part_of_a_pin_is_not_sent(self):
        self.assert_refused("No PIN was sent", pin="1234567", end="")

    def test_the_pin_is_in_no_environment(self):
        self.environment |= {"pin": "exported", "SHELLOPTS": "allexport:xtrace"}
        done = self.sign()
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertNotIn(PIN, (self.state / "environment").read_text() + done.stdout + done.stderr)

    def test_another_token_before_the_prompt(self):
        self.swap_token_at(2)
        self.assert_refused("Another YubiKey", "No PIN was sent")

    def test_another_token_while_the_pin_is_typed(self):
        self.swap_token_at(3)
        self.assert_refused("Another YubiKey", "No PIN was sent")

    def test_another_token_after_the_app_is_signed(self):
        self.swap_token_at(4)
        self.assert_refused("Another YubiKey", "Nothing was uploaded", pins=1)

    def test_the_right_one_of_several_certificates_is_found(self):
        # As a YubiKey also shows the one for attestation.
        directory = self.directory / "attestation"
        directory.mkdir()
        self.run_it("openssl", "req", "-x509", "-newkey", "rsa:2048", "-days", "2", "-subj", "/CN=attestation", "-noenc",
                    "-keyout", "key.pem", "-outform", "DER", "-out", "certificate", cwd=directory)
        self.run_it("pkcs11-tool", "--module", LIBRARY, "--login", "--pin", PIN, "--token-label", "first",
                    "--write-object", "certificate", "--type", "cert", "--id", "19", "--label", "Attestation",
                    cwd=directory)
        done = self.sign()
        self.assertEqual(0, done.returncode, done.stdout + done.stderr)
        self.assert_checks_out()

    def test_a_change_that_git_was_told_to_hide(self):
        self.run_it("git", "update-index", "--assume-unchanged", "README.md")
        (self.project / "README.md").write_text("changed")
        self.assert_refused("README.md")

    def test_a_new_file_that_git_was_told_to_hide(self):
        self.run_it("git", "config", "status.showUntrackedFiles", "no")
        (self.project / "new").write_text("new")
        self.assert_refused("isn't committed")

    def test_git_that_cannot_say(self):
        (self.project / ".git/index").write_text("broken")
        self.assert_refused("git")

    def test_a_release_key_that_is_not_committed(self):
        (self.project / ".git/info/exclude").write_text("*.pem\n")
        self.run_it("git", "rm", "-q", "--cached", "packaging/release-key.pem")
        self.commit_all()
        self.assert_refused("release-key.pem", "committed", commit=self.commit)

    def test_a_file_that_is_replaced_during_the_upload(self):
        done = self.sign(spoils="SHA256SUMS.sig")
        self.assertEqual(1, done.returncode, done.stdout)
        self.assertIn("isn't right", done.stderr)
        self.assertNotIn("Signed version", done.stdout)

    def test_a_signed_draft_with_another_file(self):
        self.sign()
        for name in (DESKTOP[4], "SHA256SUMS.sig", f"passkmp_{VERSION}.apk"):
            with self.subTest(name):
                content = (self.assets / name).read_bytes()
                (self.assets / name).write_bytes(b"another")
                self.assert_refused("isn't right")
                (self.assets / name).write_bytes(content)

    def test_no_pin_sends_none(self):
        self.assert_refused("No PIN was sent", pin="")

    def test_a_wrong_pin_costs_one_attempt(self):
        self.assert_refused("The PIN is wrong", pins=1, pin="654321")

    def test_the_key_is_gone_before_the_checksums(self):
        (self.project / "scripts/SignFile.java").write_text(
            'class SignFile { public static void main(String[] a) { System.err.println("gone"); System.exit(1); } }\n')
        self.commit_all()
        self.assert_refused("gone", "Nothing was uploaded", pins=2, commit=self.commit)

    def test_an_upload_that_was_cut_off_is_done_again(self):
        cut_off = self.sign(refused="SHA256SUMS")
        self.assertEqual(1, cut_off.returncode)
        self.assertIn("the network is gone", cut_off.stderr)
        self.assertIn("again", cut_off.stderr)
        self.assertIn(UNSIGNED, self.draft_names())

        done = self.sign()
        self.assertEqual(0, done.returncode, done.stdout + done.stderr)
        self.assertEqual(SIGNED_NAMES, self.draft_names())
        self.assert_checks_out()

    def test_a_draft_that_is_signed_already(self):
        self.sign()
        before = self.draft_files()
        done = self.sign()
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("signed already", done.stdout)
        self.assertEqual(0, self.pins())
        self.assertEqual(before, self.draft_files())

    def test_the_key_is_written_without_a_pin(self):
        packaging = self.project / "packaging"
        names = ("release-certificate.pem", "release-key.pem")
        before = [(packaging / name).read_text() for name in names]
        for name in names:
            (packaging / name).unlink()

        done = self.sign("--write-key", pin="")

        self.assertEqual(0, done.returncode, done.stdout + done.stderr)
        self.assertEqual(before, [(packaging / name).read_text() for name in names])
        self.assertEqual(0, self.pins())
        self.assertEqual("", self.calls())
        self.run_it("scripts/check-manifests.py")


if __name__ == "__main__":
    unittest.main()
