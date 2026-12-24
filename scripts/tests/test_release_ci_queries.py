"""CI run queries of the release scripts, against a stubbed gh (TASK-1251).

The real scripts run from a throwaway repo. The gh stub rejects positional
arguments the way gh does and applies --jq with the real jq, so a query that
gh would refuse fails here too.
"""
import json
import os
import shutil
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

SCRIPTS = Path(__file__).resolve().parent.parent
SHA = "a" * 40

GH_STUB = """#!__PYTHON__
import json, os, subprocess, sys
state = os.environ["STUB_STATE"]
args = sys.argv[1:]
with open(state + "/gh.log", "a") as log:
    log.write(json.dumps(args) + "\\n")
if args[:2] in (["workflow", "run"], ["release", "view"]):
    sys.exit(0)
if args[:1] == ["api"]:
    if "deployment-branch-policies" in args[1]:
        print("main\\nrelease/*")
    elif args[1].startswith("repos/k2-fsa/sherpa-onnx/"):
        print("abc123")
    else:
        sys.exit(1)
    sys.exit(0)
if args[:2] != ["run", "list"]:
    sys.exit(1)
flags, rest = {}, args[2:]
while rest:
    if not rest[0].startswith("-"):
        sys.exit("unknown argument: " + rest[0])
    name, eq, value = rest.pop(0).partition("=")
    flags[name] = value if eq else rest.pop(0)
workflow = flags.get("--workflow")
# The stagger's dispatch query is told apart from the run-id capture by --branch.
if workflow == "android-release.yml" and "--branch" in flags:
    workflow += "@main"
with open(state + "/fixtures.json") as f:
    fixtures = json.load(f)
# One response per call, the last one repeats; null means gh fails.
queue = fixtures.get(workflow, [[]])
response = queue.pop(0) if len(queue) > 1 else queue[0]
fixtures[workflow] = queue
with open(state + "/fixtures.json", "w") as f:
    json.dump(fixtures, f)
if response is None:
    sys.exit("stub: HTTP 502")
sys.exit(subprocess.run(["jq", "-r", flags["--jq"]],
                        input=json.dumps(response), text=True).returncode)
"""


