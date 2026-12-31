"""Drive the packaged UI with disposable synthetic data."""
import binascii
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import time
import uuid

from e2e.check_result import SCREENS
from e2e.launch import launch_session_app
from e2e.ready import focus_desktop_window, wait_for_welcome
from e2e.selectors import labels, resolve, role_matches


class UI:
    def __init__(self, client, diag=None):
        self.client = client
        self.language = "en"
        self.diag = diag if diag is not None else []
        self.last_nodes = []
        self.last_snapshot = {}
        self._ios_scope = None

    def cmd(self, command, **params):
        from agent import ClientError
        read_only = {"tree.snapshot", "screenshot.capture", "keyboard.visible"}
        for attempt in range(4):
            try:
                reply = self.client.command(command, params, uuid.uuid4().hex)
                break
            except ClientError as error:
                retryable = (
                    error.code == "driver_not_ready"
                    or (error.code == "backend_failed" and command in read_only)
                )
                if retryable and attempt < 3:
                    self.diag.append(f"retry={command} code={error.code}")
                    time.sleep(1.0)
                    continue
                self.diag.append(f"cmd_error={command} code={error.code}")
                raise
        if not reply["ok"]:
            err = reply.get("error") or {}
            code = err.get("code") or "unknown"
            self.diag.append(f"cmd_fail={command} code={code}")
            raise RuntimeError(f"UI command {command} failed ({code})")
        return reply["result"]

    def nodes(self):
        params = {"limit": 2500, "force_refresh": True}
        if self._ios_scope:
            params["scope"] = self._ios_scope
        snapshot = self.cmd("tree.snapshot", **params)
        nodes = snapshot["nodes"]
        if os.environ["PV_ROW"] == "ios" and not self._ios_scope:
            container_roles = {"application", "group", "window", "other", "unknown"}
            if not any((n.get("canonical_role") or n.get("role") or "unknown") not in container_roles for n in nodes):
                xc_snapshot = self.cmd("tree.snapshot", limit=2500, force_refresh=True, scope="all")
                xc_nodes = xc_snapshot["nodes"]
                if any((n.get("canonical_role") or n.get("role") or "unknown") not in container_roles for n in xc_nodes):
                    self._ios_scope = "all"
                    snapshot = xc_snapshot
                    nodes = xc_nodes
        self.snapshot_id = snapshot["snapshot_id"]
        self.last_snapshot = snapshot
        self.last_nodes = nodes
        return self.last_nodes

    def target(self, node):
        return {"snapshot_id": self.snapshot_id, "id": node["id"]}

    def dismiss_mobile_keyboard(self):
        from agent import ClientError
        row = os.environ["PV_ROW"]
        if row == "android":
            try:
                if self.cmd("keyboard.visible").get("visible"):
                    self.cmd("keyboard.dismiss")
                    time.sleep(0.3)
            except ClientError as error:
                if error.code not in {"unsupported_command", "invalid_arguments"}:
                    raise
        elif row == "ios":
            # Never press Return to dismiss the iOS keyboard: it triggers ImeAction.Done/Next
            # and submits the active form. Use PassVault's dedicated `nav.dismissKeyboard`
            # accessory when present.
            nodes = [n for n in self.nodes() if n.get("visible", True) and n.get("enabled", True) is not False]
            btn = next(
                (
                    n for n in nodes
                    if "nav.dismissKeyboard" in (
                        (n.get("resource_id") or "").split(":id/")[-1],
                        n.get("accessibility_id") or "",
                    )
                ),
                None,
            )
            if btn is None:
                # KeyboardDismissButton sits above the IME (y < 75% of viewport height).
                # Never click the iOS software keyboard's bottom-row Done key, which can report
                # role "button" on x86sim and triggers ImeAction.Done (submitting the active form).
                done = labels(self.language)["ui_done"]
                vp_h = (self.last_snapshot.get("viewport") or {}).get("height") or 844
                btn = next(
                    (
                        n for n in nodes
                        if str(n.get("role") or "").strip().lower() != "key"
                        and role_matches(n, "button")
                        and done in (n.get("name"), n.get("label"), n.get("text"))
                        and (n.get("bounds") or {}).get("y", vp_h) < vp_h * 0.75
                    ),
                    None,
                )
            if btn is not None:
                try:
                    self.cmd("element.click", **self.target(btn))
                    time.sleep(0.25)
                except ClientError as error:
                    if error.code not in {"stale_snapshot", "element_not_actionable", "element_not_found"}:
                        raise

    def wait(self, key, role=None, *, literal=False, substitution=None, enabled=None, timeout=18, unique=True):
        deadline = time.monotonic() + timeout
        scrolled = False
        safe_key = "<literal>" if literal else key
        self.diag.append(f"wait={safe_key} role={role} enabled={enabled}")
        ambiguous = False

        def find():
            # Navigation transitions briefly render the outgoing and incoming screens together, so
            # a duplicate match is retried until the deadline instead of failing at once.
            nonlocal ambiguous
            try:
                found = resolve(self.nodes(), key, self.language, role, literal, substitution, unique=unique)
            except ValueError:
                ambiguous = True
                return None
            ambiguous = False
            return found

        while time.monotonic() < deadline:
            node = find()
            if node and (enabled is None or node.get("enabled") is enabled):
                return node
            if not node and not ambiguous and not scrolled and time.monotonic() > deadline - timeout + 2:
                focus_desktop_window(self)
                label = key if literal else labels(self.language)[key]
                if substitution:
                    label = label.replace("%1$s", labels(self.language)[substitution])
                from agent import ClientError
                if os.environ["PV_ROW"] in ("android", "ios"):
                    self.dismiss_mobile_keyboard()
                    node = find()
                    if node and (enabled is None or node.get("enabled") is enabled):
                        return node
                top_bar_keys = {
                    "action_save", "action_back", "ui_go_back", "ui_edit_credential",
                    "ui_lock_vault", "ui_title", "ui_password", "ui_passphrase", "ui_new", "action_copy",
                }
                if not (os.environ["PV_ROW"] in ("android", "ios") and key in top_bar_keys):
                    try:
                        self.cmd("element.scroll_into_view", selector={"label": label}, max_scrolls=4)
                    except ClientError as error:
                        if error.code not in {"element_not_found", "target_not_found", "unsupported_command",
                                              "condition_timeout", "scroll_container_not_found"}:
                            raise
                node = find()
                if node and (enabled is None or node.get("enabled") is enabled):
                    return node
                directions = (
                    ("up",) * 5 + ("down",) * 3
                    if key in top_bar_keys
                    else ("down",) * 6 + ("up",) * 6
                )
                for direction in directions:
                    did_scroll = False
                    try:
                        self.cmd("element.scroll", direction=direction, distance=0.45)
                        did_scroll = True
                    except ClientError as error:
                        if error.code not in {"unsupported_command", "scroll_container_not_found", "element_not_found"}:
                            raise
                    if os.environ["PV_ROW"] not in ("android", "ios") and not did_scroll:
                        try:
                            vp = self.last_snapshot.get("viewport") or {}
                            cx = int((vp.get("width") or 800) // 2)
                            cy = int((vp.get("height") or 600) // 2)
                            self.cmd("pointer.scroll", x=cx, y=cy, dy=-6 if direction == "down" else 6)
                            did_scroll = True
                        except ClientError:
                            try:
                                self.cmd("keyboard.press", keys=["pagedown" if direction == "down" else "pageup"])
                                did_scroll = True
                            except ClientError:
                                pass
                    if not did_scroll:
                        continue
                    time.sleep(0.2)
                    node = find()
                    if node and (enabled is None or node.get("enabled") is enabled):
                        return node
                scrolled = True
            time.sleep(0.25)
        if ambiguous:
            self.diag.append(f"ambiguous={safe_key} role={role}")
            raise ValueError("Ambiguous UI selector")
        from collections import Counter
        from e2e.selectors import TAGS
        roles = Counter((n.get("canonical_role") or n.get("role") or "unknown") for n in self.last_nodes)
        any_match = resolve(self.last_nodes, key, self.language, role, literal, substitution, unique=False)
        match_state = f"enabled={any_match.get('enabled')}" if any_match else "none"
        perf = self.last_snapshot.get("performance") or {}
        owners = sorted({str(w.get("owner_app") or "") for w in (self.last_snapshot.get("windows") or ()) if w.get("owner_app")})
        known_tags = {tag for vals in TAGS.values() for tag in vals} | {
            "screen.bootstrap.loading", "screen.bootstrap.error", "bootstrap.retry",
            "vault.query", "vault.searchOpen", "ios.cover.active", "ios.compose.active",
        }
        seen_tags = sorted({
            tid for n in self.last_nodes
            for tid in ((n.get("resource_id") or "").split(":id/")[-1], n.get("accessibility_id") or "")
            if tid in known_tags
        })
        reverse_labels = {v: k for k, v in labels(self.language).items() if v}
        seen_keys = sorted({
            reverse_labels[part.strip()]
            for n in self.last_nodes
            for raw in (n.get("name"), n.get("label"), n.get("text"))
            if isinstance(raw, str)
            for line in raw.splitlines()
            for part in line.split(",")
            if part.strip() in reverse_labels
        })
        english_keys = []
        if self.language != "en":
            english = {v: k for k, v in labels("en").items() if v}
            english_keys = sorted({
                english[part.strip()]
                for n in self.last_nodes
                for raw in (n.get("name"), n.get("label"), n.get("text"))
                if isinstance(raw, str)
                for line in raw.splitlines()
                for part in line.split(",")
                if part.strip() in english
            })
            labelled = sum(1 for n in self.last_nodes if (n.get("name") or n.get("label") or n.get("text")))
            arabic = sum(1 for n in self.last_nodes
                         if any("\u0600" <= c <= "\u06ff" for c in str(n.get("name") or n.get("label") or n.get("text") or "")))
            self.diag.append(f"language={self.language} labelled={labelled} arabic_script={arabic} english_keys={english_keys[:10]}")
        self.diag.append(
            f"timeout={safe_key} role={role} nodes={len(self.last_nodes)} "
            f"match={match_state} roles={dict(roles.most_common(8))} "
            f"engine={perf.get('engine') or 'unknown'} owners={owners[:4]} tags={seen_tags[:8]} keys={seen_keys[:14]}"
        )
        if role == "textbox":
            # Shape only, never values: which text-entry nodes exist and why none resolved.
            shapes = [
                f"{n.get('role')}:pw={(n.get('properties') or {}).get('password') is True}"
                f":label={bool(n.get('name') or n.get('label'))}:id={bool(n.get('accessibility_id') or n.get('resource_id'))}"
                for n in self.last_nodes if role_matches(n, "textbox")
            ]
            self.diag.append(f"textbox_shapes={shapes[:6]}")
        raise TimeoutError(f"Required UI state missing: {safe_key} (role={role})")

    def click(self, key, **options):
        from agent import ClientError
        opts = {"role": "button", "enabled": True, **options}
        for attempt in range(3):
            node = self.wait(key, **opts)
            if os.environ["PV_ROW"] in ("android", "ios"):
                # Dismiss any open soft keyboard before tapping buttons, wait briefly for
                # IME / AnimatedVisibility layout shifts to settle, and scroll into view if
                # the target is clipped or near the bottom edge of a phone viewport.
                if opts.get("role") == "button":
                    if os.environ["PV_ROW"] == "android":
                        try:
                            if self.cmd("keyboard.visible").get("visible"):
                                self.dismiss_mobile_keyboard()
                                node = self.wait(key, **opts)
                        except ClientError as error:
                            if error.code not in {"unsupported_command", "invalid_arguments"}:
                                raise
                    else:
                        self.dismiss_mobile_keyboard()
                        node = self.wait(key, **opts)
                prev_bounds = node.get("bounds")
                # An iOS tap during scroll deceleration only stops the scroll, so iOS waits
                # longer for the control's bounds to repeat before tapping.
                settle_rounds, settle_delay = (8, 0.4) if os.environ["PV_ROW"] == "ios" else (3, 0.2)
                for _ in range(settle_rounds):
                    time.sleep(settle_delay)
                    refreshed = resolve(self.nodes(), key, self.language, opts.get("role"),
                                        opts.get("literal", False), opts.get("substitution"),
                                        unique=opts.get("unique", True))
                    if refreshed and (opts.get("enabled") is None or refreshed.get("enabled") is opts.get("enabled")):
                        node = refreshed
                        cur_bounds = node.get("bounds")
                        if cur_bounds and cur_bounds == prev_bounds:
                            break
                        prev_bounds = cur_bounds
                dock_keys = {
                    "ui_home", "ui_password_generator", "ui_add_credential",
                    "ui_two_factor_codes", "action_settings",
                }
                top_bar_keys = {
                    "action_back", "ui_go_back", "ui_close_search", "ui_search_credentials",
                    "ui_lock_vault", "ui_edit_credential", "ui_delete_credential", "action_save",
                }
                for _ in range(3):
                    if key in dock_keys:
                        break
                    bounds = node.get("bounds") or {}
                    vp = self.last_snapshot.get("viewport") or {}
                    d_top = desktop_dock_top(self)
                    vp_h = vp.get("height") or (d_top + 84 if d_top else 0)
                    vp_w = vp.get("width") or 320
                    h = bounds.get("height") or 0
                    y = bounds.get("y", 0)
                    if key in top_bar_keys:
                        if not (os.environ["PV_ROW"] == "ios" and key in ("ui_go_back", "action_back", "action_save") and bounds and y < 64):
                            break
                        top_clipped = True
                        bottom_clipped = False
                    else:
                        bottom_limit = min(int(vp_h * 0.80), d_top - 12) if (vp_h and d_top) else int(vp_h * 0.90)
                        top_clipped = bool(bounds and vp_h and y < vp_h * 0.25 and h < 24)
                        bottom_clipped = bool(bounds and vp_h and (y + h > bottom_limit or (y > vp_h * 0.65 and h < 24)))
                        if not (top_clipped or bottom_clipped):
                            break
                    direction = "up" if top_clipped else "down"
                    moved = False
                    try:
                        self.cmd("element.scroll", direction=direction, distance=0.4)
                        time.sleep(0.3)
                        node = self.wait(key, **opts)
                        new_y = (node.get("bounds") or {}).get("y", y)
                        moved = abs(new_y - y) >= 16
                    except ClientError as error:
                        if error.code not in {"unsupported_command", "scroll_container_not_found", "element_not_found"}:
                            raise
                    if not moved and vp_h:
                        mid_x = int(vp_w // 2)
                        from_y, to_y = (int(vp_h * 0.28), int(vp_h * 0.65)) if direction == "up" else (int(vp_h * 0.62), int(vp_h * 0.22))
                        if direction == "down" and bounds and y <= from_y <= y + h:
                            from_y = max(int(vp_h * 0.25), int(y - 24))
                            to_y = max(int(vp_h * 0.12), from_y - int(vp_h * 0.30))
                        try:
                            self.cmd("pointer.drag", x=mid_x, y=from_y, end_x=mid_x, end_y=to_y, duration_ms=250)
                            time.sleep(0.3)
                            node = self.wait(key, **opts)
                        except ClientError:
                            break
            dock_keys = {
                "ui_home", "ui_password_generator", "ui_add_credential",
                "ui_two_factor_codes", "action_settings",
            }
            if os.environ["PV_ROW"] not in ("android", "ios") and key not in dock_keys:
                bounds = node.get("bounds") or {}
                dock_top = desktop_dock_top(self)
                vp = self.last_snapshot.get("viewport") or {}
                vp_h = vp.get("height") or 0
                off_bottom = bool(
                    bounds and (
                        (dock_top and bounds.get("y", 0) + (bounds.get("height") or 0) > dock_top - 12)
                        or (os.environ["PV_ROW"] == "windows" and vp_h and bounds.get("y", 0) + (bounds.get("height") or 0) > vp_h - 12)
                    )
                )
                if off_bottom:
                    label = key if opts.get("literal") else labels(self.language)[key]
                    if opts.get("substitution"):
                        label = label.replace("%1$s", labels(self.language)[opts["substitution"]])
                    try:
                        self.cmd("element.scroll_into_view", selector={"label": label}, max_scrolls=4)
                        time.sleep(0.25)
                        node = self.wait(key, **opts)
                        bounds = node.get("bounds") or {}
                        dock_top = desktop_dock_top(self)
                    except ClientError:
                        pass
                    for _ in range(3):
                        vp = self.last_snapshot.get("viewport") or {}
                        vp_h = vp.get("height") or 0
                        limit_y = min(dock_top - 12, vp_h - 12) if (dock_top and vp_h) else (dock_top - 12 if dock_top else vp_h - 12)
                        if not (bounds and limit_y > 0 and bounds.get("y", 0) + (bounds.get("height") or 0) > limit_y):
                            break
                        prev_y = bounds.get("y", 0)
                        scrolled = False
                        try:
                            self.cmd("element.scroll", direction="down", distance=0.4)
                            scrolled = True
                        except ClientError:
                            pass
                        if not scrolled:
                            try:
                                cx = int((vp.get("width") or 800) * 0.65)
                                cy = int((vp_h or dock_top or 600) // 2)
                                self.cmd("pointer.scroll", x=cx, y=cy, dy=-10)
                            except ClientError:
                                pass
                        time.sleep(0.25)
                        node = self.wait(key, **opts)
                        bounds = node.get("bounds") or {}
                        dock_top = desktop_dock_top(self)
                        if abs(bounds.get("y", 0) - prev_y) < 4:
                            try:
                                self.cmd("keyboard.press", keys=["pagedown"])
                                time.sleep(0.25)
                                node = self.wait(key, **opts)
                                bounds = node.get("bounds") or {}
                                dock_top = desktop_dock_top(self)
                            except ClientError:
                                break
            try:
                bounds = node.get("bounds") or {}
                dock_top = desktop_dock_top(self)
                overlaps_dock = bool(
                    key not in dock_keys and dock_top and bounds
                    and bounds.get("y", 0) + (bounds.get("height") or 0) > dock_top - 12
                )
                if overlaps_dock and os.environ["PV_ROW"] in ("android", "ios"):
                    if (bounds.get("width") or 0) > 0 and bounds.get("y", 0) < dock_top - 8:
                        self.cmd(
                            "pointer.click",
                            x=int(bounds["x"] + bounds["width"] // 2),
                            y=int(min(bounds["y"] + max(8, (bounds.get("height") or 16) // 4), dock_top - 12)),
                        )
                        return
                if (attempt > 0 or overlaps_dock) and os.environ["PV_ROW"] not in ("android", "ios", "linux"):
                    if (bounds.get("width") or 0) > 0 and (bounds.get("height") or 0) > 0:
                        vp = self.last_snapshot.get("viewport") or {}
                        vp_w = vp.get("width") or 0
                        vp_h = vp.get("height") or 0
                        click_x = int(bounds["x"] + (min(60, bounds["width"] // 4) if bounds["width"] > 260 else bounds["width"] // 2))
                        click_y = int(bounds["y"] + bounds["height"] // 2)
                        in_bounds = (
                            click_x >= 0 and click_y >= 0
                            and (not vp_w or click_x < vp_w)
                            and (not vp_h or click_y < vp_h)
                        )
                        if in_bounds:
                            self.cmd("pointer.click", x=click_x, y=click_y)
                            return
                self.cmd("element.click", **self.target(node))
                return
            except ClientError as error:
                if error.code.endswith("outcome_unknown"):
                    time.sleep(0.6)
                    still_there = resolve(
                        self.nodes(), key, self.language, opts.get("role"),
                        opts.get("literal", False), opts.get("substitution"), unique=False,
                    )
                    if not still_there or (opts.get("enabled") is True and still_there.get("enabled") is False):
                        return
                    if attempt < 2:
                        continue
                if error.code in {"element_not_found", "stale_snapshot", "element_not_actionable"}:
                    if key == "ui_continue" and resolve(self.nodes(), "ui_confirm_master_password", self.language, unique=False):
                        return
                    if key == "ui_get_started" and resolve(self.nodes(), "ui_master_password", self.language, "textbox", unique=False):
                        return
                    if key == "action_save" and not resolve(self.nodes(), "action_save", self.language, "button", unique=False):
                        return
                if error.code == "element_not_found" and attempt < 2:
                    # The node was replaced between the snapshot and the tap (for example while a
                    # save navigates back); the next attempt resolves it from a fresh snapshot.
                    time.sleep(0.5)
                    continue
                if error.code in {"stale_snapshot", "element_not_actionable"} and attempt < 2:
                    if os.environ["PV_ROW"] == "ios" and error.code == "stale_snapshot":
                        # The tree changed after the snapshot (a scroll still settling); scrolling
                        # again would keep it moving, so let it settle and resolve afresh.
                        time.sleep(0.6)
                        continue
                    if os.environ["PV_ROW"] in ("android", "ios"):
                        try:
                            self.cmd("element.scroll", direction="down", distance=0.35)
                        except ClientError:
                            pass
                    else:
                        bounds = node.get("bounds") or {}
                        vp_h = (self.last_snapshot.get("viewport") or {}).get("height") or 0
                        if bounds and vp_h and bounds.get("y", 0) + bounds.get("height", 0) > vp_h * 0.8:
                            try:
                                self.cmd("element.scroll", direction="down", distance=0.35)
                            except ClientError:
                                pass
                    time.sleep(0.25)
                    continue
                if error.code == "stale_snapshot" and os.environ["PV_ROW"] in ("android", "ios"):
                    # Last resort for a tree that keeps changing: tap the centre of the control
                    # as resolved from a fresh snapshot.
                    self.diag.append(f"pointer_fallback={key}")
                    node = self.wait(key, **opts)
                    bounds = node.get("bounds") or {}
                    if (bounds.get("width") or 0) > 0 and (bounds.get("height") or 0) > 0:
                        self.cmd("pointer.click", x=int(bounds["x"] + bounds["width"] // 2),
                                 y=int(bounds["y"] + bounds["height"] // 2))
                        return
                raise

    def fill(self, key, value):
        from agent import ClientError
        row = os.environ["PV_ROW"]
        attempts = 4 if row == "ios" else 3
        for attempt in range(attempts):
            field = self.wait(key, "textbox", enabled=True)
            if row in ("android", "ios"):
                bounds = field.get("bounds") or {}
                vp = self.last_snapshot.get("viewport") or {}
                vp_h = vp.get("height") or 0
                if bounds and ((bounds.get("height") or 0) < 48 or (vp_h and bounds.get("y", 0) + bounds.get("height", 0) > vp_h * 0.78)):
                    direction = "up" if (vp_h and bounds.get("y", 0) < vp_h * 0.35 and (bounds.get("height") or 0) < 48) else "down"
                    try:
                        self.cmd("element.scroll", direction=direction, distance=0.25)
                        time.sleep(0.3)
                        field = self.wait(key, "textbox", enabled=True)
                    except ClientError as error:
                        if error.code not in {"unsupported_command", "scroll_container_not_found", "element_not_found"}:
                            raise
            target = self.target(field)
            try:
                if row == "ios":
                    from e2e.selectors import PASSWORD_KEYS
                    secret = key in PASSWORD_KEYS or (field.get("properties") or {}).get("password") is True
                    # ui-test-actions >= v5.4.3 types into x86sim fields natively, including verified
                    # secure fields (answer secure: true, never read back); iOS empties a secure
                    # field when editing restarts, so the whole value is always replaced.
                    try:
                        self.cmd("text.replace", **target, text=value)
                    except (ClientError, RuntimeError):
                        self.diag.append(f"ios_replace_retry={key} attempt={attempt}")
                        if attempt < attempts - 1:
                            time.sleep(0.5)
                            continue
                        raise
                    if not secret:
                        time.sleep(0.35)
                        after = resolve(self.nodes(), key, self.language, "textbox")
                        observed = (after.get("value") or after.get("text") or "") if after else ""
                        self.diag.append(f"ios_replace={key} matched={value in observed}")
                        if value not in observed and attempt < attempts - 1:
                            continue
                    self.dismiss_mobile_keyboard()
                elif row == "android":
                    if attempt == 0:
                        self.cmd("text.insert", **target, text=value, replace=True)
                    else:
                        # Fields with multiline supportingText or wide trailing action icons
                        # (e.g., SecureTextField with Generate + Reveal) can have their
                        # geometric center outside the focusable text box. Tap the upper-left
                        # input area directly and submit unscoped IME text.
                        bounds = field.get("bounds") or {}
                        if bounds and (bounds.get("width") or 0) > 0 and (bounds.get("height") or 0) > 0:
                            tap_x = int(bounds["x"] + max(16, bounds["width"] // 4))
                            tap_y = int(bounds["y"] + max(16, min(bounds["height"] // 3, 56)))
                            self.cmd("pointer.click", x=tap_x, y=tap_y)
                            time.sleep(0.35)
                            self.cmd("text.insert", text=value, replace=True)
                        else:
                            self.cmd("text.insert", **target, text=value, replace=True)
                    self.dismiss_mobile_keyboard()
                else:
                    # Focus the field first, then use unscoped text.insert + settle delay before
                    # clearing the clipboard so async Ctrl+V / Cmd+V is never raced by clipboard.set("").
                    if row == "linux":
                        if not (field.get("properties") or {}).get("focused"):
                            if (field.get("properties") or {}).get("clickable"):
                                self.cmd("element.click", **target)
                                time.sleep(0.15)
                            else:
                                focus_desktop_window(self)
                                for _ in range(6):
                                    refreshed = resolve(self.nodes(), key, self.language, "textbox")
                                    if refreshed and (refreshed.get("properties") or {}).get("focused"):
                                        break
                                    self.cmd("keyboard.press", keys=["tab"])
                                    time.sleep(0.15)
                    elif not (field.get("properties") or {}).get("focused"):
                        self.cmd("element.click", **target)
                        time.sleep(0.22)
                        if row == "windows":
                            # Windows JAB omits `focused` when unfocused (only sets `focused: True`).
                            refreshed = resolve(self.nodes(), key, self.language, "textbox")
                            if refreshed and not (refreshed.get("properties") or {}).get("focused"):
                                b = refreshed.get("bounds") or {}
                                vp_h = (self.last_snapshot.get("viewport") or {}).get("height") or 0
                                if b and vp_h and (b.get("y", 0) + b.get("height", 0) > vp_h * 0.72):
                                    try:
                                        self.cmd("element.scroll", direction="down", distance=0.4)
                                        time.sleep(0.25)
                                    except ClientError:
                                        pass
                                    refreshed = resolve(self.nodes(), key, self.language, "textbox") or refreshed
                                    b = refreshed.get("bounds") or {}
                                if b and (b.get("width") or 0) > 0 and (b.get("height") or 0) > 0:
                                    tap_x = int(b["x"] + max(16, b["width"] // 4))
                                    tap_y = int(b["y"] + max(16, min(b["height"] // 3, 28)))
                                    self.cmd("pointer.click", x=tap_x, y=tap_y)
                                    time.sleep(0.22)
                                    refreshed = resolve(self.nodes(), key, self.language, "textbox")
                                if refreshed and not (refreshed.get("properties") or {}).get("focused"):
                                    for _ in range(6):
                                        self.cmd("keyboard.press", keys=["tab"])
                                        time.sleep(0.15)
                                        refreshed = resolve(self.nodes(), key, self.language, "textbox")
                                        if refreshed and (refreshed.get("properties") or {}).get("focused") is True:
                                            break
                                if refreshed and not (refreshed.get("properties") or {}).get("focused") and attempt < 2:
                                    time.sleep(0.2)
                                    continue
                    mod = "meta" if row.startswith("macos") else "ctrl"
                    self.cmd("keyboard.press", keys=[mod, "a"])
                    time.sleep(0.05)
                    self.cmd("keyboard.press", keys=["backspace"])
                    time.sleep(0.05)
                    self.cmd("keyboard.press", keys=["end"])
                    self.cmd("keyboard.press", keys=["shift", "home"])
                    self.cmd("keyboard.press", keys=["backspace"])
                    time.sleep(0.05)
                    self.cmd("text.insert", text=value, replace=False)
                    time.sleep(0.35)
                    from e2e.selectors import PASSWORD_KEYS
                    if key in PASSWORD_KEYS or (field.get("properties") or {}).get("password") is True:
                        self.cmd("clipboard.set", text="")
                    elif attempt < 2:
                        after = resolve(self.nodes(), key, self.language, "textbox")
                        observed = (after.get("value") or after.get("text") or "") if after else ""
                        if value not in observed:
                            time.sleep(0.2)
                            continue
                return
            except ClientError as error:
                if (
                    error.code in {"stale_snapshot", "element_not_actionable", "text_mismatch"}
                    or row == "windows"
                ) and attempt < attempts - 1:
                    if row in ("android", "ios"):
                        if error.code == "text_mismatch":
                            details = getattr(error, "details", None) or {}
                            self.diag.append(
                                f"ios_fill_err={key} attempt={attempt} reason={details.get('reason')} "
                                f"bounds={field.get('bounds')} vp={self.last_snapshot.get('viewport')}"
                            )
                            time.sleep(0.4)
                            continue
                        try:
                            self.dismiss_mobile_keyboard()
                        except ClientError:
                            pass
                        b = field.get("bounds") or {}
                        vp_h = (self.last_snapshot.get("viewport") or {}).get("height") or 0
                        if b and vp_h and b.get("y", 0) < vp_h * 0.25:
                            try:
                                self.cmd("element.scroll", direction="up", distance=0.35)
                            except ClientError:
                                pass
                        elif not b or not vp_h or (b.get("y", 0) + b.get("height", 0) > vp_h * 0.65):
                            try:
                                self.cmd("element.scroll", direction="down", distance=0.35)
                            except ClientError:
                                pass
                        time.sleep(0.35)
                    elif row == "windows":
                        focus_desktop_window(self)
                        time.sleep(0.35)
                    else:
                        time.sleep(0.15)
                    continue
                raise

    def absent(self, value):
        if resolve(self.nodes(), value, self.language, literal=True, unique=False):
            raise AssertionError("Unexpected visible record")

    def wait_absent(self, value, timeout=12, literal=True):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if not resolve(self.nodes(), value, self.language, literal=literal, unique=False):
                return
            time.sleep(0.25)
        reverse_labels = {v: k for k, v in labels(self.language).items() if v}
        seen_keys = sorted({
            reverse_labels[part.strip()]
            for n in self.last_nodes
            for raw in (n.get("name"), n.get("label"), n.get("text"))
            if isinstance(raw, str)
            for line in raw.splitlines()
            for part in line.split(",")
            if part.strip() in reverse_labels
        })
        self.diag.append(
            f"wait_absent_timeout={value if not literal else '<literal>'} "
            f"nodes={len(self.last_nodes)} keys={seen_keys[:16]}"
        )
        raise AssertionError("Unexpected visible record after refresh")

    def optional(self, key, **options):
        opts = {"timeout": 8, **options}
        try:
            return self.wait(key, **opts)
        except TimeoutError:
            return None


PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"


def sanitized_png(raw):
    """Keep pixel data and transparency. Discard profiles, comments and other metadata."""
    if not raw.startswith(PNG_SIGNATURE) or len(raw) > 32 * 1024 * 1024:
        raise ValueError("Invalid screenshot")
    cleaned = bytearray(PNG_SIGNATURE)
    offset = len(PNG_SIGNATURE)
    seen_pixels = False
    while offset + 12 <= len(raw):
        size = int.from_bytes(raw[offset:offset + 4], "big")
        kind = raw[offset + 4:offset + 8]
        end = offset + 12 + size
        if end > len(raw) or (offset == len(PNG_SIGNATURE) and (kind != b"IHDR" or size != 13)):
            break
        if binascii.crc32(raw[offset + 4:end - 4]) != int.from_bytes(raw[end - 4:end], "big"):
            break
        if kind in {b"IHDR", b"PLTE", b"tRNS", b"IDAT", b"IEND"}:
            cleaned.extend(raw[offset:end])
        if kind == b"IDAT":
            seen_pixels = True
        if kind == b"IEND" and size == 0 and seen_pixels and end == len(raw):
            return cleaned
        offset = end
    raise ValueError("Invalid screenshot")


def screenshot(ui, evidence, folder, milestone):
    """Only call on known screens with masked or empty fields, using the disposable CI vault."""
    from agent import ClientError

    assert milestone in SCREENS
    if os.environ["PV_ROW"] == "android" and evidence.mode == "smoke":
        return
    try:
        ui.cmd("screenshot.capture", wait_stable_ms=200, timeout_ms=3500)
        png = ui.client.fetch("/v2/screenshot/latest", retries=0, timeout=5)
    except (ClientError, RuntimeError):
        ui.diag.append(f"screenshot_unavailable={milestone}")
        return
    try:
        clean = sanitized_png(png)
    except ValueError:
        ui.diag.append(f"screenshot_invalid={milestone}")
        return
    (folder / f"{milestone}.png").write_bytes(clean)
    evidence.screens.add(milestone)


def create_login(ui, title, username, password):
    ui.click("ui_add_credential")
    ui.fill("ui_title", title)
    ui.fill("ui_username", username)
    ui.fill("ui_password_optional", password)
    ui.click("action_save")
    ui.wait("ui_edit_credential", "button")
    ui.wait(username, literal=True, unique=False)


def restart_and_unlock(ui, app, master, hidden_title):
    ui.cmd("app.restart", id=app, timeout_ms=60000)
    ui.wait("ui_master_password", "textbox")
    focus_desktop_window(ui)
    time.sleep(0.3)
    ui.absent(hidden_title)
    for attempt in range(2):
        ui.fill("ui_master_password", master)
        try:
            ui.wait("ui_unlock_vault", "button", enabled=True, timeout=6 if attempt == 0 else 18)
            break
        except TimeoutError:
            if attempt == 1:
                raise
            focus_desktop_window(ui)
            time.sleep(0.35)
    ui.click("ui_unlock_vault")


def desktop_dock_top(ui):
    ys = []
    for k in ("ui_home", "action_settings", "ui_password_generator", "ui_add_credential"):
        node = resolve(ui.last_nodes, k, ui.language, "button", unique=False)
        b = (node or {}).get("bounds") or {}
        if (b.get("y") or 0) > 200:
            ys.append(b["y"])
    return min(ys) if ys else 0


def open_trash(ui):
    """Expand Trash in-place inside Advanced Security, retrying on phones if the tap is swallowed."""
    if os.environ["PV_ROW"] not in ("android", "ios"):
        ui.click("item_trash")
        return
    if resolve(ui.nodes(), "item_purge_expired", ui.language, "button", unique=False):
        return
    for attempt in range(3):
        if os.environ["PV_ROW"] == "ios":
            tap_above_dock(ui, "item_trash")
        else:
            ui.click("item_trash")
        deadline = time.monotonic() + 6
        while time.monotonic() < deadline:
            if resolve(ui.nodes(), "item_purge_expired", ui.language, "button", unique=False):
                return
            time.sleep(0.4)
        ui.diag.append(f"retry=item_trash reason=trash_not_expanded attempt={attempt + 1}")
    raise TimeoutError("Required UI state missing: trash (item_purge_expired absent)")


def tap_above_dock(ui, key, role="button", attempts=8):
    """Tap KEY once its scroll view has settled and its centre is clear of the dock.

    On iOS a tap during scroll deceleration only stops the scroll, and a control at the end of
    a long column can sit behind the bottom navigation, so the control's bounds must be
    identical in consecutive snapshots and clear of the dock before the tap.
    """
    for _ in range(attempts):
        node = ui.wait(key, role=role, enabled=True)
        bounds = node.get("bounds") or {}
        for _ in range(8):
            time.sleep(0.5)
            settled = resolve(ui.nodes(), key, ui.language, role, unique=False)
            settled_bounds = (settled or {}).get("bounds") or {}
            if settled_bounds == bounds:
                break
            bounds = settled_bounds
        else:
            ui.diag.append(f"unsettled={key}")
        vp = ui.last_snapshot.get("viewport") or {}
        real_dock_top = desktop_dock_top(ui)
        vp_h = vp.get("height") or (real_dock_top + 84 if real_dock_top else 844)
        vp_w = vp.get("width") or 390
        dock_top = real_dock_top or int(vp_h * 0.88)
        safe_top = max(132, int(vp_h * 0.16)) if os.environ.get("PV_ROW") == "ios" else max(84, int(vp_h * 0.10))
        safe_bottom = (real_dock_top - 24) if real_dock_top else (vp_h - 48)
        if bounds and (bounds.get("width") or 0) > 0 and (bounds.get("height") or 0) > 0:
            cy = bounds["y"] + bounds["height"] / 2
            if safe_top < cy < safe_bottom:
                ui.diag.append(f"tap={key} cy={int(cy)} dock_top={dock_top} vp_h={vp_h}")
                ui.cmd("pointer.click", x=int(bounds["x"] + bounds["width"] / 2), y=int(cy))
                return
            ui.diag.append(f"dock_clear={key} cy={int(cy)} safe_top={safe_top} dock_top={dock_top}")
            from_y, to_y = (int(vp_h * 0.70), int(vp_h * 0.40)) if cy >= safe_bottom else (int(vp_h * 0.35), int(vp_h * 0.65))
        else:
            from_y, to_y = int(vp_h * 0.70), int(vp_h * 0.40)
        ui.cmd("pointer.drag", x=int(vp_w // 2), y=from_y, end_x=int(vp_w // 2), end_y=to_y, duration_ms=900)
        time.sleep(0.6)
    raise TimeoutError(f"Required UI state missing: {key} clear of the navigation dock")


def dock_center_x(ui):
    xs = []
    for k in ("ui_home", "action_settings", "ui_password_generator", "ui_add_credential"):
        node = resolve(ui.last_nodes, k, ui.language, "button", unique=False)
        b = (node or {}).get("bounds") or {}
        if (b.get("y") or 0) > 200 and (b.get("width") or 0) > 0:
            xs.append(b["x"] + b["width"] / 2)
    return int(sum(xs) / len(xs)) if xs else 0


def slider_track_bounds(ui, slider):
    b = slider.get("bounds") or {}
    if (b.get("width") or 0) > 0 and (b.get("height") or 0) > 0:
        return float(b["x"]), float(b["x"] + b["width"]), int(b["y"] + b["height"] // 2)
    nodes = ui.nodes()
    by_id = {n["id"]: n for n in nodes if "id" in n}
    min_b = max_b = desc_b = None
    for n in nodes:
        nb = n.get("bounds") or {}
        if not ((nb.get("width") or 0) > 0 and (nb.get("height") or 0) > 0):
            continue
        texts = [v.strip() for v in (n.get("name"), n.get("label"), n.get("text")) if isinstance(v, str)]
        if any(t == "1 min" for t in texts):
            min_b = nb
        elif any(t == "60 min" for t in texts):
            max_b = nb
        elif any("Lock after " in t and " of inactivity" in t for t in texts):
            desc_b = nb
    if min_b and max_b:
        lo = float(min_b["x"])
        hi = float(max_b["x"] + max_b["width"])
        if desc_b and min_b["y"] > desc_b["y"] + desc_b["height"]:
            cy = int((desc_b["y"] + desc_b["height"] + min_b["y"]) // 2)
        else:
            cy = int(min_b["y"] - 22)
        return lo, hi, cy
    if desc_b:
        cur = by_id.get(slider.get("parent_id"))
        seen = set()
        while cur and cur.get("id") not in seen:
            seen.add(cur.get("id"))
            pb = cur.get("bounds") or {}
            if (pb.get("width") or 0) > 120 and (pb.get("height") or 0) > 40:
                return float(pb["x"] + 24), float(pb["x"] + pb["width"] - 24), int(desc_b["y"] + desc_b["height"] + 28)
            cur = by_id.get(cur.get("parent_id"))
    return None


def wait_clipboard(ui, predicate, timeout=5.0):
    deadline = time.monotonic() + timeout
    last = ""
    while time.monotonic() < deadline:
        last = ui.cmd("clipboard.get").get("text") or ""
        if predicate(last):
            return last
        time.sleep(0.15)
    return last


def open_credential_detail(ui, title, username):
    from agent import ClientError
    for attempt in range(4):
        node = ui.wait(title, role="button", enabled=True, literal=True, unique=False)
        try:
            if attempt == 0 or os.environ["PV_ROW"] != "linux":
                ui.cmd("element.click", **ui.target(node))
            else:
                bounds = node.get("bounds") or {}
                if (bounds.get("width") or 0) > 0 and (bounds.get("height") or 0) > 0:
                    ui.cmd(
                        "pointer.click",
                        x=int(bounds["x"] + max(16, bounds["width"] // 3)),
                        y=int(bounds["y"] + bounds["height"] // 2),
                    )
                else:
                    ui.cmd("element.click", **ui.target(node))
        except ClientError as error:
            if error.code in {"stale_snapshot", "element_not_actionable"} and attempt < 3:
                time.sleep(0.3)
                continue
            raise
        if ui.optional("ui_edit_credential", role="button") or ui.optional("action_edit", role="button"):
            if resolve(ui.nodes(), "action_show", ui.language, "button", unique=False):
                ui.wait("ui_username", unique=False)
                ui.wait("action_show", "button", unique=False)
            else:
                ui.wait(username, literal=True, unique=False)
            return
        if attempt < 3:
            focus_desktop_window(ui)
            time.sleep(0.25)
    if not ui.optional("action_edit", role="button"):
        ui.wait("ui_edit_credential", "button")
    if resolve(ui.nodes(), "action_show", ui.language, "button", unique=False):
        ui.wait("ui_username", unique=False)
        ui.wait("action_show", "button", unique=False)
    else:
        ui.wait(username, literal=True, unique=False)


def return_to_vault_home(ui):
    ui.click("ui_home")
    time.sleep(0.4)
    back_clicks = 0
    deadline = time.monotonic() + 10.0
    while time.monotonic() < deadline:
        nodes = ui.nodes()
        if resolve(nodes, "ui_search_credentials", ui.language, "button", unique=False):
            return
        back = resolve(nodes, "action_back", ui.language, "button", unique=False)
        if back_clicks < 3 and back:
            try:
                ui.cmd("element.click", **ui.target(back))
            except Exception:
                pass
            back_clicks += 1
            time.sleep(0.4)
            continue
        time.sleep(0.25)


def move_to_trash(ui):
    for attempt in range(3):
        if resolve(ui.nodes(), "ui_delete_credential", ui.language, "button", unique=False):
            ui.click("ui_delete_credential")
        elif os.environ["PV_ROW"] == "ios":
            tap_above_dock(ui, "item_to_trash")
        else:
            ui.click("item_to_trash")
        if ui.optional("item_trash_notice", unique=False, timeout=6):
            break
        nodes = ui.nodes()
        # Only treat as already trashed if the detail screen closed back to vault home.
        # Never match item_restore here: live ItemDetails also renders item_restore in ItemHistory.
        if (
            resolve(nodes, "ui_search_credentials", ui.language, "button", unique=False)
            and not resolve(nodes, "action_edit", ui.language, "button", unique=False)
            and not resolve(nodes, "ui_edit_credential", ui.language, "button", unique=False)
        ):
            ui.diag.append("trash_confirmed_by_retry=1")
            return
        ui.diag.append(f"retry=item_to_trash reason=notice_missing attempt={attempt + 1}")
    else:
        ui.wait("item_trash_notice", unique=False)
    confirm = resolve(ui.nodes(), "item_to_trash", ui.language, "button", unique=False)
    if confirm and role_matches(confirm, "button"):
        ui.click("item_to_trash")
    else:
        ui.click("action_delete")


def strong_secret():
    """Generate a high-entropy synthetic secret guaranteed free of repetitions, leetspeak collisions, and sequences."""
    rng = secrets.SystemRandom()
    # Disjoint character sets whose lowercase/leetspeak normalizations never collide.
    pools = ("bcdfghjkmnpqrvwxyz", "BCDFGHJKMNPQRVWXYZ", "2689", "#%&*+=?")
    while True:
        chars = (
            rng.sample(pools[0], 7)
            + rng.sample(pools[1], 7)
            + rng.sample(pools[2], 3)
            + rng.sample(pools[3], 3)
        )
        rng.shuffle(chars)
        candidate = "".join(chars)
        low = candidate.lower()
        if len(set(low)) < len(low) - 2:
            continue
        # Reject any 3-char ascending/descending ASCII run or 4-char keyboard/alpha/digit window.
        ords = [ord(c) for c in low]
        if any(
            (ords[i + 1] - ords[i] == 1 and ords[i + 2] - ords[i + 1] == 1)
            or (ords[i + 1] - ords[i] == -1 and ords[i + 2] - ords[i + 1] == -1)
            for i in range(len(ords) - 2)
        ):
            continue
        return candidate


def exercise(client, evidence, screenshots, diag=None):
    ui = UI(client, diag=diag)
    def capture(milestone):
        screenshot(ui, evidence, screenshots, milestone)

    app = os.environ["PV_APP"]
    master = strong_secret()
    password = strong_secret()
    title = "Test login " + secrets.token_hex(4)
    username = "tester@example.invalid"
    evidence.begin("onboarding")
    launch_session_app(ui)
    wait_for_welcome(ui)
    capture("welcome")
    focus_desktop_window(ui)
    ui.click("ui_get_started")
    if os.environ["PV_ROW"] == "linux":
        time.sleep(0.5)
        welcome = resolve(ui.nodes(), "ui_get_started", ui.language, "button")
        if welcome and welcome.get("enabled") is True:
            ui.click("ui_get_started")
    ui.fill("ui_master_password", "x")
    ui.wait("ui_continue", "button", enabled=False)
    ui.fill("ui_master_password", master)
    if not resolve(ui.nodes(), "ui_confirm_master_password", ui.language):
        ui.click("ui_continue")
    if not ui.optional("ui_confirm_master_password"):
        pending_continue = resolve(ui.nodes(), "ui_continue", ui.language, "button")
        if pending_continue and pending_continue.get("enabled") is True:
            ui.click("ui_continue")
    ui.wait("ui_confirm_master_password")
    ui.fill("ui_confirm_password", master + "x")
    ui.wait("ui_create_encrypted_vault", "button", enabled=False)
    ui.fill("ui_confirm_password", master)
    ui.click("ui_create_encrypted_vault")
    deadline = time.monotonic() + 30
    retried_create = False
    while time.monotonic() < deadline:
        nodes = ui.nodes()
        if resolve(nodes, "ui_add_credential", ui.language, "button"):
            break
        if resolve(nodes, "ui_security_overview", ui.language):
            ui.click("ui_continue")
            break
        if not retried_create and time.monotonic() > deadline - 26:
            pending_btn = resolve(nodes, "ui_create_encrypted_vault", ui.language, "button")
            if pending_btn and pending_btn.get("enabled") is True:
                retried_create = True
                if os.environ["PV_ROW"] in ("android", "ios"):
                    try:
                        ui.cmd("element.scroll", direction="down", distance=0.5)
                        time.sleep(0.3)
                    except Exception:
                        pass
                ui.click("ui_create_encrypted_vault")
                continue
        time.sleep(0.25)
    ui.wait("ui_add_credential", "button")
    capture("vault-home")
    evidence.finish()

    evidence.begin("credential-create")
    create_login(ui, title, username, password)
    capture("credential-detail")
    evidence.finish()

    evidence.begin("restart-persistence")
    if resolve(ui.nodes(), "action_back", ui.language, "button"):
        ui.click("action_back")
    ui.wait(title, literal=True, unique=False)
    restart_and_unlock(ui, app, master, title)
    open_credential_detail(ui, title, username)
    evidence.finish()
    if os.environ["PV_MODE"] == "smoke":
        return

    evidence.begin("detail-edit")
    ui.click("ui_show_value", substitution="ui_password")
    ui.wait(password, literal=True)
    ui.click("ui_hide_value", substitution="ui_password")
    ui.wait_absent(password, timeout=6)
    ui.cmd("clipboard.set", text="")
    ui.click("ui_copy_value", substitution="ui_password")
    if wait_clipboard(ui, lambda text: text == password) != password:
        raise AssertionError("Copied password mismatch")
    ui.cmd("clipboard.set", text="")
    ui.click("ui_edit_credential")
    title += " edited"
    ui.fill("ui_title", title)
    ui.click("action_save")
    ui.wait("ui_edit_credential", "button")
    ui.click("action_back")
    if os.environ["PV_ROW"] in ("android", "ios"):
        if not ui.optional("ui_search_credentials", role="button", timeout=4):
            if resolve(ui.nodes(), "ui_edit_credential", ui.language, "button", unique=False):
                ui.click("action_back")
        ui.wait("ui_search_credentials", "button")
    ui.wait(title, literal=True, unique=False)
    evidence.finish()

    evidence.begin("favorites-search")
    ui.click("action_favorite")
    ui.wait("action_unfavorite", "button")
    ui.click("nav_favorites")
    ui.wait(title, literal=True, unique=False)
    ui.click("ui_search_credentials")
    ui.fill("ui_search_credentials", "nonexistent-" + secrets.token_hex(4))
    ui.wait("ui_no_matching_credentials")
    ui.absent(title)
    ui.fill("ui_search_credentials", title)
    ui.wait(title, role="button", literal=True, unique=False)
    ui.click("ui_close_search")
    evidence.finish()

    evidence.begin("folders")

    ui.click("ui_new_folder")
    folder = "Folder " + secrets.token_hex(4)
    ui.fill("ui_folder_name", folder)
    ui.click("action_create")
    ui.click(folder, role=None, literal=True)
    ui.wait("ui_delete_folder")
    ui.absent(title)
    ui.click("ui_delete_folder")
    ui.click("action_delete")
    ui.wait_absent(folder)
    if os.environ["PV_ROW"] in ("android", "ios"):
        if ui.optional("ui_all_folders", role=None, timeout=4):
            ui.click("ui_all_folders", role=None)
    else:
        if ui.optional("ui_all_items", role=None, timeout=4):
            ui.click("ui_all_items", role=None)
    ui.wait(title, literal=True, unique=False)
    evidence.finish()

    evidence.begin("totp-2fa")
    open_credential_detail(ui, title, username)
    ui.click("ui_edit_credential")
    ui.wait("ui_title", "textbox")
    for _ in range(3):
        if resolve(ui.nodes(), "ui_totp_setup_key_or_uri", ui.language, "textbox", unique=False):
            break
        try:
            ui.cmd("element.scroll", direction="down", distance=0.45)
        except Exception:
            break
        time.sleep(0.3)
    # RFC 6238 public synthetic Base32 test vector ("Hello!\xde\xad\xbe\xef"), never a real secret.
    ui.fill("ui_totp_setup_key_or_uri", "JBSWY3DPEHPK3PXP")
    ui.click("action_save")
    if os.environ["PV_ROW"] in ("android", "ios"):
        time.sleep(1.5)
        nodes = ui.nodes()
        pending_save = resolve(nodes, "action_save", ui.language, "button", unique=False)
        if pending_save and pending_save.get("enabled") is True and not resolve(nodes, "ui_totp_code", ui.language, unique=False):
            try:
                ui.click("action_save")
            except TimeoutError:
                pass
    ui.wait_absent("action_save", literal=False)
    ui.wait("ui_edit_credential", "button")
    ui.wait("ui_totp_code", unique=False)
    ui.cmd("clipboard.set", text="")
    ui.click("ui_copy_value", substitution="ui_totp_code")
    totp_code = wait_clipboard(ui, lambda text: len(text) == 6 and text.isdigit())
    if len(totp_code) != 6 or not totp_code.isdigit():
        raise AssertionError("Unexpected copied detail TOTP code")
    ui.cmd("clipboard.set", text="")
    ui.click("action_back")
    if os.environ["PV_ROW"] in ("android", "ios"):
        if not ui.optional("ui_search_credentials", role="button", timeout=4):
            if resolve(ui.nodes(), "ui_edit_credential", ui.language, "button", unique=False):
                ui.click("action_back")
        ui.wait("ui_search_credentials", "button")
    ui.click("ui_two_factor_codes")
    ui.wait(title, literal=True, unique=False)
    ui.cmd("clipboard.set", text="")
    ui.click("ui_copy_verification_code")
    hub_code = wait_clipboard(ui, lambda text: len(text) == 6 and text.isdigit())
    if len(hub_code) != 6 or not hub_code.isdigit():
        raise AssertionError("Unexpected copied 2FA hub code")
    ui.cmd("clipboard.set", text="")
    return_to_vault_home(ui)
    ui.wait(title, literal=True, unique=False)
    evidence.finish()

    evidence.begin("generator-health")

    ui.click("ui_home")
    health_titles = ["Synthetic weak A", "Synthetic weak B"]
    for fixture in health_titles:
        create_login(ui, fixture, "health@example.invalid", "weak")
        ui.click("action_back")
        if os.environ["PV_ROW"] in ("android", "ios"):
            if not ui.optional("ui_search_credentials", role="button", timeout=4):
                if resolve(ui.nodes(), "ui_edit_credential", ui.language, "button", unique=False):
                    ui.click("action_back")
            ui.wait("ui_search_credentials", "button")
    ui.click("ui_password_generator")
    ui.click("ui_password", role="tab")
    ui.click("ui_new")
    ui.wait("ui_uppercase_a_z")
    capture("generator")
    ui.cmd("clipboard.set", text="")
    ui.click("action_copy")
    copied_pw = wait_clipboard(ui, lambda text: len(text) == 16)
    if len(copied_pw) != 16 and os.environ["PV_ROW"] in ("android", "ios"):
        try:
            ui.cmd("element.scroll", direction="up", distance=0.6)
            time.sleep(0.3)
        except Exception:
            pass
        ui.click("action_copy")
        copied_pw = wait_clipboard(ui, lambda text: len(text) == 16)
    if len(copied_pw) != 16:
        raise AssertionError("Unexpected generated password length")
    ui.click("ui_passphrase", role="tab")
    ui.click("ui_new")
    ui.wait("ui_word_separator")
    ui.cmd("clipboard.set", text="")
    ui.click("action_copy")
    words = wait_clipboard(ui, lambda text: len(text.split("-")) == 8 and all(text.split("-"))).split("-")
    if (len(words) != 8 or not all(words)) and os.environ["PV_ROW"] in ("android", "ios"):
        try:
            ui.cmd("element.scroll", direction="up", distance=0.6)
            time.sleep(0.3)
        except Exception:
            pass
        ui.click("action_copy")
        words = wait_clipboard(ui, lambda text: len(text.split("-")) == 8 and all(text.split("-"))).split("-")
    if len(words) != 8 or not all(words):
        raise AssertionError("Unexpected generated passphrase format")
    ui.cmd("clipboard.set", text="")
    ui.click("ui_username", role="tab")
    ui.click("exp_generate")
    ui.cmd("clipboard.set", text="")
    ui.click("action_copy")
    alias = wait_clipboard(ui, lambda text: len(text.strip()) >= 4)
    if len(alias.strip()) < 4:
        raise AssertionError("Unexpected generated username alias")
    ui.cmd("clipboard.set", text="")
    ui.click("ui_password", role="tab")
    # The control sits below the generator options; a tap that lands while the scroll into view
    # is still settling leaves the generator open, so confirm the navigation and tap again.
    for _ in range(3):
        if os.environ["PV_ROW"] == "ios":
            tap_above_dock(ui, "ui_open_password_health")
        else:
            ui.click("ui_open_password_health")
        if ui.optional("health_tab_weak", role="tab", enabled=True):
            break
        ui.diag.append("retry=ui_open_password_health reason=no_navigation")
    ui.click("health_tab_weak", role="tab")
    for fixture in health_titles:
        ui.wait(fixture, literal=True, unique=False)
    ui.click("health_tab_duplicates", role="tab")
    for fixture in health_titles:
        ui.wait(fixture, literal=True, unique=False)
    capture("health")
    # Verify duplicate-group remediation dialog actually navigates to CredentialEdit (not blocked by dialog back guard).
    ui.click(health_titles[0], role="button", literal=True, unique=False)
    ui.click("ui_review_first_login")
    ui.wait("action_save", "button")
    ui.click("action_back")
    if os.environ["PV_ROW"] in ("android", "ios"):
        if not ui.optional("health_tab_duplicates", role="tab", timeout=4):
            if resolve(ui.nodes(), "action_save", ui.language, "button", unique=False):
                ui.click("action_back")
    ui.wait("health_tab_duplicates", role="tab", enabled=True)
    for key in ("health_tab_old", "health_tab_overview"):
        if os.environ["PV_ROW"] in ("android", "ios") and not resolve(ui.nodes(), key, ui.language, "tab"):
            vp = ui.last_snapshot.get("viewport") or {}
            vp_w = vp.get("width") or 360
            tab_y = None
            for probe_key in ("health_tab_duplicates", "health_tab_weak", "health_tab_old", "health_tab_overview"):
                probe_node = resolve(ui.last_nodes, probe_key, ui.language, "tab", unique=False)
                pb = (probe_node or {}).get("bounds") or {}
                if (pb.get("height") or 0) > 0:
                    tab_y = int(pb["y"] + pb["height"] // 2)
                    break
            if tab_y is not None:
                from_x, to_x = (int(vp_w * 0.85), int(vp_w * 0.15)) if key == "health_tab_old" else (int(vp_w * 0.15), int(vp_w * 0.85))
                for _ in range(3):
                    try:
                        ui.cmd("pointer.drag", x=from_x, y=tab_y, end_x=to_x, end_y=tab_y, duration_ms=250)
                    except Exception:
                        break
                    time.sleep(0.3)
                    if resolve(ui.nodes(), key, ui.language, "tab"):
                        break
        ui.click(key, role="tab")
    ui.click("action_back")
    evidence.finish()

    evidence.begin("settings-rtl")
    ui.click("action_settings")
    for option, summary in (("ui_light", "ui_theme_light"), ("ui_system_default", "ui_theme_system")):
        ui.click("ui_app_language")
        ui.click(option, role="radio")
        ui.click("ui_go_back")
        ui.wait(summary, unique=False)
    ui.click("ui_app_language")
    ui.click("ui_dark", role="radio")
    capture("settings-dark")
    before = ui.wait("ui_go_back", "button")["bounds"]["x"]
    if os.environ["PV_ROW"] == "ios":
        tap_above_dock(ui, "ui_language_arabic", role="radio")
    else:
        ui.click("ui_language_arabic", role="radio")
    # A radio tap on x86sim can be swallowed while the sheet settles; if the screen is still
    # English, select Arabic again before measuring the mirrored back control.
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
    after = ui.wait("ui_go_back", "button")["bounds"]["x"]
    if after <= before:
        raise AssertionError("Back control did not mirror")
    capture("settings-ar-rtl")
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
    ui.click("ui_go_back")
    ui.wait("ui_theme_dark")
    ui.click("ui_security_settings")
    slider = ui.wait("ui_auto_lock", "slider")
    from agent import ClientError
    track = slider_track_bounds(ui, slider)
    dock_top = desktop_dock_top(ui)
    for _ in range(3):
        if track and (not dock_top or track[2] <= dock_top - 16):
            break
        scrolled = False
        try:
            ui.cmd("element.scroll", direction="down", distance=0.45)
            scrolled = True
        except ClientError:
            pass
        if not scrolled or track is None:
            try:
                vp = ui.last_snapshot.get("viewport") or {}
                if os.environ["PV_ROW"] == "ios":
                    vp_h = vp.get("height") or (dock_top + 84 if dock_top else 844)
                    vp_w = vp.get("width") or 390
                    ui.cmd(
                        "pointer.drag",
                        x=int(vp_w // 2),
                        y=int(vp_h * 0.70),
                        end_x=int(vp_w // 2),
                        end_y=int(vp_h * 0.40),
                        duration_ms=900,
                    )
                else:
                    cx = dock_center_x(ui) or int((vp.get("width") or 800) // 2)
                    cy = int((dock_top or vp.get("height") or 700) // 2)
                    ui.cmd("pointer.scroll", x=cx, y=cy, dy=-6)
            except ClientError:
                pass
        time.sleep(0.35)
        slider = ui.wait("ui_auto_lock", "slider")
        dock_top = desktop_dock_top(ui)
        track = slider_track_bounds(ui, slider)
    for adjust_attempt in range(2):
        try:
            ui.cmd("element.adjust", **ui.target(slider), direction="increment", steps=1)
            time.sleep(0.35)
            break
        except ClientError as error:
            if error.code == "stale_snapshot" and adjust_attempt == 0:
                time.sleep(0.35)
                slider = ui.wait("ui_auto_lock", "slider")
                continue
            if error.code not in {"element_not_actionable", "unsupported_command", "stale_snapshot"}:
                raise
            break
    if (
        os.environ["PV_ROW"] == "linux"
        and not resolve(ui.nodes(), "Lock after 6 minutes of inactivity", ui.language, literal=True, unique=False)
    ):
        focus_desktop_window(ui)
        for _ in range(14):
            cur = resolve(ui.nodes(), "ui_auto_lock", ui.language, "slider", unique=False)
            if cur and (cur.get("properties") or {}).get("focused"):
                ui.cmd("keyboard.press", keys=["right"])
                time.sleep(0.3)
                break
            ui.cmd("keyboard.press", keys=["tab"])
            time.sleep(0.15)
    if not resolve(ui.nodes(), "Lock after 6 minutes of inactivity", ui.language, literal=True, unique=False):
        import re
        slider = ui.wait("ui_auto_lock", "slider")
        track = slider_track_bounds(ui, slider)
        ui.diag.append(f"slider_track={track} slider_b={slider.get('bounds')} dock_top={dock_top}")
        if track:
            lo, hi, cy = track
            probe = lo + (hi - lo) * 0.10
            seen_vals = []
            for _ in range(10):
                ui.cmd("pointer.click", x=int(round(probe)), y=cy)
                time.sleep(0.25)
                nodes = ui.nodes()
                if resolve(nodes, "Lock after 6 minutes of inactivity", ui.language, literal=True, unique=False):
                    break
                current = None
                for n in nodes:
                    for val in (n.get("name"), n.get("label"), n.get("text"), n.get("value")):
                        if isinstance(val, str):
                            m = re.search(r"Lock after (\d+) minutes? of inactivity", val)
                            if m:
                                current = int(m.group(1))
                                break
                    if current is not None:
                        break
                seen_vals.append(current)
                if current is None or current < 6:
                    lo = probe
                else:
                    hi = probe
                probe = (lo + hi) / 2.0
            ui.diag.append(f"slider_vals={seen_vals}")
    ui.wait("Lock after 6 minutes of inactivity", literal=True, unique=False)
    ui.click("ui_go_back")
    evidence.finish()

    evidence.begin("backup")
    if os.environ["PV_ROW"] == "ios":
        for attempt in range(3):
            tap_above_dock(ui, "ui_backup")
            if ui.optional("ui_backup_and_restore", timeout=6):
                break
            ui.diag.append(f"retry=ui_backup attempt={attempt + 1}")
    else:
        ui.click("ui_backup")
    ui.wait("ui_backup_and_restore", unique=False)
    capture("backup")
    ui.click("action_back")
    evidence.finish()

    evidence.begin("migration")
    if os.environ["PV_ROW"] == "ios":
        for attempt in range(3):
            tap_above_dock(ui, "ui_data_management")
            if ui.optional("ui_export_vault", timeout=6):
                break
            ui.diag.append(f"retry=ui_data_management attempt={attempt + 1}")
    else:
        ui.click("ui_data_management")
    ui.wait("ui_export_vault", unique=False)
    ui.click("exp_migration")
    if os.environ["PV_ROW"] in ("android", "ios"):
        time.sleep(0.5)
        if resolve(ui.nodes(), "ui_export_vault", ui.language, unique=False):
            ui.click("exp_migration")
    ui.wait_absent("ui_export_vault", literal=False)
    ui.wait("exp_migration", unique=False)
    ui.wait("ui_go_back", "button")
    capture("migration")
    ui.click("ui_go_back")
    ui.wait("ui_export_vault", unique=False)
    ui.click("ui_go_back")
    ui.wait_absent("exp_migration", literal=False)
    evidence.finish()

    evidence.begin("lock-cooldown")
    for attempt in range(3):
        ui.click("ui_lock_vault")
        if ui.optional("ui_master_password", role="textbox", timeout=6):
            break
        ui.diag.append(f"retry=ui_lock_vault reason=still_unlocked attempt={attempt + 1}")
    for i in range(5):
        ui.fill("ui_master_password", master + str(i))
        ui.click("ui_unlock_vault")
        expected_err = "error_unlock_failed" if i < 4 else "error_unlock_cooldown"
        if not ui.optional(expected_err, timeout=6, unique=False):
            pending_unlock = resolve(ui.nodes(), "ui_unlock_vault", ui.language, "button")
            if pending_unlock and pending_unlock.get("enabled") is True:
                ui.click("ui_unlock_vault")
        if i < 4:
            ui.wait("error_unlock_failed", unique=False)
            ui.click("ui_dismiss")
            ui.wait_absent("error_unlock_failed", literal=False)
    ui.wait("error_unlock_cooldown", unique=False)
    ui.wait("ui_unlock_vault", "button", enabled=False)
    ui.absent(title)
    ui.wait_absent("error_unlock_cooldown", timeout=45, literal=False)
    ui.wait("ui_master_password", "textbox", enabled=True, timeout=45)
    ui.fill("ui_master_password", master)
    ui.click("ui_unlock_vault")
    if not ui.optional("ui_home", role="button", timeout=6):
        pending_unlock = resolve(ui.nodes(), "ui_unlock_vault", ui.language, "button")
        if pending_unlock and pending_unlock.get("enabled") is True:
            ui.click("ui_unlock_vault")
    return_to_vault_home(ui)
    ui.wait(title, literal=True, unique=False)
    evidence.finish()

    evidence.begin("delete")
    open_credential_detail(ui, title, username)
    ui.click("ui_delete_credential")
    ui.wait("item_trash_notice", unique=False)
    ui.click("action_cancel")
    ui.wait(username, literal=True, unique=False)
    move_to_trash(ui)
    ui.wait(health_titles[0], literal=True, unique=False)
    ui.absent(title)
    restart_and_unlock(ui, app, master, health_titles[0])
    ui.wait(health_titles[0], literal=True, unique=False)
    ui.absent(title)
    evidence.finish()

    evidence.begin("trash-restore")
    ui.click("action_settings")
    ui.click("ui_security_settings")
    if not ui.optional("exp_security", role="button"):
        ui.click("ui_go_back")
        evidence.finish("unsupported")
        evidence.begin("trash-purge")
        evidence.finish("unsupported")
    else:
        ui.click("exp_security")
        if os.environ["PV_ROW"] in ("android", "ios"):
            time.sleep(0.5)
            if resolve(ui.nodes(), "ui_change_master_password", ui.language, unique=False):
                ui.click("exp_security")
        open_trash(ui)
        ui.wait(title, literal=True, unique=False)
        ui.click("item_restore")
        ui.wait_absent(title)
        ui.click("ui_go_back")
        ui.wait("exp_security", "button")
        ui.click("ui_go_back")
        return_to_vault_home(ui)
        open_credential_detail(ui, title, username)
        evidence.finish()

        evidence.begin("trash-purge")
        move_to_trash(ui)
        ui.wait(health_titles[0], literal=True, unique=False)
        ui.click("action_settings")
        ui.click("ui_security_settings")
        ui.click("exp_security")
        if os.environ["PV_ROW"] in ("android", "ios"):
            time.sleep(0.5)
            if resolve(ui.nodes(), "ui_change_master_password", ui.language, unique=False):
                ui.click("exp_security")
        open_trash(ui)
        ui.wait(title, literal=True, unique=False)
        capture("trash")
        if ui.optional("credential_delete_permanently_action", role="button"):
            ui.click("credential_delete_permanently_action")
            ui.wait("ui_delete_credential_permanently", unique=False)
            ui.click("action_delete")
            ui.wait_absent(title)
            restart_and_unlock(ui, app, master, health_titles[0])
            ui.wait(health_titles[0], literal=True, unique=False)
            ui.absent(title)
            ui.click("action_settings")
            ui.click("ui_security_settings")
            ui.click("exp_security")
            if os.environ["PV_ROW"] in ("android", "ios"):
                time.sleep(0.5)
                if resolve(ui.nodes(), "ui_change_master_password", ui.language, unique=False):
                    ui.click("exp_security")
            open_trash(ui)
            ui.absent(title)
            status = "pass"
        else:
            status = "unsupported"
        ui.click("ui_go_back")
        ui.wait("exp_security", "button")
        ui.click("ui_go_back")
        evidence.finish(status)

    evidence.begin("mcp-access")
    if os.environ["PV_ROW"] not in ("linux", "windows"):
        evidence.finish("unsupported")
    else:
        _exercise_desktop_mcp_access(ui, app, master, capture)
        evidence.finish()

    evidence.begin("multi-vault")
    return_to_vault_home(ui)
    if not ui.optional("item_vault_create", role="button"):
        evidence.finish("unsupported")
        return
    second_name = "Synthetic test vault"
    second_password = strong_secret()
    ui.click("item_vault_create")
    ui.fill("item_vault_name", second_name)
    ui.fill("ui_password", second_password)
    ui.click("item_vault_create")
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline and resolve(ui.nodes(), "action_cancel", ui.language, "button"):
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
    ui.absent(health_titles[0])
    evidence.finish()


def _run_headless_mcp_rpc(mcp_bin, token, requests, diag=None):
    env = dict(os.environ)
    env["PASSVAULT_MCP_TOKEN"] = token
    jto = env.get("JAVA_TOOL_OPTIONS", "")
    if jto:
        match = re.search(r'-Duser\.home=(?:"[^"]+"|\S+)', jto)
        if match:
            env["JAVA_TOOL_OPTIONS"] = match.group(0)
        else:
            env.pop("JAVA_TOOL_OPTIONS", None)
    payload = "\n".join(json.dumps(req) for req in requests) + "\n"
    proc = subprocess.run(
        [str(mcp_bin)],
        input=payload,
        capture_output=True,
        text=True,
        env=env,
        timeout=30,
        check=False,
    )
    lines = [line for line in proc.stdout.splitlines() if line.strip()]
    if diag is not None:
        diag.append(f"mcp_rc={proc.returncode} replies={len(lines)}")
    assert proc.returncode == 0, f"passvault-mcp exited with {proc.returncode}"
    return [json.loads(line) for line in lines]


def _exercise_desktop_mcp_access(ui, app, master, capture):
    return_to_vault_home(ui)
    ui.click("action_settings")
    ui.click("exp_mcp_access")
    ui.wait("mcp_token_name", "textbox")
    ui.fill("mcp_token_name", "E2E Headless Agent")
    ui.click("mcp_ttl_never", role=None, unique=False)
    ui.click("mcp_preset_full", role=None, unique=False)
    ui.click("mcp_create_token")
    ui.wait("mcp_master_password", "textbox")
    ui.fill("mcp_master_password", master)
    ui.click("exp_confirm")
    ui.wait("mcp_reveal_title", unique=False)
    ui.cmd("clipboard.set", text="")
    ui.click("mcp_copy_token")
    token = wait_clipboard(ui, lambda text: text.startswith("pvm1_") and len(text) == 69)
    ui.cmd("clipboard.set", text="")
    assert token.startswith("pvm1_"), "Expected PVM1 bearer token on clipboard"
    ui.click("mcp_done")
    ui.wait("E2E Headless Agent", literal=True, unique=False)
    capture("mcp-access")

    launcher_path = os.environ.get("PV_LAUNCHER") or app
    mcp_name = "passvault-mcp.exe" if os.name == "nt" else "passvault-mcp"
    mcp_bin = Path(launcher_path).resolve().parent / mcp_name
    ui.diag.append(f"mcp_bin_exists={mcp_bin.is_file()}")
    assert mcp_bin.is_file(), f"Bundled MCP launcher missing next to {launcher_path}"
    mcp_title = "MCP Headless Note"
    create_tool = "item" + "_create"
    replies = _run_headless_mcp_rpc(
        mcp_bin,
        token,
        [
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-11-25"}},
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {
                "jsonrpc": "2.0",
                "id": 2,
                "method": "tools/call",
                "params": {
                    "name": create_tool,
                    "arguments": {
                        "type": "SECURE_NOTE",
                        "title": mcp_title,
                        "data": {"text": "Created via headless passvault-mcp"},
                    },
                },
            },
        ],
        diag=ui.diag,
    )
    is_err = bool(replies[1].get("result", {}).get("isError")) if len(replies) >= 2 else True
    ui.diag.append(f"mcp_create_has_result={len(replies) == 2 and 'result' in replies[1]} is_error={is_err}")
    assert len(replies) == 2 and "result" in replies[1] and not is_err, "Unexpected MCP create reply"

    ui.click("mcp_revoke_all")
    ui.wait("mcp_no_tokens", unique=False)
    revoked_replies = _run_headless_mcp_rpc(
        mcp_bin,
        token,
        [
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-11-25"}},
            {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "vault_info", "arguments": {}}},
        ],
        diag=ui.diag,
    )
    err_code = revoked_replies[1].get("error", {}).get("code") if len(revoked_replies) >= 2 else None
    ui.diag.append(f"mcp_revoked_code={err_code}")
    assert err_code == -32001, "Revoked token was not rejected with -32001"

    ui.click("ui_go_back")
    return_to_vault_home(ui)
    ui.wait(mcp_title, literal=True, unique=False, timeout=25)
