import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

from project_copy import ROOT

SCRIPT = ROOT / "scripts/only-own-skiko.py"
LIBRARIES = {
    "linux-x64": "libskiko-linux-x64.so",
    "linux-arm64": "libskiko-linux-arm64.so",
    "macos-x64": "libskiko-macos-x64.dylib",
    "macos-arm64": "libskiko-macos-arm64.dylib",
    "windows-x64": "skiko-windows-x64.dll",
    "windows-arm64": "skiko-windows-arm64.dll",
}
SHARED = ["META-INF/MANIFEST.MF", "icudtl.dat"]


class OnlyOwnSkikoTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.jars = Path(directory.name)
        self.jar = self.jars / "skiko-awt-runtime-all-0.156.1.jar"
        (self.jars / "skiko-awt-0.156.1.jar").write_text("another one")

    def write(self, names):
        with zipfile.ZipFile(self.jar, "w", zipfile.ZIP_DEFLATED) as archive:
            for name in names:
                archive.writestr(name, f"content of {name}")

    def write_all(self):
        self.write([*SHARED, *(name + end for name in LIBRARIES.values() for end in ("", ".sha256"))])

    def run_for(self, system):
        return subprocess.run([sys.executable, SCRIPT, self.jars, system], capture_output=True, text=True)

    def test_only_the_own_library_stays(self):
        for system in ("linux-x64", "macos-arm64", "macos-x64", "windows-x64"):
            with self.subTest(system):
                self.write_all()
                result = self.run_for(system)
                self.assertEqual(0, result.returncode, result.stderr)
                with zipfile.ZipFile(self.jar) as archive:
                    own = LIBRARIES[system]
                    self.assertEqual([*SHARED, own, own + ".sha256"], archive.namelist())
                    self.assertEqual(f"content of {own}", archive.read(own).decode())

    def assert_refused(self, system="linux-x64"):
        before = {file.name: file.read_bytes() for file in self.jars.iterdir()}
        self.assertEqual(1, self.run_for(system).returncode)
        self.assertEqual(before, {file.name: file.read_bytes() for file in self.jars.iterdir()})

    def test_a_jar_without_the_own_library_is_refused(self):
        self.write([*SHARED, LIBRARIES["macos-x64"]])
        self.assert_refused()

    def test_a_jar_with_a_library_by_another_name_is_refused(self):
        # As it would stay in the package without anybody seeing it.
        self.write([*SHARED, *LIBRARIES.values(), "libskiko-plan9-x64.so"])
        self.assert_refused()

    def test_it_must_be_one_jar(self):
        self.assert_refused()
        self.write_all()
        (self.jars / "skiko-awt-runtime-linux-x64-0.156.1.jar").write_bytes(self.jar.read_bytes())
        self.assert_refused()


if __name__ == "__main__":
    unittest.main()
