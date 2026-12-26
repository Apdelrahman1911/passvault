import ast
import binascii
from contextlib import redirect_stdout
import hashlib
import io
import os
from pathlib import Path
import re
import struct
import sys
import tempfile
import types
import unittest
from unittest import mock
import zlib

from e2e import check_result, prepare
from e2e.scenarios import UI, move_to_trash, sanitized_png, strong_secret, tap_above_dock
from e2e.selectors import labels, resolve

ROOT = Path(__file__).resolve().parents[1]


class PreparationTests(unittest.TestCase):
    def test_matrix_architecture(self):
        for row, (system, arch) in prepare.HOSTS.items():
            prepare.verify_host(row, system, arch.upper())
            with self.assertRaises(RuntimeError):
                prepare.verify_host(row, system, "wrong-architecture")

    def test_android_screenshot_variant_is_reserved_for_full_runs(self):
        self.assertEqual(prepare.android_variant("smoke"), "debug")
        self.assertEqual(prepare.android_variant("full"), "storeScreenshot")
        self.assertEqual(prepare.android_variant("gallery"), "storeScreenshot")

    def test_token_digest_mask_and_exclusive_creation(self):
        with tempfile.TemporaryDirectory() as temp, redirect_stdout(io.StringIO()) as log:
            path = Path(temp, "token")
            digest = prepare.token(path)
            token = path.read_text()
            self.assertRegex(token, r"^[0-9a-f]{64}$")
            self.assertEqual(digest, hashlib.sha256(token.encode()).hexdigest())
            self.assertEqual(log.getvalue(), f"::add-mask::{token}\n")
            if os.name != "nt":
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            with self.assertRaises(FileExistsError):
                prepare.token(path)


