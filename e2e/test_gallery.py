"""Unit tests for the PV_MODE=gallery screenshot walkthrough and gallery bundle."""
import binascii
import json
import shutil
import struct
import tempfile
import unittest
import zlib
from pathlib import Path

from e2e import build_gallery_index, check_result, gallery, prepare
from e2e.selectors import labels


def png_bytes(width, height):
    """Build a tiny valid RGB PNG with correctly sized IHDR metadata."""
    def chunk(kind, data):
        return (
            struct.pack(">I", len(data)) + kind + data
            + struct.pack(">I", binascii.crc32(kind + data) & 0xFFFFFFFF)
        )
    header = b"\x89PNG\r\n\x1a\n" + chunk(
        b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
    pixels = b"".join(b"\0" + b"\0\0\0" * width for _ in range(height))
    return header + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b"")


class GalleryPreparationTests(unittest.TestCase):
    def test_gallery_android_variant_uses_the_screenshot_apk(self):
        self.assertEqual(prepare.android_variant("smoke"), "debug")
        self.assertEqual(prepare.android_variant("full"), "storeScreenshot")
        self.assertEqual(prepare.android_variant("gallery"), "storeScreenshot")


class GalleryEvidenceTests(unittest.TestCase):
    revision = "b" * 40
    row = "linux"

    def fixture(self, mode, optional_unsupported=False):
        evidence = check_result.Evidence(mode)
        for key in check_result.cases(mode):
            evidence.begin(key)
            unsupported = optional_unsupported and key in check_result.optional_cases(mode)
            evidence.finish("unsupported" if unsupported else "pass")
        return evidence

    def verify(self, evidence, status="0", manifest=None):
        return check_result.verify(
            check_result.report(evidence.results),
            manifest or evidence.manifest(self.revision, self.row),
            evidence.mode, self.row, self.revision, status,
        )

    def test_gallery_case_list_and_screens_are_complete_and_ordered(self):
        self.assertEqual(check_result.cases("gallery"), check_result.GALLERY_CASES)
        self.assertEqual(len(check_result.GALLERY_CASES), 10)
        self.assertEqual(len(check_result.GALLERY_SCREENS), 62)
        self.assertEqual(sorted(check_result.GALLERY_SCREENS),
                         [f"{index:02d}-{name}" for index, name in enumerate((
                             "welcome", "onboarding-create-vault", "onboarding-confirm-password",
                             "onboarding-security-overview", "vault-empty",
                             "credential-create-form", "typed-item-create-form",
                             "typed-item-detail", "vault-home-populated", "credential-detail",
                             "credential-edit", "add-custom-field-dialog",
                             "discard-changes-dialog", "credential-detail-totp",
                             "delete-credential-dialog", "favorites-filtered", "search-results",
                             "search-no-results", "new-folder-dialog", "folders-view",
                             "delete-folder-dialog", "two-factor-codes", "generator-password",
                             "generator-passphrase", "generator-username", "health-overview",
                             "health-weak", "health-duplicates", "health-duplicate-dialog",
                             "health-old", "settings-main", "settings-vault-info-dialog",
                             "settings-appearance-light", "settings-appearance-dark",
                             "vault-home-dark", "settings-arabic-rtl", "vault-home-arabic-rtl",
                             "backup-create-tab", "backup-restore-tab", "data-management",
                             "export-vault", "import-vault", "migration-wizard",
                             "security-settings", "change-password-dialog", "advanced-security",
                             "trash", "recovery-kit", "emergency-access", "audit-log",
                             "scheduled-backups", "sync-devices", "encrypted-sharing",
                             "developer-tools", "dev-vault-profiles", "lock-screen",
                             "unlock-error", "unlock-forgot-dialog", "multi-vault-create",
                             "multi-vault-switched", "item-type-dropdown-open",
                             "typed-item-expiry-picker",
                         ), 1)])

    def test_valid_gallery_evidence_passes(self):
        evidence = self.fixture("gallery")
        evidence.screens = set(check_result.GALLERY_SCREENS)
        self.assertTrue(self.verify(evidence))
        self.assertFalse(self.verify(evidence, status="1"))
        optional = self.fixture("gallery", optional_unsupported=True)
        self.assertTrue(self.verify(optional))

    def test_gallery_rejects_non_allowlisted_or_legacy_screenshots(self):
        evidence = self.fixture("gallery")
        manifest = evidence.manifest(self.revision, self.row)
        for bad in (["99-not-a-screen.png"], ["welcome.png"], ["../synthetic-secret.png"]):
            manifest["screenshots"] = bad
            with self.assertRaises(ValueError):
                self.verify(evidence, manifest=manifest)
        manifest["screenshots"] = [
            "01-welcome.png", "36-settings-arabic-rtl.png", "60-multi-vault-switched.png",
        ]
        self.assertTrue(self.verify(evidence, manifest=manifest))

    def test_gallery_screenshot_names_stay_out_of_smoke_and_full_allowlists(self):
        for mode in ("smoke", "full"):
            evidence = self.fixture(mode)
            manifest = evidence.manifest(self.revision, self.row)
            manifest["screenshots"] = ["01-welcome.png"]
            with self.assertRaises(ValueError):
                self.verify(evidence, manifest=manifest)

    def test_gallery_optional_checkpoints_may_be_unsupported(self):
        evidence = check_result.Evidence("gallery")
        for key in check_result.cases("gallery"):
            evidence.begin(key)
            evidence.finish("unsupported" if key == "sync-and-devtools" else "pass")
        self.assertTrue(self.verify(evidence))
        required = check_result.Evidence("gallery")
        required.begin("onboarding")
        with self.assertRaises(AssertionError):
            required.finish("unsupported")