def _exe(path: Path, body: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(body, encoding="utf-8")
    path.chmod(0o755)


def _sandbox(tmp_path: Path, script: str, fixtures: dict) -> dict:
    """Copy one script into tmp_path/repo and put the stubs first on PATH."""
    (tmp_path / "repo" / "scripts").mkdir(parents=True)
    shutil.copy(SCRIPTS / script, tmp_path / "repo" / "scripts" / script)
    _exe(tmp_path / "bin" / "gh", GH_STUB.replace("__PYTHON__", sys.executable))
    _exe(tmp_path / "bin" / "sleep", "#!/bin/sh\nexit 0\n")
    (tmp_path / "fixtures.json").write_text(json.dumps(fixtures))
    env = _clean_env()
    env.update(PATH=f"{tmp_path / 'bin'}{os.pathsep}{env['PATH']}",
               STUB_STATE=str(tmp_path), DRY_RUN="0")
    return env


def _clean_env() -> dict:
    # An inherited GIT_DIR (hooks, rebase --exec) would redirect the sandbox.
    return {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}


def _git(cwd: Path, *args: str) -> None:
    subprocess.run(
        ["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid",
         "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", *args],
        cwd=cwd, env=_clean_env(), check=True, capture_output=True)


def _gh_calls(tmp_path: Path) -> list:
    return [json.loads(l) for l in (tmp_path / "gh.log").read_text().splitlines()]


def _run(run_id, status, conclusion=None, sha=SHA):
    return {"databaseId": run_id, "headSha": sha, "status": status,
            "conclusion": conclusion}


@pytest.mark.parametrize("response,verdict", [
    ([_run(7, "completed", "success")], "OK   CI run 7 green"),
    ([_run(7, "completed", "failure")], "FAIL newest CI run 7 for aaaaaaaa is failure"),
    ([_run(7, "in_progress")], "FAIL CI run 7 for aaaaaaaa is in_progress"),
    ([_run(7, "completed", "success", sha="b" * 40)], "FAIL no CI run for aaaaaaaa"),
    ([_run(6, "completed", "success"), _run(7, "completed", "failure")],
     "FAIL newest CI run 7"),
    (None, "FAIL cannot query CI runs for aaaaaaaa"),
], ids=["success", "failure", "in-progress", "no-run", "newest-wins", "gh-error"])
def test_preflight_ci_verdict(tmp_path, response, verdict):
    env = _sandbox(tmp_path, "release-preflight.sh", {"ci.yml": [response]})
    repo = tmp_path / "repo"
    (repo / "app").mkdir()
    (repo / "app" / "build.gradle.kts").write_text(
        'versionCode = 1\nversionName = "1.0.0"\n')
    _git(repo, "init", "-q", "-b", "main")
    env["FORK_DATA_DIR"] = str(tmp_path / "no-fork")
    out = subprocess.run(
        ["bash", str(repo / "scripts" / "release-preflight.sh"),
         "--tag", "v1.0.0", "--commit", SHA],
        env=env, capture_output=True, text=True)
    assert verdict in out.stdout, out.stdout + out.stderr
    # On main no verdict may coach a skip: wait, triage or fix gh.
    assert "--offline" not in out.stdout and "--skip-ci" not in out.stdout
    query = next(c for c in _gh_calls(tmp_path) if c[:2] == ["run", "list"])
    assert query[query.index("--workflow") + 1] == "ci.yml"
    assert query[query.index("--event") + 1] == "push"


def _prepare(tmp_path: Path, ci: list, release: list,
             args: tuple = ("prepare", "v1.0.0", SHA),
             dispatch_on_main: list = [[]]) -> str:
    env = _sandbox(tmp_path, "release-fdroid-references.sh",
                   {"ci.yml": ci, "android-release.yml": release,
                    "android-release.yml@main": dispatch_on_main})
    scripts = tmp_path / "repo" / "scripts"
    _exe(scripts / "release-preflight.sh",
         '#!/bin/sh\necho "$@" > "$STUB_STATE/preflight.args"\n')
    for name in ("sync-fdroid-mirror.sh", "check-fdroid-release.sh",
                 "release-run-verdict.sh"):
        _exe(scripts / name, "#!/bin/sh\nexit 0\n")
    _exe(scripts / "check-upstream-recipe.sh", "#!/bin/sh\nexit 3\n")
    (scripts / "fossil-guard.sh").write_text("")
    fork = tmp_path / "fork"
    fork.mkdir()
    _git(fork, "init", "-q", "-b", "master")
    _git(fork, "commit", "-q", "--allow-empty", "-m", "base")
    _git(fork, "remote", "add", "upstream", str(fork))
    env["FORK_CHECKOUT"] = str(fork)
    out = subprocess.run(
        ["bash", str(scripts / "release-fdroid-references.sh"), *args],
        env=env, capture_output=True, text=True)
    assert out.returncode == 0, out.stdout + out.stderr
    return out.stdout + out.stderr


def _iso(delta_seconds: int = 0) -> str:
    moment = datetime.now(timezone.utc) + timedelta(seconds=delta_seconds)
    return moment.strftime("%Y-%m-%dT%H:%M:%SZ")


def _dispatched():
    # Newest first, as gh lists: ours, then the previous release's run.
    # Ahead of now: built at collection time, before the script takes T0.
    return [{"databaseId": 42, "createdAt": _iso(3600)},
            {"databaseId": 41, "createdAt": _iso(-86400)}]


def test_stagger_waits_on_the_ci_push_run(tmp_path):
    out = _prepare(
        tmp_path,
        ci=[[{"status": "in_progress", "createdAt": _iso()}],
            [{"status": "completed", "createdAt": _iso()}]],
        release=[_dispatched()])
    assert "stagger window cleared (status: completed)" in out
    stagger = _gh_calls(tmp_path)[0]
    assert stagger[stagger.index("--workflow") + 1] == "ci.yml"
    assert stagger[stagger.index("--event") + 1] == "push"


@pytest.mark.parametrize("ci,warning", [
    ([None], "WARN: stagger NOT checked"),
    ([[{"status": "queued", "createdAt": _iso()}], None],
     "WARN: stagger wait cut short"),
], ids=["first-poll", "mid-wait"])
def test_stagger_gh_failure_is_reported(tmp_path, ci, warning):
    out = _prepare(tmp_path, ci=ci, release=[_dispatched()])
    assert warning in out
    assert "stagger window cleared" not in out


@pytest.mark.parametrize("release,verdict", [
    ([_dispatched()], "dispatch run id: 42"),
    ([[{"databaseId": 43, "createdAt": _iso(7200)}] + _dispatched()],
     "dispatch run id: 42"),
    ([None, _dispatched()], "dispatch run id: 42"),
    ([[{"databaseId": 41, "createdAt": "2000-01-01T00:00:00Z"}]],
     "dispatch run id: NOT CAPTURED"),
    ([None], "dispatch run id: CAPTURE FAILED"),
], ids=["captured", "first-after-t0", "transient-error", "only-older-runs", "gh-error"])
def test_dispatch_run_id_capture(tmp_path, release, verdict):
    out = _prepare(tmp_path, ci=[[]], release=release)
    assert verdict in out, out


@pytest.mark.parametrize("args,commit", [
    (("prepare", "v1.0.0", "--offline"), None),
    (("prepare", "--offline", "v1.0.0"), None),
    (("prepare", "v1.0.0", "--offline", SHA), SHA),
    (("prepare", "v1.0.0", SHA, "--offline"), SHA),
], ids=["no-commit", "before-tag", "before-commit", "after-commit"])
def test_prepare_accepts_offline_in_any_position(tmp_path, args, commit):
    _prepare(tmp_path, ci=[[]], release=[_dispatched()], args=args)
    expected = "--tag v1.0.0 " + (f"--commit {commit} " if commit else "") + "--offline"
    assert (tmp_path / "preflight.args").read_text().strip() == expected
    dispatch = next(c for c in _gh_calls(tmp_path) if c[:2] == ["workflow", "run"])
    assert (f"commit={commit}" if commit else "tag=v1.0.0") in dispatch


@pytest.mark.parametrize("flag", ["--offline", "--skip-ci-check"])
def test_finalize_still_refuses_preflight_flags(tmp_path, flag):
    env = _sandbox(tmp_path, "release-fdroid-references.sh", {})
    scripts = tmp_path / "repo" / "scripts"
    (scripts / "fossil-guard.sh").write_text("")
    out = subprocess.run(
        ["bash", str(scripts / "release-fdroid-references.sh"),
         "finalize", "v1.0.0", flag],
        env=env, capture_output=True, text=True)
    assert out.returncode == 2, out.stdout + out.stderr
    assert "usage:" in out.stderr


def _green_side_branch(tmp_path: Path) -> dict:
    """A side-branch tree where every preflight check but 9 passes."""
    env = _sandbox(tmp_path, "release-preflight.sh", {"ci.yml": [[]]})
    repo = tmp_path / "repo"
    # The sandbox copy must not overwrite a real preflight's /tmp files.
    script = repo / "scripts" / "release-preflight.sh"
    script.write_text(script.read_text(encoding="utf-8").replace(
        "/tmp/preflight-", f"{tmp_path}/preflight-"), encoding="utf-8")
    files = {
        "app/build.gradle.kts":
            'versionCode = 1\nversionName = "1.0.0"\n'
            'requireNotNull(defaultConfig.versionCode)\n'
            'baseVersionCode * 10\n'
            'val abiCode = when (abi) {\n"arm64-v8a" -> 1\nelse -> 0\n}\n',
        "app/libs/sherpa-onnx.aar": "12345",
        "scripts/fetch-sherpa-aar.sh": 'SHERPA_ONNX_VERSION="1.2.3"\n',
        "scripts/extract-release-notes.py":
            "import pathlib, sys\n"
            "out = pathlib.Path(sys.argv[2])\n"
            "out.mkdir(parents=True, exist_ok=True)\n"
            "for loc in ('en-US', 'it-IT'):\n"
            "    (out / ('whatsnew-' + loc)).write_text('notes')\n",
        "fastlane/metadata/android/en-US/changelogs/1.txt": "notes",
        ".github/workflows/android-release.yml":
            "needs: [test, build]\n"
            "needs: [test, build, reproducible-fdroid, publish-play-store]\n",
        "../fork-data/metadata/com.antivocale.app.yml":
            f"    commit: {SHA}\n    versionCode: 11\n"
            "      - sherpa_onnx@abc123\nCurrentVersionCode: 11\n",
    }
    for name, body in files.items():
        path = repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body, encoding="utf-8")
    _exe(tmp_path / "bin" / "curl", "#!/bin/sh\necho 'content-length: 5'\n")
    _git(repo, "init", "-q", "-b", "release/1.0.x")
    env["FORK_DATA_DIR"] = str(tmp_path / "fork-data")
    return env