class SelectorTests(unittest.TestCase):
    def test_id_precedes_translated_name(self):
        field = {"id": "field", "resource_id": "com.passvault:id/unlock.password"}
        other = {"id": "other", "name": labels("ar")["ui_master_password"]}
        self.assertIs(resolve([field, other], "ui_master_password", "ar", "textbox"), field)

    def test_localized_label_projects_to_its_control(self):
        for locale in ("en", "ar"):
            button = {"id": "control", "role": "button"}
            child = {"id": "text", "role": "text", "parent_id": "control",
                     "name": labels(locale)["ui_get_started"]}
            self.assertIs(resolve([button, child], "ui_get_started", locale, "button"), button)

    def test_reject_duplicate_and_hidden(self):
        node = {"id": "one", "name": "fixture"}
        self.assertIsNone(resolve([{**node, "visible": False}], "fixture", literal=True))
        with self.assertRaises(ValueError):
            resolve([node, {**node, "id": "two"}], "fixture", literal=True)

    def test_wait_retries_transient_duplicates_then_rejects_persistent_ones(self):
        node = {"id": "one", "name": "fixture"}
        frames = [[node, {**node, "id": "two"}], [node]]

        class FakeUI(UI):
            def nodes(self):
                self.last_nodes = frames.pop(0) if len(frames) > 1 else frames[0]
                return self.last_nodes

        self.assertEqual(FakeUI(None).wait("fixture", literal=True, timeout=5)["id"], "one")
        frames[:] = [[node, {**node, "id": "two"}]]
        with self.assertRaises(ValueError):
            FakeUI(None).wait("fixture", literal=True, timeout=0.6)

    def test_redacted_password_textbox_and_role_aliases(self):
        pwd = {"id": "p1", "role": "password text", "name": "", "properties": {"password": True, "editable": True}}
        self.assertIs(resolve([pwd], "ui_master_password", "en", "textbox"), pwd)
        mac_pwd = {"id": "m1", "role": "textfield", "name": "", "text": ""}
        self.assertIs(resolve([mac_pwd], "ui_master_password", "en", "textbox"), mac_pwd)
        ios_pwd = {"id": "i1", "role": "AXSecureTextField", "canonical_role": "textbox", "name": ""}
        self.assertIs(resolve([ios_pwd], "ui_master_password", "en", "textbox"), ios_pwd)
        x86sim_pwd = {"id": "r1", "role": "textfield", "label": "Secure field", "value": "", "password": True,
                      "accessibility_id": "", "properties": {"editable": True, "password": True}}
        self.assertIs(resolve([x86sim_pwd], "ui_master_password", "en", "textbox"), x86sim_pwd)
        x86sim_plain = {"id": "r2", "role": "textfield", "label": "Search", "accessibility_id": "",
                        "properties": {"editable": True}}
        self.assertIsNone(resolve([x86sim_plain], "ui_master_password", "en", "textbox"))
        android_other = {"id": "a1", "role": "textbox", "resource_id": "com.passvault:id/onboard.password",
                         "properties": {"password": True, "editable": True}}
        self.assertIsNone(resolve([android_other], "ui_confirm_password", "en", "textbox"))
        pwd2 = {"id": "p2", "role": "password text", "name": "", "bounds": {"x": 0, "y": 500, "width": 200, "height": 50},
                "properties": {"password": True, "editable": True}}
        pwd1 = {**pwd, "bounds": {"x": 0, "y": 200, "width": 200, "height": 50}}
        self.assertIs(resolve([pwd2, pwd1], "ui_password_optional", "en", "textbox"), pwd1)
        self.assertIs(resolve([pwd2, pwd1], "ui_totp_setup_key_or_uri", "en", "textbox"), pwd2)
        totp_copy = {"id": "tc", "role": "button", "accessibility_id": "totp.copy"}
        pw_copy = {"id": "pc", "role": "button", "accessibility_id": "credential.copyPassword"}
        self.assertIs(resolve([pw_copy, totp_copy], "ui_copy_value", "en", "button", substitution="ui_totp_code"), totp_copy)
        self.assertIs(resolve([pw_copy, totp_copy], "ui_copy_value", "en", "button", substitution="ui_password"), pw_copy)
        with self.assertRaises(ValueError):
            resolve([pwd2, pwd1], "ui_master_password", "en", "textbox")

    def test_merged_comma_semantics_and_navigation_rail(self):
        row = {"id": "r1", "role": "push button", "name": "Test login 1234, tester@example.invalid"}
        self.assertIs(resolve([row], "Test login 1234", literal=True), row)
        home = {"id": "h", "role": "push button", "name": labels("en")["ui_home"],
                "bounds": {"x": 10, "y": 100, "width": 80, "height": 40}}
        rail_gen = {"id": "g1", "role": "push button", "name": labels("en")["ui_password_generator"],
                    "bounds": {"x": 10, "y": 200, "width": 80, "height": 40}}
        hdr_gen = {"id": "g2", "role": "push button", "name": labels("en")["ui_password_generator"],
                   "bounds": {"x": 600, "y": 20, "width": 80, "height": 40}}
        self.assertIs(resolve([home, rail_gen, hdr_gen], "ui_password_generator", "en", "button"), rail_gen)
        unfav_label = labels("en")["action_unfavorite"]
        merged_row = {"id": "row", "role": "XCUIElementTypeButton", "name": f"Title, user, {unfav_label}"}
        fav_btn = {"id": "fav", "parent_id": "row", "role": "XCUIElementTypeButton", "name": unfav_label}
        fav_icon = {"id": "ico", "parent_id": "fav", "role": "XCUIElementTypeImage", "name": unfav_label}
        self.assertIs(resolve([merged_row, fav_btn, fav_icon], "action_unfavorite", "en", "button"), fav_btn)
        self.assertIs(resolve([merged_row, fav_btn, fav_icon], "action_unfavorite", "en"), fav_btn)

    def test_scenario_strings_exist_in_both_locales(self):
        prefixes = ("ui_", "action_", "nav_", "health_tab_", "error_", "item_", "exp_", "workspace_", "credential_delete_")
        keys = set()
        for rel in ("e2e/scenarios.py", "e2e/gallery.py"):
            tree = ast.parse((ROOT / rel).read_text())
            keys |= {node.value for node in ast.walk(tree) if isinstance(node, ast.Constant)
                     and isinstance(node.value, str) and node.value.startswith(prefixes)}
        for locale in ("en", "ar"):
            self.assertFalse(keys - labels(locale).keys())

    def test_strong_secret_has_all_classes_and_no_repeats(self):
        for _ in range(200):
            s = strong_secret()
            self.assertEqual(len(s), 20)
            self.assertEqual(len(set(s)), 20)
            self.assertTrue(any(c.islower() for c in s))
            self.assertTrue(any(c.isupper() for c in s))
            self.assertTrue(any(c.isdigit() for c in s))
            self.assertTrue(any(not c.isalnum() for c in s))


