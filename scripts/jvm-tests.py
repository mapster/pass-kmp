#!/usr/bin/env python3
"""Runs the tests on the JVM, on GitHub. If a few fail, their classes get a second try, on the same machine.
Nothing else runs then, as a busy machine is the usual reason.

The machines there are slow at times, and a test that depends on the order of things then fails now and then. So that
doesn't stop a change, but it is a warning on the page of the run, with the name of the test. Look into it all the same:
it has been a fault of the app before. Here, run `./kotlin test -p jvm`, which hides nothing.

Usage: scripts/jvm-tests.py <the command for the Kotlin Toolchain> [-- <options for its test>]
"""
import re
import subprocess
import sys

# More than this is no accident.
MOST = 3


def run(command):
    """Runs it, shows what it prints, and returns that and its exit code."""
    lines = []
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as process:
        for line in process.stdout:
            sys.stdout.buffer.write(line)
            sys.stdout.buffer.flush()
            lines.append(re.sub(r"\x1b\[[0-9;]*[A-Za-z]", "", line.decode("utf-8", "replace")).rstrip("\r\n"))
    return lines, process.returncode


def say(text):
    sys.stdout.buffer.write((text + "\n").encode())
    sys.stdout.buffer.flush()


def main():
    end = sys.argv.index("--") if "--" in sys.argv else len(sys.argv)
    command, options = [*sys.argv[1:end], "test", "-p", "jvm"], sys.argv[end + 1:]
    lines, code = run(command + options)
    if code == 0:
        return 0
    modules = {it[1] for line in lines if (it := re.search(r"JVM tests failed for module '([^']+)'", line))}
    tests = [line.removeprefix("Failed ") for line in lines if re.match(r"Failed \S", line)]
    # As --include-classes wants them, and only if all are known, or a test that failed might not run again.
    sources = [it[1] for line in lines if (it := re.search(r"MethodSource \[className = '([^']+)'", line))]
    classes = {it.replace("$", "/") for it in sources} if len(sources) == len(tests) else set()
    if not modules or not 0 < len(tests) <= MOST:
        return code
    for test in tests:
        # As GitHub wants it: https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-commands
        say("::warning title=A test failed, and is tried again::" + test.replace("%", "%25"))
    # Instead of the modules that were asked for.
    others = [it for i, it in enumerate(options) if it != "-m" and options[i - 1:i] != ["-m"]]
    again = [("-m", it) for it in sorted(modules)] + [("--include-classes", it) for it in sorted(classes)]
    return run(command + others + [part for pair in again for part in pair])[1]


if __name__ == "__main__":
    sys.exit(main())
