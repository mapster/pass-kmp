import io
import json
import re
import sys
import tempfile
import tomllib
import unittest
from pathlib import Path
from unittest import mock

from project_copy import ROOT, copy_project

sys.path.insert(0, str(ROOT / "scripts"))
import licences  # noqa: E402

SOURCE = "packaging/licences/components.toml"


class LicencesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.trees = licences.read_trees(ROOT)

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        copy_project(self.root)

    def replace(self, old, new):
        """Changes the one place in the source that has this."""
        file = self.root / SOURCE
        text = file.read_text()
        self.assertEqual(1, text.count(old), old)
        file.write_text(text.replace(old, new))

    def assert_problem(self, problem, **added):
        """That this is all that is wrong, with these lines at the end of the trees."""
        trees = {app: tree + added.get(app, "") for app, tree in self.trees.items()}
        self.assertEqual([problem], licences.problems(self.root, trees))

    def test_libraries(self):
        tree = """\
Dependencies of module desktopApp:

Module desktopApp
│ - scope = RUNTIME
├─── Module core
│    ├─── core:jvm:org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0
│    │    ╰─── org.jetbrains:annotations:13.0 -> 23.0.0
│    ├─── core:jvm:org.jetbrains.kotlin:kotlin-stdlib:2.5.0, implicit
│    ├─── org.jetbrains.kotlin:kotlin-stdlib:2.2.20 -> 2.5.0 (*)
│    ├─── org.slf4j:slf4j-api:2.0.18 (*)
│    ├─── core:jvm:org.jetbrains.compose.runtime:runtime:1.13.0, implicit (because Compose is enabled)
│    ├─── org.jetbrains.compose.ui:ui:1.12.0 -> 1.13.0, implicit (because Compose is enabled) (*)
│    ├─── org.example:only-a-constraint:1.0 (c)
│    ╰─── org.eclipse.jgit:org.eclipse.jgit:7.8.1.202611041320-r
"""
        self.assertEqual(
            {
                "org.jetbrains.kotlinx:kotlinx-coroutines-core": "1.11.0",
                "org.jetbrains:annotations": "23.0.0",
                "org.jetbrains.kotlin:kotlin-stdlib": "2.5.0",
                "org.slf4j:slf4j-api": "2.0.18",
                "org.jetbrains.compose.runtime:runtime": "1.13.0",
                "org.jetbrains.compose.ui:ui": "1.13.0",
                "org.eclipse.jgit:org.eclipse.jgit": "7.8.1.202611041320-r",
            },
            licences.libraries(tree),
        )
        # Neither headings nor our own modules are lines that it can't read.
        self.assertEqual([], licences.unread(tree))

    def test_it_asks_again_when_something_is_wrong(self):
        # As the toolchain leaves out what it couldn't download, and says nothing of it.
        half = {app: "".join(tree.splitlines(True)[:12]) for app, tree in self.trees.items()}
        for answers, status in (([self.trees], 0), ([half, self.trees], 0), ([half, half], 1)):
            with mock.patch.object(licences, "read_trees", side_effect=answers) as asked, \
                    mock.patch.object(sys, "argv", ["licences.py"]), mock.patch("sys.stderr", io.StringIO()):
                with self.assertRaises(SystemExit) as end:
                    licences.main()
            self.assertEqual(status, end.exception.code)
            self.assertEqual(len(answers), asked.call_count)

    def test_the_project_is_right(self):
        self.assertEqual([], licences.problems(self.root, self.trees))

    def test_a_library_that_nothing_names(self):
        self.assert_problem(
            "desktopApp gets org.example:new 1.0, which nothing in packaging/licences/components.toml names. "
            "Add it there, with its licence.",
            desktop="├─── org.example:new:1.0\n",
        )

    def test_a_library_that_is_there_because_of_a_setting(self):
        self.assert_problem(
            "desktopApp gets org.example:new 1.0, which nothing in packaging/licences/components.toml names. "
            "Add it there, with its licence.",
            desktop="├─── desktopApp:main:org.example:new:1.0, implicit (because Compose is enabled)\n",
        )

    def test_a_line_that_cant_be_read(self):
        for line in (
            "org.example:new:[1.0,2.0)",
            "org.example:new:1.0 (something new)",
            "org.example:new:1.0 -> [1.0,2.0)",
            "org.example:new",
            "core:jvm:org.example:new:1.0, implied",
        ):
            with self.subTest(line=line):
                self.assert_problem(
                    f'desktopApp gets "{line}", which scripts/licences.py must learn to read: '
                    "./kotlin show dependencies prints something new",
                    desktop=f"│    ├─── {line}\n",
                )

    def test_a_library_of_the_other_app(self):
        self.assert_problem(
            'desktopApp gets com.yubico.yubikit:core 3.4.0, but "yubikit-android" is only said to be in android',
            desktop="├─── com.yubico.yubikit:core:3.4.0\n",
        )

    def test_a_library_whose_inside_was_not_looked_into(self):
        self.replace('"org.apache.sshd:sshd-core" = "2.21.0"', '"org.apache.sshd:sshd-core" = "2.20.0"')
        self.assert_problem(
            "What is inside org.apache.sshd:sshd-core was looked into for 2.20.0, and the apps get 2.21.0. "
            'Look again, and change looked_into of "Apache MINA SSHD".')

    def test_what_was_looked_into_is_gone(self):
        self.replace('"org.apache.sshd:sshd-core" = "2.21.0"', '"org.apache.sshd:sshd-gone" = "2.21.0"')
        self.assert_problem('"Apache MINA SSHD" has looked_into for org.apache.sshd:sshd-gone, which no app gets')

    def test_a_library_that_is_gone(self):
        self.replace('"org.eclipse.jgit:org.eclipse.jgit"', '"org.eclipse.jgit:org.eclipse.jgit", "org.example:old"')
        self.assert_problem('"JGit" names org.example:old, which no app gets')

    def test_an_app_that_gets_nothing_of_it(self):
        self.replace('name = "Logback"\napps = ["desktop"]', 'name = "Logback"\napps = ["desktop", "android"]')
        self.assert_problem('"Logback" is said to be in android, but androidApp gets none of its libraries')

    def test_a_jar_that_is_gone(self):
        self.replace('"org.eclipse.jgit-*.jar"', '"org.eclipse.jgit-*.jar", "old-*.jar"')
        self.assert_problem('"JGit" names old-*.jar, which is no library of desktopApp')

    def test_a_licence_without_its_text(self):
        (self.root / "packaging/licences/texts/EPL-2.0.txt").unlink()
        self.assert_problem(
            '"Logback" is under EPL-2.0, but there is no packaging/licences/texts/EPL-2.0.txt, and no text_at'
        )

    def test_a_licence_without_a_name(self):
        self.replace('"EPL-2.0" = "Eclipse Public License 2.0"\n', "")
        self.assert_problem('"Logback" is under EPL-2.0, which [licences] has no name for')

    def test_inside_of_nothing(self):
        self.replace(
            'name = "FreeType"\napps = ["desktop"]\ninside = "Skiko"',
            'name = "FreeType"\napps = ["desktop"]\ninside = "Skia"',
        )
        self.assert_problem('"FreeType" is said to be inside "Skia", which is no component with files')

    def test_a_component_without_its_source(self):
        self.replace('source = "https://github.com/eclipse-jgit/jgit"\n', "")
        self.assert_problem('"JGit" has no source in packaging/licences/components.toml')

    def test_a_text_that_nothing_needs(self):
        (self.root / "packaging/licences/texts/Old-1.0.txt").write_text("Do as you like.\n")
        self.assert_problem("packaging/licences/texts/Old-1.0.txt is the licence of nothing")

    def test_a_backtick_that_the_apps_would_show(self):
        file = self.root / SOURCE
        before = file.read_text()
        for old, new, problem in (
            ('"2007-present Stephen', '"2007-present `Stephen', '"ThreeTenBP" has a backtick in its copyright'),
            ('source = "https://github.com/ThreeTen', 'source = "`https://github.com/ThreeTen',
             '"ThreeTenBP" has a backtick in its source'),
            ('note = "Some functions', 'note = "`Some` functions',
             '"Boost\'s special math functions" has a backtick in its note'),
            ('= "Eclipse Public', '= "`Eclipse` Public', "[licences] has a backtick in the name of EPL-2.0"),
        ):
            with self.subTest(place=new):
                self.replace(old, new)
                found = licences.problems(self.root, self.trees)
                # Before anything can fail, so that what comes next is only about its own place.
                file.write_text(before)
                self.assertEqual([f"{problem}, which the apps show as it is"], found)

    def test_what_was_changed_by_hand(self):
        files = (
            "packaging/copyright",
            "desktopApp/resources/no/rosbach/pass/licences.json",
            "phone/resources/no/rosbach/pass/phone/licences.json",
        )
        for name in files:
            with self.subTest(file=name):
                file = self.root / name
                before = file.read_text()
                file.write_text(before + "\n")
                found = licences.problems(self.root, self.trees)
                # Before anything can fail, so that what comes next is only about its own file.
                file.write_text(before)
                self.assertEqual([f"{name} isn't what scripts/licences.py makes. Run it with --write."], found)

    def test_a_tree_that_says_nothing(self):
        self.assertEqual(
            ["Found no libraries of desktopApp. Does ./kotlin show dependencies print something else now?"],
            licences.problems(self.root, {**self.trees, "desktop": ""}),
        )

    def test_paragraphs(self):
        text = "\n  First   line,\n   and the   second.\n\n \n\t1. A point\n      that goes on\n\nThe end\n"
        self.assertEqual(
            ["First line, and the second.", "1. A point that goes on", "The end"], licences.paragraphs(text)
        )

    def test_paragraphs_of_a_text_in_comments(self):
        text = "Word list\n\n # A line\n #  and the next.\n #\n #  /*\n #   * In a comment,\n #       *   too.\n #   */"
        self.assertEqual(["Word list", "A line and the next.", "In a comment, too."], licences.paragraphs(text))

    def test_paragraphs_of_a_list(self):
        text = "Conditions:\n * One that\n   goes on - and on\n * Two\n- Three\n\nThe end\n"
        self.assertEqual(
            ["Conditions:", "* One that goes on - and on", "* Two", "- Three", "The end"], licences.paragraphs(text)
        )

    def test_paragraphs_of_a_list_in_comments(self):
        text = """\
 #  * One
 #    - That goes
 #      on
 #  * Two
 #  /*
 #   * Conditions:
 #   *
 #   * . Three that
 #   *   goes on
 #   * . Four
 #   */
 #  * Five
"""
        self.assertEqual(
            ["* One", "- That goes on", "* Two", "Conditions:", ". Three that goes on", ". Four", "* Five"],
            licences.paragraphs(text),
        )

    def test_the_apps_name_what_they_contain(self):
        made = {name: json.loads(text) for name, text in licences.outputs(self.root).items() if name.endswith(".json")}
        desktop = made["desktopApp/resources/no/rosbach/pass/licences.json"]
        phone = made["phone/resources/no/rosbach/pass/phone/licences.json"]
        for app in (desktop, phone):
            names = [component["name"] for component in app["components"]]
            self.assertEqual(sorted(names, key=str.lower), names)
            self.assertNotIn("pass-kmp", names)
            self.assertIn("Apache License 2.0", [text["name"] for text in app["texts"]])
        [free_type] = [component for component in desktop["components"] if component["name"] == "FreeType"]
        self.assertTrue(free_type["note"].endswith(
            " The text of its licence is at java.desktop/freetype.md, with the licences of Java."
        ))
        self.assertNotIn("Eclipse Public License 2.0", [text["name"] for text in phone["texts"]])
        [slf4j] = [component for component in phone["components"] if component["name"] == "SLF4J"]
        self.assertNotIn("note", slf4j)

    def test_the_copyright_file_is_in_debians_format(self):
        text = licences.outputs(self.root)["packaging/copyright"]
        self.assertTrue(text.endswith("\n") and not text.endswith("\n\n"))
        self.assertIn("/usr/share/common-licenses/Apache-2.0", text)
        self.assertIn("/usr/share/common-licenses/GPL-2", text)
        used, explained = set(), set()
        for number, paragraph in enumerate(text.removesuffix("\n").split("\n\n")):
            [first, *others] = paragraph.split("\n")
            self.assertRegex(first, r"^Format: " if number == 0 else r"^(Files|License): ")
            for line in others:
                self.assertRegex(line, r"^([A-Z][A-Za-z-]+:( |$)| \.$| +[^ ])")
                self.assertEqual(line.rstrip(), line)
            if first.startswith("License: "):
                explained.add(first.removeprefix("License: "))
                self.assertTrue(others, first)
            elif first.startswith("Files: "):
                [names] = re.findall(r"^License: (.+)$", paragraph, re.MULTILINE)
                used.update(names.split(" and "))
        self.assertEqual(set(), used - explained)

    def test_every_component_with_files_is_in_the_copyright_file(self):
        text = licences.outputs(self.root)["packaging/copyright"]
        components = tomllib.loads((self.root / SOURCE).read_text())["component"]
        for component in components:
            if component.get("files") or component.get("inside"):
                for line in component["copyright"]:
                    with self.subTest(component=component["name"], line=line):
                        self.assertIn(line, " ".join(text.split()))


if __name__ == "__main__":
    unittest.main()
