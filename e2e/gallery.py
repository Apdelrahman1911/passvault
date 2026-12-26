"""Walk every PassVault screen, capture sanitized screenshots and audit the AX layout.

The gallery is deliberately built from the same helpers as the smoke/full scenarios so
the Linux desktop, Windows desktop, Android emulator and x86sim iOS backends all drive
the packaged app through the same ui-test-actions v5.9.0 protocol. Only synthetic,
disposable records are created; screenshots are sanitized before they are written.
"""
import hashlib
import json
import os
import struct
import time
from pathlib import Path

from e2e.check_result import GALLERY_SCREENS
from e2e.launch import launch_session_app
from e2e.ready import focus_desktop_window, wait_for_welcome
from e2e.scenarios import (
    UI,
    create_login,
    desktop_dock_top,
    move_to_trash,
    open_credential_detail,
    open_trash,
    resolve,
    return_to_vault_home,
    role_matches,
    sanitized_png,
    strong_secret,
    tap_above_dock,
)
from e2e.selectors import labels

# The ui-test-actions ClientError lives in its runtime `agent` module, which is only on
# sys.path inside start_client; gallery.py never imports it at module load so the unit
# tests can run without the driver checkout.
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
INTERACTIVE_ROLES = ("button", "textbox", "radio", "switch")
DOCK_KEYS = (
    "ui_home",
    "action_settings",
    "ui_password_generator",
    "ui_add_credential",
    "ui_two_factor_codes",
)


def png_dimensions(raw):
    """Read the width and height from a PNG IHDR chunk."""
    if not isinstance(raw, (bytes, bytearray)) or len(raw) < 33 or not raw.startswith(PNG_SIGNATURE):
        raise ValueError("Invalid screenshot")
    if raw[12:16] != b"IHDR" or int.from_bytes(raw[8:12], "big") != 13:
        raise ValueError("Invalid screenshot")
    return struct.unpack(">II", raw[16:24])


def _interactive_role(node):
    for role in INTERACTIVE_ROLES:
        if role_matches(node, role):
            return role
    raw = str(node.get("canonical_role") or node.get("role") or "").strip().lower()
    if raw in {"switch", "toggle switch", "axswitch", "xcuielementtypeswitch"}:
        return "switch"
    return None


def _bounds(node):
    bounds = node.get("bounds")
    if not isinstance(bounds, dict) or not bounds:
        return None
    try:
        return (
            float(bounds.get("x", 0)),
            float(bounds.get("y", 0)),
            float(bounds.get("width", 0)),
            float(bounds.get("height", 0)),
        )
    except (TypeError, ValueError):
        return None


def _viewport(ui):
    viewport = (getattr(ui, "last_snapshot", {}) or {}).get("viewport") or {}
    width = viewport.get("width", viewport.get("w"))
    height = viewport.get("height", viewport.get("h"))
    try:
        return (float(width), float(height)) if width is not None and height is not None else (None, None)
    except (TypeError, ValueError):
        return None, None


DOCK_TAGS = frozenset({
    "nav.vault",
    "nav.generator",
    "vault.create",
    "nav.twoFactor",
    "nav.settings",
})


def _dock_ids(ui, nodes, dock_top):
    ids = set()
    by_id = {node["id"]: node for node in nodes if node.get("id") is not None}
    language = getattr(ui, "language", "en")
    dock_labels = {
        labels(language).get(key) for key in DOCK_KEYS
    }
    dock_labels.discard(None)

    def in_dock(bounds):
        return bool(bounds and bounds[1] > 200 and dock_top
                    and abs(bounds[1] - dock_top) <= 96)

    children_by_parent = {}
    for node in nodes:
        pid = node.get("parent_id")
        if pid is not None:
            children_by_parent.setdefault(pid, []).append(node)

    def mark_with_family(node):
        cur = node
        seen = set()
        while cur and cur.get("id") is not None and cur["id"] not in seen:
            seen.add(cur["id"])
            bounds = _bounds(cur)
            if bounds and not in_dock(bounds):
                break
            ids.add(cur["id"])
            cur = by_id.get(cur.get("parent_id"))
        stack = [node]
        while stack:
            item = stack.pop()
            item_id = item.get("id")
            if item_id is None:
                continue
            for child in children_by_parent.get(item_id, ()):
                cid = child.get("id")
                if cid is None or cid in ids:
                    continue
                cbounds = _bounds(child)
                if cbounds and not in_dock(cbounds):
                    continue
                ids.add(cid)
                stack.append(child)

    for node in nodes:
        bounds = _bounds(node)
        if not in_dock(bounds):
            continue
        rid = (node.get("resource_id") or "").split(":id/")[-1]
        aid = node.get("accessibility_id") or ""
        values = (node.get("name"), node.get("label"), node.get("text"), node.get("value"))
        if rid in DOCK_TAGS or aid in DOCK_TAGS or any(
            value == label for value in values for label in dock_labels
        ):
            mark_with_family(node)
    for key in DOCK_KEYS:
        node = resolve(nodes, key, language, "button", unique=False)
        if node and node.get("id") is not None and in_dock(_bounds(node)):
            mark_with_family(node)
    return ids


def _bottom_dock_top(ui, nodes, viewport_height):
    """Return the bottom-dock top only when the dock controls actually form a bottom row.

    A single content button such as the empty-state "Add credential" call to action must
    not turn the whole page into dock-occluded content.  Dock controls share one row, so
    cluster matching y positions and prefer the most populated lower-screen cluster.
    """
    ys = []
    for key in DOCK_KEYS:
        node = resolve(nodes, key, getattr(ui, "language", "en"), "button", unique=False)
        bounds = (node or {}).get("bounds") or {}
        y = bounds.get("y")
        if isinstance(y, (int, float)) and y > 200:
            ys.append(float(y))
    top = desktop_dock_top(ui)
    if top and not any(abs(y - top) <= 1 for y in ys):
        ys.append(float(top))
    if viewport_height:
        ys = [y for y in ys if y >= viewport_height * 0.55]
    clusters = {}
    for y in ys:
        clusters.setdefault(round(y / 8), []).append(y)
    valid = [cluster for cluster in clusters.values() if len(cluster) >= 2]
    if not valid:
        return 0
    cluster = max(valid, key=lambda values: (len(values), max(values)))
    return int(min(cluster))


