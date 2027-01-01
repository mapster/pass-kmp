import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from project_copy import ROOT, copy_project


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name) / "project"
        copy_project(self.root)
        (self.root / "packaging/version").write_text("0.4.0\n")
        (self.root / "packaging/java").write_text("version 25.0.5.1+2\n")
        self.changes = self.root / "docs/changes.md"

    def release(self, *arguments):
        script = self.root / "scripts/release.py"
        return subprocess.run([sys.executable, script, *arguments], capture_output=True, text=True)

    def test_the_files_of_a_draft(self):
        self.assertEqual([
            "OpenJDK25U-jdk-sources_25.0.5.1_2.tar.gz",
            "passkmp-0.4.0-linux-x64.tar.gz",
            "passkmp-0.4.0-macos-arm64-preview.dmg",
            "passkmp-0.4.0-unsigned.apk",
            "passkmp-0.4.0-windows-x64-preview.msi",
            "passkmp_0.4.0_amd64.deb",
        ], self.release("files").stdout.splitlines())

    def test_the_files_once_it_is_signed(self):
        self.assertEqual([
            "OpenJDK25U-jdk-sources_25.0.5.1_2.tar.gz",
            "SHA256SUMS",
            "SHA256SUMS.sig",
            "passkmp-0.4.0-linux-x64.tar.gz",
            "passkmp-0.4.0-macos-arm64-preview.dmg",
            "passkmp-0.4.0-windows-x64-preview.msi",
            "passkmp_0.4.0.apk",
            "passkmp_0.4.0_amd64.deb",
        ], self.release("files", "--signed").stdout.splitlines())

    def test_the_notes_are_those_of_the_version(self):
        self.changes.write_text("# Changes\n\n## 0.4.01\n\nNot this.\n\n## 0.4.0\n\nThis.\n\n### More\n\nToo.\n\n## 0.3.0\n\nOld.\n")
        result = self.release("notes")
        self.assertEqual((0, "This.\n\n### More\n\nToo.\n"), (result.returncode, result.stdout))

    def test_a_version_without_notes_is_wrong(self):
        for text in ("# Changes\n\n## 0.3.0\n\nOld.\n", "# Changes\n\n## 0.4.0\n\n## 0.3.0\n\nOld.\n"):
            with self.subTest(text):
                self.changes.write_text(text)
                result = self.release("notes")
                self.assertEqual(1, result.returncode)
                self.assertIn("docs/changes.md", result.stderr)

    def test_the_checksums_are_what_sha256sum_checks(self):
        files = self.root / "files"
        files.mkdir()
        (files / "b").write_text("b")
        (files / "a").write_text("a")
        sums = self.release("sums", files).stdout
        self.assertEqual(["a", "b"], [line.split("  ")[1] for line in sums.splitlines()])
        checked = subprocess.run(["sha256sum", "--check", "--strict"], cwd=files, input=sums, text=True, capture_output=True)
        self.assertEqual(0, checked.returncode, checked.stderr)


if __name__ == "__main__":
    unittest.main()
