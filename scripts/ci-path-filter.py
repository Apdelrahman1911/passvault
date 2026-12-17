#!/usr/bin/env python3
"""Fail-closed PR path filter for PassVault GitHub Actions workflows.

Determines which optional OS build, UI E2E, and companion suites are affected by a
pull request diff. Any non-pull_request event, missing/errored git diff, empty path
list, shared/build/workflow/script change, or unrecognized path fails closed and
enables every suite.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

ALL_FLAGS = (
    "android",
    "desktop",
    "macos",
    "shared",
    "ios",
    "ui_android",
    "ui_ios",
    "ui_linux",
    "ui_windows",
    "companion_browser",
    "companion_native_messaging",
    "companion_sync",
    "companion_golden",
    "companion_process",
)

UI_RUNNERS = (
    ("android", "ubuntu-24.04", "ui_android"),
    ("ios", "ubuntu-24.04", "ui_ios"),
    ("windows", "windows-2025", "ui_windows"),
    ("linux", "ubuntu-24.04", "ui_linux"),
)

DOCS_EXACT_FILES = frozenset({
    "AGENTS.md",
    "BUILD.md",
    "CHANGELOG.md",
    "ISSUE_TRIAGE_SUMMARY.md",
    "PENTEST.md",
    "README.md",
    "RELEASE_CHECKLIST.md",
    "SECURITY.md",
})

DOCS_PREFIXES = (
    "docs/",
    "site/",
    ".github/ISSUE_TEMPLATE/",
    "Review 22-8/",
    "agent-skills/",
)


def _all_true() -> dict[str, bool]:
    return {flag: True for flag in ALL_FLAGS}


def _all_false() -> dict[str, bool]:
    return {flag: False for flag in ALL_FLAGS}


def _normalize_path(raw: str) -> str:
    p = raw.strip().replace("\\", "/")
    while p.startswith("./"):
        p = p[2:]
    return p


def classify_paths(paths: list[str], event_name: str = "pull_request") -> dict[str, bool]:
    """Return a dict mapping each flag in ALL_FLAGS to True/False (fail-closed)."""
    if event_name != "pull_request":
        return _all_true()

    cleaned = [_normalize_path(p) for p in paths if p.strip()]
    if not cleaned:
        return _all_true()

    flags = _all_false()
    for path in cleaned:
        if (
            path in DOCS_EXACT_FILES
            or path.startswith(DOCS_PREFIXES)
            or path.startswith(".github/PULL_REQUEST_TEMPLATE")
        ):
            continue

        if (
            path.startswith("app-android/")
            or path.startswith("release/android/")
            or path.startswith("release/store-assets/android/")
        ):
            flags["android"] = True
            flags["ui_android"] = True
            continue

        if path.startswith("iosApp/") or path.startswith("release/store-assets/ios/"):
            flags["ios"] = True
            flags["ui_ios"] = True
            continue

        if path.startswith("scripts/apple-linux/") or path.startswith("ci/apple-linux/"):
            flags["ios"] = True
            flags["macos"] = True
            flags["ui_ios"] = True
            continue

        if path.startswith("app-desktop/native-messaging/"):
            flags["companion_native_messaging"] = True
            flags["companion_process"] = True
            continue

        if path.startswith("app-desktop/"):
            flags["desktop"] = True
            flags["macos"] = True
            flags["shared"] = True
            flags["ui_linux"] = True
            flags["ui_windows"] = True
            flags["companion_process"] = True
            continue

        if path.startswith("app-cli/"):
            flags["desktop"] = True
            flags["shared"] = True
            flags["companion_process"] = True
            continue

        if path.startswith("browser-extension/"):
            flags["companion_browser"] = True
            continue

        if path.startswith("sync-server/"):
            flags["companion_sync"] = True
            flags["companion_process"] = True
            continue

        if path.startswith("test-fixtures/"):
            flags["companion_golden"] = True
            flags["companion_browser"] = True
            flags["companion_native_messaging"] = True
            flags["companion_sync"] = True
            flags["companion_process"] = True
            continue

        if path.startswith("e2e/companion/"):
            flags["companion_browser"] = True
            flags["companion_process"] = True
            continue

        if path.startswith("e2e/"):
            flags["ui_android"] = True
            flags["ui_ios"] = True
            flags["ui_linux"] = True
            flags["ui_windows"] = True
            continue

        # Any shared/core/feature/gradle/workflow/script/legal/license/unknown file fails closed.
        return _all_true()

    return flags


def _run_git(args: list[str], cwd: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", *args],
        cwd=str(cwd),
        capture_output=True,
        text=True,
        check=False,
    )


def detect_changed_paths_git(repo_dir: Path, base_sha: str, head_sha: str = "HEAD") -> list[str] | None:
    """Return changed file paths between PR base and head, or None to trigger fail-closed."""
    # On pull_request checkout with fetch-depth >= 2, HEAD is the synthetic merge commit
    # whose first parent (HEAD^1) is the exact base commit of the PR merge tree.
    head_p2 = _run_git(["rev-parse", "--verify", f"{head_sha}^2"], repo_dir)
    head_p1 = _run_git(["rev-parse", "--verify", f"{head_sha}^1"], repo_dir)
    compare_base = ""
    if head_p2.returncode == 0 and head_p1.returncode == 0:
        compare_base = head_p1.stdout.strip()
    elif base_sha:
        verify = _run_git(["cat-file", "-e", f"{base_sha}^{{commit}}"], repo_dir)
        if verify.returncode != 0:
            _run_git(
                ["fetch", "--no-tags", "--filter=blob:none", "--depth=1", "origin", base_sha],
                repo_dir,
            )
            verify = _run_git(["cat-file", "-e", f"{base_sha}^{{commit}}"], repo_dir)
        if verify.returncode == 0:
            compare_base = base_sha

    if not compare_base:
        return None

    diff = _run_git(["diff", "--name-only", compare_base, head_sha], repo_dir)
    if diff.returncode != 0:
        return None
    paths = [line.strip() for line in diff.stdout.splitlines() if line.strip()]
    return paths if paths else None


def build_ui_matrix(flags: dict[str, bool], platform_filter: str = "all") -> list[dict[str, str]]:
    rows: list[dict[str, str]] = []
    for row, runner, flag in UI_RUNNERS:
        if platform_filter not in ("all", row):
            continue
        if flags.get(flag, True):
            rows.append({"row": row, "runner": runner, "target": row.split("-")[0]})
    return rows


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--event-name", default=os.environ.get("EVENT_NAME") or os.environ.get("GITHUB_EVENT_NAME") or "push")
    parser.add_argument("--base-sha", default=os.environ.get("BASE_SHA") or "")
    parser.add_argument("--head-sha", default="HEAD")
    parser.add_argument("--repo-dir", type=Path, default=Path("."))
    parser.add_argument("--paths-file", type=Path, default=None)
    parser.add_argument("--platform-filter", default=os.environ.get("FILTER") or "all")
    parser.add_argument("--github-output", type=Path, default=None)
    args = parser.parse_args(argv)

    reason = "non_pull_request"
    changed_paths: list[str] | None = None
    if args.event_name == "pull_request":
        if args.paths_file is not None:
            changed_paths = args.paths_file.read_text(encoding="utf-8").splitlines()
            reason = "paths_file"
        else:
            changed_paths = detect_changed_paths_git(args.repo_dir, args.base_sha, args.head_sha)
            reason = "git_diff" if changed_paths else "fail_closed_git_unavailable"

    if changed_paths is None:
        flags = _all_true()
    else:
        flags = classify_paths(changed_paths, event_name=args.event_name)

    ui_rows = build_ui_matrix(flags, platform_filter=args.platform_filter)
    summary = {
        "event_name": args.event_name,
        "reason": reason,
        "changed_count": 0 if changed_paths is None else len([p for p in changed_paths if p.strip()]),
        "flags": flags,
        "ui_rows": [r["row"] for r in ui_rows],
    }
    print(json.dumps(summary, sort_keys=True))

    output_path = args.github_output
    if output_path is None and os.environ.get("GITHUB_OUTPUT"):
        output_path = Path(os.environ["GITHUB_OUTPUT"])
    if output_path is not None:
        with output_path.open("a", encoding="utf-8") as fh:
            for key in ALL_FLAGS:
                fh.write(f"{key}={'true' if flags[key] else 'false'}\n")
            fh.write(f"matrix={json.dumps({'include': ui_rows})}\n")
            fh.write(f"has_rows={'true' if ui_rows else 'false'}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