def _preflight(tmp_path: Path, env: dict, *extra: str):
    return subprocess.run(
        ["bash", str(tmp_path / "repo" / "scripts" / "release-preflight.sh"),
         "--tag", "v1.0.0", "--commit", SHA, *extra],
        env=env, capture_output=True, text=True)


def test_preflight_side_branch_without_ci_run_names_skip_flag(tmp_path):
    out = _preflight(tmp_path, _green_side_branch(tmp_path))
    assert out.returncode == 1, out.stdout + out.stderr
    assert "PREFLIGHT FAIL: 1 check(s)" in out.stdout, out.stdout
    failure = next(l for l in out.stdout.splitlines() if l.startswith("FAIL"))
    assert "--skip-ci-check" in failure
    assert "--offline" not in failure
    assert "forward" not in failure


def test_preflight_skip_ci_check_skips_only_check_9(tmp_path):
    env = _green_side_branch(tmp_path)
    out = _preflight(tmp_path, env, "--skip-ci-check")
    assert out.returncode == 0, out.stdout + out.stderr
    lines = out.stdout.splitlines()
    for ran in ("OK   sherpa AAR on disk matches upstream",
                "OK   recipe vercodes: 11",
                "OK   recipe sherpa srclib pin",
                "OK   deployment-branch policy admits release/1.0.x",
                "WARN CI verdict NOT checked (--skip-ci-check)",
                "PREFLIGHT PASS (v1.0.0), CI verdict NOT checked"):
        assert any(l.startswith(ran) for l in lines), ran + "\n" + out.stdout
    assert not any(l.startswith("OK") and "CI " in l for l in lines), out.stdout
    assert not any(c[:2] == ["run", "list"] for c in _gh_calls(tmp_path))