def audit_screen(ui, screen_id, png=None, *, ltr_back_x=None):
    """Inspect the current AX tree for clipping, zero-size controls and RTL mirroring.

    The result deliberately contains geometry and roles only; never node names, values,
    labels or ids, because a screen can contain synthetic credential text.
    """
    nodes = ui.nodes()
    viewport_width, viewport_height = _viewport(ui)
    dock_top = _bottom_dock_top(ui, nodes, viewport_height)
    width = height = None
    if png is not None:
        raw = Path(png).read_bytes() if isinstance(png, (str, os.PathLike)) else png
        width, height = png_dimensions(raw)

    result = {
        "screen": screen_id,
        "width": width,
        "height": height,
        "viewport": {
            "width": int(viewport_width) if viewport_width is not None else None,
            "height": int(viewport_height) if viewport_height is not None else None,
        },
        "node_count": len(nodes),
        "interactive_count": 0,
        "dock_top": int(dock_top) if dock_top else None,
        "issues": [],
        "warnings": [],
    }
    has_explicit_viewport = viewport_width is not None and viewport_height is not None
    if not has_explicit_viewport:
        result["warnings"].append({"kind": "missing_viewport"})
        if width and height:
            viewport_width, viewport_height = float(width), float(height)
    if not dock_top and os.environ.get("PV_ROW") in ("android", "ios") and any(
            resolve(nodes, key, getattr(ui, "language", "en"), "button", unique=False)
            for key in DOCK_KEYS):
        result["warnings"].append({"kind": "missing_bottom_dock"})

    dock_ids = _dock_ids(ui, nodes, dock_top) if dock_top else set()
    for node in nodes:
        if node.get("visible") is False or node.get("offscreen") is True:
            continue
        if node.get("enabled") is False:
            continue
        role = _interactive_role(node)
        if role is None:
            continue
        result["interactive_count"] += 1
        bounds = _bounds(node)
        if bounds is None:
            result["warnings"].append({"kind": "missing_bounds", "role": role})
            continue
        x, y, node_width, node_height = bounds
        geometry = {
            "x": round(x, 1), "y": round(y, 1),
            "width": round(node_width, 1), "height": round(node_height, 1),
        }
        if node_width <= 0 or node_height <= 0:
            result["issues"].append({
                "kind": "zero_size", "role": role, "bounds": geometry,
            })
            continue
        if has_explicit_viewport and viewport_width and viewport_height and (
            x < -0.5 or y < -0.5
            or x + node_width > viewport_width + 0.5
            or y + node_height > viewport_height + 0.5
        ):
            result["issues"].append({
                "kind": "outside_viewport", "role": role, "bounds": geometry,
                "viewport": {
                    "width": int(viewport_width), "height": int(viewport_height),
                },
            })
        if dock_top and node.get("id") not in dock_ids:
            center_y = y + node_height / 2.0
            if center_y >= dock_top:
                result["issues"].append({
                    "kind": "dock_occluded", "role": role, "bounds": geometry,
                    "center_y": round(center_y, 1), "dock_top": int(dock_top),
                })

    if screen_id.endswith("-settings-arabic-rtl"):
        midpoint = (viewport_width or width or 0) / 2.0
        rtl = {
            "checked": True,
            "ok": False,
            "midpoint": round(midpoint, 1),
            "ltr_back_x": ltr_back_x,
        }
        back = resolve(nodes, "ui_go_back", getattr(ui, "language", "en"), "button", unique=False)
        back_bounds = _bounds(back) if back else None
        if back is None or back_bounds is None:
            result["issues"].append({"kind": "rtl_back_missing"})
        else:
            back_x = back_bounds[0]
            rtl["back_x"] = round(back_x, 1)
            rtl["right_half"] = bool(midpoint and back_x >= midpoint)
            rtl["mirrored"] = bool(
                rtl["right_half"] and (ltr_back_x is None or back_x > ltr_back_x))
            rtl["ok"] = rtl["mirrored"]
            if not rtl["ok"]:
                result["issues"].append({
                    "kind": "rtl_not_mirrored",
                    "back_x": round(back_x, 1),
                    "midpoint": round(midpoint, 1),
                    "ltr_back_x": ltr_back_x,
                })
        result["rtl"] = rtl
    return result


class GalleryAudit:
    """Collect per-screen findings and write the gallery audit next to evidence.json."""

    def __init__(self, work):
        self.path = Path(work) / "gallery_audit.json"
        self.platform = os.environ.get("PV_ROW", "unknown")
        self.screens = []
        self.skipped = []

    def record(self, finding):
        self.screens = [item for item in self.screens if item.get("screen") != finding["screen"]]
        self.screens.append(finding)
        self.write()

    def skip(self, checkpoint, screen, reason="skipped_not_present"):
        self.skipped = [item for item in self.skipped if item.get("screen") != screen]
        self.skipped.append({"checkpoint": checkpoint, "screen": screen, "reason": reason})
        self.write()

    def summary(self):
        kinds = {}
        warnings = 0
        warning_kinds = {}
        issues = 0
        for item in self.screens:
            issues += len(item.get("issues") or ())
            warnings += len(item.get("warnings") or ())
            for issue in item.get("issues") or ():
                kinds[issue["kind"]] = kinds.get(issue["kind"], 0) + 1
            for warning in item.get("warnings") or ():
                warning_kinds[warning["kind"]] = warning_kinds.get(warning["kind"], 0) + 1
        return {
            "screens": len(self.screens),
            "issues": issues,
            "warnings": warnings,
            "skipped": len(self.skipped),
            "issue_kinds": dict(sorted(kinds.items())),
            "warning_kinds": dict(sorted(warning_kinds.items())),
        }

    def write(self):
        data = {
            "schema": 1,
            "mode": "gallery",
            "platform": self.platform,
            "commit": os.environ.get("GITHUB_SHA", ""),
            "screens": sorted(self.screens, key=lambda item: item["screen"]),
            "skipped": sorted(self.skipped, key=lambda item: item["screen"]),
            "summary": self.summary(),
        }
        tmp = self.path.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        tmp.replace(self.path)


