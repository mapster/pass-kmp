import os
import shlex
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

from project_copy import ROOT


@unittest.skipIf(os.name == "nt", "The apps in this test are shell scripts")
class TryAppTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)

    def script(self, name, text):
        file = self.directory / name
        file.write_text(f"#!/bin/sh\ncd {shlex.quote(str(self.directory))}\n{text}\n")
        file.chmod(0o755)
        return file

    def app(self, first, second="exit 0"):
        """An app that does one thing when it is started first, and another when it runs already."""
        return self.script("app", f"if [ -e running ]; then {second}; fi\ntouch running\n{first}")

    def try_app(self, *command):
        return subprocess.run(
            [sys.executable, ROOT / "scripts/try-app.py", "--seconds", "1", *command],
            capture_output=True, text=True, timeout=40,
        )

    def test_an_app_that_stays_and_answers_is_right(self):
        result = self.try_app(self.app("echo started; exec sleep 60"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("started", result.stdout)

    def test_an_app_that_ends_too_soon_is_named_with_its_code(self):
        result = self.try_app(self.app("echo what went wrong >&2; exit 3"))
        self.assertEqual(1, result.returncode)
        self.assertIn("ended", result.stderr)
        self.assertIn("with 3", result.stderr)
        self.assertIn("what went wrong", result.stdout)

    def test_an_app_that_ends_when_it_is_asked_again_is_wrong(self):
        result = self.try_app(self.app("while [ ! -e asked ]; do sleep 0.1; done", "touch asked; exit 0"))
        self.assertEqual(1, result.returncode)
        self.assertIn("ended", result.stderr)

    def test_an_error_in_its_log_is_wrong(self):
        for line in ("2027-01-01 12:00:00.000 [main] ERROR no.rosbach.pass.Main - failed", 'Exception in thread "main"'):
            with self.subTest(line):
                (self.directory / "running").unlink(missing_ok=True)
                result = self.try_app(self.app(f"echo {shlex.quote(line)} >&2; exec sleep 60"))
                self.assertEqual(1, result.returncode)
                self.assertIn(line, result.stderr)

    def test_what_skiko_says_without_a_graphics_card_is_no_error(self):
        line = "org.jetbrains.skiko.RenderException: Cannot create Linux GL context"
        self.assertEqual(0, self.try_app(self.app(f"echo '{line}' >&2; exec sleep 60")).returncode)

    def test_a_command_that_does_not_reach_it_is_wrong(self):
        result = self.try_app(self.app("exec sleep 60"), self.script("command", "exit 1"))
        self.assertEqual(1, result.returncode)
        self.assertIn("doesn't reach", result.stderr)

    def test_nothing_runs_any_more_afterwards(self):
        self.try_app(self.app("sleep 60 & echo $! > child; wait"))
        child = int((self.directory / "child").read_text())
        for _ in range(50):
            try:
                os.kill(child, 0)
            except ProcessLookupError:
                return
            time.sleep(0.1)
        self.fail("What the app started still runs")

    def test_it_has_a_home_of_its_own_and_no_card(self):
        self.try_app(self.app('echo "$PASSKMP_HOME" > home; ls "$PASSKMP_HOME" > files; '
                              'echo "$JAVA_TOOL_OPTIONS" > options; exec sleep 60'))
        home = (self.directory / "home").read_text().strip()
        self.assertNotIn(home, ("", os.environ.get("PASSKMP_HOME")))
        self.assertFalse(Path(home).exists())
        self.assertEqual("", (self.directory / "files").read_text())
        self.assertIn("-Dsun.security.smartcardio.library=/nonexistent", (self.directory / "options").read_text())


if __name__ == "__main__":
    unittest.main()
