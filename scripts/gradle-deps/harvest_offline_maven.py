#!/usr/bin/env python3
"""Harvest PassVault's Gradle plugin and dependency artifacts into a deterministic offline Maven2 repo.

Contains strictly public Maven/Gradle artifacts; rejects any secrets, keystores, or Apple SDK files.
Every artifact fetched from remote mirrors is cryptographically verified against the SHA-256 digest
recorded in gradle/verification-metadata.xml.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import fnmatch
import gzip
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

VERIFICATION_NS = {"v": "https://schema.gradle.org/dependency-verification"}

# Public upstream repositories searched in resilient mirror-first order.
UPSTREAM_REPOS = (
    "https://maven-central.storage-download.googleapis.com/maven2",
    "https://dl.google.com/dl/android/maven2",
    "https://plugins.gradle.org/m2",
    "https://repo.maven.apache.org/maven2",
)

# Forbidden filenames/extensions that must NEVER enter a public dependency package.
FORBIDDEN_SUFFIXES = (
    ".p12",
    ".pfx",
    ".jks",
    ".keystore",
    ".mobileprovision",
    ".provisionprofile",
    ".age",
    ".pem",
    ".key",
    ".cer",
    ".crt",
    ".p8",
    ".ipa",
    ".xcarchive",
)
FORBIDDEN_SUBSTRINGS = (
    "xcode",
    "iphoneos.sdk",
    "iphonesimulator.sdk",
    "macosx.sdk",
    "apple-inputs",
    "passvault-upload",
)

# Multi-hundred-MB legacy/IDE-only archives not needed in Linux/Windows CI Maven resolution.
DEFAULT_SKIP_PATTERNS = (
    "gradle:gradle:*/gradle-*-src.zip",
    "org.jetbrains.kotlin:kotlin-native-prebuilt:2.4.10/*",
    "org.jetbrains.kotlin:kotlin-native-prebuilt:*/kotlin-native-prebuilt-*-macos-*.tar.gz",
    "org.jetbrains.kotlin:kotlin-native-prebuilt:*/kotlin-native-prebuilt-*-windows-*.zip",
    "org.jetbrains.kotlin:kotlin-native-prebuilt:*/kotlin-native-prebuilt-*-linux-*.tar.gz",
)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def assert_public_artifact_path(rel_path: str) -> None:
    lower = rel_path.lower()
    if rel_path.startswith("/") or ".." in Path(rel_path).parts:
        raise ValueError(f"Unsafe relative artifact path: {rel_path}")
    for suffix in FORBIDDEN_SUFFIXES:
        if lower.endswith(suffix):
            raise ValueError(f"Forbidden secret/bundle suffix in public dependency repo: {rel_path}")
    for token in FORBIDDEN_SUBSTRINGS:
        if token in lower:
            raise ValueError(f"Forbidden Apple/secret token in public dependency repo: {rel_path}")


def maven_rel_path(group: str, name: str, version: str, filename: str) -> str:
    group_path = "/".join(group.split("."))
    rel = f"{group_path}/{name}/{version}/{filename}"
    assert_public_artifact_path(rel)
    return rel


def should_skip(group: str, name: str, version: str, filename: str, skip_patterns: tuple[str, ...]) -> bool:
    coord = f"{group}:{name}:{version}/{filename}"
    return any(fnmatch.fnmatch(coord, pat) for pat in skip_patterns)


def build_module_url_map(repo_dir: Path) -> dict[tuple[str, str], str]:
    """Map (component_rel_dir, metadata_file_name) -> maven_url from Gradle .module JSON files.

    Gradle stores files in caches/modules-2/files-2.1 and verification-metadata.xml under the
    logical `files[].name` (e.g. `library-release.aar`, `foo-iosArm64Main-1.0.klib`), whereas a
    Maven2 repository serves them at `files[].url` (e.g. `components-resources-android-1.12.2.aar`).
    """
    mapping: dict[tuple[str, str], str] = {}
    for mod_path in sorted(repo_dir.rglob("*.module")):
        if not mod_path.is_file() or mod_path.is_symlink():
            continue
        try:
            doc = json.loads(mod_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        comp_dir = mod_path.parent.relative_to(repo_dir).as_posix()
        for variant in doc.get("variants") or ():
            for f in variant.get("files") or ():
                fname = f.get("name")
                furl = f.get("url")
                if isinstance(fname, str) and isinstance(furl, str) and fname and furl and "/" not in furl:
                    mapping[(comp_dir, fname)] = furl
    return mapping


def remap_repo_files_from_module_metadata(repo_dir: Path, collected: dict[str, str]) -> int:
    """Ensure every artifact whose .module `url` differs from its logical `name` is placed at `url`."""
    mapping = build_module_url_map(repo_dir)
    remapped = 0
    for (comp_dir, fname), furl in mapping.items():
        if fname == furl:
            continue
        src_rel = f"{comp_dir}/{fname}"
        dst_rel = f"{comp_dir}/{furl}"
        assert_public_artifact_path(dst_rel)
        src = repo_dir / src_rel
        dst = repo_dir / dst_rel
        if src.is_file() and not dst.is_file():
            shutil.copy2(src, dst)
            collected[dst_rel] = collected.get(src_rel) or sha256_file(dst)
            remapped += 1
    return remapped


def copy_gradle_files_cache(
    gradle_home: Path,
    repo_dir: Path,
    skip_patterns: tuple[str, ...] = DEFAULT_SKIP_PATTERNS,
) -> dict[str, str]:
    """Convert Gradle's caches/modules-2/files-2.1 layout into a standard Maven2 repository."""
    files_root = gradle_home / "caches" / "modules-2" / "files-2.1"
    copied: dict[str, str] = {}
    if not files_root.is_dir():
        return copied
    for group_dir in sorted(p for p in files_root.iterdir() if p.is_dir()):
        group = group_dir.name
        for artifact_dir in sorted(p for p in group_dir.iterdir() if p.is_dir()):
            name = artifact_dir.name
            for version_dir in sorted(p for p in artifact_dir.iterdir() if p.is_dir()):
                version = version_dir.name
                for hash_dir in sorted(p for p in version_dir.iterdir() if p.is_dir()):
                    for src in sorted(p for p in hash_dir.iterdir() if p.is_file()):
                        filename = src.name
                        if should_skip(group, name, version, filename, skip_patterns):
                            continue
                        rel = maven_rel_path(group, name, version, filename)
                        dest = repo_dir / rel
                        dest.parent.mkdir(parents=True, exist_ok=True)
                        if not dest.exists():
                            shutil.copy2(src, dest)
                        copied[rel] = sha256_file(dest)
    remap_repo_files_from_module_metadata(repo_dir, copied)
    return copied


