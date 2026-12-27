"""The post-release check never overwrites a diverged local release tag (TASK-1262).

check-postrelease.sh fetches the release tag with a forced refspec
(+refs/tags/TAG:refs/tags/TAG), which git answers by moving the local tag
without asking. The check asserts the guard: a local tag pointing at a
different commit than origin's stops the script before the fetch, naming
both commits; a missing or matching local tag lets the fetch proceed.

The real script runs from a throwaway repo against a local bare origin,
no network.
"""
import os
import shutil
import subprocess
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent.parent

GIT = ["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid",
       "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null"]


def _git(cwd: Path, *args: str) -> str:
    out = subprocess.run(GIT + list(args), cwd=cwd, check=True,
                         capture_output=True, text=True)
    return out.stdout.strip()


def _seed(tmp_path: Path) -> tuple[Path, str]:
    """A clone of a bare origin carrying main and the release tag; tag sha."""
    origin = tmp_path / "origin.git"
    subprocess.run(["git", "init", "-q", "--bare", "-b", "main", str(origin)], check=True,
                   capture_output=True)
    seed = tmp_path / "seed"
    seed.mkdir()
    _git(seed, "init", "-q", "-b", "main")
    (seed / "app").mkdir()
    (seed / "app" / "build.gradle.kts").write_text(
        'versionCode = 1\nversionName = "1.1.0-SNAPSHOT"\n')
    index = seed / "app" / "src" / "main" / "assets" / "external-catalog"
    index.mkdir(parents=True)
    (index / "index-1.1.0.json").write_text("{}")
    _git(seed, "add", "-A")
    _git(seed, "commit", "-q", "-m", "release state")
    tag_sha = _git(seed, "rev-parse", "HEAD")
    _git(seed, "tag", "v1.0.0")
    _git(seed, "push", "-q", str(origin), "main", "v1.0.0")
    work = tmp_path / "work"
    subprocess.run(["git", "clone", "-q", str(origin), str(work)], check=True,
                   capture_output=True)
    scripts = work / "scripts"
    scripts.mkdir()
    shutil.copy(SCRIPTS / "check-postrelease.sh", scripts / "check-postrelease.sh")
    # Upstream recipe probe stubbed green so the fetch leg alone decides the exit.
    (scripts / "check-upstream-recipe.sh").write_text("#!/bin/sh\nexit 0\n")
    (scripts / "check-upstream-recipe.sh").chmod(0o755)
    return work, tag_sha


def _run(work: Path, path_prepend: Path = None) -> subprocess.CompletedProcess:
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    if path_prepend is not None:
        env["PATH"] = f"{path_prepend}{os.pathsep}{env['PATH']}"
    return subprocess.run(
        ["bash", str(work / "scripts" / "check-postrelease.sh"), "v1.0.0"],
        cwd=work, env=env, capture_output=True, text=True)


def test_local_tag_absent_fetch_proceeds(tmp_path):
    work, tag_sha = _seed(tmp_path)
    # git clone follows tags reachable from the cloned history, so the
    # absent branch needs the tag explicitly removed.
    _git(work, "tag", "-d", "v1.0.0")
    out = _run(work)
    assert out.returncode == 0, out.stdout + out.stderr
    assert _git(work, "rev-parse", "v1.0.0^{commit}") == tag_sha


def test_local_tag_equal_fetch_proceeds(tmp_path):
    work, tag_sha = _seed(tmp_path)
    assert _git(work, "rev-parse", "v1.0.0^{commit}") == tag_sha
    out = _run(work)
    assert out.returncode == 0, out.stdout + out.stderr
    assert _git(work, "rev-parse", "v1.0.0^{commit}") == tag_sha


def test_local_tag_divergent_refused_and_left_alone(tmp_path):
    work, tag_sha = _seed(tmp_path)
    _git(work, "commit", "-q", "--allow-empty", "-m", "local divergence")
    local_sha = _git(work, "rev-parse", "HEAD")
    _git(work, "tag", "-f", "v1.0.0")
    out = _run(work)
    assert out.returncode != 0, out.stdout + out.stderr
    assert "FAIL" in out.stderr
    assert tag_sha in out.stderr and local_sha in out.stderr, out.stderr
    assert _git(work, "rev-parse", "v1.0.0^{commit}") == local_sha


def test_unqueryable_origin_fails_closed_when_local_tag_exists(tmp_path):
    work, tag_sha = _seed(tmp_path)
    # A local tag exists, so the guard must not let a failed tag probe fall
    # through to the forced fetch (which could overwrite it). The git stub
    # fails ONLY the tag ls-remote; the origin/main fetch still succeeds, so
    # the run reaches the guard and must fail closed there.
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    stub = bin_dir / "git"
    stub.write_text(
        "#!/bin/sh\n"
        '[ "$1" = ls-remote ] && exit 1\n'
        f'exec {shutil.which("git")} "$@"\n')
    stub.chmod(0o755)
    out = _run(work, path_prepend=bin_dir)
    assert out.returncode != 0, out.stdout + out.stderr
    assert "cannot query origin for tag v1.0.0" in out.stderr
    assert _git(work, "rev-parse", "v1.0.0^{commit}") == tag_sha
