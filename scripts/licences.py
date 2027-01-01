#!/usr/bin/env python3
"""Checks that packaging/licences names all that the apps contain from others, with their licences.

components.toml there is the one source. What is made from it is committed, and never changed by hand:

  packaging/copyright                                    for the Debian package, in its format
  desktopApp/resources/no/rosbach/pass/licences.json     what the desktop app shows
  phone/resources/no/rosbach/pass/phone/licences.json    what the Android app shows

Usage: scripts/licences.py [--write]

  --write   first make those three files, unless something else is wrong

It says what is wrong, and then ends with 1. What the apps get is what `./kotlin show dependencies` prints. What is in
one of the libraries, or in none, such as the Public Suffix List, it can't see.

Needs Python 3.11 or later.
"""
import argparse
import json
import re
import subprocess
import sys
import textwrap
import tomllib
from fnmatch import fnmatchcase
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = "packaging/licences/components.toml"
TEXTS = "packaging/licences/texts"
COPYRIGHT = "packaging/copyright"

MODULES = {"desktop": "desktopApp", "android": "androidApp"}
SHOWN = {
    "desktop": "desktopApp/resources/no/rosbach/pass/licences.json",
    "android": "phone/resources/no/rosbach/pass/phone/licences.json",
}
ALWAYS_THERE = ("name", "apps", "copyright", "licence", "source")

# Where the Debian package has the libraries, and what it says of the texts that Debian has itself, and wants named
# rather than repeated.
JARS = "usr/lib/passkmp/lib/app/"
DEBIAN_HAS = {
    "Apache-2.0": "The text of the Apache License 2.0 is in /usr/share/common-licenses/Apache-2.0.",
    "GPL-2 with Classpath exception":
        "The text of version 2 of the GNU General Public License is in /usr/share/common-licenses/GPL-2.",
}

LIBRARY = re.compile(
    r"([\w.\-]+):([\w.\-]+):([\w.\-+]+)(?: -> ([\w.\-+]+))?"
    r"((?:, implicit(?: \(because [^()]*\))?)?(?: \([*c]\))*)\s*$"
)
# What any library looks like, however its version is written, and what is drawn before it.
COORDINATES = re.compile(r"[\w.\-]+:[\w.\-]+")
BRANCHES = " │├╰─"

HEAD = """\
Format: https://www.debian.org/doc/packaging-manuals/copyright-format/1.0/
Upstream-Name: pass-kmp
Upstream-Contact: Alexander Hoem Rosbach <alexander@rosbach.no>
Source: https://github.com/mapster/pass-kmp
Comment:
 scripts/licences.py makes this file from packaging/licences/components.toml. Don't change it by hand.
 .
 The paths are those of the installed files. The last paragraph that matches a file is the one that counts, so the one
 for the whole directory is first. scripts/build-image.sh refuses a jar that isn't named here.
 .
 The sources of the libraries are also on Maven Central and in Google's Maven repository, under the names and versions
 of the jars.
"""


def libraries(tree):
    """The libraries in what `./kotlin show dependencies` prints, as `group:artifact`, with their versions."""
    found = {}
    for line in tree.splitlines():
        match = LIBRARY.search(line)
        # One with (c) only says which version it would have to be.
        if match and "(c)" not in match[5]:
            found[f"{match[1]}:{match[2]}"] = match[4] or match[3]
    return found


def unread(tree):
    """The lines of the tree that name a library, but not in a way that `libraries` can read."""
    return [
        line.strip(BRANCHES) for line in tree.splitlines() if COORDINATES.search(line) and not LIBRARY.search(line)
    ]


def read_trees(root):
    """What `./kotlin show dependencies` prints for each app. Both in one run, as that takes half as long."""
    modules = [word for module in MODULES.values() for word in ("-m", module)]
    command = ["./kotlin", "show", "dependencies", *modules, "--scope=runtime"]
    result = subprocess.run(command, cwd=root, capture_output=True, text=True)
    if result.returncode != 0:
        print(result.stdout + result.stderr, file=sys.stderr)
        sys.exit(f"{' '.join(command)} failed, so the licences weren't checked")
    # What comes before the first of these lines, and each module after its own.
    [_, *parts] = re.split(r"^Dependencies of module (\S+):$", result.stdout, flags=re.MULTILINE)
    printed = dict(zip(parts[::2], parts[1::2]))
    return {app: printed.get(module, "") for app, module in MODULES.items()}


def read_source(root):
    """The components, and the names of the licences."""
    source = tomllib.loads((root / SOURCE).read_text())
    return source["component"], source["licences"]


def text_of(root, licence):
    return root / TEXTS / f"{licence}.txt"


def problems(root, trees):
    """What is wrong. What was made from the source is only compared with it when nothing else is."""
    return problems_of_source(root, trees) or [
        f"{name} isn't what scripts/licences.py makes. Run it with --write."
        for name, text in outputs(root).items()
        if not (root / name).is_file() or (root / name).read_text() != text
    ]