SKIPPED = "WARN CI verdict NOT checked (--skip-ci-check)"


@pytest.mark.parametrize("args", [
    ("prepare", "v1.0.0", SHA, "--skip-ci-check"),
    ("prepare", "--skip-ci-check", "v1.0.0"),
], ids=["after-commit", "before-tag"])
def test_prepare_forwards_skip_ci_check(tmp_path, args):
    out = _prepare(tmp_path, ci=[[]], release=[_dispatched()], args=args)
    assert "--skip-ci-check" in (tmp_path / "preflight.args").read_text().split()
    lines = out.splitlines()
    assert lines.count(SKIPPED) == 2, out
    assert lines[-1] == SKIPPED, out


RELEASE_CREATE_GH = """#!/bin/sh
case "$1 $2" in
  "run view") echo '{"status":"completed","conclusion":"success","headSha":"__SHA__","jobs":[{"name":"reproducible","conclusion":"success","steps":[]}]}' ;;
  "run download")
    while [ "$1" != "-n" ]; do shift; done
    [ "$2" = app-fdroid-release ] || exit 0
    cd "$4" && touch app-fdroid-arm64-v8a-release-unsigned.apk \
      app-fdroid-arm64-v8a-release.apk antivocale-debug-arm64-v8a.apk \
      antivocale-fdroid-testsigned-arm64-v8a.apk ;;
  *) exit 1 ;;
esac
"""

RELEASE_CREATE_GIT = """#!/bin/sh
case "$1" in
  show) echo 'versionName = "1.0.0"' ;;
  ls-remote | fetch | merge-base) exit 0 ;;
  *) exit 1 ;;
esac
"""


