# Desktop vault performance

The desktop suite exercises the production Room repositories against in-memory bundled SQLite. Attachment objects and the V2 backup use filesystem streams. Each test creates its own vault with the desktop libsodium engine. The password-health benchmark lives in the health module so it can exercise the same internal analyzer as the UI.

| Vault | Credentials | Folders | Tags | TOTP accounts | Attachment payloads |
|---|---:|---:|---:|---:|---|
| Small | 100 | 5 | 10 | 5 | — |
| Medium | 1,000 | 25 | 30 | 50 | — |
| Large | 5,000 | 50 | 50 | 100 | 1 MiB and 4 MiB |
| Summary extension | 10,000 | 50 | 50 | 100 | Restored large vault |

Each login has a folder and a tag. The test fixes identifiers, credential timestamps, search targets and TOTP clock steps. The crypto provider generates fresh keys, salts and nonces on every run. Vault creation selects its normal Argon2id profile. The benchmark checks the stored algorithm, a minimum of three operations and at least 64 MiB before deriving with the stored settings. Session locking, authenticated encryption and key cleanup follow the production paths.

## Measurements and regression checks

One warm-up precedes five timed operations. The median and nearest-rank p95 are the third and fifth sorted wall-clock samples. With five samples, p95 is the observed maximum. Fixture creation and per-sample setup are outside the timer. Median live JVM heap change can be negative when a collection occurs. It excludes native libsodium and SQLite memory. Throughput uses decimal MB/s and the median elapsed time. Attachment rates use plaintext length and backup rates use archive length.

- Unlock and hydration include password verification, session creation and loading all summaries, folders and tags. The summary-only metric starts with an unlocked session.
- Summary reads permit one projection query and exactly one tag lookup per 900 IDs or fraction thereof. The 10,000-row test expects 12 tag queries. A single-credential tag lookup fails immediately.
- Search times the vault screen's case-insensitive query and result filtering after its data has loaded. TOTP uses the screen ticker and the real generator. Each rollover must generate once per enrolled account. Each subsequent cached tick must generate zero times.
- Password health uses deterministic pairs of matching passwords in permuted order. Each run checks the analyzed credential count and the duplicate group count.
- Attachment encryption includes repository import and atomic object publication. Decryption includes streaming to an in-memory sink. Export and restore include password-based encryption and V2 validation. Every restore consumes the archive through a rewindable file source.
- The maximum permitted sample is 10 s for derivation or attachment I/O, 45 s for unlock and hydration, 30 s for summaries, 2 s for search or a ticker update, 15 s for analysis and 120 s for a complete export or restore. These ceilings detect severe slowdowns. Query and generator counts catch smaller regressions independently of runner speed.

## Reproduce

From the repository root, run the following with the Android SDK configured.

```sh
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew verifyDependencies \
  :core:database:desktopTest :core:database:detekt \
  :feature:health:desktopTest :feature:health:detekt \
  --no-configuration-cache --console=plain -Djava.net.preferIPv4Stack=true --max-workers=2
```

Gradle captures each JSON measurement in the module's desktopTest JUnit XML under `build/test-results/desktopTest`. For fresh timings on an unchanged checkout, append `--rerun-tasks`.

## Reference environment

Ubuntu 24.04.4 LTS, Linux 6.1.72 x86-64, 12 logical Intel Xeon CPUs, 32,878,632 KiB host RAM, OpenJDK 21.0.12+8 Ubuntu 64-bit Server VM, Gradle 9.7.1. The worktree and its backup files reside on tmpfs. These numbers describe a warm desktop JVM with memory-backed storage.

## Reference results

The desktop test worker used a 512 MiB maximum JVM heap. All three vaults selected Argon2id with three operations and 67,108,864 bytes. Timings below are milliseconds and heap deltas are bytes.