def problems_of_source(root, trees):
    found = {app: libraries(tree) for app, tree in trees.items()}
    # Nothing else can be said then.
    if empty := [app for app in found if not found[app]]:
        return [
            f"Found no libraries of {MODULES[app]}. Does ./kotlin show dependencies print something else now?"
            for app in empty
        ]
    components, names = read_source(root)
    missing = [
        f'"{component.get("name", "?")}" has no {key} in {SOURCE}'
        for component in components for key in ALWAYS_THERE if key not in component
    ]
    if missing:
        return missing
    return [
        *(f'{MODULES[app]} gets "{line}", which scripts/licences.py must learn to read: '
          "./kotlin show dependencies prints something new" for app, tree in trees.items() for line in unread(tree)),
        *library_problems(components, found),
        *licence_problems(root, components, names),
        *(f'"{component["name"]}" has a backtick in its {key}, which the apps show as it is'
          for component in components for key in ("name", "copyright", "source", "note", "text_at")
          if "`" in str(component.get(key, ""))),
        *(f"[licences] has a backtick in the name of {licence}, which the apps show as it is"
          for licence, name in names.items() if "`" in name),
    ]


def library_problems(components, found):
    """What is wrong between the libraries that the apps get and those that the components name."""
    for app, versions in found.items():
        for library, version in versions.items():
            owners = [
                component for component in components
                if any(fnmatchcase(library, pattern) for pattern in component.get("libraries", []))
            ]
            if not owners:
                yield (f"{MODULES[app]} gets {library} {version}, which nothing in {SOURCE} names. "
                       "Add it there, with its licence.")
            elif not any(app in component["apps"] for component in owners):
                yield (f'{MODULES[app]} gets {library} {version}, but "{owners[0]["name"]}" is only said to be in '
                       + " and ".join(owners[0]["apps"]))
    jars = [f"{library.split(':')[1]}-{version}.jar" for library, version in found["desktop"].items()]
    for component in components:
        name, patterns = component["name"], component.get("libraries", [])
        for pattern in patterns:
            if not any(fnmatchcase(library, pattern) for versions in found.values() for library in versions):
                yield f'"{name}" names {pattern}, which no app gets'
        for app in component["apps"] if patterns else []:
            if not any(fnmatchcase(library, pattern) for library in found[app] for pattern in patterns):
                yield f'"{name}" is said to be in {app}, but {MODULES[app]} gets none of its libraries'
        for file in component.get("files", []) if "desktop" in component["apps"] else []:
            if "/" not in file and not any(fnmatchcase(jar, file) for jar in jars):
                yield f'"{name}" names {file}, which is no library of {MODULES["desktop"]}'
        for library, looked_into in component.get("looked_into", {}).items():
            versions = sorted({versions[library] for versions in found.values() if library in versions})
            if not versions:
                yield f'"{name}" has looked_into for {library}, which no app gets'
            elif versions != [looked_into]:
                yield (f"What is inside {library} was looked into for {looked_into}, and the apps get "
                       f'{" and ".join(versions)}. Look again, and change looked_into of "{name}".')


def licence_problems(root, components, names):
    """What is wrong with the licences of the components, and with their texts."""
    with_files = {component["name"] for component in components if component.get("files")}
    for component in components:
        name = component["name"]
        for licence in component["licence"]:
            if licence not in names:
                yield f'"{name}" is under {licence}, which [licences] has no name for'
            if not text_of(root, licence).is_file() and "text_at" not in component:
                yield f'"{name}" is under {licence}, but there is no {TEXTS}/{licence}.txt, and no text_at'
        if "inside" in component and component["inside"] not in with_files:
            yield f'"{name}" is said to be inside "{component["inside"]}", which is no component with files'
    needed = {licence for component in components for licence in component["licence"]}
    for file in sorted((root / TEXTS).iterdir()):
        if file.stem not in needed or file.suffix != ".txt":
            yield f"{TEXTS}/{file.name} is the licence of nothing"


def note_of(component):
    """What is said about a component beside its copyright and licence, or an empty text."""
    place = component.get("text_at")
    return " ".join(filter(None, [component.get("note"), place and f"The text of its licence is at {place}."]))


def without_marks(text):
    """The lines without the marks of comments, which the text of ICU has. A `*` is only one of those in `/* … */`."""
    inside = False
    for line in text.split("\n"):
        if match := re.match(r"[ \t]*#[ \t]*(/\*)?", line):
            line = line[match.end():]
            inside = inside or match[1] is not None
            if inside:
                inside = "*/" not in line
                line = re.sub(r"^\*(?=\s|$)|\*/", "", line)
        yield line


