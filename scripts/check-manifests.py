#!/usr/bin/env python3
"""Checks that androidApp is what androidTestApp tests, and that it lets nobody else in.

The toolchain doesn't merge the manifest or resources of a library, so both apps have their own copies. They may only
differ in what is listed below. Nothing may be exported but the launcher activity and the autofill service. Both must
ask Android about the browsers that `Browsers.kt` trusts, or they couldn't be told from others. Both have the version in
packaging/version, as has `About.kt`. And no module may depend on one in `test`, such as the simulated card, except for
its own tests. What signatures of a release are checked with must be the key that signs the Android app.

With --apk, it also looks into a release build of androidApp, where the libraries have added theirs. That needs --aapt2.
"""
import argparse
import base64
import hashlib
import posixpath
import re
import struct
import subprocess
import sys
import xml.etree.ElementTree as ElementTree
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID = "{http://schemas.android.com/apk/res/android}"
TOOLS = "{http://schemas.android.com/tools}"
APPS = {"androidApp": ROOT / "androidApp", "androidTestApp": ROOT / "test/androidTestApp"}

LAUNCHER = "no.rosbach.pass.phone.MainActivity"
AUTOFILL_PERMISSION = "android.permission.BIND_AUTOFILL_SERVICE"

# The only component of ours that others may use beside the launcher activity.
AUTOFILL_SERVICE = "no.rosbach.pass.phone.fill.PassAutofillService"

# What only the test app has, by its name, and whether it is exported.
ONLY_IN_TESTS = {
    "no.rosbach.pass.test.FormActivity": False,
    "no.rosbach.pass.test.NativeFormActivity": False,
    "no.rosbach.pass.test.WebFormActivity": False,
    "no.rosbach.pass.test.FailingActivity": False,
    "no.rosbach.pass.test.KeyMoveReceiver": False,
}

# Attributes of <application> that may differ, and those that only the test app may have.
MAY_DIFFER = {ANDROID + "name", ANDROID + "label"}
MAY_BE_ADDED = {ANDROID + "usesCleartextTraffic", ANDROID + "networkSecurityConfig"}

COMPONENTS = ("activity", "activity-alias", "service", "receiver", "provider")

# Where the modules are that are only for tests, and those of them whose classes would be found in an app.
TEST_DIRECTORY = "test/"
SIMULATORS = ("cardsim", "gitsim")

# In the resources of `phone`, which both apps get. Without its end, sites of different people would pass for one.
SUFFIX_LIST = "no/rosbach/pass/phone/public_suffix_list.dat"

# There too. The licences of what is in the app must be passed on with it.
LICENCES = "no/rosbach/pass/phone/licences.json"

# How slf4j finds something that logs: since version 2, and before.
LOG_PROVIDER_FILE = "META-INF/services/org.slf4j.spi.SLF4JServiceProvider"
LOG_PROVIDER_CLASS = b"Lorg/slf4j/impl/StaticLoggerBinder;"

problems = []


def name_of(element):
    return element.get(ANDROID + "name", "")


def described(element):
    """An element with all that is in it, in an order that doesn't matter."""
    return element.tag, tuple(sorted(element.attrib.items())), tuple(sorted(map(described, element)))


def check_component(app, element):
    name = name_of(element)
    if element.get(TOOLS + "node") == "remove":
        return
    if name.startswith(".") or "." not in name:
        problems.append(f"{app}: {name} must have its full name")
    exported = element.get(ANDROID + "exported")
    if exported not in ("true", "false"):
        problems.append(f"{app}: {name} must say whether it is exported")
    if exported != "true" or name == LAUNCHER:
        return
    is_test_service = app == "androidTestApp" and ONLY_IN_TESTS.get(name)
    if name != AUTOFILL_SERVICE and not is_test_service:
        problems.append(f"{app}: {name} must not be exported")
    elif element.tag != "service" or element.get(ANDROID + "permission") != AUTOFILL_PERMISSION:
        problems.append(f"{app}: {name} must need {AUTOFILL_PERMISSION}")