class ScreenshotTests(unittest.TestCase):
    def test_png_metadata_is_removed_and_corrupt_data_rejected(self):
        def chunk(kind, data):
            return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", binascii.crc32(kind + data))

        header = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 0, 0, 0, 0))
        pixels = chunk(b"IDAT", zlib.compress(b"\0\0"))
        end = chunk(b"IEND", b"")
        png = header + pixels + end
        with_metadata = header + chunk(b"tEXt", b"Comment\0synthetic-secret") + pixels + end
        self.assertEqual(sanitized_png(with_metadata), png)
        with self.assertRaises(ValueError):
            sanitized_png(with_metadata[:-1])


class TapAboveDockTests(unittest.TestCase):
    def test_infers_nonzero_viewport_height_when_snapshot_omits_it(self):
        label = labels("en")["item_trash"]
        behind = {"id": "target", "role": "button", "name": label,
                  "bounds": {"x": 0, "y": 800, "width": 100, "height": 40}}
        cleared = {"id": "target", "role": "button", "name": label,
                   "bounds": {"x": 0, "y": 300, "width": 100, "height": 40}}
        sequence = [behind, cleared]
        state = {"idx": -1, "node": None}
        calls = []

        class FakeUI:
            def __init__(self):
                self.language = "en"
                self.diag = []
                self.last_nodes = []
                self.last_snapshot = {}  # "viewport" deliberately omitted

            def wait(self, key, role=None, enabled=None):
                state["idx"] += 1
                state["node"] = sequence[state["idx"]]
                return state["node"]

            def nodes(self):
                return [state["node"]]

            def cmd(self, command, **params):
                calls.append((command, params))
                return {}

        with mock.patch("e2e.scenarios.time.sleep"):
            tap_above_dock(FakeUI(), "item_trash")

        self.assertEqual([c for c, _ in calls], ["pointer.drag", "pointer.click"])
        _, drag = calls[0]
        _, click = calls[1]
        # A docked control (cy=820) sits below dock_top-24, so it must be dragged clear first.
        self.assertEqual(set(drag), {"x", "y", "end_x", "end_y", "duration_ms"})
        self.assertNotEqual(drag["y"], drag["end_y"])
        self.assertGreater(drag["y"], 0)
        self.assertGreater(drag["end_y"], 0)
        self.assertGreater(drag["x"], 0)
        self.assertEqual(drag["end_x"], drag["x"])
        # Once scrolled clear (cy=320), the single tap lands above the inferred dock.
        self.assertGreater(click["y"], 0)
        self.assertLess(click["y"], int(844 * 0.88) - 24)


