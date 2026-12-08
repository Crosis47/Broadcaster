import json
import os
import re
import subprocess
import sys
from pathlib import Path


MAX_BUILD_NUMBER = 2_147_483_647


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def is_ancestor(commit, head):
    result = subprocess.run(["git", "merge-base", "--is-ancestor", commit, head], check=False)
    if result.returncode > 1:
        result.check_returncode()
    return result.returncode == 0


def select_version(tags, head, releases, imported_baseline):
    numbered_tags = {}
    for tag in tags:
        if not re.fullmatch(r"[0-9]+", tag):
            continue
        if not re.fullmatch(r"[1-9][0-9]{0,9}", tag) or int(tag) > MAX_BUILD_NUMBER:
            raise ValueError(f"Invalid numeric release tag: {tag}")
        numbered_tags[int(tag)] = git("rev-parse", f"refs/tags/{tag}^{{commit}}")

    latest = max(numbered_tags, default=0)
    on_head = [number for number, commit in numbered_tags.items() if commit == head]
    if on_head:
        if on_head != [latest]:
            raise ValueError("This commit is already tagged and is not the sole latest numbered tag")
        number = latest
    else:
        if latest and not is_ancestor(numbered_tags[latest], head):
            raise ValueError("This commit does not descend from the latest numbered tag")
        if latest == MAX_BUILD_NUMBER:
            raise ValueError("The numeric build range is exhausted")
        number = latest + 1

    release_states = {}
    for release in releases:
        tag = release["tag_name"]
        if not re.fullmatch(r"[1-9][0-9]{0,9}", tag):
            continue
        build = int(tag)
        if build not in numbered_tags and build != number:
            continue
        if build in release_states:
            raise ValueError(f"Multiple GitHub releases for tag {tag}")
        if release["prerelease"]:
            release_states[build] = "prerelease"
        else:
            release_states[build] = "draft" if release["draft"] else "published"

    state = release_states.get(number, "missing")
    if state == "prerelease" or (state != "missing" and not on_head):
        raise ValueError(f"Unexpected GitHub release for build {number}: {state}")

    previous = 0
    for build in sorted(numbered_tags, reverse=True):
        if build < number and release_states.get(build) == "published" and is_ancestor(numbered_tags[build], head):
            previous = build
            break
    if not previous and imported_baseline:
        commit = numbered_tags.get(imported_baseline)
        if not commit or imported_baseline >= number or not is_ancestor(commit, head):
            raise ValueError(f"Invalid imported release baseline: {imported_baseline}")
        previous = imported_baseline

    return number, previous, bool(on_head), state


if __name__ == "__main__":
    try:
        tags = git("for-each-ref", "--format=%(refname:strip=2)", "refs/tags").splitlines()
        # gh api --paginate --slurp emits an array of release pages.
        releases = [release for page in json.load(sys.stdin) for release in page]
        baseline = int(os.environ.get("IMPORTED_RELEASE_BASELINE") or "0")
        number, previous, already_tagged, state = select_version(tags, git("rev-parse", "HEAD"), releases, baseline)
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            output.write(f"number={number}\nprevious={previous or ''}\nalready_tagged={str(already_tagged).lower()}\nstate={state}\n")
    except (ValueError, TypeError, KeyError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)) from error