def parse_verification_metadata(metadata_path: Path) -> list[tuple[str, str, str, str, set[str]]]:
    """Return list of (group, name, version, artifact_filename, allowed_sha256s)."""
    tree = ET.parse(metadata_path)
    root = tree.getroot()
    entries: list[tuple[str, str, str, str, set[str]]] = []
    for comp in root.findall(".//v:component", VERIFICATION_NS):
        group = comp.attrib["group"]
        name = comp.attrib["name"]
        version = comp.attrib["version"]
        for art in comp.findall("v:artifact", VERIFICATION_NS):
            filename = art.attrib["name"]
            hashes = {
                node.attrib["value"].lower()
                for node in art.findall("v:sha256", VERIFICATION_NS)
                if "value" in node.attrib
            }
            if hashes:
                entries.append((group, name, version, filename, hashes))
    return entries


def _download_verified(rel: str, allowed_sha256s: set[str], dest: Path, repos: tuple[str, ...]) -> tuple[str, str | None]:
    last_error = None
    for base in repos:
        url = f"{base.rstrip('/')}/{rel}"
        req = urllib.request.Request(url, headers={"User-Agent": "PassVault-Offline-Maven-Harvester/1.0"})
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                data = resp.read()
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            last_error = str(exc)
            continue
        actual = hashlib.sha256(data).hexdigest()
        if actual not in allowed_sha256s:
            last_error = f"sha256 mismatch from {base}: got {actual}"
            continue
        dest.parent.mkdir(parents=True, exist_ok=True)
        tmp = dest.with_suffix(dest.suffix + ".tmp")
        tmp.write_bytes(data)
        tmp.replace(dest)
        return rel, actual
    return rel, None if last_error is None else f"FAILED:{last_error}"