def _capture_png(ui):
    for attempt in range(2):
        try:
            ui.cmd("screenshot.capture", wait_stable_ms=250, timeout_ms=3500)
            return sanitized_png(ui.client.fetch("/v2/screenshot/latest", retries=0, timeout=5))
        except Exception:
            if attempt:
                raise
            time.sleep(0.4)


def capture(ui, evidence, screenshots, audit, screen_id, *, ltr_back_x=None):
    if screen_id not in GALLERY_SCREENS:
        raise ValueError(f"Unregistered gallery screen: {screen_id}")
    png = _capture_png(ui)
    (Path(screenshots) / f"{screen_id}.png").write_bytes(png)
    evidence.screens.add(screen_id)
    try:
        finding = audit_screen(ui, screen_id, png=png, ltr_back_x=ltr_back_x)
    except Exception:
        # A screenshot is still useful evidence when a transient snapshot fails; record the
        # missing audit explicitly rather than discarding an otherwise valid screen.
        finding = {
            "screen": screen_id, "width": None, "height": None,
            "viewport": {"width": None, "height": None},
            "node_count": 0, "interactive_count": 0,
            "issues": [], "warnings": [{"kind": "audit_failed"}],
        }
    finding["_digest"] = hashlib.sha256(png).hexdigest()
    audit.record({k: v for k, v in finding.items() if not k.startswith("_")})
    return finding


def _dismiss_keyboard(ui):
    try:
        ui.dismiss_mobile_keyboard()
    except Exception:
        pass


def _to_home_from_detail(ui):
    ui.click("action_back")
    if os.environ["PV_ROW"] in ("android", "ios"):
        if not ui.optional("ui_search_credentials", role="button", timeout=4):
            if resolve(ui.nodes(), "ui_edit_credential", ui.language, "button", unique=False):
                ui.click("action_back")
    ui.wait("ui_search_credentials", "button")


def _wait_settings_root(ui):
    # Waiting for items that only exist on the settings root prevents a returning
    # security/appearance/data page title from being mistaken for the root transition.
    ui.wait("ui_security_settings", unique=False)
    ui.wait("ui_backup", unique=False)


