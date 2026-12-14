# Archived Historical Branches Manifest

This `archive` branch preserves commit reachability (via non-destructive `--no-ff -s ours` parent links) for historical unmerged branches removed from `origin` during branch hygiene consolidation on 2026-12-14. All commits below remain permanently reachable in Git history via `git log archive` and their exact commit SHAs.

| Original Branch | Tip Commit SHA | Date | Commits Ahead of `main` | Summary |
|---|---|---|---|---|
| `ci/apple-inputs-bootstrap` | `6b3aa42f6e284507557ca6b47f9a3d89c872dad2` | 2026-12-11 | 1 | ci(apple-linux): one-time Xcode 27.2 input harvest into private age-encrypted GHCR |
| `codex/audit-continuation-linux-20260908` | `df30e43c26184c30a9845c80c368d3ad5413f125` | 2026-09-15 | 57 | Retain Windows after-flush results and current completion blockers [skip ci] |
| `codex/consolidation-evidence-20260915` | `47dd3f04f799af473352f1f4d057aa9449024085` | 2026-09-16 | 87 | Preserve final testing CI and admitted 1.0.10 dispatch evidence |
| `release` | `61f55216302023d9872aba17546126450e5fbad3` | 2026-09-01 | 17 | Promote PassVault 1.0.7 to testing |
| `testing` | `25880c3b1168dcd1f97876866341338f097d41fa` | 2026-09-16 | 22 | Promote verified 1.0.10 and build 1017004 to testing (#193) |
