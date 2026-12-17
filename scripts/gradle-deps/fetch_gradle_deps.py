#!/usr/bin/env python3
"""Pull, verify, and unpack the pinned PassVault offline Gradle Maven archive on Linux or Windows.

Uses Python 3 stdlib only (no external oras/zstd binaries required on Windows runners).
Verifies both the OCI manifest digest and the downloaded tarball SHA-256 against ci/gradle-deps.lock.
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.parse
import urllib.request

REF_PATTERN = re.compile(r"^ghcr\.io/([a-z0-9._-]+/[a-z0-9._-]+)@(sha256:[0-9a-f]{64})$")
SHA256_PATTERN = re.compile(r"^[0-9a-f]{64}$")
OCI_MANIFEST_ACCEPT = ", ".join((
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.v2+json",
))
ARCHIVE_TITLES = ("passvault-gradle-deps.tar.zst", "passvault-gradle-deps.tar.gz")
ZSTD_MAGIC = b"\x28\xb5\x2f\xfd"
GZIP_MAGIC = b"\x1f\x8b"


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def parse_lockfile(lock_path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    for raw in lock_path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            raise ValueError(f"Malformed lockfile line: {line}")
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip()
    return values


def _ghcr_bearer_token(repository: str, gh_token: str | None) -> str:
    query = urllib.parse.urlencode({"service": "ghcr.io", "scope": f"repository:{repository}:pull"})
    url = f"https://ghcr.io/token?{query}"
    attempts: list[dict[str, str]] = []
    if gh_token:
        creds = base64.b64encode(f"oauth2:{gh_token}".encode("utf-8")).decode("ascii")
        attempts.append({
            "User-Agent": "PassVault-Gradle-Deps-Fetcher/1.0",
            "Authorization": f"Basic {creds}",
        })
    attempts.append({"User-Agent": "PassVault-Gradle-Deps-Fetcher/1.0"})
    last_error: Exception | None = None
    for headers in attempts:
        req = urllib.request.Request(url, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                payload = json.loads(resp.read().decode("utf-8"))
            token = payload.get("token") or payload.get("access_token")
            if token:
                return token
        except urllib.error.HTTPError as exc:
            last_error = exc
            if exc.code in (401, 403):
                continue
            raise
    raise RuntimeError(f"GHCR token endpoint did not return a bearer token: {last_error}")


def _http_get_bytes(url: str, headers: dict[str, str], retries: int = 3) -> bytes:
    last_error: Exception | None = None
    for attempt in range(retries):
        req = urllib.request.Request(url, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=120) as resp:
                return resp.read()
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            last_error = exc
            if attempt + 1 < retries:
                time.sleep(2 * (attempt + 1))
    raise RuntimeError(f"Failed to GET {url}: {last_error}")


def _http_download_file(url: str, headers: dict[str, str], dest: Path, retries: int = 3) -> str:
    last_error: Exception | None = None
    for attempt in range(retries):
        req = urllib.request.Request(url, headers=headers)
        tmp = dest.with_suffix(dest.suffix + ".part")
        try:
            digest = hashlib.sha256()
            with urllib.request.urlopen(req, timeout=300) as resp, tmp.open("wb") as out:
                for chunk in iter(lambda: resp.read(1024 * 1024), b""):
                    digest.update(chunk)
                    out.write(chunk)
            tmp.replace(dest)
            return digest.hexdigest()
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            last_error = exc
            tmp.unlink(missing_ok=True)
            if attempt + 1 < retries:
                time.sleep(3 * (attempt + 1))
    raise RuntimeError(f"Failed to download {url}: {last_error}")


def pull_oci_archive(ref: str, expected_archive_sha256: str, archive_dest: Path, gh_token: str | None) -> None:
    match = REF_PATTERN.fullmatch(ref)
    if not match:
        raise ValueError(f"GRADLE_DEPS_REF must be a digest-pinned ghcr.io ref, got: {ref}")
    if not SHA256_PATTERN.fullmatch(expected_archive_sha256):
        raise ValueError(f"Invalid GRADLE_DEPS_ARCHIVE_SHA256: {expected_archive_sha256}")

    repository, manifest_digest = match.group(1), match.group(2)
    token = _ghcr_bearer_token(repository, gh_token)
    base_headers = {
        "Authorization": f"Bearer {token}",
        "User-Agent": "PassVault-Gradle-Deps-Fetcher/1.0",
    }

    manifest_url = f"https://ghcr.io/v2/{repository}/manifests/{manifest_digest}"
    manifest_bytes = _http_get_bytes(manifest_url, {**base_headers, "Accept": OCI_MANIFEST_ACCEPT})
    actual_manifest_digest = "sha256:" + hashlib.sha256(manifest_bytes).hexdigest()
    if actual_manifest_digest != manifest_digest:
        raise RuntimeError(
            f"OCI manifest digest mismatch: expected {manifest_digest}, got {actual_manifest_digest}"
        )
    manifest = json.loads(manifest_bytes.decode("utf-8"))

    archive_layer = None
    for layer in manifest.get("layers", []):
        title = (layer.get("annotations") or {}).get("org.opencontainers.image.title", "")
        if title in ARCHIVE_TITLES or layer.get("digest") == f"sha256:{expected_archive_sha256}":
            archive_layer = layer
            break
    if archive_layer is None:
        raise RuntimeError(
            "OCI manifest does not contain passvault-gradle-deps.tar.zst or passvault-gradle-deps.tar.gz layer"
        )

    blob_digest = archive_layer["digest"]
    if blob_digest != f"sha256:{expected_archive_sha256}":
        raise RuntimeError(
            f"OCI layer digest mismatch: expected sha256:{expected_archive_sha256}, got {blob_digest}"
        )

    archive_dest.parent.mkdir(parents=True, exist_ok=True)
    blob_url = f"https://ghcr.io/v2/{repository}/blobs/{blob_digest}"
    actual_sha256 = _http_download_file(blob_url, base_headers, archive_dest)
    if actual_sha256 != expected_archive_sha256:
        archive_dest.unlink(missing_ok=True)
        raise RuntimeError(
            f"Downloaded archive SHA-256 mismatch: expected {expected_archive_sha256}, got {actual_sha256}"
        )


def _extract_stream(tf: tarfile.TarFile, resolved_dest: Path) -> int:
    dest_prefix = str(resolved_dest) + os.sep
    created_dirs: set[str] = {str(resolved_dest)}
    extracted = 0
    for member in tf:
        if member.issym() or member.islnk() or member.isdev() or member.isfifo():
            raise RuntimeError(f"Unsafe tar member type rejected: {member.name}")
        if not member.isfile():
            continue
        member_path = Path(member.name)
        if member_path.is_absolute() or ".." in member_path.parts:
            raise RuntimeError(f"Unsafe tar member path rejected: {member.name}")
        target_str = os.path.normpath(os.path.join(str(resolved_dest), *member_path.parts))
        if not target_str.startswith(dest_prefix):
            raise RuntimeError(f"Tar path escaped destination: {member.name}")
        parent_str = os.path.dirname(target_str)
        if parent_str not in created_dirs:
            os.makedirs(parent_str, exist_ok=True)
            created_dirs.add(parent_str)
        src = tf.extractfile(member)
        if src is None:
            continue
        with src, open(target_str, "wb") as out:
            shutil.copyfileobj(src, out, length=1024 * 1024)
        extracted += 1
    return extracted


def _find_zstd() -> str | None:
    found = shutil.which("zstd")
    if found:
        return found
    if os.name == "nt":
        for candidate in (
            Path(r"C:\Program Files\Git\usr\bin\zstd.exe"),
            Path(r"C:\msys64\usr\bin\zstd.exe"),
        ):
            if candidate.is_file():
                return str(candidate)
    return None


def _detect_archive_kind(archive_path: Path) -> str:
    with archive_path.open("rb") as fh:
        magic = fh.read(4)
    if magic == ZSTD_MAGIC:
        return "zst"
    if magic[:2] == GZIP_MAGIC:
        return "gz"
    if archive_path.name.endswith(".tar.zst"):
        return "zst"
    return "gz"


def _extract_via_command(cmd: list[str], resolved_dest: Path) -> int:
    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    assert proc.stdout is not None and proc.stderr is not None
    try:
        with tarfile.open(fileobj=proc.stdout, mode="r|") as tf:
            extracted = _extract_stream(tf, resolved_dest)
        stderr_bytes = proc.stderr.read()
    except Exception:
        proc.kill()
        proc.wait()
        raise
    finally:
        proc.stdout.close()
        proc.stderr.close()
    rc = proc.wait()
    if rc != 0:
        raise RuntimeError(
            f"{Path(cmd[0]).name} failed with exit {rc}: {stderr_bytes.decode('utf-8', errors='replace').strip()}"
        )
    return extracted


def safe_extract_archive(archive_path: Path, dest_dir: Path) -> int:
    if dest_dir.exists():
        shutil.rmtree(dest_dir)
    dest_dir.mkdir(parents=True, exist_ok=True)
    resolved_dest = dest_dir.resolve()
    kind = _detect_archive_kind(archive_path)
    if kind == "zst":
        zstd_bin = _find_zstd()
        if not zstd_bin:
            raise RuntimeError("zstd binary is required to extract a .tar.zst offline Gradle archive")
        return _extract_via_command([zstd_bin, "-dc", str(archive_path)], resolved_dest)

    decompressor = None
    if os.name != "nt":
        decompressor = shutil.which("pigz") or shutil.which("gzip")
    if decompressor:
        return _extract_via_command([decompressor, "-dc", str(archive_path)], resolved_dest)
    with tarfile.open(archive_path, mode="r|gz") as tf:
        return _extract_stream(tf, resolved_dest)


def safe_extract_tar_gz(archive_path: Path, dest_dir: Path) -> int:
    return safe_extract_archive(archive_path, dest_dir)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lock", type=Path, default=Path("ci/gradle-deps.lock"))
    parser.add_argument("--cache-dir", type=Path, required=True)
    parser.add_argument("--dest", type=Path, required=True)
    parser.add_argument("--offline-only", action="store_true")
    args = parser.parse_args(argv)

    lock = parse_lockfile(args.lock)
    ref = lock.get("GRADLE_DEPS_REF", "")
    expected_sha256 = lock.get("GRADLE_DEPS_ARCHIVE_SHA256", "")
    if not ref or ref == "PENDING" or expected_sha256 == "PENDING":
        print("gradle-deps: lockfile is PENDING (offline repo not yet published); using online mirrors.")
        return 0

    start = time.monotonic()
    args.cache_dir.mkdir(parents=True, exist_ok=True)
    archive_path = None
    for candidate_name in ARCHIVE_TITLES:
        candidate = args.cache_dir / candidate_name
        if candidate.is_file() and sha256_file(candidate) == expected_sha256:
            archive_path = candidate
            break
    source = "cache"
    if archive_path is None:
        source = "ghcr"
        for candidate_name in ARCHIVE_TITLES:
            (args.cache_dir / candidate_name).unlink(missing_ok=True)
        staging_path = args.cache_dir / "passvault-gradle-deps.download"
        staging_path.unlink(missing_ok=True)
        gh_token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN") or None
        pull_oci_archive(ref, expected_sha256, staging_path, gh_token)
        kind = _detect_archive_kind(staging_path)
        archive_path = args.cache_dir / (
            "passvault-gradle-deps.tar.zst" if kind == "zst" else "passvault-gradle-deps.tar.gz"
        )
        staging_path.replace(archive_path)

    extracted = safe_extract_archive(archive_path, args.dest)
    resolved_dest = str(args.dest.resolve())
    github_env = os.environ.get("GITHUB_ENV")
    if github_env:
        with open(github_env, "a", encoding="utf-8") as fh:
            fh.write(f"PASSVAULT_OFFLINE_MAVEN_REPO={resolved_dest}\n")
            if args.offline_only:
                fh.write("PASSVAULT_OFFLINE_ONLY=true\n")
    elapsed = round(time.monotonic() - start, 2)
    print(f"gradle_deps_source={source} extracted_files={extracted} elapsed_s={elapsed} dest={resolved_dest}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
