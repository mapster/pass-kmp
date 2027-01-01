import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from project_copy import copy_project


@unittest.skipIf(os.name == "nt", "It is a shell script, for Linux")
class OwnImageTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name).resolve()
        self.root, self.jdk = self.directory / "project", self.directory / "jdk"
        self.jdk.mkdir()
        copy_project(self.root)
        (self.root / "packaging/version").write_text("0.5.0\n")
        # Neither downloads nor builds: one says where the Java is, and the other what it was asked.
        self.stand_in("java.py", f'[ "$1" = home ] && echo "{self.jdk}"')
        self.stand_in("build-image.sh", 'mkdir "$1"; echo "$2 $JAVA_HOME" > "$1/asked"')

    def stand_in(self, name, text):
        (self.root / "scripts" / name).write_text(f"#!/bin/sh\n{text}\n")

    def image(self, version="0.5.0", jdk=None):
        image = self.directory / "image"
        (image / "passkmp-app/lib/app").mkdir(parents=True)
        (image / "passkmp-app/lib/app/passkmp-app.cfg").write_text(
            f"[JavaOptions]\njava-options=-Djpackage.app-version={version}\n")
        (image / "jdk").symlink_to(jdk or self.jdk)
        return image

    def run_it(self, image=None):
        environment = {"PATH": os.environ["PATH"], "JAVA_HOME": "/another/java"}
        if image:
            environment["PASSKMP_IMAGE"] = str(image)
        return subprocess.run([self.root / "scripts/own-image.sh", self.directory / "made"], env=environment,
                              capture_output=True, text=True)

    def test_it_is_built_with_the_version_and_the_java_of_the_project(self):
        done = self.run_it()
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual(f"0.5.0 {self.jdk}\n", (self.directory / "made/asked").read_text())

    def test_one_that_is_there_is_taken(self):
        done = self.run_it(self.image())
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertTrue((self.directory / "made/passkmp-app/lib/app/passkmp-app.cfg").is_file())

    def test_one_of_another_version_is_refused(self):
        done = self.run_it(self.image(version="1.0"))
        self.assertEqual(1, done.returncode)
        self.assertIn("is of version 1.0, and packaging/version has 0.5.0", done.stderr)

    def test_one_with_another_java_is_refused(self):
        other = self.directory / "other"
        other.mkdir()
        done = self.run_it(self.image(jdk=other))
        self.assertEqual(1, done.returncode)
        self.assertIn(f"has the Java in {other}", done.stderr)


if __name__ == "__main__":
    unittest.main()
