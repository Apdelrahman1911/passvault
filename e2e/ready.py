"""The client additionally requires an actionable welcome control on every target."""
import json
import os
import subprocess
from pathlib import Path


def wait_for_welcome(ui):
    # The authenticated driver must see the packaged app on the active display.
    return ui.wait("ui_get_started", "button", enabled=True, timeout=60)


def ready():
    row = os.environ["PV_ROW"]
    if row == "android":
        activities = subprocess.check_output(["adb", "shell", "dumpsys", "activity", "activities"], text=True)
        return any("ResumedActivity" in line and os.environ["PV_APP"] + "/" in line
                   for line in activities.splitlines())
    if row == "ios":
        tree = subprocess.check_output([os.environ["AXE_BINARY"], "describe-ui", "--udid",
                                        os.environ["AXE_DEVICE"]], stderr=subprocess.DEVNULL)
        return bool(json.loads(tree)[0]["children"])
    return Path(os.environ["PV_LAUNCHER"]).is_file() and Path(os.environ["PV_WORK"], "profile").is_dir()


if __name__ == "__main__":
    raise SystemExit(0 if ready() else 1)