class MoveToTrashTests(unittest.TestCase):
    def test_dismiss_mobile_keyboard_ignores_bottom_row_ios_keyboard_done_key(self):
        done_label = labels("en")["ui_done"]
        keyboard_done = {
            "id": "kbd-done",
            "role": "button",
            "label": done_label,
            "bounds": {"x": 290, "y": 755, "width": 92, "height": 42},
        }
        accessory_done = {
            "id": "acc-done",
            "role": "button",
            "label": done_label,
            "bounds": {"x": 300, "y": 490, "width": 74, "height": 48},
        }
        calls = []

        class FakeUI(UI):
            def __init__(self, nodes_list):
                super().__init__(None)
                self._nodes = nodes_list
                self.snapshot_id = "snap-1"
                self.last_snapshot = {"viewport": {"width": 390, "height": 844}}

            def nodes(self):
                self.last_nodes = self._nodes
                return self._nodes

            def cmd(self, command, **params):
                calls.append((command, params))
                return {}

        fake_agent = types.SimpleNamespace(ClientError=RuntimeError)
        with mock.patch.dict(sys.modules, {"agent": fake_agent}), \
                mock.patch.dict(os.environ, {"PV_ROW": "ios"}), \
                mock.patch("e2e.scenarios.time.sleep"):
            FakeUI([keyboard_done]).dismiss_mobile_keyboard()
            self.assertEqual(calls, [])

            FakeUI([keyboard_done, accessory_done]).dismiss_mobile_keyboard()
            self.assertEqual(calls, [("element.click", {"snapshot_id": "snap-1", "id": "acc-done"})])

    def test_dismiss_mobile_keyboard_filters_transient_errors_and_propagates_backend_failed(self):
        class FakeClientError(RuntimeError):
            def __init__(self, code):
                super().__init__(code)
                self.code = code

        accessory_done = {
            "id": "acc-done",
            "role": "button",
            "accessibility_id": "nav.dismissKeyboard",
            "bounds": {"x": 300, "y": 490, "width": 74, "height": 48},
        }

        class FailingUI(UI):
            def __init__(self, code):
                super().__init__(None)
                self._code = code
                self.snapshot_id = "snap-1"
                self.last_snapshot = {"viewport": {"width": 390, "height": 844}}

            def nodes(self):
                self.last_nodes = [accessory_done]
                return self.last_nodes

            def cmd(self, command, **params):
                raise FakeClientError(self._code)

        fake_agent = types.SimpleNamespace(ClientError=FakeClientError)
        with mock.patch.dict(sys.modules, {"agent": fake_agent}), \
                mock.patch.dict(os.environ, {"PV_ROW": "ios"}), \
                mock.patch("e2e.scenarios.time.sleep"):
            for ignored in ("stale_snapshot", "element_not_actionable", "element_not_found"):
                FailingUI(ignored).dismiss_mobile_keyboard()
            with self.assertRaises(FakeClientError):
                FailingUI("backend_failed").dismiss_mobile_keyboard()

    def test_cmd_retries_screenshot_capture_on_backend_failed(self):
        class FakeClientError(RuntimeError):
            def __init__(self, code):
                super().__init__(code)
                self.code = code

        attempts = {"count": 0}

        class FakeClient:
            def command(self, command, params, req_id):
                attempts["count"] += 1
                if attempts["count"] < 3:
                    raise FakeClientError("backend_failed")
                return {"ok": True, "result": {"png_b64": "AAAA"}}

        fake_agent = types.SimpleNamespace(ClientError=FakeClientError)
        with mock.patch.dict(sys.modules, {"agent": fake_agent}), \
                mock.patch("e2e.scenarios.time.sleep"):
            result = UI(FakeClient()).cmd("screenshot.capture")
        self.assertEqual(result, {"png_b64": "AAAA"})
        self.assertEqual(attempts["count"], 3)

    def test_ignores_item_history_restore_on_live_detail_and_retries_on_ios(self):
        node_to_trash = {"id": "t1", "role": "button", "name": labels("en")["item_to_trash"]}
        node_restore = {"id": "r1", "role": "button", "name": labels("en")["item_restore"]}
        node_edit = {"id": "e1", "role": "button", "name": labels("en")["action_edit"]}
        notice = {"id": "n1", "role": "button", "name": labels("en")["item_trash_notice"]}

        class FakeUI:
            language = "en"

            def __init__(self):
                self.diag = []
                self.optional_calls = 0
                self.click_calls = []

            def nodes(self):
                return [node_to_trash, node_restore, node_edit]

            def optional(self, key, **opts):
                self.optional_calls += 1
                return None if self.optional_calls == 1 else notice

            def click(self, key, **opts):
                self.click_calls.append(key)

        ui = FakeUI()
        with mock.patch.dict(os.environ, {"PV_ROW": "ios"}), mock.patch("e2e.scenarios.tap_above_dock") as tap:
            move_to_trash(ui)

        self.assertEqual([c.args for c in tap.call_args_list],
                         [(ui, "item_to_trash"), (ui, "item_to_trash")])
        self.assertNotIn("trash_confirmed_by_retry=1", ui.diag)
        self.assertIn("retry=item_to_trash reason=notice_missing attempt=1", ui.diag)
        self.assertEqual(ui.click_calls, ["item_to_trash"])

    def test_accepts_vault_home_return_as_already_trashed(self):
        search_node = {"id": "s1", "role": "button", "name": labels("en")["ui_search_credentials"]}

        class FakeUI:
            language = "en"

            def __init__(self):
                self.diag = []
                self.wait_calls = []
                self.click_calls = []

            def nodes(self):
                return [search_node]

            def optional(self, key, **opts):
                return None

            def click(self, key, **opts):
                self.click_calls.append(key)

            def wait(self, key, **opts):
                self.wait_calls.append((key, opts))
                return None

        ui = FakeUI()
        with mock.patch.dict(os.environ, {"PV_ROW": "android"}):
            result = move_to_trash(ui)

        self.assertIsNone(result)
        self.assertIn("trash_confirmed_by_retry=1", ui.diag)
        self.assertFalse(any(key == "item_trash_notice" for key, _ in ui.wait_calls))

    def test_clicks_top_bar_delete_directly_without_tap_above_dock_on_ios(self):
        delete_node = {"id": "d1", "role": "button", "accessibility_id": "credential.delete",
                       "name": labels("en")["ui_delete_credential"]}
        notice = {"id": "n1", "role": "button", "name": labels("en")["item_trash_notice"]}

        for include_trash, expected in (
            (False, ["ui_delete_credential", "action_delete"]),
            (True, ["ui_delete_credential", "item_to_trash"]),
        ):
            nodes = [delete_node]
            if include_trash:
                nodes.append({"id": "t1", "role": "button", "name": labels("en")["item_to_trash"]})

            class FakeUI:
                language = "en"

                def __init__(self):
                    self.diag = []
                    self.optional_calls = 0
                    self.click_calls = []

                def nodes(self):
                    return nodes

                def optional(self, key, **opts):
                    self.optional_calls += 1
                    return notice if self.optional_calls == 1 else None

                def click(self, key, **opts):
                    self.click_calls.append(key)

            ui = FakeUI()
            with mock.patch.dict(os.environ, {"PV_ROW": "ios"}), \
                    mock.patch("e2e.scenarios.tap_above_dock") as tap:
                move_to_trash(ui)

            with self.subTest(include_trash=include_trash):
                tap.assert_not_called()
                self.assertEqual(ui.click_calls, expected)


