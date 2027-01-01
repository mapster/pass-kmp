#!/usr/bin/env python3
"""Prints which libraries the apps have, as GitHub wants it, which then tells of the holes that are known in them.

Usage: scripts/libraries.py   in a workflow of GitHub, whose variables say which commit it is

GitHub can't read that from the project itself. What is inside a library isn't here: see looked_into in
packaging/licences/components.toml.
"""
import datetime
import json
import os
import sys

import licences


def snapshot(trees, commit, ref, run, now):
    """As in https://docs.github.com/en/rest/dependency-graph/dependency-submission"""
    manifests = {}
    for app, tree in trees.items():
        module = licences.MODULES[app]
        found = licences.libraries(tree)
        if not found:
            sys.exit(f"Found no libraries of {module}. Does ./kotlin show dependencies print something else now?")
        manifests[module] = {
            "name": module,
            "resolved": {
                name: {"package_url": f"pkg:maven/{name.replace(':', '/')}@{version}", "scope": "runtime"}
                for name, version in sorted(found.items())
            },
        }
    return {
        "version": 0,
        "sha": commit,
        "ref": ref,
        # A later snapshot with the same correlator takes the place of this one.
        "job": {"id": run, "correlator": "libraries"},
        "detector": {
            "name": "scripts/libraries.py", "version": "1", "url": "https://github.com/mapster/pass-kmp",
        },
        "scanned": now,
        "manifests": manifests,
    }


def main():
    now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    try:
        commit, ref, run = (os.environ[name] for name in ("GITHUB_SHA", "GITHUB_REF", "GITHUB_RUN_ID"))
    except KeyError as missing:
        sys.exit(f"{missing} isn't set, which GitHub does in a workflow")
    print(json.dumps(snapshot(licences.read_trees(licences.ROOT), commit, ref, run, now), indent=1))


if __name__ == "__main__":
    main()
