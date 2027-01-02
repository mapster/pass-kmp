"""jvm-tests.py, with a stand-in for ./kotlin that fails as it is told."""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "jvm-tests.py"

# It takes its next answer from a file, and notes what it was called with.
KOTLIN = """
import json, sys
from pathlib import Path
here = Path(sys.argv[1])
answers = json.loads((here / "answers").read_text())
with (here / "calls").open("a") as calls: calls.write(json.dumps(sys.argv[2:]) + "\\n")
text, code = answers.pop(0)
(here / "answers").write_text(json.dumps(answers))
sys.stdout.buffer.write(text.encode())
sys.exit(code)
"""


def failure(module, *tests, classes=()):
    return "".join(f"Started {it}()\nFailed {it}()\n" for it in tests) + \
        "".join(f"    MethodSource [className = '{it}', methodName = 'a']\n" for it in classes) + \
        f"\x1b[31mERROR: JVM tests failed for module '{module}' with exit code 1 (see errors above)\x1b[0m\n"


class JvmTestsTest(unittest.TestCase):
    def run_with(self, *answers, options=()):
        """What it prints, its exit code, and what it called."""
        with tempfile.TemporaryDirectory() as directory:
            here = Path(directory)
            (here / "answers").write_text(json.dumps(answers))
            (here / "kotlin.py").write_text(KOTLIN)
            done = subprocess.run(
                [sys.executable, SCRIPT, sys.executable, here / "kotlin.py", here, *options],
                capture_output=True, env={**os.environ, "PYTHONUTF8": "0"}, timeout=30,
            )
            calls = [json.loads(it) for it in (here / "calls").read_text().splitlines()]
            return done.stdout.decode(), done.returncode, calls

    def test_what_passes_runs_once(self):
        out, code, calls = self.run_with(["Passed å()\n", 0])
        self.assertEqual((0, [["test", "-p", "jvm"]]), (code, calls))
        self.assertIn("Passed å()", out)
        self.assertNotIn("::warning", out)

    def test_only_modules_that_failed_run_again_and_it_is_told(self):
        first = failure("ui", "a 100% button") + failure("app", "a save")
        out, code, calls = self.run_with([first, 1], ["Passed\n", 0])
        self.assertEqual(0, code)
        self.assertEqual(["test", "-p", "jvm", "-m", "app", "-m", "ui"], calls[1])
        self.assertIn("a 100%25 button()", out)
        self.assertEqual(2, out.count("::warning"))

    def test_it_passes_options_on_also_the_second_time(self):
        options = ["--", "-m", "ui", "-m", "app", "--include-tag", "sway"]
        _, code, calls = self.run_with([failure("ui", "a"), 1], ["", 0], options=options)
        self.assertEqual(0, code)
        self.assertEqual(["test", "-p", "jvm", *options[1:]], calls[0])
        self.assertEqual(["test", "-p", "jvm", "--include-tag", "sway", "-m", "ui"], calls[1])

    def test_only_the_classes_that_failed_run_again(self):
        first = failure("ui", "a", "b", classes=["a.UiTest$Inner", "a.UiTest$Inner"]) + \
            failure("app", "c", classes=["a.AppTest"])
        _, code, calls = self.run_with([first, 1], ["", 0])
        self.assertEqual(0, code)
        self.assertEqual(
            ["test", "-p", "jvm", "-m", "app", "-m", "ui",
             "--include-classes", "a.AppTest", "--include-classes", "a.UiTest/Inner"], calls[1])

    def test_whole_modules_run_again_when_a_class_is_not_known(self):
        first = failure("ui", "a") + failure("app", "c", classes=["a.AppTest"])
        _, _, calls = self.run_with([first, 1], ["", 0])
        self.assertEqual(["test", "-p", "jvm", "-m", "app", "-m", "ui"], calls[1])

    def test_what_fails_twice_fails(self):
        _, code, calls = self.run_with([failure("ui", "a"), 1], [failure("ui", "a"), 1])
        self.assertEqual((1, 2), (code, len(calls)))

    def test_what_is_no_failed_test_is_not_tried_again(self):
        _, code, calls = self.run_with(["ERROR: it doesn't compile\n", 3])
        self.assertEqual((3, 1), (code, len(calls)))

    def test_many_failed_tests_are_no_accident(self):
        _, code, calls = self.run_with([failure("ui", *"abcd"), 1])
        self.assertEqual((1, 1), (code, len(calls)))


if __name__ == "__main__":
    unittest.main()
