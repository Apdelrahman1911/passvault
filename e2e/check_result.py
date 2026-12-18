"""Write and verify the allowlisted E2E evidence contract."""
import json
import os
import re
import sys
import time
from pathlib import Path
import xml.etree.ElementTree as ET

SMOKE = ("onboarding", "credential-create", "restart-persistence")
FULL = SMOKE + (
    "detail-edit", "favorites-search", "folders", "totp-2fa", "generator-health", "settings-rtl",
    "backup", "migration", "lock-cooldown", "delete", "trash-restore", "trash-purge", "multi-vault",
)
GALLERY_CASES = (
    "onboarding", "vault-empty-and-create", "credential-detail-edit",
    "search-favorites-folders", "generator-and-health-tabs", "settings-themes-rtl",
    "backup-and-migration", "security-trash-recovery", "sync-and-devtools",
    "lock-and-multivault",
)
GALLERY_SCREENS = {
    "01-welcome",
    "02-onboarding-create-vault",
    "03-vault-empty",
    "04-credential-create-form",
    "05-vault-home-populated",
    "06-credential-detail",
    "07-credential-edit",
    "08-favorites-filtered",
    "09-search-results",
    "10-folders-view",
    "11-generator",
    "12-health-overview",
    "13-health-weak",
    "14-health-duplicates",
    "15-health-old",
    "16-settings-main",
    "17-settings-appearance-light",
    "18-settings-appearance-dark",
    "19-settings-arabic-rtl",
    "20-backup-restore",
    "21-data-management",
    "22-migration-wizard",
    "23-security-settings",
    "24-advanced-security",
    "25-trash",
    "26-sync-devices",
    "27-developer-tools",
    "28-lock-screen",
    "29-multi-vault-create",
    "30-multi-vault-switched",
}
OPTIONAL = {"trash-restore", "trash-purge", "multi-vault"}
GALLERY_OPTIONAL = {"security-trash-recovery", "sync-and-devtools", "lock-and-multivault"}
SCREENS = {
    "welcome", "vault-home", "credential-detail", "generator", "health", "settings-dark",
    "settings-ar-rtl", "backup", "migration", "trash",
}
STATUSES = {"pass", "fail", "unreached", "unsupported"}


def cases(mode):
    return {"smoke": SMOKE, "full": FULL, "gallery": GALLERY_CASES}[mode]


def optional_cases(mode):
    return GALLERY_OPTIONAL if mode == "gallery" else OPTIONAL


class Evidence:
    def __init__(self, mode):
        self.mode = mode
        self.results = dict.fromkeys(cases(mode), ("unreached", 0))
        self.active = None
        self.screens = set()

    def begin(self, key):
        assert self.active is None and self.results[key][0] == "unreached"
        self.active = key, time.monotonic()

    def finish(self, status="pass"):
        key, started = self.active
        assert status in {"pass", "fail"} or (
            status == "unsupported" and key in optional_cases(self.mode))
        self.results[key] = status, round((time.monotonic() - started) * 1000)
        self.active = None

    def manifest(self, revision, platform):
        return {
            "schema": 1, "commit": revision, "platform": platform, "mode": self.mode,
            "cases": [{"id": key, "status": status, "elapsed_ms": elapsed}
                      for key, (status, elapsed) in self.results.items()],
            "screenshots": [f"{key}.png" for key in sorted(self.screens)],
        }


def report(results):
    suite = ET.Element(
        "testsuite", name="PassVault", tests=str(len(results)),
        failures=str(sum(status == "fail" for status, _ in results.values())), errors="0",
        skipped=str(sum(status in {"unreached", "unsupported"} for status, _ in results.values())),
    )
    for key, (status, elapsed) in results.items():
        case = ET.SubElement(suite, "testcase", name=key, time=f"{elapsed / 1000:.3f}")
        if status == "fail":
            ET.SubElement(case, "failure", message="Checkpoint failed")
        elif status != "pass":
            ET.SubElement(case, "skipped", message=status)
    return ET.tostring(suite, encoding="utf-8", xml_declaration=True)


def verify(raw, manifest, mode, platform, revision, status):
    if len(raw) > 8192 or not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ValueError("invalid report metadata")
    if (not isinstance(manifest, dict)
            or set(manifest) != {"schema", "commit", "platform", "mode", "cases", "screenshots"}
            or (manifest["schema"], manifest["commit"], manifest["platform"], manifest["mode"])
            != (1, revision, platform, mode)):
        raise ValueError("invalid evidence manifest")
    checkpoints = manifest["cases"]
    if not isinstance(checkpoints, list) or len(checkpoints) != len(cases(mode)):
        raise ValueError("invalid checkpoints")
    results = {}
    optional = optional_cases(mode)
    for key, item in zip(cases(mode), checkpoints):
        if (not isinstance(item, dict) or set(item) != {"id", "status", "elapsed_ms"}
                or item["id"] != key or item["status"] not in STATUSES
                or type(item["elapsed_ms"]) is not int or not 0 <= item["elapsed_ms"] <= 6_000_000
                or (item["status"] == "unsupported" and key not in optional)
                or (item["status"] == "unreached" and item["elapsed_ms"] != 0)):
            raise ValueError("invalid checkpoint")
        results[key] = item["status"], item["elapsed_ms"]
    screenshots = manifest["screenshots"]
    allowed_screens = GALLERY_SCREENS if mode == "gallery" else SCREENS
    if (not isinstance(screenshots, list)
            or any(name not in {f"{screen}.png" for screen in allowed_screens} for name in screenshots)
            or screenshots != sorted(set(screenshots))):
        raise ValueError("invalid screenshot list")
    if raw != report(results):
        raise ValueError("invalid JUnit report")
    return status == "0" and all(outcome in {"pass", "unsupported"} for outcome, _ in results.values())


def main():
    work = Path(os.environ["PV_WORK"])
    end = time.monotonic() + 45
    while not (work / "exit").exists() and time.monotonic() < end:
        time.sleep(0.5)
    raw = (work / "result.xml").read_bytes()
    manifest = json.loads((work / "evidence.json").read_text(encoding="utf-8"))
    passed = verify(raw, manifest, os.environ["PV_MODE"], os.environ["PV_ROW"],
                    os.environ["GITHUB_SHA"], (work / "exit").read_text())
    expected = set(manifest["screenshots"])
    actual = {file.name for file in (work / "screenshots").iterdir()}
    if expected != actual:
        raise ValueError("incomplete screenshot evidence")
    (work / "junit.xml").write_bytes(raw)
    if not passed:
        diag = work / "diagnostic.txt"
        if diag.is_file():
            sys.stderr.write("E2E diagnostics (sanitized):\n" + diag.read_text(encoding="utf-8"))
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