def complete_from_verification_metadata(
    metadata_path: Path,
    repo_dir: Path,
    existing: dict[str, str],
    skip_patterns: tuple[str, ...] = DEFAULT_SKIP_PATTERNS,
    repos: tuple[str, ...] = UPSTREAM_REPOS,
    workers: int = 8,
) -> tuple[int, int]:
    """Fetch missing verified artifacts declared in gradle/verification-metadata.xml.

    Fetches metadata (.module/.pom) first so logical artifact names (e.g. `library-release.aar`)
    are translated to their true Maven2 URLs via Gradle Module Metadata before fetching binaries.
    """
    entries = parse_verification_metadata(metadata_path)
    metadata_entries = [e for e in entries if e[3].endswith((".module", ".pom"))]
    artifact_entries = [e for e in entries if not e[3].endswith((".module", ".pom"))]

    def fetch_batch(
        batch: list[tuple[str, str, str, str, set[str]]],
        url_map: dict[tuple[str, str], str],
    ) -> tuple[int, int]:
        missing: list[tuple[str, set[str], Path]] = []
        for group, name, version, filename, hashes in batch:
            if should_skip(group, name, version, filename, skip_patterns):
                continue
            comp_dir = "/".join(group.split(".")) + f"/{name}/{version}"
            mapped_filename = url_map.get((comp_dir, filename), filename)
            rel = maven_rel_path(group, name, version, mapped_filename)
            dest = repo_dir / rel
            if rel in existing or dest.is_file():
                digest = existing.get(rel) or sha256_file(dest)
                if digest not in hashes:
                    raise RuntimeError(f"Checksum mismatch for {rel}: {digest} not in {sorted(hashes)}")
                continue
            missing.append((rel, hashes, dest))

        fetched = 0
        unresolved = 0
        if not missing:
            return fetched, unresolved
        with ThreadPoolExecutor(max_workers=workers) as pool:
            futures = [pool.submit(_download_verified, rel, hashes, dest, repos) for rel, hashes, dest in missing]
            for fut in as_completed(futures):
                rel, result = fut.result()
                if result and not result.startswith("FAILED:"):
                    existing[rel] = result
                    fetched += 1
                else:
                    unresolved += 1
                    print(f"note: optional/historical metadata entry not fetched: {rel} ({result})", file=sys.stderr)
        return fetched, unresolved

    f1, u1 = fetch_batch(metadata_entries, {})
    url_map = build_module_url_map(repo_dir)
    remap_repo_files_from_module_metadata(repo_dir, existing)
    f2, u2 = fetch_batch(artifact_entries, url_map)
    return f1 + f2, u1 + u2


def verify_repo_hygiene(repo_dir: Path) -> list[Path]:
    files: list[Path] = []
    for path in sorted(repo_dir.rglob("*")):
        if path.is_symlink():
            raise RuntimeError(f"Symlink forbidden in offline Maven repo: {path}")
        if path.is_file():
            rel = path.relative_to(repo_dir).as_posix()
            assert_public_artifact_path(rel)
            files.append(path)
    return files


def _write_deterministic_tar(repo_dir: Path, files: list[Path], fileobj) -> int:
    total_raw_bytes = 0
    with tarfile.open(fileobj=fileobj, mode="w|", format=tarfile.PAX_FORMAT) as tf:
        for path in files:
            rel = path.relative_to(repo_dir).as_posix()
            st = path.stat()
            total_raw_bytes += st.st_size
            info = tarfile.TarInfo(name=rel)
            info.size = st.st_size
            info.mode = 0o644
            info.mtime = 0
            info.uid = 0
            info.gid = 0
            info.uname = ""
            info.gname = ""
            with path.open("rb") as fh:
                tf.addfile(info, fh)
    return total_raw_bytes


def build_deterministic_tar_gz(repo_dir: Path, archive_path: Path) -> tuple[str, int, int]:
    """Pack repo_dir into a bit-for-bit reproducible gzip tarball."""
    files = verify_repo_hygiene(repo_dir)
    archive_path.parent.mkdir(parents=True, exist_ok=True)
    with archive_path.open("wb") as raw_out:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw_out, compresslevel=6, mtime=0) as gz:
            total_raw_bytes = _write_deterministic_tar(repo_dir, files, gz)
    return sha256_file(archive_path), len(files), total_raw_bytes


