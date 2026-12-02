import ast
from contextlib import redirect_stdout
import hashlib
import io
import os
from pathlib import Path
import re
import tempfile
import unittest

from e2e import check_result, prepare
from e2e.selectors import labels, resolve

ROOT = Path(__file__).resolve().parents[1]


class PreparationTests(unittest.TestCase):
    def test_matrix_architecture(self):
        for row, (system, arch) in prepare.HOSTS.items():
            prepare.verify_host(row, system, arch.upper())
            with self.assertRaises(RuntimeError):
                prepare.verify_host(row, system, "wrong-architecture")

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

    def test_scenario_strings_exist_in_both_locales(self):
        tree = ast.parse((ROOT / "e2e/scenarios.py").read_text())
        keys = {node.value for node in ast.walk(tree) if isinstance(node, ast.Constant)
                and isinstance(node.value, str) and node.value.startswith(
                    ("ui_", "action_", "nav_", "health_tab_", "error_"))}
        for locale in ("en", "ar"):
            self.assertFalse(keys - labels(locale).keys())


class ResultTests(unittest.TestCase):
    def test_requires_all_cases_and_zero_exit(self):
        for mode in ("full", "smoke"):
            cases = set(check_result.cases(mode))
            raw = check_result.report(mode, cases)
            self.assertTrue(check_result.verify(raw, mode, "0"))
            self.assertFalse(check_result.verify(raw, mode, "1"))
            cases.pop()
            self.assertFalse(check_result.verify(check_result.report(mode, cases), mode, "0"))

    def test_rejects_skips_missing_duplicate_and_raw_diagnostics(self):
        raw = check_result.report("smoke", set(check_result.SMOKE))
        for bad in (raw.replace(b"onboarding", b"unexpected"), raw.replace(b"onboarding", b"credential-create"),
                    raw.replace(b"</testsuite>", b"<skipped/></testsuite>"),
                    raw + b"<!--synthetic-secret-->", raw.replace(b'errors="0"', b'errors="1"')):
            with self.assertRaises(ValueError):
                check_result.verify(bad, "smoke", "0")

    def test_only_allowlisted_values_serialized(self):
        raw = check_result.report("full", {"synthetic-secret"})
        self.assertNotIn(b"synthetic-secret", raw)
        self.assertFalse(check_result.verify(raw, "full", "0"))


class WorkflowTests(unittest.TestCase):
    def test_all_actions_are_pinned_and_report_upload_is_narrow(self):
        yaml = (ROOT / ".github/workflows/ui-e2e-tests.yml").read_text()
        actions = re.findall(r"(?m)^\s*-?\s*uses:\s*(.+)$", yaml)
        self.assertGreaterEqual(len(actions), 5)
        for action in actions:
            self.assertRegex(action, r"^[\w./-]+@[a-f0-9]{40} # v[\d.]+$")
        self.assertEqual(yaml.count("9a013652687bddc5a01d2aaf3991553a899648ca"), 2)
        self.assertIn('path: ${{ env.PV_WORK }}/junit.xml', yaml)
        self.assertLess(yaml.index("run: python -m e2e.start_client"),
                        yaml.index("uses: ui-test-actions/"))
