#!/usr/bin/env python3
"""Spends release pre-check: run on the exact commit you will tag, BEFORE `git push origin vX.Y.Z`.

  python scripts/ci/release_preflight.py <commit>      (exit 0 = PASS)

Owner approved adding it on 24 Dec 2026 ("Add the check"). The laptop's release tag guard refuses a vX.Y.Z push
unless this passed on that commit in the last 30 minutes. On PASS it writes the stamp the guard reads:
<git-common-dir>/release-preflight.json {"sha", "passed_at"}. On FAIL it removes any stamp. Never write the stamp
by hand, and never add a flag that skips a check.

It reads the COMMIT, GitHub and origin, never the working copy. It fails when:
  - the commit is not on origin/main;
  - the CI workflow has no finished green run on that exact commit, or its newest run is not green;
  - the version is not X.Y.Z, or the versionCode is not higher than every earlier tag's;
  - the tag is already on GitHub, or the local tag is missing or on another commit;
  - play/whatsnew.txt is not for this version, is empty, or is over Play's limit (play_upload.py would cut it);
  - PROGRESS.md does not quote the owner's "Release" with a date for this version;
  - a signing secret is missing (the build would quietly ship an unsigned debug app);
  - any of these cannot be read.
"""
from __future__ import annotations

import json
import re
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from play_upload import NOTES_LIMIT, notes_for  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
SECRETS = ("KEYSTORE_BASE64", "KEYSTORE_PASSWORD")
APPROVAL_RE = re.compile(r'Owner said "[^"]*release[^"]*" on \d{1,2} [A-Z][a-z]{2} 20\d\d, \d{1,2}:\d\d', re.I)


def run(*cmd: str) -> str:
    """The command's output. Raises when it fails, so nothing unread can count as a pass."""
    r = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60)
    if r.returncode != 0:
        raise RuntimeError(f"{' '.join(cmd[:3])}: {(r.stderr or r.stdout).strip()[:200]}")
    return r.stdout


def version_of(gradle: str) -> tuple[str, int]:
    """(versionName, versionCode) from app/build.gradle.kts; ('', 0) parts when absent. PURE."""
    name = re.search(r'versionName\s*=\s*"([^"]+)"', gradle)
    code = re.search(r"versionCode\s*=\s*(\d+)", gradle)
    return (name.group(1) if name else ""), (int(code.group(1)) if code else 0)


def release_entry(progress: str, version: str) -> str:
    """The PROGRESS.md release line for this version, or ''. PURE."""
    return next((l for l in progress.splitlines() if l.startswith(f"- **v{version}**")), "")


def problems(f: dict) -> list[str]:
    """Every reason not to tag, from the facts `gather` read. Empty = PASS. PURE."""
    out = []
    version, code, sha = f["version"], f["code"], f["sha"]
    tag = f"v{version}"
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        out.append(f"versionName is {version!r}, not X.Y.Z")
    if not f["on_main"]:
        out.append("the commit is not on origin/main")
    runs = sorted(f["ci_runs"], key=lambda r: r["createdAt"], reverse=True)
    if not runs:
        out.append("CI never ran on this commit")
    elif runs[0]["status"] != "completed" or runs[0]["conclusion"] != "success":
        out.append(f"the newest CI run ({runs[0]['databaseId']}) is {runs[0]['conclusion'] or runs[0]['status']}, not green")
    if tag in f["remote_tags"]:
        out.append(f"{tag} is already on GitHub: this version was released")
    if f["local_tag_sha"] != sha:
        out.append(f"local tag {tag} is " + (f"on {f['local_tag_sha'][:12]}" if f["local_tag_sha"] else "missing")
                   + f"; it must be on {sha[:12]}")
    if code <= f["last_code"]:
        out.append(f"versionCode {code} is not higher than the last release's {f['last_code']}")
    notes = notes_for(f["whatsnew"], version)
    if not notes:
        out.append(f"play/whatsnew.txt has no notes for {version}: testers would see only the plain fallback line")
    else:
        body = [l.rstrip() for l in f["whatsnew"].replace("\r\n", "\n").split("\n")[1:] if l.strip()]
        if notes != "\n".join(body):
            out.append(f"play/whatsnew.txt is over {NOTES_LIMIT} characters: the last lines would be cut")
    if not APPROVAL_RE.search(release_entry(f["progress"], version)):
        out.append(f'PROGRESS.md has no line "- **{tag}** ... Owner said "Release" on <date>, <time>"')
    for s in SECRETS:
        if s not in f["secrets"]:
            out.append(f"the GitHub secret {s} is missing: the build would not be signed")
    return out