def check_manifests():
    roots = {}
    for app in APPS:
        root = roots[app] = ElementTree.parse(APPS[app] / "src/AndroidManifest.xml").getroot()
        application = root.find("application")
        for element in application:
            if element.tag in COMPONENTS:
                check_component(app, element)
        if application.get(ANDROID + "allowBackup") != "false" or not application.get(ANDROID + "dataExtractionRules"):
            problems.append(f"{app}: it must not be in backups")

    real, test = (roots[app] for app in APPS)
    if real.findall("instrumentation"):
        problems.append("androidApp: it must have no instrumentation")
    for element in test.findall("instrumentation"):
        test.remove(element)
    if set(real.find("application").keys()) & MAY_BE_ADDED:
        problems.append("androidApp: only the test app may have cleartext")
    for root in (real, test):
        for attribute in MAY_DIFFER | MAY_BE_ADDED:
            root.find("application").attrib.pop(attribute, None)
    application = test.find("application")
    for element in list(application):
        exported = element.get(ANDROID + "exported") == "true"
        if element.tag in COMPONENTS and ONLY_IN_TESTS.get(name_of(element)) == exported:
            application.remove(element)

    def parts(root):
        yield root.tag, tuple(sorted(root.attrib.items()))
        yield "application", tuple(sorted(root.find("application").attrib.items()))
        yield from (described(element) for element in root if element.tag != "application")
        yield from (described(element) for element in root.find("application"))

    in_real, in_test = set(parts(real)), set(parts(test))
    problems.extend(f"Only in the manifest of androidApp: {part}" for part in sorted(in_real - in_test, key=str))
    problems.extend(f"Only in the manifest of androidTestApp: {part}" for part in sorted(in_test - in_real, key=str))


def check_browsers():
    """That both apps may see all browsers that they trust, and no others by their name."""
    code = (ROOT / "app/src/fill/Browsers.kt").read_text()
    trusted = set(re.findall(r'^ +"([\w.]+)" to setOf\($', code, re.MULTILINE))
    if not trusted:
        problems.append("There are no browsers in Browsers.kt, so this can't read it")
    for app in APPS:
        root = ElementTree.parse(APPS[app] / "src/AndroidManifest.xml").getroot()
        asked = {name_of(package) for package in root.findall("queries/package")}
        for name in sorted(asked ^ trusted):
            problems.append(f"{app}: {name} must be both in <queries> and in Browsers.kt")


def check_files():
    """The resources and the rules for R8 must be the same, but for the name of the app."""
    def files(app):
        directory = APPS[app]
        paths = [*directory.glob("res/**/*"), *directory.glob("assets/**/*"), directory / "proguard-rules.pro"]
        return {path.relative_to(directory): path.read_bytes() for path in paths if path.is_file()}

    def without_name(content):
        return re.sub(rb'(<string name="app_name">)[^<]*', rb"\1", content)

    real, test = map(files, APPS)
    for path in sorted(real.keys() | test.keys()):
        if path not in real or path not in test:
            problems.append(f"Only in {'androidTestApp' if path in test else 'androidApp'}: {path}")
        elif without_name(real[path]) != without_name(test[path]):
            problems.append(f"Not the same in both apps: {path}")


def words_in(file, section):
    """What is in the sections of a YAML file whose name begins so: names and values, however the file is laid out."""
    inside = False
    for line in file.read_text().splitlines():
        line = re.sub(r"(^|\s)#.*", "", line)
        if match := re.match(r"""["']?([\w@+-]+)["']?\s*:(?=\s|$)""", line):
            inside = match[1].startswith(section)
            line = line[match.end():]
        if inside:
            yield from (word.rstrip(":") for word in re.findall(r"""[^\s,"'\[\]{}]+""", line))


def check_dependencies():
    """That no module names one that is only for tests, but for its own tests."""
    modules = [posixpath.normpath(word) for word in words_in(ROOT / "project.yaml", "modules") if word != "-"]
    if "androidApp" not in modules:
        problems.append("androidApp isn't in project.yaml, so this can't read it")
    for module in modules:
        if module.startswith(TEST_DIRECTORY):
            continue
        found = set()
        for word in words_in(ROOT / module / "module.yaml", "dependencies"):
            # A path begins at the project with "//", and at the module with a dot. The rest are libraries and such.
            if word.startswith("//"):
                found.add(posixpath.normpath(word[2:]))
            elif word.startswith("."):
                found.add(posixpath.normpath(posixpath.join(module, word)))
        for path in sorted(found):
            if path.startswith(TEST_DIRECTORY):
                problems.append(f"{module} must not depend on {path}, which is only for tests")


def check_versions():
    """That both apps and the constant have the version in packaging/version, as nothing reads it from there."""
    version = (ROOT / "packaging/version").read_text().strip()
    major, minor, patch = map(int, version.split("."))
    if minor > 99 or patch > 99:
        problems.append(f"packaging/version: {version} has no versionCode, as that has two digits for each part")
    wanted = {"versionName": version, "versionCode": str(major * 10000 + minor * 100 + patch)}
    for app in APPS:
        found = dict(re.findall(r"^    (version\w+): (\S+)", (APPS[app] / "module.yaml").read_text(), re.MULTILINE))
        if found != wanted:
            problems.append(f"{app}: its module.yaml must have {wanted} for packaging/version, and has {found}")
    constant = "app/src/about/About.kt"
    if f'const val VERSION = "{version}"' not in (ROOT / constant).read_text().splitlines():
        problems.append(f'{constant}: VERSION must be "{version}", as in packaging/version')


