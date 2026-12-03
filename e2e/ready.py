"""The client additionally requires an actionable welcome control on every target."""
import json
import os
import subprocess
from pathlib import Path


def focus_desktop_window(ui):
    if os.environ["PV_ROW"] in ("ios", "android"):
        return
    try:
        windows = ui.cmd("windows.list").get("windows") or []
    except Exception:
        return
    for window in windows:
        title = str(window.get("title") or window.get("name") or "")
        app = str(window.get("app") or window.get("owner") or "")
        if "passvault" in title.lower() or "passvault" in app.lower():
            wid = window.get("id")
            if wid is not None:
                try:
                    ui.cmd("windows.focus", id=wid)
                except Exception:
                    pass
            return


def wait_for_welcome(ui):
    # The authenticated driver must see the packaged app on the active display.
    focus_desktop_window(ui)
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