def gather(sha: str) -> dict:
    def show(path: str) -> str:
        return run("git", "show", f"{sha}:{path}")

    def tags_and_last_code() -> tuple[dict, int]:
        tags = {l.split("refs/tags/")[1].removesuffix("^{}"): l.split()[0]
                for l in run("git", "ls-remote", "--tags", "origin").splitlines()}
        rel = [t for t in tags if re.fullmatch(r"v\d+\.\d+\.\d+", t)]
        newest = max(rel, key=lambda t: tuple(map(int, t[1:].split("."))), default="")
        if not newest:
            return tags, 0
        old = f"{tags[newest]}:app/build.gradle.kts"
        try:
            return tags, version_of(run("git", "show", old))[1]
        except RuntimeError:  # that commit is not on this laptop yet
            run("git", "fetch", "--quiet", "--no-tags", "origin", tags[newest])
            return tags, version_of(run("git", "show", old))[1]

    with ThreadPoolExecutor(4) as pool:
        ci = pool.submit(lambda: json.loads(run("gh", "run", "list", "--workflow", "ci.yml", "--commit", sha, "--json",
                                                "databaseId,status,conclusion,createdAt")))
        sec = pool.submit(lambda: [s["name"] for s in json.loads(run("gh", "secret", "list", "--json", "name"))])
        tags_code = pool.submit(tags_and_last_code)
        main_read = pool.submit(run, "git", "fetch", "--quiet", "--no-tags", "origin", "main")
        remote_tags, last = tags_code.result()
        main_read.result()
        version, code = version_of(show("app/build.gradle.kts"))
        local = subprocess.run(["git", "rev-parse", "-q", "--verify", f"refs/tags/v{version}^{{commit}}"], cwd=ROOT,
                               capture_output=True, text=True).stdout.strip()
        on_main = subprocess.run(["git", "merge-base", "--is-ancestor", sha, "origin/main"], cwd=ROOT).returncode == 0
        return {"sha": sha, "version": version, "code": code, "on_main": on_main, "ci_runs": ci.result(),
                "remote_tags": set(remote_tags), "local_tag_sha": local, "last_code": last,
                "whatsnew": show("play/whatsnew.txt"), "progress": show("PROGRESS.md"), "secrets": sec.result()}


def stamp_path() -> Path:
    p = Path(run("git", "rev-parse", "--git-common-dir").strip())
    return (p if p.is_absolute() else ROOT / p) / "release-preflight.json"


def main() -> int:
    if len(sys.argv) != 2 or sys.argv[1].startswith("-"):
        print(__doc__)
        return 2
    stamp = stamp_path()
    stamp.unlink(missing_ok=True)
    try:
        sha = run("git", "rev-parse", "--verify", f"{sys.argv[1]}^{{commit}}").strip()
        facts = gather(sha)
        bad = problems(facts)
    except Exception as e:
        print(f"FAIL: could not read everything: {type(e).__name__}: {e}")
        return 1
    for b in bad:
        print(f"FAIL: {b}")
    if bad:
        return 1
    stamp.write_text(json.dumps({"sha": sha, "passed_at": time.time()}), encoding="utf-8")
    print(f"PASS: v{facts['version']} ({facts['code']}) on {sha[:12]}. Push the tag within 30 minutes.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
