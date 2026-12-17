#!/usr/bin/env python3
"""Unit tests for PassVault's fail-closed PR path filter."""
from __future__ import annotations

import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT_PATH = Path(__file__).resolve().parent / "ci-path-filter.py"


def _load():
    spec = importlib.util.spec_from_file_location("ci_path_filter", SCRIPT_PATH)
    mod = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(mod)
    return mod


pf = _load()


class CiPathFilterTests(unittest.TestCase):
    def test_non_pull_request_always_runs_everything(self):
        for event in ("push", "workflow_dispatch", "schedule", ""):
            flags = pf.classify_paths(["README.md"], event_name=event)
            self.assertTrue(all(flags.values()), f"expected all True for {event}")

    def test_empty_paths_fail_closed(self):
        flags = pf.classify_paths([], event_name="pull_request")
        self.assertTrue(all(flags.values()))

    def test_docs_only_skips_heavy_surfaces(self):
        flags = pf.classify_paths(
            ["README.md", "docs/APPLE_ON_LINUX_CI.md", "site/index.html", ".github/ISSUE_TEMPLATE/bug.md"],
            event_name="pull_request",
        )
        self.assertFalse(any(flags.values()))
        self.assertEqual(pf.build_ui_matrix(flags), [])

    def test_license_and_third_party_notices_fail_closed(self):
        for path in ("LICENSE.txt", "NOTICE.txt", "THIRD_PARTY_NOTICES.md", "THIRD_PARTY_LICENSES/foo.txt"):
            with self.subTest(path=path):
                flags = pf.classify_paths([path], event_name="pull_request")
                self.assertTrue(all(flags.values()))

    def test_android_only_pr(self):
        flags = pf.classify_paths(["app-android/src/main/kotlin/MainActivity.kt"], event_name="pull_request")
        self.assertTrue(flags["android"])
        self.assertTrue(flags["ui_android"])
        for k, v in flags.items():
            if k not in ("android", "ui_android"):
                self.assertFalse(v, f"unexpected {k}=True")
        rows = pf.build_ui_matrix(flags)
        self.assertEqual([r["row"] for r in rows], ["android"])

    def test_ios_only_pr(self):
        flags = pf.classify_paths(["iosApp/iosApp/ContentView.swift"], event_name="pull_request")
        self.assertTrue(flags["ios"])
        self.assertTrue(flags["ui_ios"])
        self.assertFalse(flags["android"])
        self.assertFalse(flags["desktop"])
        self.assertFalse(flags["macos"])

    def test_apple_linux_scripts_trigger_ios_and_macos_only(self):
        flags = pf.classify_paths(["scripts/apple-linux/x86sim-boot.sh"], event_name="pull_request")
        self.assertTrue(flags["ios"])
        self.assertTrue(flags["macos"])
        self.assertTrue(flags["ui_ios"])
        self.assertFalse(flags["android"])
        self.assertFalse(flags["desktop"])

    def test_browser_extension_only_pr(self):
        flags = pf.classify_paths(["browser-extension/src/popup.js"], event_name="pull_request")
        self.assertTrue(flags["companion_browser"])
        for k, v in flags.items():
            if k != "companion_browser":
                self.assertFalse(v, f"unexpected {k}=True")

    def test_sync_server_only_pr(self):
        flags = pf.classify_paths(["sync-server/src/server.js"], event_name="pull_request")
        self.assertTrue(flags["companion_sync"])
        self.assertTrue(flags["companion_process"])
        self.assertFalse(flags["android"])
        self.assertFalse(flags["ios"])
        self.assertFalse(flags["desktop"])

    def test_shared_or_workflow_or_unknown_file_fails_closed(self):
        for path in (
            "shared/src/commonMain/kotlin/App.kt",
            "core/crypto/src/commonMain/kotlin/Crypto.kt",
            "feature/vault/src/commonMain/kotlin/Vault.kt",
            "build.gradle.kts",
            "gradle/libs.versions.toml",
            ".github/workflows/ci.yml",
            "scripts/ci-run.py",
            "brand-new-top-level-file.txt",
        ):
            with self.subTest(path=path):
                flags = pf.classify_paths([path], event_name="pull_request")
                self.assertTrue(all(flags.values()), f"expected fail-closed for {path}")

    def test_mixed_android_and_ios_unions_flags(self):
        flags = pf.classify_paths(
            ["app-android/build.gradle.kts", "iosApp/iosApp/PassVaultApp.swift"],
            event_name="pull_request",
        )
        self.assertTrue(flags["android"])
        self.assertTrue(flags["ui_android"])
        self.assertTrue(flags["ios"])
        self.assertTrue(flags["ui_ios"])
        self.assertFalse(flags["desktop"])
        self.assertFalse(flags["companion_browser"])

    def test_git_merge_commit_detection_and_github_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            env = {
                **os.environ,
                "GIT_AUTHOR_NAME": "Test",
                "GIT_AUTHOR_EMAIL": "test@example.invalid",
                "GIT_COMMITTER_NAME": "Test",
                "GIT_COMMITTER_EMAIL": "test@example.invalid",
            }
            def git(*args):
                subprocess.run(["git", *args], cwd=str(repo), env=env, check=True, capture_output=True)

            git("init", "-b", "main")
            (repo / "README.md").write_text("base\n", encoding="utf-8")
            git("add", "README.md")
            git("commit", "-m", "base")

            git("checkout", "-b", "pr-branch")
            (repo / "iosApp" / "iosApp").mkdir(parents=True)
            (repo / "iosApp" / "iosApp" / "Test.swift").write_text("// test\n", encoding="utf-8")
            git("add", ".")
            git("commit", "-m", "ios change")

            git("checkout", "main")
            git("merge", "--no-ff", "pr-branch", "-m", "synthetic PR merge")

            gh_out = Path(tmp) / "github_output.txt"
            rc = pf.main([
                "--event-name", "pull_request",
                "--repo-dir", str(repo),
                "--github-output", str(gh_out),
            ])
            self.assertEqual(rc, 0)
            lines = dict(line.split("=", 1) for line in gh_out.read_text(encoding="utf-8").splitlines())
            self.assertEqual(lines["ios"], "true")
            self.assertEqual(lines["ui_ios"], "true")
            self.assertEqual(lines["android"], "false")
            self.assertEqual(lines["desktop"], "false")
            self.assertEqual(lines["has_rows"], "true")
            matrix = json.loads(lines["matrix"])
            self.assertEqual([r["row"] for r in matrix["include"]], ["ios"])


if __name__ == "__main__":
    unittest.main()
