#!/usr/bin/env python3
"""Unit tests for PassVault's offline Gradle dependency harvester and OCI fetcher."""
from __future__ import annotations

import gzip
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent


def _load(name: str):
    spec = importlib.util.spec_from_file_location(name, TOOLS_DIR / f"{name}.py")
    mod = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(mod)
    return mod


harvest = _load("harvest_offline_maven")
fetch = _load("fetch_gradle_deps")


class HarvestOfflineMavenTests(unittest.TestCase):
    def test_converts_gradle_cache_to_deterministic_maven_tarball(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ghome = root / "gradle-home"
            sample = (
                ghome
                / "caches/modules-2/files-2.1"
                / "org.gradle.toolchains.foojay-resolver-convention"
                / "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin"
                / "1.0.0"
                / "abcd1234"
                / "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin-1.0.0.pom"
            )
            sample.parent.mkdir(parents=True)
            sample.write_text("<project/>", encoding="utf-8")

            repo1 = root / "repo1"
            repo2 = root / "repo2"
            copied1 = harvest.copy_gradle_files_cache(ghome, repo1)
            copied2 = harvest.copy_gradle_files_cache(ghome, repo2)
            self.assertEqual(copied1, copied2)
            expected_rel = (
                "org/gradle/toolchains/foojay-resolver-convention/"
                "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin/1.0.0/"
                "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin-1.0.0.pom"
            )
            self.assertIn(expected_rel, copied1)

            sha1, count1, _ = harvest.build_deterministic_tar_gz(repo1, root / "a1.tar.gz")
            sha2, count2, _ = harvest.build_deterministic_tar_gz(repo2, root / "a2.tar.gz")
            self.assertEqual(count1, 1)
            self.assertEqual(count2, 1)
            self.assertEqual(sha1, sha2)

            if shutil.which("zstd"):
                zsha1, zcount1, _ = harvest.build_deterministic_tar_zst(repo1, root / "a1.tar.zst")
                zsha2, zcount2, _ = harvest.build_deterministic_tar_zst(repo2, root / "a2.tar.zst")
                self.assertEqual(zcount1, 1)
                self.assertEqual(zcount2, 1)
                self.assertEqual(zsha1, zsha2)

    def test_remaps_gradle_module_logical_names_to_maven_urls(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            gcache = root / "ghome" / "caches" / "modules-2" / "files-2.1" / "io.example" / "lib-android" / "1.0.0"
            mod_dir = gcache / "hash1"
            aar_dir = gcache / "hash2"
            mod_dir.mkdir(parents=True)
            aar_dir.mkdir(parents=True)
            (mod_dir / "lib-android-1.0.0.module").write_text(
                json.dumps({
                    "variants": [{
                        "name": "releaseRuntimeElements",
                        "files": [{"name": "library-release.aar", "url": "lib-android-1.0.0.aar"}],
                    }]
                }),
                encoding="utf-8",
            )
            (aar_dir / "library-release.aar").write_bytes(b"fake-aar")
            repo = root / "repo"
            collected = harvest.copy_gradle_files_cache(root / "ghome", repo)
            expected = "io/example/lib-android/1.0.0/lib-android-1.0.0.aar"
            self.assertIn(expected, collected)
            self.assertTrue((repo / expected).is_file())

    def test_rejects_secrets_and_apple_sdk_paths(self):
        for bad in (
            "com/example/cert/1.0/signing.p12",
            "com/example/key/1.0/identity.age",
            "com/apple/xcode/27.2/iPhoneOS.sdk.tar.zst",
            "../escape/foo.jar",
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    harvest.assert_public_artifact_path(bad)


class FetchGradleDepsTests(unittest.TestCase):
    def test_pending_lockfile_exits_cleanly_without_network(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            lock = root / "gradle-deps.lock"
            lock.write_text(
                "GRADLE_DEPS_REF=PENDING\nGRADLE_DEPS_ARCHIVE_SHA256=PENDING\n",
                encoding="utf-8",
            )
            rc = fetch.main(["--lock", str(lock), "--cache-dir", str(root / "cache"), "--dest", str(root / "dest")])
            self.assertEqual(rc, 0)
            self.assertFalse((root / "dest").exists())

    def test_cache_hit_verifies_sha256_and_extracts_safely(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src_repo = root / "src"
            art = src_repo / "com/example/demo/1.0/demo-1.0.pom"
            art.parent.mkdir(parents=True)
            art.write_text("<project>ok</project>", encoding="utf-8")

            cache_dir = root / "cache"
            archive = cache_dir / "passvault-gradle-deps.tar.gz"
            sha, _, _ = harvest.build_deterministic_tar_gz(src_repo, archive)

            lock = root / "gradle-deps.lock"
            manifest_digest = "a" * 64
            lock.write_text(
                f"GRADLE_DEPS_REF=ghcr.io/apdelrahman1911/passvault-gradle-deps@sha256:{manifest_digest}\n"
                f"GRADLE_DEPS_ARCHIVE_SHA256={sha}\n",
                encoding="utf-8",
            )
            env_file = root / "github_env.txt"
            dest = root / "maven-repo"
            with mock.patch.dict(os.environ, {"GITHUB_ENV": str(env_file)}), \
                    mock.patch.object(fetch, "pull_oci_archive", side_effect=AssertionError("unexpected pull")):
                rc = fetch.main(["--lock", str(lock), "--cache-dir", str(cache_dir), "--dest", str(dest), "--offline-only"])
            self.assertEqual(rc, 0)
            self.assertTrue((dest / "com/example/demo/1.0/demo-1.0.pom").is_file())
            env_text = env_file.read_text(encoding="utf-8")
            self.assertIn(f"PASSVAULT_OFFLINE_MAVEN_REPO={dest.resolve()}", env_text)
            self.assertIn("PASSVAULT_OFFLINE_ONLY=true", env_text)

    def test_rejects_path_traversal_and_symlinks_in_tarball(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bad_tar = root / "evil.tar.gz"
            with tarfile.open(bad_tar, "w:gz") as tf:
                info = tarfile.TarInfo(name="../outside.txt")
                data = b"pwned"
                info.size = len(data)
                tf.addfile(info, io.BytesIO(data))
            with self.assertRaisesRegex(RuntimeError, "Unsafe tar member path"):
                fetch.safe_extract_tar_gz(bad_tar, root / "out")

    def test_oci_pull_verifies_manifest_and_layer_digests(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive_bytes = gzip.compress(b"synthetic-archive", mtime=0)
            archive_sha = hashlib.sha256(archive_bytes).hexdigest()
            manifest_bytes = json.dumps({
                "schemaVersion": 2,
                "layers": [{
                    "digest": f"sha256:{archive_sha}",
                    "annotations": {"org.opencontainers.image.title": "passvault-gradle-deps.tar.gz"},
                }],
            }).encode("utf-8")
            manifest_digest = "sha256:" + hashlib.sha256(manifest_bytes).hexdigest()
            ref = f"ghcr.io/apdelrahman1911/passvault-gradle-deps@{manifest_digest}"
            dest = root / "pulled.tar.gz"

            def fake_download(url, headers, out_path, retries=3):
                out_path.write_bytes(archive_bytes)
                return archive_sha

            with mock.patch.object(fetch, "_ghcr_bearer_token", return_value="tok"), \
                    mock.patch.object(fetch, "_http_get_bytes", return_value=manifest_bytes), \
                    mock.patch.object(fetch, "_http_download_file", side_effect=fake_download):
                fetch.pull_oci_archive(ref, archive_sha, dest, "gh-tok")
            self.assertEqual(dest.read_bytes(), archive_bytes)

    def test_zstd_cache_hit_oci_pull_and_path_traversal_rejection(self):
        zstd_bin = fetch._find_zstd()
        if not zstd_bin:
            self.skipTest("zstd binary not installed")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src_repo = root / "src"
            art = src_repo / "com/example/demo/2.0/demo-2.0.pom"
            art.parent.mkdir(parents=True)
            art.write_text("<project>zst</project>", encoding="utf-8")

            cache_dir = root / "cache"
            archive = cache_dir / "passvault-gradle-deps.tar.zst"
            sha, count, _ = harvest.build_deterministic_tar_zst(src_repo, archive)
            self.assertEqual(count, 1)
            self.assertEqual(archive.read_bytes()[:4], fetch.ZSTD_MAGIC)

            lock = root / "gradle-deps.lock"
            manifest_bytes = json.dumps({
                "schemaVersion": 2,
                "layers": [{
                    "digest": f"sha256:{sha}",
                    "annotations": {"org.opencontainers.image.title": "passvault-gradle-deps.tar.zst"},
                }],
            }).encode("utf-8")
            manifest_digest = "sha256:" + hashlib.sha256(manifest_bytes).hexdigest()
            ref = f"ghcr.io/apdelrahman1911/passvault-gradle-deps@{manifest_digest}"
            lock.write_text(
                f"GRADLE_DEPS_REF={ref}\nGRADLE_DEPS_ARCHIVE_SHA256={sha}\n",
                encoding="utf-8",
            )
            dest = root / "maven-repo"
            with mock.patch.object(fetch, "pull_oci_archive", side_effect=AssertionError("unexpected pull")):
                rc = fetch.main(["--lock", str(lock), "--cache-dir", str(cache_dir), "--dest", str(dest)])
            self.assertEqual(rc, 0)
            self.assertEqual((dest / "com/example/demo/2.0/demo-2.0.pom").read_text(encoding="utf-8"), "<project>zst</project>")

            pulled = root / "pulled.tar.zst"
            archive_bytes = archive.read_bytes()

            def fake_download(url, headers, out_path, retries=3):
                out_path.write_bytes(archive_bytes)
                return sha

            with mock.patch.object(fetch, "_ghcr_bearer_token", return_value="tok"), \
                    mock.patch.object(fetch, "_http_get_bytes", return_value=manifest_bytes), \
                    mock.patch.object(fetch, "_http_download_file", side_effect=fake_download):
                fetch.pull_oci_archive(ref, sha, pulled, "gh-tok")
            self.assertEqual(pulled.read_bytes(), archive_bytes)

            # Verify unsafe path traversal is rejected inside .tar.zst streams as well.
            raw_tar = io.BytesIO()
            with tarfile.open(fileobj=raw_tar, mode="w") as tf:
                info = tarfile.TarInfo(name="../outside.txt")
                data = b"pwned"
                info.size = len(data)
                tf.addfile(info, io.BytesIO(data))
            evil_zst = root / "evil.tar.zst"
            subprocess.run(
                [zstd_bin, "-q", "-f", "-o", str(evil_zst)],
                input=raw_tar.getvalue(),
                check=True,
            )
            with self.assertRaisesRegex(RuntimeError, "Unsafe tar member path"):
                fetch.safe_extract_archive(evil_zst, root / "evil-out")


if __name__ == "__main__":
    unittest.main()
