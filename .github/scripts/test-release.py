"""Exercise the release scripts with scratch Git, local assets and offline command stubs."""

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile


SCRIPT = Path(__file__).resolve()
SCRIPTS = SCRIPT.parent
EGG = "egg-m-c-xbox-broadcast.json"
EXTENSION = "MCXboxBroadcastExtension.jar"
STANDALONE = "MCXboxBroadcastStandalone.jar"
ASSETS = {EXTENSION, STANDALONE, EGG}
MAIN = "com.rtm516.mcxboxbroadcast.bootstrap.standalone.StandaloneMain"


def github_stub(root, action, tag, *args):
    release = root / "remote" / tag
    state = release / "state"
    with (root / "gh.log").open("a") as log:
        print(action, file=log)
    if action == "create":
        assert args == ("--verify-tag", "--draft", "--title", f"Build {tag} (master)", "--notes-file", "release_notes.md")
        subprocess.run(["git", "show-ref", "--verify", f"refs/tags/{tag}"], check=True)
        release.mkdir()
        state.write_text("true")
        shutil.copyfile(args[-1], release / "notes")
    elif action == "view":
        if args == ("--json", "isDraft", "--jq", ".isDraft"):
            print(state.read_text())
        else:
            assert args == ("--json", "body", "--jq", ".body")
            print((release / "notes").read_text(), end="")
    elif action == "upload":
        assert args[0] == "--clobber" and {Path(path).name for path in args[1:]} == ASSETS
        assert state.read_text() == "true"
        for path in map(Path, args[1:]):
            shutil.copyfile(path, release / path.name)
    elif action == "download":
        assert args[:2] == ("--dir", "release-assets") and args[2::2] == ("--pattern",) * 3
        assert set(args[3::2]) == ASSETS
        destination = Path(args[1])
        destination.mkdir()
        for name in args[3::2]:
            source = release / name
            if name == EXTENSION and os.environ.get("FIXTURE_TAMPER") == "1":
                source = release / STANDALONE  # Valid ZIP, wrong bytes.
            shutil.copyfile(source, destination / name)
    elif action == "edit":
        assert state.read_text() == "true"
        if args == ("--notes-file", "release_notes.md"):
            shutil.copyfile(args[-1], release / "notes")
        else:
            assert args == ("--draft=false", "--latest")
            state.write_text("false")
    else:
        raise AssertionError(action)


def stub(command, *args):
    root = Path(os.environ["FIXTURE_ROOT"])
    if command == "gh":
        assert args[0] == "release"
        github_stub(root, *args[1:])
    elif command == "curl":
        url = args[-1]
        destination = Path(args[args.index("--output") + 1])
        if url.endswith("/" + STANDALONE):
            assert url == "https://github.com/Crosis47/MC-XBOXLiveBroadcaster/releases/latest/download/" + STANDALONE
            shutil.copyfile(os.environ["FIXTURE_DOWNLOAD"], destination)
            print("200")
        else:
            assert url == "https://api.modrinth.com/v2/project/mcxboxbroadcast/version/167"
            shutil.copyfile(root / "modrinth.json", destination)
            print(os.environ["FIXTURE_MODRINTH_STATUS"])
    elif command == "gradlew":
        assert args == ("-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64", ":bootstrap-geyser:modrinth",
                        f"-PmodrinthJar=release-assets/{EXTENSION}")
        assert Path("release_notes.md").read_bytes() == (root / "remote/167/notes").read_bytes()
        (root / "modrinth-upload").touch()
    else:
        assert command == "apk" and args == ("add", "--no-cache", "unzip")