class ResultTests(unittest.TestCase):
    revision = "a" * 40
    row = "linux"

    def fixture(self, mode):
        evidence = check_result.Evidence(mode)
        for key in check_result.cases(mode):
            evidence.begin(key)
            evidence.finish()
        return evidence

    def verify(self, evidence, status="0", raw=None, manifest=None):
        return check_result.verify(
            raw if raw is not None else check_result.report(evidence.results),
            manifest if manifest is not None else evidence.manifest(self.revision, self.row),
            evidence.mode, self.row, self.revision, status,
        )

    def test_requires_all_required_cases_and_zero_exit(self):
        for mode in ("full", "smoke", "gallery"):
            evidence = self.fixture(mode)
            self.assertTrue(self.verify(evidence))
            self.assertFalse(self.verify(evidence, status="1"))
            evidence.results["onboarding"] = ("unreached", 0)
            self.assertFalse(self.verify(evidence))

    def test_failed_unreached_and_unsupported_are_distinct(self):
        evidence = check_result.Evidence("full")
        evidence.begin("trash-restore")
        evidence.finish("unsupported")
        evidence.begin("delete")
        evidence.finish("fail")
        raw = check_result.report(evidence.results)
        self.assertIn(b'failures="1"', raw)
        self.assertIn(b'message="unsupported"', raw)
        self.assertIn(b'message="unreached"', raw)
        self.assertFalse(self.verify(evidence))
        complete = self.fixture("full")
        complete.results["trash-purge"] = ("unsupported", 2)
        self.assertTrue(self.verify(complete))

    def test_rejects_tampered_junit_and_nonallowlisted_manifest(self):
        evidence = self.fixture("smoke")
        raw = check_result.report(evidence.results)
        for bad in (raw.replace(b"onboarding", b"unexpected"), raw.replace(b"onboarding", b"credential-create"),
                    raw.replace(b"</testsuite>", b"<skipped/></testsuite>"),
                    raw + b"<!--synthetic-secret-->", raw.replace(b'errors="0"', b'errors="1"')):
            with self.assertRaises(ValueError):
                self.verify(evidence, raw=bad)
        manifest = evidence.manifest(self.revision, self.row)
        manifest["screenshots"] = ["../synthetic-secret.png"]
        with self.assertRaises(ValueError):
            self.verify(evidence, manifest=manifest)
        manifest["screenshots"] = []
        manifest["cases"][0]["status"] = "unsupported"
        with self.assertRaises(ValueError):
            self.verify(evidence, manifest=manifest)