@pytest.mark.parametrize("flags,preflight_rc,dry_run,rc", [
    (["--skip-ci-check"], 0, "1", 0),
    (["--skip-ci-check"], 1, "1", 1),
    # "gh release create" fails here and set -e aborts, bypassing fail().
    (["--skip-ci-check"], 0, "0", 1),
    ([], 0, "1", 0),
], ids=["dry-run", "preflight-red", "publish-dies", "no-flag"])
def test_release_create_forwards_skip_ci_check(tmp_path, flags, preflight_rc,
                                               dry_run, rc):
    env = _sandbox(tmp_path, "release-create.sh", {})
    repo = tmp_path / "repo"
    (repo / "app").mkdir()
    (repo / "app" / "build.gradle.kts").write_text(
        'val abiCode = when (abi) {\n"arm64-v8a" -> 1\nelse -> 0\n}\n')
    (repo / "notes.md").write_text("notes")
    _exe(repo / "scripts" / "release-preflight.sh",
         '#!/bin/sh\necho "$@" > "$STUB_STATE/preflight.args"\n'
         f"exit {preflight_rc}\n")
    _exe(tmp_path / "bin" / "gh", RELEASE_CREATE_GH.replace("__SHA__", SHA))
    _exe(tmp_path / "bin" / "git", RELEASE_CREATE_GIT)
    env["DRY_RUN"] = dry_run
    out = subprocess.run(
        ["bash", str(repo / "scripts" / "release-create.sh"), "v1.0.0",
         "--run-id", "7", "--commit", SHA, "--notes-file",
         str(repo / "notes.md"), *flags],
        env=env, capture_output=True, text=True)
    assert out.returncode == rc, out.stdout + out.stderr
    forwarded = (tmp_path / "preflight.args").read_text().split()
    assert ("--skip-ci-check" in forwarded) == bool(flags), forwarded
    lines = out.stdout.splitlines()
    if not flags:
        assert SKIPPED not in lines
    else:
        assert lines.count(SKIPPED) == (1 if preflight_rc else 2), out.stdout
        assert lines[-1] == SKIPPED, out.stdout


def _main_run(status: str, age_seconds: int = 0) -> list:
    return [{"status": status, "createdAt": _iso(-age_seconds)}]


@pytest.mark.parametrize("ci", [
    _main_run("completed"),
    _main_run("in_progress", 1200),
], ids=["ci-done", "ci-past-the-window"])
def test_stagger_waits_on_a_younger_dispatch_run(tmp_path, ci):
    out = _prepare(
        tmp_path, ci=[ci], release=[_dispatched()],
        dispatch_on_main=[_main_run("in_progress"), _main_run("completed")])
    assert "waiting out the Maven 429 window" in out, out
    assert "stagger window cleared" in out, out
    query = next(c for c in _gh_calls(tmp_path)
                 if "android-release.yml" in c and "--branch" in c)
    assert query[query.index("--branch") + 1] == "main"
    assert query[query.index("--event") + 1] == "workflow_dispatch"


def test_stagger_dispatch_query_failure_is_reported(tmp_path):
    out = _prepare(tmp_path, ci=[[]], release=[_dispatched()],
                   dispatch_on_main=[None])
    assert "WARN: stagger NOT checked" in out
    assert "stagger window cleared" not in out


def test_stagger_sees_an_active_run_behind_a_finished_one(tmp_path):
    listed = _main_run("completed") + _main_run("in_progress", 300)
    out = _prepare(
        tmp_path, ci=[[]], release=[_dispatched()],
        dispatch_on_main=[listed, _main_run("completed")])
    assert "waiting out the Maven 429 window" in out, out
    query = next(c for c in _gh_calls(tmp_path)
                 if "android-release.yml" in c and "--branch" in c)
    assert int(query[query.index("--limit") + 1]) > 1


def test_stagger_names_a_queued_run_as_queued(tmp_path):
    out = _prepare(
        tmp_path, ci=[[]], release=[_dispatched()],
        dispatch_on_main=[_main_run("queued"), _main_run("completed")])
    assert "old and queued; waiting out" in out, out
