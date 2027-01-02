"""The workflows cost nothing: a free GitHub account has only what is asked of them here."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
WORKFLOWS = sorted((ROOT / ".github/workflows").glob("*.y*ml"))

# The standard runners, which are free in a public repository. All others, like those with "large" or "cores" in their
# names, are paid for there too. https://docs.github.com/en/actions/reference/runners/github-hosted-runners
FREE = {"ubuntu-24.04", "ubuntu-26.04", "macos-26", "windows-2025"}

# The packages of a release are some 400 MB, and a free account has 500 MB for what private repositories keep. GitHub
# doesn't say that those of a public one don't count, so nothing stays for long.
DAYS = 7


def steps(text):
    """The steps of all jobs, each with its lines."""
    return re.split(r"^ +- (?=\w+:)", text, flags=re.M)[1:]


class WorkflowsTest(unittest.TestCase):
    def test_there_are_some(self):
        self.assertTrue(WORKFLOWS)

    def test_every_runner_is_free(self):
        for file in WORKFLOWS:
            with self.subTest(file.name):
                runners = re.findall(r"runs-on:[ \t]*(.*)", file.read_text())
                self.assertTrue(runners)
                self.assertEqual(set(), set(runners) - FREE)

    def test_every_job_that_runs_has_a_limit(self):
        for file in WORKFLOWS:
            with self.subTest(file.name):
                text = file.read_text()
                self.assertEqual(text.count("runs-on:"), len(re.findall(r"^    timeout-minutes: \d+$", text, re.M)))

    def test_what_is_uploaded_is_soon_gone(self):
        for file in WORKFLOWS:
            for step in steps(file.read_text()):
                if "actions/upload-artifact@" in step:
                    with self.subTest(file.name, step=step):
                        days = re.search(r"retention-days: (\d+)", step)
                        self.assertIsNotNone(days, "no retention-days")
                        self.assertLessEqual(int(days[1]), DAYS)

    def test_a_release_waits_for_all_that_it_does_not_look_at_itself(self):
        text = (ROOT / ".github/workflows/release.yml").read_text()
        draft = text[text.index("\n  draft:"):]
        needs = set(re.search(r"needs: \[(.*)\]", draft)[1].split(", "))
        jobs = set(re.findall(r"^  ([\w-]+):$", text[text.index("\njobs:"):], re.M))
        self.assertEqual(jobs - {"draft"}, needs)
        # It looks at the files of this one.
        self.assertEqual(needs - {"packages"}, set(re.findall(r"needs\.([\w-]+)\.result == 'success'", draft)))

    def test_a_package_is_uploaded_last(self):
        for name in "packages.yml", "package-macos.yml":
            text = (ROOT / ".github/workflows" / name).read_text()
            for job in re.split(r"^  (?=[\w-]+:$)", text[text.index("\njobs:"):], flags=re.M)[1:]:
                if "runs-on:" in job:
                    with self.subTest(name, job=job.split(":")[0]):
                        self.assertIn("actions/upload-artifact@", steps(job)[-1])


if __name__ == "__main__":
    unittest.main()
