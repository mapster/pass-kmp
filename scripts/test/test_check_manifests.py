import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from project_copy import copy_project


class CheckManifestsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        copy_project(self.root)

    def check(self):
        """The problems that the script finds in the copy."""
        script = self.root / "scripts/check-manifests.py"
        result = subprocess.run([sys.executable, script], capture_output=True, text=True)
        problems = result.stderr.splitlines()
        self.assertEqual(1 if problems else 0, result.returncode, result.stderr)
        return problems

    def test_the_project_is_right(self):
        self.assertEqual([], self.check())

    def test_no_module_may_depend_on_one_that_is_only_for_tests(self):
        for module in ("androidApp", "desktopApp", "quick", "ui"):
            for section in ("dependencies", "dependencies@jvm"):
                with self.subTest(module=module, section=section):
                    file = self.root / module / "module.yaml"
                    before = file.read_text()
                    file.write_text(f"{before}\n{section}:\n  - //test/gitsim\n")
                    problems = self.check()
                    # Before anything can fail, so that what comes next is only about its own module.
                    file.write_text(before)
                    self.assertEqual([f"{module} must not depend on test/gitsim, which is only for tests"], problems)

    def test_a_module_may_use_one_in_its_own_tests(self):
        file = self.root / "ui/module.yaml"
        file.write_text(f"{file.read_text()}\ntest-dependencies@jvm:\n  - //test/gitsim\n")
        self.assertEqual([], self.check())


if __name__ == "__main__":
    unittest.main()
