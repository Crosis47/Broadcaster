import os
import re
import subprocess
from pathlib import Path


MAX_BUILD_NUMBER = 2_147_483_647


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def select_version(tags, head):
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
            raise ValueError("This commit is already tagged and is not the sole latest release")
        return latest, max(numbered_tags.keys() - {latest}, default=0), True

    if latest and subprocess.run(
        ["git", "merge-base", "--is-ancestor", numbered_tags[latest], head], check=False
    ).returncode != 0:
        raise ValueError("This commit does not descend from the latest release tag")
    if latest == MAX_BUILD_NUMBER:
        raise ValueError("The numeric build range is exhausted")
    return latest + 1, latest, False


if __name__ == "__main__":
    try:
        tags = git("for-each-ref", "--format=%(refname:strip=2)", "refs/tags").splitlines()
        number, previous, already_tagged = select_version(tags, git("rev-parse", "HEAD"))
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            output.write(f"number={number}\nprevious={previous or ''}\nalready_tagged={str(already_tagged).lower()}\n")
    except (ValueError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)) from error
