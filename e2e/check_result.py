"""Accept only reports reproducible from the fixed case IDs and boolean outcomes."""
import os
import sys
import time
from pathlib import Path
import xml.etree.ElementTree as ET

SMOKE = ("onboarding", "credential-create", "restart-persistence")
FULL = SMOKE + ("detail-edit", "favorites-search", "folders", "generator-health",
                "settings-rtl", "lock-cooldown", "delete")


def cases(mode):
    return {"smoke": SMOKE, "full": FULL}[mode]


def report(mode, completed):
    ids = cases(mode)
    completed = set(ids).intersection(completed)
    suite = ET.Element("testsuite", name="PassVault", tests=str(len(ids)),
                       failures=str(len(ids) - len(completed)), errors="0", skipped="0")
    for key in ids:
        case = ET.SubElement(suite, "testcase", name=key)
        if key not in completed:
            ET.SubElement(case, "failure", message="Case did not complete")
    return ET.tostring(suite, encoding="utf-8", xml_declaration=True)


def verify(raw, mode, status):
    if len(raw) > 8192:
        raise ValueError("oversized report")
    root = ET.fromstring(raw)
    passed = {case.get("name") for case in root if len(case) == 0}
    if raw != report(mode, passed):
        raise ValueError("invalid report")
    return status == "0" and passed == set(cases(mode))


def main():
    work = Path(os.environ["PV_WORK"])
    end = time.monotonic() + 45
    while not (work / "exit").exists() and time.monotonic() < end:
        time.sleep(0.5)
    raw = (work / "result.xml").read_bytes()
    passed = verify(raw, os.environ["PV_MODE"], (work / "exit").read_text())
    (work / "junit.xml").write_bytes(raw)
    if not passed:
        diag = work / "diagnostic.txt"
        if diag.is_file():
            sys.stderr.write("E2E diagnostics (sanitized):\n" + diag.read_text(encoding="utf-8"))
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