class FakeUI:
    language = "en"

    def __init__(self, nodes, viewport=None):
        self._nodes = list(nodes)
        self.last_nodes = list(nodes)
        self.last_snapshot = {"viewport": viewport or {"width": 400, "height": 800}}

    def nodes(self):
        self.last_nodes = list(self._nodes)
        return self.last_nodes


class GalleryAuditTests(unittest.TestCase):
    def test_zero_size_out_of_bounds_and_dock_occluded_controls_are_reported(self):
        dock = {
            "id": "dock-home", "role": "button", "name": labels("en")["ui_home"],
            "bounds": {"x": 10, "y": 740, "width": 50, "height": 40},
        }
        dock_settings = {
            "id": "dock-settings", "role": "button", "name": labels("en")["action_settings"],
            "bounds": {"x": 70, "y": 740, "width": 50, "height": 40},
        }
        dock_two_factor = {
            "id": "dock-2fa", "role": "button", "name": labels("en")["ui_two_factor_codes"],
            "bounds": {"x": 130, "y": 740, "width": 50, "height": 40},
        }
        dock_fab = {
            "id": "dock-fab", "role": "button", "resource_id": "com.passvault:id/vault.create",
            "bounds": {"x": 180, "y": 740, "width": 48, "height": 48},
        }
        nodes = [
            dock,
            dock_settings,
            dock_two_factor,
            dock_fab,
            {"id": "zero", "role": "button", "name": "Zero", "enabled": True,
             "bounds": {"x": 10, "y": 100, "width": 0, "height": 40}},
            {"id": "wide", "role": "textbox", "name": "Wide", "enabled": True,
             "bounds": {"x": 390, "y": 120, "width": 40, "height": 30}},
            {"id": "behind", "role": "button", "name": "Behind", "enabled": True,
             "bounds": {"x": 10, "y": 730, "width": 100, "height": 40}},
        ]
        result = gallery.audit_screen(
            FakeUI(nodes), "01-welcome", png=png_bytes(400, 800))
        kinds = [issue["kind"] for issue in result["issues"]]
        self.assertIn("zero_size", kinds)
        self.assertIn("outside_viewport", kinds)
        self.assertIn("dock_occluded", kinds)
        self.assertEqual(result["width"], 400)
        self.assertEqual(result["height"], 800)
        self.assertEqual(result["node_count"], 7)
        self.assertFalse(any(
            issue.get("kind") == "dock_occluded" and issue.get("role") == "button"
            and issue.get("bounds", {}).get("y") == 740
            for issue in result["issues"]
        ))

    def test_rtl_requires_back_control_on_the_right_half_and_right_of_ltr(self):
        ar_back = labels("ar")["ui_go_back"]
        left = [{"id": "back", "role": "button", "name": ar_back,
                 "bounds": {"x": 12, "y": 20, "width": 90, "height": 40}}]
        right = [{"id": "back", "role": "button", "name": ar_back,
                  "bounds": {"x": 298, "y": 20, "width": 90, "height": 40}}]
        left_ui = FakeUI(left)
        left_ui.language = "ar"
        right_ui = FakeUI(right)
        right_ui.language = "ar"
        left_result = gallery.audit_screen(
            left_ui, "36-settings-arabic-rtl", png=png_bytes(400, 800), ltr_back_x=12)
        right_result = gallery.audit_screen(
            right_ui, "36-settings-arabic-rtl", png=png_bytes(400, 800), ltr_back_x=12)
        self.assertFalse(left_result["rtl"]["ok"])
        self.assertIn("rtl_not_mirrored", [issue["kind"] for issue in left_result["issues"]])
        self.assertTrue(right_result["rtl"]["ok"])
        self.assertTrue(right_result["rtl"]["mirrored"])
        self.assertTrue(right_result["rtl"]["right_half"])
        self.assertNotIn("rtl_not_mirrored", [issue["kind"] for issue in right_result["issues"]])

    def test_missing_viewport_and_bounds_are_warnings_not_crashes(self):
        nodes = [
            {"id": "b", "role": "button", "name": "No geometry", "enabled": True},
            {"id": "hidpi", "role": "button", "name": "HiDPI", "enabled": True,
             "bounds": {"x": 1400, "y": 900, "width": 80, "height": 40}},
        ]
        ui = FakeUI(nodes)
        ui.last_snapshot = {}
        result = gallery.audit_screen(ui, "01-welcome", png=png_bytes(1280, 800))
        kinds = [warning["kind"] for warning in result["warnings"]]
        self.assertIn("missing_viewport", kinds)
        self.assertIn("missing_bounds", kinds)
        self.assertNotIn("outside_viewport", [issue["kind"] for issue in result["issues"]])


