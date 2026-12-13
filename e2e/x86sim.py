"""Harness-side x86sim calls for the UI / ios row (iOS Simulator in x86sim on ubuntu-24.04).

ui-test-actions drives the app through its x86sim backend, including the pasteboard and
secure-field entry since v5.4.3 (ui-test-actions#130). The harness only installs, launches
and checks the foreground app on the preselected device before the session starts.
"""
import json
import os
import subprocess


class X86SimError(RuntimeError):
    pass


def _cli(*args, stdin=None, timeout=60):
    command = ["x86sim", "--phone", os.environ["PV_DEVICE"], *args]
    try:
        result = subprocess.run(command, input=stdin, capture_output=True, text=True,
                                timeout=timeout, check=True)
    except (OSError, subprocess.SubprocessError):
        # Arguments can hold synthetic secrets: report the operation only.
        raise X86SimError(f"x86sim {args[0]} failed") from None
    return result.stdout


def launch(app):
    _cli("launch", app, timeout=120)


def install(bundle):
    _cli("install", str(bundle), timeout=600)


def foreground(app):
    """True when APP is the front app and owns at least one accessibility element."""
    try:
        data = json.loads(_cli("snapshot", "--json", timeout=45))
    except (X86SimError, ValueError):
        return False
    front = data.get("front") or []
    return bool(front) and front[0] == app and any(
        isinstance(element, dict) and element.get("app") == app for element in data.get("elements") or ())