class WorkflowTests(unittest.TestCase):
    def test_all_actions_are_pinned_and_report_upload_is_narrow(self):
        yaml = (ROOT / ".github/workflows/ui-e2e-tests.yml").read_text()
        actions = re.findall(r"(?m)^\s*-?\s*uses:\s*(.+)$", yaml)
        self.assertGreaterEqual(len(actions), 5)
        for action in actions:
            if action in {"./.github/actions/apple-linux-setup", "./.github/actions/gradle-offline-repo"}:
                continue
            self.assertRegex(action, r"^[\w./-]+@[a-f0-9]{40} # v[\d.]+$")
        self.assertEqual(yaml.count("08b217d7d09cf1504d99a7dc920212b2a0a669c5"), 2)
        gallery_yaml = (ROOT / ".github/workflows/visual-gallery.yml").read_text()
        self.assertEqual(gallery_yaml.count("08b217d7d09cf1504d99a7dc920212b2a0a669c5"), 2)
        direct_yaml = (ROOT / ".github/workflows/ios-direct-install.yml").read_text()
        self.assertEqual(direct_yaml.count("08b217d7d09cf1504d99a7dc920212b2a0a669c5"), 1)
        self.assertNotIn("macos-", yaml)
        self.assertIn("ios-backend: ${{ matrix.row == 'ios' && 'x86sim' || 'auto' }}", yaml)
        self.assertIn('path: ${{ env.PV_WORK }}/junit.xml', yaml)
        self.assertIn('${{ env.PV_WORK }}/evidence.json', yaml)
        self.assertIn('${{ env.PV_WORK }}/screenshots/*.png', yaml)
        self.assertIn('at-spi2-core xclip', yaml)
        self.assertLess(yaml.index("run: python -m e2e.start_client"),
                        yaml.index("uses: ui-test-actions/"))

    def test_item_to_trash_disambiguates_topbar_and_body_triggers(self):
        from e2e.selectors import resolve, labels
        trash_label = labels("en")["item_to_trash"]
        cancel_label = labels("en")["action_cancel"]
        # Both TopAppBar (credential.delete) and body ItemActions render "Move to trash" on Desktop.
        nodes_no_dialog = [
            {"id": "top", "role": "button", "label": trash_label, "accessibility_id": "credential.delete",
             "bounds": {"x": 720, "y": 40, "width": 40, "height": 40}, "visible": True, "enabled": True},
            {"id": "body", "role": "button", "label": trash_label,
             "bounds": {"x": 80, "y": 460, "width": 600, "height": 48}, "visible": True, "enabled": True},
        ]
        chosen = resolve(nodes_no_dialog, "item_to_trash", "en", "button", unique=True)
        self.assertEqual(chosen["id"], "top")
        # When confirmation dialog is open, prefer dialog.confirm / button aligned with Cancel.
        nodes_with_dialog = nodes_no_dialog + [
            {"id": "cancel", "role": "button", "label": cancel_label,
             "bounds": {"x": 360, "y": 320, "width": 90, "height": 40}, "visible": True, "enabled": True},
            {"id": "confirm", "role": "button", "label": trash_label, "accessibility_id": "dialog.confirm",
             "bounds": {"x": 460, "y": 320, "width": 120, "height": 40}, "visible": True, "enabled": True},
        ]
        confirmed = resolve(nodes_with_dialog, "item_to_trash", "en", "button", unique=True)
        self.assertEqual(confirmed["id"], "confirm")