def check_release(root):
    repo = root / "repo"
    repo.mkdir()
    (root / "remote").mkdir()
    env = {key: value for key, value in os.environ.items()
           if key not in {"GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN", "GITHUB_ENTERPRISE_TOKEN", "MODRINTH_TOKEN"}}
    env.update(FIXTURE_ROOT=root.as_posix(), FIXTURE_PYTHON=Path(sys.executable).as_posix(),
               FIXTURE_SCRIPT=SCRIPT.as_posix(), BUILD_NUMBER="167", GIT_CONFIG_NOSYSTEM="1",
               GIT_CONFIG_GLOBAL=os.devnull, GIT_TERMINAL_PROMPT="0", IMPORTED_RELEASE_BASELINE="166")
    bin_dir = root / "bin"
    bin_dir.mkdir()
    env["PATH"] = str(bin_dir) + os.pathsep + env["PATH"]
    for tool in (bin_dir / "gh", bin_dir / "curl", bin_dir / "apk", repo / "gradlew"):
        tool.write_bytes(b'#!/usr/bin/env bash\nexec "$FIXTURE_PYTHON" "$FIXTURE_SCRIPT" "${0##*/}" "$@"\n')
        tool.chmod(0o755)
    for name in ("stage-release.sh", "publish-modrinth.sh"):
        (repo / name).write_bytes((SCRIPTS / name).read_bytes().replace(b"\r\n", b"\n"))

    def run(*args, input=None, failure=None):
        result = subprocess.run(args, cwd=repo, env=env, input=input, text=True, capture_output=True)
        output = result.stdout + result.stderr
        if failure is None:
            assert result.returncode == 0, (args, output)
        else:
            assert result.returncode != 0 and failure in output, (args, output)
        return result.stdout

    def version(number, previous, tagged, state, *pages):
        output = root / "version"
        output.write_text("")
        env["GITHUB_OUTPUT"] = str(output)
        run(sys.executable, SCRIPTS / "release-version.py", input=json.dumps(pages))
        assert output.read_text().splitlines() == [f"number={number}", f"previous={previous}",
                                                 f"already_tagged={tagged}", f"state={state}"]

    def release(tag, draft=False):
        return {"tag_name": str(tag), "draft": draft, "prerelease": False}

    def stage(state, boundary, *expected_calls, failure=None):
        (root / "gh.log").write_text("")
        shutil.rmtree(repo / "release-assets", ignore_errors=True)
        run("bash", "stage-release.sh", state, str(boundary), failure=failure)
        assert (root / "gh.log").read_text().splitlines() == list(expected_calls)

    def jar(path, main):
        path.parent.mkdir(parents=True, exist_ok=True)
        with ZipFile(path, "w") as file:
            file.writestr("META-INF/MANIFEST.MF", f"Manifest-Version: 1.0\r\nMain-Class: {main}\r\n\r\n")
            file.writestr(main.replace(".", "/") + ".class", b"fixture")

    run("git", "init", "-q")
    run("git", "config", "user.name", "Release Fixture")
    run("git", "config", "user.email", "fixture@example.invalid")
    run("git", "commit", "--allow-empty", "-qm", "Imported upstream history")
    run("git", "tag", "9")
    run("git", "tag", "166")
    run("git", "commit", "--allow-empty", "-qm", "First fork release")
    version(167, 166, "false", "missing", [])

    remote = root / "remote/167"
    extension = repo / "bootstrap/geyser/build/libs" / EXTENSION
    standalone = repo / "bootstrap/standalone/build/libs" / STANDALONE
    jar(extension, "fixture.Extension")
    jar(standalone, MAIN)
    shutil.copyfile(SCRIPTS.parents[1] / EGG, repo / EGG)
    run("git", "tag", "167")
    version(167, 166, "true", "missing", [])
    env["FIXTURE_TAMPER"] = "1"
    stage("missing", 166, "create", "view", "upload", "download", failure="differ")
    assert (remote / "state").read_text() == "true"
    (remote / EXTENSION).write_bytes(b"stale")
    (remote / STANDALONE).unlink()
    del env["FIXTURE_TAMPER"]
    version(167, 166, "true", "draft", [release(167, draft=True)])
    stage("draft", 166, "view", "edit", "upload", "download", "edit")
    assert (remote / "state").read_text() == "false"
    assert "First fork release" in (remote / "notes").read_text()
    assert "Imported upstream history" not in (remote / "notes").read_text()
    for path in (extension, standalone, repo / EGG):
        assert path.read_bytes() == (remote / path.name).read_bytes()
        if path.suffix == ".jar":
            path.unlink()

    version(167, 166, "true", "published", [release(167)])
    (repo / "release_notes.md").unlink()
    stage("published", 166, "view", "download", "view")
    published_jar = f"release-assets/{EXTENSION}"
    assert (repo / published_jar).read_bytes() == (remote / EXTENSION).read_bytes()
    hash_ = hashlib.sha512((repo / published_jar).read_bytes()).hexdigest()
    modrinth = root / "modrinth.json"
    env["FIXTURE_MODRINTH_STATUS"] = "200"
    for digest, failure in ((hash_, None), ("wrong", "different artifact")):
        modrinth.write_text(json.dumps({"version_number": "167", "files": [{"primary": True, "hashes": {"sha512": digest}}]}))
        run("bash", "publish-modrinth.sh", published_jar, failure=failure)
        assert not (root / "modrinth-upload").exists()
    env["FIXTURE_MODRINTH_STATUS"] = "404"
    run("bash", "publish-modrinth.sh", published_jar)
    assert (root / "modrinth-upload").exists()

    run("git", "commit", "--allow-empty", "-qm", "Work from abandoned reservation")
    run("git", "tag", "168")
    run("git", "commit", "--allow-empty", "-qm", "Next fork release")
    version(169, 167, "false", "missing", [release(168, draft=True)], [release(167)])
    version(169, 167, "false", "missing", [release(167)])  # After the operator deletes the draft.
    jar(extension, "fixture.Extension")
    jar(standalone, MAIN)
    run("git", "tag", "169")
    env["BUILD_NUMBER"] = "169"
    stage("missing", 167, "create", "view", "upload", "download", "edit")
    notes = (root / "remote/169/notes").read_text()
    assert "Work from abandoned reservation" in notes and "Next fork release" in notes
    assert "First fork release" not in notes
    run("git", "checkout", "-q", "167")
    run(sys.executable, SCRIPTS / "release-version.py", input="[[]]", failure="not the sole latest numbered tag")

    server = root / "server"
    server.mkdir()
    install = root / "install.sh"
    script = json.loads((repo / EGG).read_text(encoding="utf-8"))["scripts"]["installation"]["script"]
    install.write_bytes(script.replace("\r\n", "\n").encode())
    env.update(FIXTURE_SERVER=server.as_posix(), SERVER_JARFILE="server.jar")
    # Redirect the Panel mount into scratch space while running the actual embedded script.
    installer = ("sh", "-c", 'cd() { test "$1" = /mnt/server && command cd "$FIXTURE_SERVER"; }; . "$1"',
                 "sh", install.as_posix())
    installed = server / "server.jar"
    installed.write_bytes(b"original JAR")
    env["FIXTURE_DOWNLOAD"] = (remote / EXTENSION).as_posix()
    run(*installer, failure="standalone JAR")
    assert installed.read_bytes() == b"original JAR" and not list(server.glob(".broadcaster.*"))
    env["SERVER_JARFILE"] = "../server.jar"
    run(*installer, failure="simple .jar filename")
    assert not (root / "server.jar").exists()
    env.update(FIXTURE_DOWNLOAD=(remote / STANDALONE).as_posix(), SERVER_JARFILE="server.jar")
    run(*installer)
    assert installed.read_bytes() == (remote / STANDALONE).read_bytes()
    print("Release fixture passed: draft creation and repair, published retry, Modrinth, notes, stale run, and installer")


if __name__ == "__main__":
    if len(sys.argv) > 1:
        stub(*sys.argv[1:])
    else:
        with tempfile.TemporaryDirectory(prefix="broadcaster-release-") as directory:
            check_release(Path(directory))