def build_deterministic_tar_zst(repo_dir: Path, archive_path: Path, level: int = 6) -> tuple[str, int, int]:
    """Pack repo_dir into a bit-for-bit reproducible Zstandard tarball (single-threaded for determinism)."""
    zstd_bin = shutil.which("zstd")
    if not zstd_bin:
        raise RuntimeError("zstd binary is required to build a .tar.zst archive")
    files = verify_repo_hygiene(repo_dir)
    archive_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = archive_path.with_suffix(archive_path.suffix + ".part")
    tmp_path.unlink(missing_ok=True)
    proc = subprocess.Popen(
        [zstd_bin, f"-{level}", "-T1", "--no-progress", "-q", "-f", "-o", str(tmp_path)],
        stdin=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    assert proc.stdin is not None and proc.stderr is not None
    try:
        total_raw_bytes = _write_deterministic_tar(repo_dir, files, proc.stdin)
        proc.stdin.close()
        stderr_bytes = proc.stderr.read()
    except Exception:
        proc.kill()
        proc.wait()
        tmp_path.unlink(missing_ok=True)
        raise
    finally:
        if not proc.stdin.closed:
            proc.stdin.close()
        proc.stderr.close()
    rc = proc.wait()
    if rc != 0:
        tmp_path.unlink(missing_ok=True)
        raise RuntimeError(
            f"zstd failed with exit {rc}: {stderr_bytes.decode('utf-8', errors='replace').strip()}"
        )
    tmp_path.replace(archive_path)
    return sha256_file(archive_path), len(files), total_raw_bytes


def copy_seed_repo(seed_dir: Path, repo_dir: Path) -> dict[str, str]:
    """Copy an existing Maven2 directory into repo_dir after hygiene checks."""
    copied: dict[str, str] = {}
    if not seed_dir.is_dir():
        return copied
    for src in verify_repo_hygiene(seed_dir):
        rel = src.relative_to(seed_dir).as_posix()
        dest = repo_dir / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        if not dest.exists():
            shutil.copy2(src, dest)
        copied[rel] = sha256_file(dest)
    return copied


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gradle-home", action="append", default=[], type=Path,
                        help="Gradle user home containing caches/modules-2/files-2.1 (repeatable)")
    parser.add_argument("--seed-repo", action="append", default=[], type=Path,
                        help="Existing Maven2 repository directory to merge first (repeatable)")
    parser.add_argument("--verification-metadata", type=Path, default=Path("gradle/verification-metadata.xml"))
    parser.add_argument("--libs-versions", type=Path, default=Path("gradle/libs.versions.toml"))
    parser.add_argument("--out-dir", required=True, type=Path)
    parser.add_argument("--complete-from-verification", action="store_true",
                        help="Download any missing verified artifacts from gradle/verification-metadata.xml")
    parser.add_argument("--no-archive", action="store_true",
                        help="Populate out-dir/repo without packing the offline archive")
    parser.add_argument("--format", choices=("zst", "gz"), default="zst",
                        help="Archive compression format (default: zst)")
    parser.add_argument("--workers", type=int, default=8)
    args = parser.parse_args(argv)

    repo_dir = args.out_dir / "repo"
    if repo_dir.exists():
        shutil.rmtree(repo_dir)
    repo_dir.mkdir(parents=True, exist_ok=True)

    collected: dict[str, str] = {}
    for seed in args.seed_repo:
        collected.update(copy_seed_repo(seed, repo_dir))
    seeded_count = len(collected)
    for ghome in args.gradle_home:
        collected.update(copy_gradle_files_cache(ghome, repo_dir))
    print(f"seeded_from_repo={seeded_count} harvested_from_gradle_cache={len(collected) - seeded_count}")

    fetched = 0
    unresolved = 0
    if args.complete_from_verification:
        fetched, unresolved = complete_from_verification_metadata(
            args.verification_metadata, repo_dir, collected, workers=args.workers
        )
        print(f"completed_from_verification={fetched} unresolved_optional={unresolved}")

    if args.no_archive:
        files = verify_repo_hygiene(repo_dir)
        print(json.dumps({"repo_dir": str(repo_dir), "file_count": len(files)}, sort_keys=True))
        return 0

    if args.format == "zst":
        archive_path = args.out_dir / "passvault-gradle-deps.tar.zst"
        archive_sha256, file_count, total_raw_bytes = build_deterministic_tar_zst(repo_dir, archive_path)
    else:
        archive_path = args.out_dir / "passvault-gradle-deps.tar.gz"
        archive_sha256, file_count, total_raw_bytes = build_deterministic_tar_gz(repo_dir, archive_path)
    manifest = {
        "schema": 1,
        "archive": archive_path.name,
        "archive_sha256": archive_sha256,
        "archive_bytes": archive_path.stat().st_size,
        "file_count": file_count,
        "raw_bytes": total_raw_bytes,
        "verification_metadata_sha256": sha256_file(args.verification_metadata),
        "libs_versions_sha256": sha256_file(args.libs_versions),
        "harvested_from_gradle_cache": len(collected) - fetched,
        "completed_from_verification": fetched,
        "unresolved_optional": unresolved,
    }
    manifest_path = args.out_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(json.dumps(manifest, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
