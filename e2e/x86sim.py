"""Harness-side x86sim calls for the UI / ios row (iOS Simulator in x86sim on ubuntu-24.04).

ui-test-actions drives the app through its x86sim backend. That backend (v5.4.1) has no
pasteboard commands and, by design, refuses to type into secure fields. The harness fills
those two gaps on the same preselected device with the x86sim CLI the session uses:
`pbcopy`/`pbpaste` for the clipboard checks and `type --clear` into the native first
responder that the session focused. Values are synthetic CI data. They are never logged.
Tracked upstream: https://github.com/ui-test-actions/ui-test-actions/issues/130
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


def pbcopy(text):
    _cli("pbcopy", stdin=text)


def pbpaste():
    text = _cli("pbpaste")
    return text[:-1] if text.endswith("\n") else text


def type_focused(text):
    """Replace the focused field's content with TEXT as the software keyboard does."""
    if not text or text.startswith("-") or not text.isprintable():
        raise X86SimError("x86sim type needs printable text without a leading hyphen")
    _cli("type", text, "--clear", timeout=90)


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
