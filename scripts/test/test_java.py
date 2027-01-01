import hashlib
import io
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

from project_copy import ROOT

sys.path.insert(0, str(ROOT / "scripts"))
import java  # noqa: E402


class JavaTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name) / "project"
        self.cache = Path(directory.name) / "cache"
        (self.root / "packaging").mkdir(parents=True)

    def archive(self, kind, names):
        """Has java get an archive with these files, which `packaging/java` names."""
        file = self.root / ("jdk.zip" if kind == "windows-x64" else "jdk.tar.gz")
        if file.suffix == ".zip":
            with zipfile.ZipFile(file, "w") as archive:
                for name in names:
                    archive.writestr(name, "x")
        else:
            with tarfile.open(file, "w:gz") as archive:
                for name in names:
                    entry = tarfile.TarInfo(name)
                    entry.size = 1
                    archive.addfile(entry, io.BytesIO(b"x"))
        digest = hashlib.sha256(file.read_bytes()).hexdigest()
        (self.root / "packaging/java").write_text(f"version 25.0.5.1+2\n{kind} {digest}\n")
        patched = mock.patch.object(java, "url", lambda version, kind: file.as_uri())
        patched.start()
        self.addCleanup(patched.stop)
        return file

    def test_addresses(self):
        base = "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5.1%2B2/"
        for kind, name in {
            "linux-x64": "OpenJDK25U-jdk_x64_linux_hotspot_25.0.5.1_2.tar.gz",
            "macos-arm64": "OpenJDK25U-jdk_aarch64_mac_hotspot_25.0.5.1_2.tar.gz",
            "windows-x64": "OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.zip",
            "source": "OpenJDK25U-jdk-sources_25.0.5.1_2.tar.gz",
        }.items():
            with self.subTest(kind):
                self.assertEqual(base + name, java.url("25.0.5.1+2", kind))

    def test_the_project_names_a_java_for_each_system_and_its_source(self):
        pinned = java.read(ROOT)
        self.assertEqual({"version", "linux-x64", "macos-arm64", "windows-x64", "source"}, set(pinned))

    def test_an_answer_that_says_nothing_is_no_newer_java(self):
        for answer in (b"<html>", b"[]", b"[{}]", b'[{"version": null}]'):
            with self.subTest(answer), mock.patch("urllib.request.urlopen", return_value=io.BytesIO(answer)), \
                    mock.patch.object(sys, "argv", ["java.py", "newest"]), mock.patch("sys.stderr", io.StringIO()):
                with self.assertRaises(SystemExit) as end:
                    java.main()
                # 1 would say that there is a newer one, and stop a release.
                self.assertEqual(2, end.exception.code)

    def test_another_file_is_refused_and_not_kept(self):
        file = self.root / "file"
        file.write_text("something else")
        self.cache.mkdir()
        with self.assertRaisesRegex(SystemExit, "checksum"):
            java.fetch(file.as_uri(), "0" * 64, self.cache / "target")
        self.assertEqual([], list(self.cache.iterdir()))

    def test_the_home_for_each_system(self):
        for kind, inside in {"linux-x64": "", "macos-arm64": "Contents/Home/", "windows-x64": ""}.items():
            with self.subTest(kind):
                self.archive(kind, [f"jdk-25.0.5.1+2/{inside}release"])
                home = java.home(self.root, self.cache / kind, kind)
                self.assertTrue((home / "release").is_file())

    def test_it_is_only_downloaded_once(self):
        file = self.archive("linux-x64", ["jdk-25.0.5.1+2/release"])
        home = java.home(self.root, self.cache, "linux-x64")
        file.unlink()
        self.assertEqual(home, java.home(self.root, self.cache, "linux-x64"))

    def test_a_cut_off_unpacking_is_done_again(self):
        # As a run leaves it that was killed.
        left = self.cache / "linux-x64-25.0.5.1+2.part/jdk-25.0.5.1+2"
        left.mkdir(parents=True)
        (left / "half").write_text("x")
        self.archive("linux-x64", ["jdk-25.0.5.1+2/release"])
        home = java.home(self.root, self.cache, "linux-x64")
        self.assertEqual(["release"], [file.name for file in home.iterdir()])

    def test_newer(self):
        for found, newer in {
            "25.0.6+8-LTS": True, "25.0.5.1+3-LTS": True, "25.0.5.1+2-LTS": False, "25.0.5+2-LTS": False,
            "25.0.10+1-LTS": True,
        }.items():
            with self.subTest(found):
                self.assertEqual(newer, java.is_newer(found, "25.0.5.1+2"))


if __name__ == "__main__":
    unittest.main()