| Credentials | Operation | p50 ms | p95 ms | Median heap delta | MB/s |
|---:|---|---:|---:|---:|---:|
| 100 | argon2id | 87.480691 | 89.989376 | 0 | — |
| 100 | unlock_and_hydrate | 103.679726 | 121.760731 | 799,936 | — |
| 100 | summaries | 8.17562 | 15.617286 | 858,440 | — |
| 100 | search | 0.024964 | 0.043101 | 0 | — |
| 100 | totp_rollover | 0.04979 | 0.063636 | 0 | — |
| 100 | totp_cached | 0.022305 | 0.045603 | 0 | — |
| 1,000 | health_analysis | 13.858324 | 25.574723 | 1,678,448 | — |
| 1,000 | argon2id | 92.808943 | 135.294515 | 0 | — |
| 1,000 | unlock_and_hydrate | 140.724895 | 157.511689 | 7,494,064 | — |
| 1,000 | summaries | 30.016573 | 50.386474 | 6,793,256 | — |
| 1,000 | search | 0.36782 | 6.584312 | 0 | — |
| 1,000 | totp_rollover | 1.35273 | 2.983446 | 0 | — |
| 1,000 | totp_cached | 0.070649 | 0.121113 | 0 | — |
| 5,000 | health_analysis | 35.055601 | 92.623523 | 9,437,184 | — |
| 5,000 | argon2id | 85.561308 | 113.950744 | 0 | — |
| 5,000 | unlock_and_hydrate | 273.344254 | 378.697544 | 14,938,952 | — |
| 5,000 | summaries | 161.39011 | 203.234674 | 35,127,032 | — |
| 5,000 | search | 1.06509 | 2.036817 | 0 | — |
| 5,000 | totp_rollover | 0.747305 | 0.833219 | 0 | — |
| 5,000 | totp_cached | 0.053822 | 0.060316 | 0 | — |
| 5,000 | attachment_encrypt_1MiB | 3.433445 | 4.582045 | 4,980,704 | 305.401 |
| 5,000 | attachment_decrypt_1MiB | 3.652402 | 9.019477 | 8,912,976 | 287.092 |
| 5,000 | attachment_encrypt_4MiB | 11.536878 | 18.440699 | 17,563,616 | 363.556 |
| 5,000 | attachment_decrypt_4MiB | 18.713298 | 39.032725 | 34,340,848 | 224.135 |
| 5,000 | backup_export | 749.210713 | 802.073866 | -514,608 | 12.95 |
| 5,000 | backup_restore | 1038.211424 | 1226.150113 | 26,681,680 | 9.345 |
| 10,000 | summaries | 611.593574 | 642.712787 | 41,996,352 | — |

## Profile and verification

JDK Flight Recorder ran with the `profile` settings on the database test worker. The three benchmark cases occupied 61.687 seconds including fixture setup. Within that interval JFR recorded 75 Java execution samples and 3,050 native method samples. Of the native samples, 2,690 landed in epoll waits, 251 in JNA integer calls and 64 in SQLite statement stepping. Wait samples include idle threads and cannot be interpreted as CPU percentages. The recording resolves the JVM-to-native call boundary only.

The 5,000-row and 10,000-row summary scans used 7 and 13 repository DAO queries respectively, including the projection. Their median elapsed times were 161 ms and 612 ms. Both scans returned every row. At 100 TOTP accounts a cached tick took 0.054 ms with zero generator calls, compared with 0.747 ms and 100 calls on rollover. The profile and query counts did not isolate an avoidable production bottleneck that would justify a crypto or repository change.

The requested Gradle verification completed in 3 min 41 s. Database and health reported 329 passed, zero failures and zero errors. Four pre-existing cold-provider biometric cases require separate provider processes and were skipped by the standard command. All benchmark cases executed. Both requested Detekt checkstyle reports contained zero findings.

## Issue #222 qualification status

The reference run above predates the integrated candidate. It measures desktop repository and in-memory UI operations. Cold application startup, timed credential CRUD, rendered large-vault scrolling, autofill, extension latency and sync still need candidate measurements. JVM heap deltas and JFR samples give partial memory and CPU evidence.

Release automation and the E2E harness unit tests validate the tooling. Six-platform UI qualification requires passing candidate-matched reports for Android, iOS, macOS ARM64, macOS Intel, Windows and Linux. Browser qualification also requires Chrome, Edge, Firefox and Safari results. Installer and uninstaller checks need the corresponding platform artifacts. Signing, store submission and physical biometric checks remain separate owner/device gates. See the [release enablement checklist](RELEASE_ENABLEMENT_CHECKLIST.md).
