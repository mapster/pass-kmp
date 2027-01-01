#!/usr/bin/env python3
"""Sees that the desktop app starts, stays, and answers when it is started again. It knows nothing of what it shows.

Usage: scripts/try-app.py [--seconds 20] <app> [<command that reaches it>]

The app needs a display, on Linux such as xvfb-run gives. It gets a home of its own, which is empty and deleted
afterwards, and finds no card. After the seconds it must still run. Then the command, or else the app itself, is run
without arguments, which must end with 0 as it reaches the app that runs.

It prints what the app logs, and ends with 1 if that has an error, or if anything else is wrong.
"""
import argparse
import os
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

# Logback's level, and what Java says of a thread that failed.
ERROR = re.compile(r"^.*(?: ERROR |Exception in thread).*$", re.MULTILINE)
ANSWER_TIME = 30


def end(app):
    """Ends the app and all that it has started."""
    if os.name == "nt":
        subprocess.run(["taskkill", "/T", "/F", "/PID", str(app.pid)], capture_output=True)
    else:
        try:
            os.killpg(app.pid, 9)
        except ProcessLookupError:
            pass
    app.wait()


def problem_of(app, command, environment, seconds):
    """What is wrong with an app that was just started, or None."""
    begin = time.monotonic()
    while time.monotonic() - begin < seconds:
        if app.poll() is not None:
            return f"The app ended after {time.monotonic() - begin:.1f} s with {app.returncode}"
        time.sleep(0.1)
    try:
        answer = subprocess.run([command], env=environment, stdin=subprocess.DEVNULL, timeout=ANSWER_TIME)
    except subprocess.TimeoutExpired:
        return f"{command} doesn't reach the app: it took more than {ANSWER_TIME} s"
    if answer.returncode != 0:
        return f"{command} doesn't reach the app: it ended with {answer.returncode}"
    time.sleep(1)
    if app.poll() is not None:
        return f"The app ended with {app.returncode} when it was asked to open its window"
    return None


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--seconds", type=int, default=20)
    parser.add_argument("app")
    parser.add_argument("command", nargs="?")
    options = parser.parse_args()
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as directory:
        home, log = Path(directory) / "home", Path(directory) / "log"
        home.mkdir()
        environment = {
            **os.environ,
            "PASSKMP_HOME": str(home),
            "JAVA_TOOL_OPTIONS": "-Dsun.security.smartcardio.library=/nonexistent",
        }
        with log.open("wb") as output:
            app = subprocess.Popen(
                [options.app], env=environment, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT,
                start_new_session=True,
            )
            try:
                problem = problem_of(app, options.command or options.app, environment, options.seconds)
            finally:
                end(app)
        logged = log.read_text(errors="replace")
    print(logged, end="")
    if problem:
        sys.exit(problem)
    if errors := ERROR.findall(logged):
        sys.exit("\n".join(["The app logged errors:", *errors]))


if __name__ == "__main__":
    main()