def paragraphs(text):
    """What is between empty lines, each on one line. Each point of a list is one of its own."""
    lines = "\n".join(without_marks(text)).strip()
    return [" ".join(part.split()) for part in re.split(r"\n\s*\n|\n(?=[ \t]*[*.-][ \t])", lines)]


def shown(root, components, names, app):
    """What an app shows, as JSON."""
    contained = [component for component in components if app in component["apps"]]
    entries = []
    for component in sorted(contained, key=lambda component: component["name"].lower()):
        entry = {
            "name": component["name"],
            "licence": " and ".join(names[licence] for licence in component["licence"]),
            "copyright": component["copyright"],
            "source": component["source"],
        }
        if note := note_of(component):
            entry["note"] = note
        entries.append(entry)
    used = {licence for component in contained for licence in component["licence"]}
    texts = [
        {"name": names[licence], "paragraphs": paragraphs(text_of(root, licence).read_text())}
        for licence in sorted(used, key=lambda licence: names[licence].lower()) if text_of(root, licence).is_file()
    ]
    return json.dumps({"components": entries, "texts": texts}, ensure_ascii=False, indent=1) + "\n"


def wrapped(text, first=" ", others=" "):
    return textwrap.wrap(
        text, 120, initial_indent=first, subsequent_indent=others, break_long_words=False, break_on_hyphens=False,
    )


def files_paragraph(component, components):
    """The paragraph of a component with files, and of what is inside it."""
    files = [file if "/" in file else JARS + file for file in component["files"]]
    lines = ["Files: " + files[0], *(" " + file for file in files[1:])]
    [first, *others] = component["copyright"]
    lines += wrapped(first, "Copyright: ")
    lines += [line for holder in others for line in wrapped(holder)]
    lines += ["License: " + " and ".join(component["licence"]), "Comment:"]
    lines += wrapped(f"{component['name']}, from {component['source']}")
    if note := note_of(component):
        lines += [" .", *wrapped(note)]
    inside = [other for other in components if other.get("inside") == component["name"]]
    if inside:
        lines += [" .", " It contains:", " ."]
    for other in inside:
        lines += wrapped(f"{other['name']}, from {other['source']}: {' and '.join(other['licence'])}", "  * ", "    ")
        for holder in other["copyright"]:
            lines += wrapped(f"Copyright {holder}", "    ", "    ")
        lines += wrapped(note_of(other), "    ", "    ")
    return "\n".join(lines) + "\n"


def licence_paragraph(root, licence, name, components):
    """The paragraph with the text of a licence, or where that is."""
    if licence not in DEBIAN_HAS and text_of(root, licence).is_file():
        text = text_of(root, licence).read_text().strip("\n")
        lines = [f" {line.rstrip()}" if line.strip() else " ." for line in text.split("\n")]
    else:
        places = [
            f"{component['name']}: {component['text_at']}." for component in components
            if licence in component["licence"] and "text_at" in component
        ]
        lines = wrapped(DEBIAN_HAS[licence]) if licence in DEBIAN_HAS else []
        if places:
            lines += [f" All of the {name} is at:"]
            lines += [line for place in places for line in wrapped(place, "  * ", "    ")]
    return "\n".join([f"License: {licence}", *lines]) + "\n"


def copyright_file(root, components, names):
    """What Debian wants to know about the package, in its format."""
    with_files = [component for component in components if component.get("files")]
    packaged = {component["name"] for component in with_files}
    # The places of the other texts are said where the component is.
    licences = {licence for component in with_files for licence in component["licence"]} | {
        licence for component in components if component.get("inside") in packaged
        for licence in component["licence"] if text_of(root, licence).is_file()
    }
    return "\n".join([
        HEAD,
        *(files_paragraph(component, components) for component in with_files),
        *(licence_paragraph(root, licence, names[licence], components) for licence in sorted(licences)),
    ])


def outputs(root):
    """What the files that are made from the source must have, by their paths."""
    components, names = read_source(root)
    return {
        COPYRIGHT: copyright_file(root, components, names),
        **{file: shown(root, components, names, app) for app, file in SHOWN.items()},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--write", action="store_true", help="first make the files that are made from components.toml")
    options = parser.parse_args()
    trees = read_trees(ROOT)
    if problems_of_source(ROOT, trees):
        # When the toolchain couldn't download what a library needs, it leaves that out, and doesn't say so.
        print("Something is wrong, so this asks ./kotlin once more", file=sys.stderr)
        trees = read_trees(ROOT)
    if options.write and not problems_of_source(ROOT, trees):
        for name, text in outputs(ROOT).items():
            (ROOT / name).parent.mkdir(parents=True, exist_ok=True)
            (ROOT / name).write_text(text)
    found = problems(ROOT, trees)
    for problem in found:
        print(problem, file=sys.stderr)
    sys.exit(1 if found else 0)


if __name__ == "__main__":
    main()
