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

    def check_with(self, lines):
        """The problems with these lines at the end of the `module.yaml` of `ui`."""
        file = self.root / "ui/module.yaml"
        before = file.read_text()
        file.write_text(f"{before}\n{lines}\n")
        problems = self.check()
        file.write_text(before)
        return problems

    def test_a_dependency_is_seen_however_it_is_written(self):
        for lines in (
            "dependencies:\n  - ../test/gitsim",
            "dependencies:\n  - ./../test/gitsim/",
            "dependencies:\n- //test/gitsim",
            "dependencies:\n      -   //test/gitsim",
            'dependencies:\n  - "//test/gitsim"',
            "dependencies:\n  - '../test/gitsim'",
            "dependencies:\n  - //test/gitsim: exported",
            'dependencies:\n  - "//test/gitsim": exported',
            "dependencies:\n  - //test/gitsim: # for now\n      exported: true",
            "dependencies: [//test/gitsim]",
            "dependencies: [ //core, '../test/gitsim' ]",
            "dependencies: [\n  //core,\n  //test/gitsim\n]",
            '"dependencies@jvm" :\n  - //test/gitsim',
            "dependencies:\n\n# Said at the margin.\n  - //test/gitsim",
            "dependencies:\n  - //test/gitsim\ndependencies@jvm:\n  - ../test/gitsim",
        ):
            with self.subTest(lines=lines):
                expected = "ui must not depend on test/gitsim, which is only for tests"
                self.assertEqual([expected], self.check_with(lines))

    def test_what_only_looks_like_a_dependency_on_one_is_none(self):
        for lines in (
            "dependencies:\n  # - //test/gitsim",
            "dependencies:\n  - //core # not //test/gitsim",
            "dependencies:\n  - //testing/x",
            "dependencies:\n  - ../testing/x",
            "test-dependencies: [../test/gitsim]",
        ):
            with self.subTest(lines=lines):
                self.assertEqual([], self.check_with(lines))

    def test_a_module_is_checked_however_the_project_names_it(self):
        file = self.root / "ui/module.yaml"
        file.write_text(f"{file.read_text()}\ndependencies:\n  - //test/gitsim\n")
        project = self.root / "project.yaml"
        before = project.read_text()
        for name in ('  - "ui"', "- ui", "  - ./ui # the screens"):
            with self.subTest(name=name):
                project.write_text(before.replace("  - ui\n", f"{name}\n"))
                self.assertEqual(["ui must not depend on test/gitsim, which is only for tests"], self.check())

    def test_a_module_may_use_one_in_its_own_tests(self):
        file = self.root / "ui/module.yaml"
        file.write_text(f"{file.read_text()}\ntest-dependencies@jvm:\n  - //test/gitsim\n")
        self.assertEqual([], self.check())

    def test_a_version_that_was_forgotten(self):
        (self.root / "packaging/version").write_text("0.4.1\n")
        problems = self.check()
        self.assertEqual(3, len(problems), problems)
        for app in ("androidApp", "androidTestApp"):
            self.assertTrue(any(problem.startswith(f"{app}: its module.yaml must have") for problem in problems))
        self.assertIn('app/src/about/About.kt: VERSION must be "0.4.1", as in packaging/version', problems)


if __name__ == "__main__":
    unittest.main()
