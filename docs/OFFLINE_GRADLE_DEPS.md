# Offline Gradle Dependencies OCI Package

PassVault eliminates cold-runner Maven Central and Gradle Plugin Portal throttling (HTTP `429` / cold plugin marker misses) by pre-seeding CI runners from a pinned, public GHCR OCI package (`ghcr.io/apdelrahman1911/passvault-gradle-deps`) containing strictly public Maven/Gradle artifacts.

## How It Works

1. **Deterministic Harvest (`scripts/gradle-deps/harvest_offline_maven.py`)**:
   - Collects all Gradle plugin markers, plugin JARs, POM/module metadata, KSP, Room, Compose, Android, Desktop, and iOS artifacts from a clean Gradle cache and completes cross-platform entries declared in `gradle/verification-metadata.xml`.
   - Verifies every fetched file against `gradle/verification-metadata.xml` SHA-256 checksums and rejects any secret, keystore, or Apple SDK path before packing a reproducible `passvault-gradle-deps.tar.gz`.
   - Proves a zero-network cold-cache build (`PASSVAULT_OFFLINE_ONLY=true` + `--offline` on an empty `GRADLE_USER_HOME`) with strict dependency verification before pushing.

2. **Runner Pre-Seeding (`.github/actions/gradle-offline-repo/action.yml`)**:
   - Restores `passvault-gradle-deps.tar.gz` via `actions/cache` keyed on `ci/gradle-deps.lock`, falling back to a digest-pinned OCI pull via `scripts/gradle-deps/fetch_gradle_deps.py` (Python 3 stdlib only, identical on `ubuntu-24.04` and `windows-2025`).
   - Verifies both the OCI manifest digest and archive SHA-256 against `ci/gradle-deps.lock`, unpacks safely into `$RUNNER_TEMP/passvault-maven-repo`, and exports `PASSVAULT_OFFLINE_MAVEN_REPO`.

3. **Gradle Repository Order (`settings.gradle.kts`)**:
   - `PassVaultOfflineRepo` (`file://$PASSVAULT_OFFLINE_MAVEN_REPO`) is registered **first** in both `pluginManagement.repositories` and `dependencyResolutionManagement.repositories`.
   - When `PASSVAULT_OFFLINE_ONLY=true`, zero external Maven/Portal repositories are registered.
   - When online resolution is enabled (e.g., local development or dependency updates), Google's Maven Central mirror (`https://maven-central.storage-download.googleapis.com/maven2/`) is queried ahead of `mavenCentral()`.
   - Gradle's `gradle/verification-metadata.xml` SHA-256 verification remains **100% enforced** for all artifacts loaded from the offline repository.

## Refreshing After Dependency Updates

1. Update versions in `gradle/libs.versions.toml` and regenerate `gradle/verification-metadata.xml`.
2. Merge or push the update and trigger `.github/workflows/publish-gradle-deps.yml` (`workflow_dispatch`).
3. Copy the emitted `GRADLE_DEPS_REF`, `GRADLE_DEPS_TAG`, `GRADLE_DEPS_ARCHIVE_SHA256`, and `GRADLE_DEPS_VERIFICATION_SHA256` into `ci/gradle-deps.lock`.
