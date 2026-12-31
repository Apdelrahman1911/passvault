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
    "backup", "migration", "lock-cooldown", "delete", "trash-restore", "trash-purge", "mcp-access", "multi-vault",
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
    "03-onboarding-confirm-password",
    "04-onboarding-security-overview",
    "05-vault-empty",
    "06-credential-create-form",
    "07-typed-item-create-form",
    "08-typed-item-detail",
    "09-vault-home-populated",
    "10-credential-detail",
    "11-credential-edit",
    "12-add-custom-field-dialog",
    "13-discard-changes-dialog",
    "14-credential-detail-totp",
    "15-delete-credential-dialog",
    "16-favorites-filtered",
    "17-search-results",
    "18-search-no-results",
    "19-new-folder-dialog",
    "20-folders-view",
    "21-delete-folder-dialog",
    "22-two-factor-codes",
    "23-generator-password",
    "24-generator-passphrase",
    "25-generator-username",
    "26-health-overview",
    "27-health-weak",
    "28-health-duplicates",
    "29-health-duplicate-dialog",
    "30-health-old",
    "31-settings-main",
    "32-settings-vault-info-dialog",
    "33-settings-appearance-light",
    "34-settings-appearance-dark",
    "35-vault-home-dark",
    "36-settings-arabic-rtl",
    "37-vault-home-arabic-rtl",
    "38-backup-create-tab",
    "39-backup-restore-tab",
    "40-data-management",
    "41-export-vault",
    "42-import-vault",
    "43-migration-wizard",
    "44-security-settings",
    "45-change-password-dialog",
    "46-advanced-security",
    "47-trash",
    "48-recovery-kit",
    "49-emergency-access",
    "50-audit-log",
    "51-scheduled-backups",
    "52-sync-devices",
    "53-encrypted-sharing",
    "54-developer-tools",
    "55-dev-vault-profiles",
    "56-lock-screen",
    "57-unlock-error",
    "58-unlock-forgot-dialog",
    "59-multi-vault-create",
    "60-multi-vault-switched",
    "61-item-type-dropdown-open",
    "62-typed-item-expiry-picker",
}
OPTIONAL = {"trash-restore", "trash-purge", "mcp-access", "multi-vault"}
GALLERY_OPTIONAL = {"security-trash-recovery", "sync-and-devtools", "lock-and-multivault"}
SCREENS = {
    "welcome", "vault-home", "credential-detail", "generator", "health", "settings-dark",
    "settings-ar-rtl", "backup", "migration", "trash", "mcp-access",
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