class GalleryBuildTests(unittest.TestCase):
    screens = ["01-welcome", "02-onboarding-create-vault", "36-settings-arabic-rtl"]

    def make_input(self, root):
        for index, platform in enumerate(build_gallery_index.PLATFORMS):
            shots = Path(root, platform, "screenshots")
            shots.mkdir(parents=True)
            for order, screen in enumerate(self.screens):
                width = 390 + index * 10
                height = 844 + order
                (shots / f"{screen}.png").write_bytes(png_bytes(width, height))
            (Path(root, platform) / "evidence.json").write_text(
                json.dumps({"schema": 1, "mode": "gallery", "platform": platform}),
                encoding="utf-8")
            (Path(root, platform) / "gallery_audit.json").write_text(json.dumps({
                "schema": 1,
                "platform": platform,
                "screens": [{
                    "screen": "01-welcome", "width": 390, "height": 844,
                    "node_count": 5, "interactive_count": 2,
                    "issues": [{"kind": "zero_size", "role": "button"}],
                    "warnings": [{"kind": "missing_bottom_dock"}],
                }, {
                    "screen": "36-settings-arabic-rtl", "width": 390, "height": 844,
                    "node_count": 9, "interactive_count": 3,
                    "issues": [],
                    "warnings": [],
                    "rtl": {"checked": True, "ok": True, "back_x": 300, "midpoint": 200},
                }],
                "skipped": [{
                    "checkpoint": "sync-and-devtools", "screen": "52-sync-devices",
                    "reason": "skipped_not_present",
                }],
                "summary": {"screens": 2, "issues": 1, "warnings": 1, "skipped": 1},
            }), encoding="utf-8")
        # Files outside the allowlist must never be copied into the bundle.
        (Path(root, "linux", "screenshots") / "99-secret.png").write_bytes(png_bytes(10, 10))

    def test_bundle_contains_platforms_indexes_and_manifest(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "input"
            output = root / "output"
            source.mkdir()
            self.make_input(source)
            manifest = build_gallery_index.build_gallery(
                source, output, "c" * 40, "https://example.invalid/run/1")

            for platform in build_gallery_index.PLATFORMS:
                self.assertTrue((output / platform).is_dir())
                self.assertTrue((output / platform / "01-welcome.png").is_file())
                self.assertFalse((output / platform / "99-secret.png").exists())
            for name in ("GALLERY_INDEX.md", "index.html", "manifest.json"):
                self.assertTrue((output / name).is_file())

            data = json.loads((output / "manifest.json").read_text(encoding="utf-8"))
            self.assertEqual(data["commit"], "c" * 40)
            self.assertEqual(data["run_url"], "https://example.invalid/run/1")
            self.assertEqual(len(data["platforms"]), 4)
            self.assertEqual(len(data["screens"]), len(check_result.GALLERY_SCREENS))
            welcome = next(item for item in data["screens"] if item["id"] == "01-welcome")
            self.assertEqual(welcome["images"]["linux"]["width"], 390)
            self.assertEqual(welcome["images"]["linux"]["height"], 844)
            self.assertGreater(welcome["images"]["linux"]["bytes"], 0)
            self.assertNotIn("99-secret", json.dumps(data))
            self.assertEqual(data["audit"]["linux"]["skipped"][0]["reason"],
                             "skipped_not_present")

            markdown = (output / "GALLERY_INDEX.md").read_text(encoding="utf-8")
            self.assertIn("[390×844](linux/01-welcome.png)", markdown)
            self.assertIn("## Screen coverage", markdown)
            self.assertIn("## Automated layout, clipping and RTL audit", markdown)
            self.assertIn("zero_size", markdown)
            self.assertIn("RTL mirrored: yes", markdown)
            self.assertIn("Skipped `52-sync-devices`", markdown)

            page = (output / "index.html").read_text(encoding="utf-8")
            self.assertIn('data-platform-filter="linux"', page)
            self.assertIn('id="lightbox"', page)
            self.assertIn('<dialog id="lightbox">', page)
            self.assertIn('src="linux/01-welcome.png"', page)
            self.assertIn('zero_size', page)
            self.assertNotIn("<script src", page)
            self.assertNotIn("<link ", page)

    def test_build_without_run_url_and_optional_audit_still_works(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "input"
            output = root / "output"
            source.mkdir()
            self.make_input(source)
            (source / "windows" / "gallery_audit.json").unlink()
            shutil.rmtree(source / "windows" / "screenshots")
            build_gallery_index.build_gallery(source, output, "d" * 40)
            for platform in build_gallery_index.PLATFORMS:
                self.assertTrue((output / platform).is_dir())
            data = json.loads((output / "manifest.json").read_text(encoding="utf-8"))
            self.assertIsNone(data["run_url"])
            self.assertGreaterEqual(len(data["screens"]), 1)
            windows = next(item for item in data["platforms"] if item["id"] == "windows")
            self.assertEqual(windows["screenshots"], 0)
            self.assertEqual(windows["audit"]["issues"], 0)


if __name__ == "__main__":
    unittest.main()