def _scroll_up_page(ui, steps=1):
    for _ in range(steps):
        try:
            if os.environ["PV_ROW"] == "ios":
                vp = ui.last_snapshot.get("viewport") or {}
                vp_w = vp.get("width") or 390
                vp_h = vp.get("height") or 844
                ui.cmd(
                    "pointer.drag",
                    x=int(vp_w // 2),
                    y=int(vp_h * 0.28),
                    end_x=int(vp_w // 2),
                    end_y=int(vp_h * 0.78),
                    duration_ms=700,
                )
            else:
                ui.cmd("element.scroll", direction="up", distance=0.85)
        except Exception:
            break
        time.sleep(0.35)


def _scroll_top(ui, steps=2):
    if os.environ.get("PV_ROW") == "ios":
        _scroll_up_page(ui, steps)
        return
    for _ in range(steps):
        try:
            ui.cmd("element.scroll", direction="up", distance=1.0)
            time.sleep(0.3)
        except Exception:
            break


def _open_appearance(ui):
    """Open Appearance & Language via the unique App language row (avoids ambiguous Appearance header)."""
    for _ in range(3):
        if os.environ["PV_ROW"] in ("android", "ios"):
            tap_above_dock(ui, "ui_app_language")
        else:
            ui.click("ui_app_language")
        if ui.optional("ui_main_color", unique=False, timeout=6):
            return
        ui.diag.append("retry=ui_app_language reason=no_navigation")
    ui.wait("ui_main_color", unique=False)


def _scroll_down_page(ui, steps=1):
    for _ in range(steps):
        try:
            if os.environ["PV_ROW"] == "ios":
                vp = ui.last_snapshot.get("viewport") or {}
                vp_w = vp.get("width") or 390
                vp_h = vp.get("height") or 844
                ui.cmd(
                    "pointer.drag",
                    x=int(vp_w // 2),
                    y=int(vp_h * 0.72),
                    end_x=int(vp_w // 2),
                    end_y=int(vp_h * 0.28),
                    duration_ms=700,
                )
            else:
                ui.cmd("element.scroll", direction="down", distance=0.6)
        except Exception:
            break
        time.sleep(0.35)


def _scroll_for_settings_button(ui, key, max_scrolls=4):
    """Find a lower Settings action button, scrolling down on phones if it is below the fold."""
    if ui.optional(key, role="button", timeout=3):
        return True
    if os.environ["PV_ROW"] in ("android", "ios"):
        for _ in range(max_scrolls):
            _scroll_down_page(ui, 1)
            if ui.optional(key, role="button", timeout=3):
                return True
    return False


def _capture_expansion_panel(ui, evidence, screenshots, audit, checkpoint, button_key, screen_id):
    """Open an ExpansionPanel overlay dialog, capture it, and close it cleanly."""
    if not _scroll_for_settings_button(ui, button_key, max_scrolls=5):
        audit.skip(checkpoint, screen_id)
        return False
    if os.environ["PV_ROW"] in ("android", "ios"):
        tap_above_dock(ui, button_key)
    else:
        ui.click(button_key)
    if not ui.optional("action_close", role="button", timeout=6):
        audit.skip(checkpoint, screen_id, reason="panel_did_not_open")
        return False
    capture(ui, evidence, screenshots, audit, screen_id)
    ui.click("action_close")
    ui.wait_absent("action_close", literal=False)
    return True


def _wait_text(ui, needle, timeout=12):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for node in ui.nodes():
            for value in (node.get("name"), node.get("label"), node.get("text"), node.get("value")):
                if isinstance(value, str) and needle in value:
                    return node
        time.sleep(0.25)
    raise TimeoutError(f"Required UI text missing: {needle}")


def _select_health_tab(ui, key):
    """Select a health tab, dragging the horizontal selector on phone layouts."""
    if os.environ["PV_ROW"] in ("android", "ios") and not resolve(
            ui.nodes(), key, ui.language, "tab"):
        vp = ui.last_snapshot.get("viewport") or {}
        vp_w = vp.get("width") or 360
        tab_y = None
        for probe_key in ("health_tab_duplicates", "health_tab_weak", "health_tab_old", "health_tab_overview"):
            probe = resolve(ui.last_nodes, probe_key, ui.language, "tab", unique=False)
            bounds = (probe or {}).get("bounds") or {}
            if (bounds.get("height") or 0) > 0:
                tab_y = int(bounds["y"] + bounds["height"] // 2)
                break
        if tab_y is not None:
            from_x, to_x = (
                (int(vp_w * 0.85), int(vp_w * 0.15))
                if key == "health_tab_old" else (int(vp_w * 0.15), int(vp_w * 0.85))
            )
            for _ in range(3):
                try:
                    ui.cmd("pointer.drag", x=from_x, y=tab_y, end_x=to_x, end_y=tab_y, duration_ms=250)
                except Exception:
                    break
                time.sleep(0.3)
                if resolve(ui.nodes(), key, ui.language, "tab"):
                    break
    ui.click(key, role="tab")


def _open_health(ui):
    for _ in range(3):
        if os.environ["PV_ROW"] == "ios":
            tap_above_dock(ui, "ui_open_password_health")
        else:
            ui.click("ui_open_password_health")
        if ui.optional("health_tab_weak", role="tab", enabled=True, timeout=5):
            return
        ui.diag.append("retry=ui_open_password_health reason=no_navigation")
    raise TimeoutError("Required UI state missing: password health")


def _switch_to_english(ui):
    if os.environ["PV_ROW"] == "ios":
        tap_above_dock(ui, "ui_language_english", role="radio")
    else:
        ui.click("ui_language_english", role="radio")
    for _ in range(2):
        ui.language = "en"
        if ui.optional("ui_app_language", timeout=6):
            break
        ui.language = "ar"
        if not ui.optional("ui_language_english", role="radio", enabled=True, timeout=4):
            break
        ui.diag.append("retry=ui_language_english reason=still_arabic")
        if os.environ["PV_ROW"] == "ios":
            tap_above_dock(ui, "ui_language_english", role="radio")
        else:
            ui.click("ui_language_english", role="radio")
    ui.language = "en"
    ui.wait("ui_app_language")


def _switch_to_arabic(ui):
    if os.environ["PV_ROW"] == "ios":
        tap_above_dock(ui, "ui_language_arabic", role="radio")
    else:
        ui.click("ui_language_arabic", role="radio")
    for _ in range(2):
        ui.language = "ar"
        if ui.optional("ui_go_back", role="button"):
            break
        ui.language = "en"
        if not ui.optional("ui_language_arabic", role="radio", enabled=True, timeout=4):
            break
        ui.diag.append("retry=ui_language_arabic reason=still_english")
        if os.environ["PV_ROW"] == "ios":
            tap_above_dock(ui, "ui_language_arabic", role="radio")
        else:
            ui.click("ui_language_arabic", role="radio")
    ui.language = "ar"


def _multi_vault(ui, evidence, screenshots, audit):
    """Create and switch to a second vault, or record the platform skip cleanly."""
    if not ui.optional("item_vault_create", role="button", timeout=5):
        audit.skip("lock-and-multivault", "59-multi-vault-create")
        audit.skip("lock-and-multivault", "60-multi-vault-switched")
        return False
    second_name = "Synthetic test vault"
    second_password = strong_secret()
    ui.click("item_vault_create")
    ui.wait("item_vault_name", "textbox")
    capture(ui, evidence, screenshots, audit, "59-multi-vault-create")
    ui.fill("item_vault_name", second_name)
    ui.fill("ui_password", second_password)
    ui.click("item_vault_create")
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline and resolve(
            ui.nodes(), "action_cancel", ui.language, "button"):
        time.sleep(0.25)
    for attempt in range(2):
        ui.click("workspace_unlocked", role=None)
        if ui.optional(second_name, role=None, literal=True, unique=False):
            break
        if attempt == 0:
            time.sleep(0.5)
    ui.click(second_name, role=None, literal=True, unique=False)
    ui.click("exp_confirm")
    if os.environ["PV_ROW"] == "linux":
        time.sleep(0.4)
        if resolve(ui.nodes(), "exp_confirm", ui.language, "button", unique=False):
            ui.click("exp_confirm")
    ui.wait("ui_master_password", "textbox")
    ui.fill("ui_master_password", second_password)
    ui.click("ui_unlock_vault")
    ui.wait("ui_add_credential", "button")
    ui.wait("empty_state_vault_title", unique=False)
    capture(ui, evidence, screenshots, audit, "60-multi-vault-switched")
    return True


def exercise_gallery(client, evidence, screenshots, diag=None):
    """Drive the ordered 60-screen visual walkthrough and write gallery_audit.json."""
    screenshots = Path(screenshots)
    ui = UI(client, diag=diag)
    audit = GalleryAudit(screenshots.parent)
    master = strong_secret()
    password = strong_secret()
    title = "Test login " + os.urandom(4).hex()
    note_title = "Synthetic note " + os.urandom(3).hex()
    username = "tester@example.invalid"

    def shot(screen_id, **options):
        return capture(ui, evidence, screenshots, audit, screen_id, **options)

    try:
        evidence.begin("onboarding")
        launch_session_app(ui)
        wait_for_welcome(ui)
        shot("01-welcome")
        focus_desktop_window(ui)
        ui.click("ui_get_started")
        if os.environ["PV_ROW"] == "linux":
            time.sleep(0.5)
            welcome = resolve(ui.nodes(), "ui_get_started", ui.language, "button")
            if welcome and welcome.get("enabled") is True:
                ui.click("ui_get_started")
        ui.wait("ui_master_password", "textbox")
        if os.environ["PV_ROW"] == "ios":
            time.sleep(0.6)
        _dismiss_keyboard(ui)
        time.sleep(0.35)
        if os.environ["PV_ROW"] == "ios":
            _dismiss_keyboard(ui)
            time.sleep(0.35)
        shot("02-onboarding-create-vault")
        ui.fill("ui_master_password", "x")
        ui.wait("ui_continue", "button", enabled=False)
        ui.fill("ui_master_password", master)
        if not resolve(ui.nodes(), "ui_confirm_master_password", ui.language):
            ui.click("ui_continue")
        if not ui.optional("ui_confirm_master_password"):
            pending = resolve(ui.nodes(), "ui_continue", ui.language, "button")
            if pending and pending.get("enabled") is True:
                ui.click("ui_continue")
        ui.wait("ui_confirm_master_password")
        if os.environ["PV_ROW"] == "ios":
            time.sleep(0.6)
        _dismiss_keyboard(ui)
        time.sleep(0.35)
        if os.environ["PV_ROW"] == "ios":
            _dismiss_keyboard(ui)
            time.sleep(0.35)
        shot("03-onboarding-confirm-password")
        ui.fill("ui_confirm_password", master + "x")
        ui.wait("ui_create_encrypted_vault", "button", enabled=False)
        ui.fill("ui_confirm_password", master)
        ui.click("ui_create_encrypted_vault")
        deadline = time.monotonic() + 30
        retried = False
        captured_security_overview = False
        while time.monotonic() < deadline:
            nodes = ui.nodes()
            if resolve(nodes, "ui_add_credential", ui.language, "button"):
                break
            if resolve(nodes, "ui_security_overview", ui.language):
                if not captured_security_overview:
                    _dismiss_keyboard(ui)
                    shot("04-onboarding-security-overview")
                    captured_security_overview = True
                ui.click("ui_continue")
                break
            if not retried and time.monotonic() > deadline - 26:
                pending = resolve(nodes, "ui_create_encrypted_vault", ui.language, "button")
                if pending and pending.get("enabled") is True:
                    retried = True
                    if os.environ["PV_ROW"] in ("android", "ios"):
                        try:
                            ui.cmd("element.scroll", direction="down", distance=0.5)
                            time.sleep(0.3)
                        except Exception:
                            pass
                    ui.click("ui_create_encrypted_vault")
                    continue
            time.sleep(0.25)
        if not captured_security_overview:
            audit.skip("onboarding", "04-onboarding-security-overview")
        ui.wait("ui_add_credential", "button")
        ui.wait("empty_state_vault_title", unique=False)
        shot("05-vault-empty")
        evidence.finish()

        evidence.begin("vault-empty-and-create")
        ui.click("ui_add_credential")
        ui.wait("ui_title", "textbox")
        _dismiss_keyboard(ui)
        login_form = shot("06-credential-create-form")
        # Create a typed item (Secure Note) to verify typed creation + detail routes.
        if ui.optional("workspace_type_login", role="button", timeout=4):
            ui.click("workspace_type_login")
            if ui.optional("workspace_type_note", role=None, timeout=5, unique=False):
                time.sleep(0.35)
                dropdown_open = shot("61-item-type-dropdown-open")
                if login_form.get("_digest") and dropdown_open.get("_digest") == login_form.get("_digest"):
                    raise AssertionError(
                        "61-item-type-dropdown-open PNG matched 06-credential-create-form "
                        "(native dropdown menu was not composited to framebuffer)"
                    )
                ui.click("workspace_type_note", role=None, unique=False)
                ui.wait("workspace_type_note", role="button", unique=False)
                ui.wait_absent("ui_username", literal=False)
                ui.wait("ui_title", "textbox")
                time.sleep(0.45)
                _dismiss_keyboard(ui)
                note_form = shot("07-typed-item-create-form")
                if login_form.get("_digest") and note_form.get("_digest") in (
                    login_form.get("_digest"),
                    dropdown_open.get("_digest"),
                ):
                    raise AssertionError(
                        "07-typed-item-create-form PNG matched 06-credential-create-form or 61-item-type-dropdown-open "
                        "(dropdown dismissal redraw freeze)"
                    )
                if os.environ["PV_ROW"] in ("android", "ios") and not ui.optional(
                    "item_expiry_toggle", role="switch", timeout=1, unique=False,
                ):
                    _scroll_down_page(ui, 1)
                if ui.optional("item_expiry_toggle", role="switch", timeout=4, unique=False):
                    ui.click("item_expiry_toggle", role="switch", unique=False)
                    time.sleep(0.35)
                    if os.environ["PV_ROW"] in ("android", "ios"):
                        _scroll_down_page(ui, 1)
                    shot("62-typed-item-expiry-picker")
                    ui.click("item_expiry_toggle", role="switch", unique=False)
                    time.sleep(0.25)
                else:
                    audit.skip("vault-empty-and-create", "62-typed-item-expiry-picker")
                if os.environ["PV_ROW"] in ("android", "ios"):
                    _scroll_up_page(ui, 2)
                ui.fill("ui_title", note_title)
                ui.click("action_save")
                ui.wait("ui_edit_credential", "button")
                shot("08-typed-item-detail")
                _to_home_from_detail(ui)
                ui.click("ui_add_credential")
                ui.wait("ui_title", "textbox")
            else:
                audit.skip("vault-empty-and-create", "61-item-type-dropdown-open")
                audit.skip("vault-empty-and-create", "07-typed-item-create-form")
                audit.skip("vault-empty-and-create", "62-typed-item-expiry-picker")
                audit.skip("vault-empty-and-create", "08-typed-item-detail")
        else:
            audit.skip("vault-empty-and-create", "61-item-type-dropdown-open")
            audit.skip("vault-empty-and-create", "07-typed-item-create-form")
            audit.skip("vault-empty-and-create", "62-typed-item-expiry-picker")
            audit.skip("vault-empty-and-create", "08-typed-item-detail")
        ui.fill("ui_title", title)
        ui.fill("ui_username", username)
        ui.fill("ui_password_optional", password)
        ui.click("action_save")
        ui.wait("ui_edit_credential", "button")
        ui.wait(username, literal=True, unique=False)
        _to_home_from_detail(ui)
        ui.wait(title, literal=True, unique=False)
        shot("09-vault-home-populated")
        evidence.finish()

        evidence.begin("credential-detail-edit")
        open_credential_detail(ui, title, username)
        shot("10-credential-detail")
        ui.click("ui_edit_credential")
        ui.wait("action_save", "button")
        ui.wait("ui_title", "textbox")
        _dismiss_keyboard(ui)
        shot("11-credential-edit")
        # Capture Add Custom Field dialog.
        if _scroll_for_settings_button(ui, "ui_add_custom_field", max_scrolls=4):
            ui.click("ui_add_custom_field")
            if ui.optional("ui_field_name", role="textbox", timeout=5):
                _dismiss_keyboard(ui)
                shot("12-add-custom-field-dialog")
                ui.click("action_cancel")
                ui.wait_absent("ui_field_name", literal=False)
            else:
                audit.skip("credential-detail-edit", "12-add-custom-field-dialog")
        else:
            audit.skip("credential-detail-edit", "12-add-custom-field-dialog")
        # Add synthetic RFC 6238 TOTP secret, also triggering Discard Changes dialog before saving.
        for _ in range(3):
            if resolve(ui.nodes(), "ui_totp_setup_key_or_uri", ui.language, "textbox", unique=False):
                break
            _scroll_down_page(ui, 1)
        ui.fill("ui_totp_setup_key_or_uri", "JBSWY3DPEHPK3PXP")
        _dismiss_keyboard(ui)
        ui.click("action_back")
        if ui.optional("ui_discard_changes", timeout=5, unique=False):
            shot("13-discard-changes-dialog")
            ui.click("ui_keep_editing")
            ui.wait_absent("ui_discard_changes", literal=False)
        else:
            audit.skip("credential-detail-edit", "13-discard-changes-dialog")
            if resolve(ui.nodes(), "ui_edit_credential", ui.language, "button", unique=False):
                ui.click("ui_edit_credential")
                ui.wait("ui_title", "textbox")
                for _ in range(3):
                    if resolve(ui.nodes(), "ui_totp_setup_key_or_uri", ui.language, "textbox", unique=False):
                        break
                    _scroll_down_page(ui, 1)
                ui.fill("ui_totp_setup_key_or_uri", "JBSWY3DPEHPK3PXP")
        ui.click("action_save")
        if os.environ["PV_ROW"] in ("android", "ios"):
            time.sleep(1.2)
            nodes = ui.nodes()
            pending_save = resolve(nodes, "action_save", ui.language, "button", unique=False)
            if pending_save and pending_save.get("enabled") is True and not resolve(nodes, "ui_totp_code", ui.language, unique=False):
                try:
                    ui.click("action_save")
                except TimeoutError:
                    pass
        ui.wait("ui_edit_credential", "button")
        ui.wait("ui_totp_code", unique=False)
        if ui.optional("ui_show_value", role="button", substitution="ui_password", timeout=3, unique=False):
            ui.click("ui_show_value", substitution="ui_password", unique=False)
            time.sleep(0.3)
        shot("14-credential-detail-totp")
        # Capture Move-to-trash / Delete credential confirmation dialog.
        if ui.optional("ui_delete_credential", role="button", timeout=4, unique=False):
            ui.click("ui_delete_credential", unique=False)
            if ui.optional("action_cancel", role="button", timeout=5):
                shot("15-delete-credential-dialog")
                ui.click("action_cancel")
                ui.wait_absent("action_cancel", literal=False)
            else:
                audit.skip("credential-detail-edit", "15-delete-credential-dialog")
        else:
            audit.skip("credential-detail-edit", "15-delete-credential-dialog")
        _to_home_from_detail(ui)
        evidence.finish()

        evidence.begin("search-favorites-folders")
        ui.click("action_favorite", unique=False)
        ui.wait("action_unfavorite", "button", unique=False)
        ui.click("nav_favorites")
        ui.wait("action_unfavorite", "button", unique=False)
        shot("16-favorites-filtered")
        ui.click("ui_all", role=None)
        ui.wait(title, literal=True, unique=False)
        ui.click("ui_search_credentials")
        ui.fill("ui_search_credentials", title)
        ui.wait(title, role="button", literal=True, unique=False)
        _dismiss_keyboard(ui)
        shot("17-search-results")
        ui.fill("ui_search_credentials", "zzzz-no-match-9999")
        time.sleep(0.4)
        _dismiss_keyboard(ui)
        shot("18-search-no-results")
        ui.click("ui_close_search")
        return_to_vault_home(ui)
        ui.wait("ui_search_credentials", "button")
        ui.click("ui_new_folder")
        ui.wait("ui_folder_name", "textbox")
        _dismiss_keyboard(ui)
        shot("19-new-folder-dialog")
        folder = "Folder " + os.urandom(2).hex()
        ui.fill("ui_folder_name", folder)
        ui.click("action_create")
        ui.click(folder, role=None, literal=True)
        ui.wait("ui_delete_folder")
        shot("20-folders-view")
        ui.click("ui_delete_folder")
        if ui.optional("action_cancel", role="button", timeout=5):
            shot("21-delete-folder-dialog")
            ui.click("action_cancel")
            ui.wait_absent("action_cancel", literal=False)
        else:
            audit.skip("search-favorites-folders", "21-delete-folder-dialog")
        if os.environ["PV_ROW"] in ("android", "ios"):
            if ui.optional("ui_all_folders", role=None):
                ui.click("ui_all_folders", role=None)
            else:
                ui.click("ui_clear_filters")
        else:
            ui.click("ui_all_items", role=None)
        ui.wait(title, literal=True, unique=False)
        # Capture 2FA / TOTP codes hub populated with live verification code.
        ui.click("ui_two_factor_codes")
        ui.wait(title, literal=True, unique=False)
        shot("22-two-factor-codes")
        return_to_vault_home(ui)
        ui.wait("ui_search_credentials", "button")
        evidence.finish()

        evidence.begin("generator-and-health-tabs")
        return_to_vault_home(ui)
        health_titles = ["Synthetic weak A", "Synthetic weak B"]
        for fixture in health_titles:
            create_login(ui, fixture, "health@example.invalid", "weak")
            _to_home_from_detail(ui)
            ui.wait("ui_search_credentials", "button")
        ui.click("ui_password_generator")
        ui.click("ui_password", role="tab")
        ui.click("ui_new")
        ui.wait("ui_uppercase_a_z")
        _scroll_top(ui, steps=2)
        shot("23-generator-password")
        ui.click("ui_passphrase", role="tab")
        ui.wait("ui_word_separator", unique=False)
        _scroll_top(ui, steps=2)
        shot("24-generator-passphrase")
        ui.click("ui_username", role="tab")
        ui.wait("exp_generate", role="button")
        shot("25-generator-username")
        ui.click("ui_password", role="tab")
        _open_health(ui)
        ui.click("health_tab_overview", role="tab")
        ui.wait("ui_password_health", unique=False)
        shot("26-health-overview")
        ui.click("health_tab_weak", role="tab")
        for fixture in health_titles:
            ui.wait(fixture, literal=True, unique=False)
        shot("27-health-weak")
        ui.click("health_tab_duplicates", role="tab")
        for fixture in health_titles:
            ui.wait(fixture, literal=True, unique=False)
        shot("28-health-duplicates")
        if ui.optional("ui_review", role="button", timeout=4, unique=False):
            ui.click("ui_review", unique=False)
            if ui.optional("action_close", role="button", timeout=5):
                shot("29-health-duplicate-dialog")
                ui.click("action_close")
                ui.wait_absent("action_close", literal=False)
            else:
                audit.skip("generator-and-health-tabs", "29-health-duplicate-dialog")
        else:
            audit.skip("generator-and-health-tabs", "29-health-duplicate-dialog")
        _select_health_tab(ui, "health_tab_old")
        ui.optional("ui_no_old_passwords_found", timeout=5, unique=False)
        shot("30-health-old")
        ui.click("action_back")
        return_to_vault_home(ui)
        ui.wait("ui_search_credentials", "button")
        evidence.finish()

        evidence.begin("settings-themes-rtl")
        ui.click("action_settings")
        _wait_settings_root(ui)
        _scroll_top(ui)
        shot("31-settings-main")
        if _scroll_for_settings_button(ui, "ui_vault_info", max_scrolls=4):
            if os.environ["PV_ROW"] in ("android", "ios"):
                tap_above_dock(ui, "ui_vault_info")
            else:
                ui.click("ui_vault_info")
            if ui.optional("ui_ok", role="button", timeout=5):
                shot("32-settings-vault-info-dialog")
                ui.click("ui_ok")
                ui.wait_absent("ui_ok", literal=False)
            else:
                audit.skip("settings-themes-rtl", "32-settings-vault-info-dialog")
        else:
            audit.skip("settings-themes-rtl", "32-settings-vault-info-dialog")
        _scroll_top(ui)
        _open_appearance(ui)
        ui.click("ui_light", role="radio")
        time.sleep(0.4)
        _scroll_top(ui, steps=2)
        shot("33-settings-appearance-light")
        ui.click("ui_dark", role="radio")
        time.sleep(0.4)
        _scroll_top(ui, steps=2)
        shot("34-settings-appearance-dark")
        # Capture Vault home in Dark theme.
        ui.click("ui_go_back")
        _wait_settings_root(ui)
        return_to_vault_home(ui)
        ui.wait("ui_search_credentials", "button")
        shot("35-vault-home-dark")
        ui.click("action_settings")
        _wait_settings_root(ui)
        _open_appearance(ui)
        before = ui.wait("ui_go_back", "button")["bounds"]["x"]
        _switch_to_arabic(ui)
        after = ui.wait("ui_go_back", "button")["bounds"]["x"]
        if after <= before:
            raise AssertionError("Back control did not mirror")
        _scroll_top(ui, steps=2)
        time.sleep(0.3)
        shot("36-settings-arabic-rtl", ltr_back_x=before)
        # Capture Vault home in Arabic RTL.
        ui.click("ui_go_back")
        _wait_settings_root(ui)
        return_to_vault_home(ui)
        ui.wait("ui_search_credentials", "button")
        shot("37-vault-home-arabic-rtl")
        ui.click("action_settings")
        _wait_settings_root(ui)
        _open_appearance(ui)
        _switch_to_english(ui)
        ui.click("ui_light", role="radio")
        time.sleep(0.3)
        ui.click("ui_go_back")
        _wait_settings_root(ui)
        evidence.finish()

        evidence.begin("backup-and-migration")
        for _ in range(3):
            ui.click("ui_backup")
            if ui.optional("ui_backup_and_restore", unique=False, timeout=5):
                break
            ui.diag.append("retry=ui_backup reason=no_navigation")
        ui.wait("ui_backup_and_restore", unique=False)
        shot("38-backup-create-tab")
        ui.click("ui_restore_backup", role="tab")
        ui.wait("ui_choose_encrypted_backup", "button")
        shot("39-backup-restore-tab")
        ui.click("action_back")
        _wait_settings_root(ui)
        for _ in range(3):
            ui.click("ui_data_management")
            if ui.optional("ui_export_vault", unique=False, timeout=5):
                break
            ui.diag.append("retry=ui_data_management reason=no_navigation")
        ui.wait("ui_export_vault", unique=False)
        _scroll_top(ui)
        shot("40-data-management")
        # Capture dedicated Export & Import routes reachable from Data Management.
        if _scroll_for_settings_button(ui, "action_export", max_scrolls=2):
            if os.environ["PV_ROW"] in ("android", "ios"):
                tap_above_dock(ui, "action_export")
            else:
                ui.click("action_export")
            ui.wait_absent("exp_migration", literal=False)
            shot("41-export-vault")
            ui.click("action_back")
            _scroll_top(ui, steps=2)
            ui.wait("exp_migration", unique=False)
        else:
            audit.skip("backup-and-migration", "41-export-vault")
        if _scroll_for_settings_button(ui, "action_import", max_scrolls=3):
            if os.environ["PV_ROW"] in ("android", "ios"):
                tap_above_dock(ui, "action_import")
            else:
                ui.click("action_import")
            ui.wait_absent("exp_migration", literal=False)
            shot("42-import-vault")
            ui.click("action_back")
            _scroll_top(ui, steps=2)
            ui.wait("exp_migration", unique=False)
        else:
            audit.skip("backup-and-migration", "42-import-vault")
        ui.click("exp_migration")
        if os.environ["PV_ROW"] in ("android", "ios"):
            time.sleep(0.5)
            if resolve(ui.nodes(), "ui_export_vault", ui.language, unique=False):
                ui.click("exp_migration")
        ui.wait_absent("ui_export_vault", literal=False)
        ui.wait("exp_migration", unique=False)
        shot("43-migration-wizard")
        ui.click("ui_go_back")
        ui.wait("ui_export_vault", unique=False)
        ui.click("ui_go_back")
        _wait_settings_root(ui)
        evidence.finish()

        evidence.begin("security-trash-recovery")
        return_to_vault_home(ui)
        ui.wait("ui_search_credentials", "button")
        open_credential_detail(ui, health_titles[1], "health@example.invalid")
        move_to_trash(ui)
        ui.wait(health_titles[0], literal=True, unique=False)
        ui.absent(health_titles[1])
        ui.click("action_settings")
        _wait_settings_root(ui)
        for _ in range(3):
            if os.environ["PV_ROW"] in ("android", "ios"):
                tap_above_dock(ui, "ui_security_settings")
            else:
                ui.click("ui_security_settings")
            if ui.optional("ui_change_master_password", unique=False, timeout=5):
                break
            ui.diag.append("retry=ui_security_settings reason=no_navigation")
        ui.wait("ui_change_master_password", unique=False)
        shot("44-security-settings")
        ui.click("ui_change_master_password")
        if ui.optional("action_cancel", role="button", timeout=5):
            _dismiss_keyboard(ui)
            shot("45-change-password-dialog")
            ui.click("action_cancel")
            ui.wait_absent("action_cancel", literal=False)
        else:
            audit.skip("security-trash-recovery", "45-change-password-dialog")
        if ui.optional("exp_security", role="button", timeout=5):
            ui.click("exp_security")
            if os.environ["PV_ROW"] in ("android", "ios"):
                time.sleep(0.5)
                if resolve(ui.nodes(), "ui_change_master_password", ui.language, unique=False):
                    ui.click("exp_security")
            ui.wait("exp_breach", unique=False)
            shot("46-advanced-security")
            if ui.optional("item_trash", role="button", timeout=4):
                open_trash(ui)
                ui.wait("item_purge_expired", "button", unique=False)
                shot("47-trash")
            else:
                audit.skip("security-trash-recovery", "47-trash")
            _capture_expansion_panel(
                ui, evidence, screenshots, audit,
                "security-trash-recovery", "settings_recovery_kit", "48-recovery-kit",
            )
            _capture_expansion_panel(
                ui, evidence, screenshots, audit,
                "security-trash-recovery", "settings_emergency_access", "49-emergency-access",
            )
            _capture_expansion_panel(
                ui, evidence, screenshots, audit,
                "security-trash-recovery", "settings_open_audit_log", "50-audit-log",
            )
            _capture_expansion_panel(
                ui, evidence, screenshots, audit,
                "security-trash-recovery", "item_schedule", "51-scheduled-backups",
            )
            _scroll_top(ui, steps=4)
            ui.click("ui_go_back")
            ui.wait("ui_change_master_password", unique=False)
        else:
            for skipped in (
                "46-advanced-security", "47-trash", "48-recovery-kit",
                "49-emergency-access", "50-audit-log", "51-scheduled-backups",
            ):
                audit.skip("security-trash-recovery", skipped)
        ui.click("ui_go_back")
        _wait_settings_root(ui)
        evidence.finish()

        evidence.begin("sync-and-devtools")
        captured = 0
        if _scroll_for_settings_button(ui, "exp_sync"):
            if os.environ["PV_ROW"] in ("android", "ios"):
                tap_above_dock(ui, "exp_sync")
            else:
                ui.click("exp_sync")
            ui.wait("exp_devices", unique=False)
            shot("52-sync-devices")
            captured += 1
            _capture_expansion_panel(
                ui, evidence, screenshots, audit,
                "sync-and-devtools", "settings_encrypted_sharing", "53-encrypted-sharing",
            )
            _scroll_top(ui, steps=2)
            ui.click("ui_go_back")
            _wait_settings_root(ui)
        else:
            audit.skip("sync-and-devtools", "52-sync-devices")
            audit.skip("sync-and-devtools", "53-encrypted-sharing")
        if _scroll_for_settings_button(ui, "exp_dev"):
            if os.environ["PV_ROW"] in ("android", "ios"):
                tap_above_dock(ui, "exp_dev")
            else:
                ui.click("exp_dev")
            _wait_text(ui, labels(ui.language)["exp_ssh"])
            shot("54-developer-tools")
            captured += 1
            _capture_expansion_panel(
                ui, evidence, screenshots, audit,
                "sync-and-devtools", "settings_dev_vault_profiles", "55-dev-vault-profiles",
            )
            _scroll_top(ui, steps=2)
            ui.click("ui_go_back")
            _wait_settings_root(ui)
        else:
            audit.skip("sync-and-devtools", "54-developer-tools")
            audit.skip("sync-and-devtools", "55-dev-vault-profiles")
        evidence.finish("pass" if captured else "unsupported")

        evidence.begin("lock-and-multivault")
        return_to_vault_home(ui)
        ui.wait("ui_search_credentials", "button")
        for _ in range(3):
            ui.click("ui_lock_vault")
            if ui.optional("ui_master_password", role="textbox", timeout=5):
                break
            ui.diag.append("retry=ui_lock_vault reason=still_unlocked")
        ui.wait("ui_master_password", "textbox")
        _dismiss_keyboard(ui)
        shot("56-lock-screen")
        # Trigger wrong-password error banner on Unlock screen.
        ui.fill("ui_master_password", master + "wrong")
        ui.click("ui_unlock_vault")
        time.sleep(1.0)
        _dismiss_keyboard(ui)
        shot("57-unlock-error")
        # Capture Forgot password / recovery info dialog on Unlock screen.
        if ui.optional("ui_forgot_password", role="button", timeout=4):
            ui.click("ui_forgot_password")
            if ui.optional("ui_ok", role="button", timeout=5):
                shot("58-unlock-forgot-dialog")
                ui.click("ui_ok")
                ui.wait_absent("ui_ok", literal=False)
            else:
                audit.skip("lock-and-multivault", "58-unlock-forgot-dialog")
        else:
            audit.skip("lock-and-multivault", "58-unlock-forgot-dialog")
        ui.fill("ui_master_password", master)
        ui.click("ui_unlock_vault")
        ui.wait("ui_add_credential", "button")
        _multi_vault(ui, evidence, screenshots, audit)
        evidence.finish()
    finally:
        audit.write()