def check_release_key():
    """That what the signatures of a release are checked with is the key that signs the Android app, if there is one."""
    packaging = ROOT / "packaging"
    certificate, key = packaging / "release-certificate.pem", packaging / "release-key.pem"
    if certificate.exists() != key.exists():
        problems.append(f"packaging must have both {certificate.name} and {key.name}, or neither")
    if not certificate.exists() or not key.exists():
        return

    def content(file):
        return base64.b64decode("".join(re.findall(r"^[\w+/=]+$", file.read_text(), re.MULTILINE)))

    found = hashlib.sha256(content(certificate)).hexdigest()
    wanted = packaging / "android-certificate"
    if wanted.exists() and (expected := re.sub(r"[:\s]", "", wanted.read_text()).lower()) != found:
        problems.append(f"packaging/{certificate.name} has the SHA-256 {found}, and packaging/{wanted.name} has {expected}")
    # A certificate has its public key just as the file with the key has it.
    if not content(key) or content(key) not in content(certificate):
        problems.append(f"packaging/{key.name} isn't the key in packaging/{certificate.name}")


def classes_in(dex):
    """The descriptors of the classes that are in a dex file, without those that are only named there."""
    def numbers(offset, count=1):
        return struct.unpack_from(f"<{count}I", dex, offset)

    [strings], [types] = numbers(0x3C), numbers(0x44)
    [count, classes] = numbers(0x60, 2)
    for i in range(count):
        [kind] = numbers(classes + 32 * i)
        [name] = numbers(types + 4 * kind)
        [start] = numbers(strings + 4 * name)
        # Its length comes first, in as many bytes as it takes.
        while dex[start] & 0x80:
            start += 1
        yield dex[start + 1:dex.index(0, start + 1)]


def check_apk(apk, aapt2):
    tree = subprocess.run(
        [aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", apk], check=True, capture_output=True, text=True,
    ).stdout
    component = None
    exported = []
    attributes = {}

    def finish():
        if component is None:
            return
        name = attributes.get("name")
        if attributes.get("exported") == "true":
            exported.append(name)
            is_service = name == AUTOFILL_SERVICE and attributes.get("permission") == AUTOFILL_PERMISSION
            if name != LAUNCHER and not is_service:
                problems.append(f"{apk.name}: {name} must not be exported")

    depth = 0
    for line in tree.splitlines():
        indent = len(line) - len(line.lstrip())
        if match := re.match(r"\s*E: ([\w-]+)", line):
            if component is None or indent <= depth:
                finish()
                component, attributes, depth = (match[1], {}, indent) if match[1] in COMPONENTS else (None, {}, 0)
            # What is in a component is none itself, and its attributes aren't those of the component.
            inside = component is not None and indent > depth
        elif component is not None and not inside:
            if match := re.match(r'\s*A: http://schemas.android.com/apk/res/android:(\w+)\(\w+\)="?([^"\s]*)', line):
                attributes[match[1]] = match[2]
    finish()
    if LAUNCHER not in exported:
        problems.append(f"{apk.name}: it has no launcher activity, so this can't read it: {exported}")

    # R8 is told to keep the names.
    with zipfile.ZipFile(apk) as archive:
        code = [archive.read(name) for name in archive.namelist() if name.endswith(".dex")]
        files = archive.namelist()
        resources = {name: archive.read(name) for name in (SUFFIX_LIST, LICENCES) if name in files}
    for name, content in ((SUFFIX_LIST, "the Public Suffix List"), (LICENCES, "the licences")):
        if resources.get(name) != (ROOT / "phone/resources" / name).read_bytes():
            problems.append(f"{apk.name}: it doesn't have {content} as in phone/resources")
    if not any(b"Lno/rosbach/pass/phone/PhoneApp;" in dex for dex in code):
        problems.append(f"{apk.name}: it doesn't have the names of the classes, so this can't read it")
    for module in SIMULATORS:
        if any(f"Lno/rosbach/pass/{module}/".encode() in dex for dex in code):
            problems.append(f"{apk.name}: it has classes of {module}")
    # yubikit logs whole commands, with the PIN, for whoever listens.
    if LOG_PROVIDER_FILE in files or any(LOG_PROVIDER_CLASS in classes_in(dex) for dex in code):
        problems.append(f"{apk.name}: it has a slf4j provider, so that libraries could log the PIN")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--apk", type=Path, help="a release build of androidApp")
    parser.add_argument("--aapt2", type=Path, help="from the build-tools of the Android SDK")
    options = parser.parse_args()
    if options.apk and not options.aapt2:
        parser.error("--apk needs --aapt2")
    check_manifests()
    check_browsers()
    check_files()
    check_dependencies()
    check_versions()
    check_release_key()
    if options.apk:
        check_apk(options.apk, options.aapt2)
    for problem in problems:
        print(problem, file=sys.stderr)
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
