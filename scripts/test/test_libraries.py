import sys
import unittest

from project_copy import ROOT

sys.path.insert(0, str(ROOT / "scripts"))
import libraries  # noqa: E402

TREES = {
    "desktop": "├─── Module core\n│    ├─── core:jvm:org.bouncycastle:bcpg-jdk18on:1.85 -> 1.87 (*)\n",
    "android": "├─── com.yubico.yubikit:core:3.4.0\n",
}


class LibrariesTest(unittest.TestCase):
    def test_the_snapshot(self):
        snapshot = libraries.snapshot(TREES, "a" * 40, "refs/heads/main", "12", "2027-01-01T00:00:00Z")

        self.assertEqual(
            {"package_url": "pkg:maven/org.bouncycastle/bcpg-jdk18on@1.87", "scope": "runtime"},
            snapshot["manifests"]["desktopApp"]["resolved"]["org.bouncycastle:bcpg-jdk18on"])
        self.assertEqual({"desktopApp", "androidApp"}, set(snapshot["manifests"]))
        self.assertEqual(["com.yubico.yubikit:core"], list(snapshot["manifests"]["androidApp"]["resolved"]))
        # What GitHub must have: https://docs.github.com/en/rest/dependency-graph/dependency-submission
        self.assertEqual({"version", "sha", "ref", "job", "detector", "scanned", "manifests"}, set(snapshot))
        self.assertEqual({"id", "correlator"}, set(snapshot["job"]))
        self.assertEqual({"name", "version", "url"}, set(snapshot["detector"]))

    def test_an_app_without_libraries_is_an_error(self):
        # GitHub would take it for an app without holes.
        with self.assertRaisesRegex(SystemExit, "androidApp"):
            libraries.snapshot({**TREES, "android": "nothing"}, "a" * 40, "refs/heads/main", "12", "")


if __name__ == "__main__":
    unittest.main()
