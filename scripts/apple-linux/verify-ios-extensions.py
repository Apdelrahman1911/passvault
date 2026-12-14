#!/usr/bin/env python3
"""Verify iOS extension targets, Info.plist, entitlements, and localization parity on Linux.

    python3 -I scripts/apple-linux/verify-ios-extensions.py
"""
import json
import plistlib
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).resolve().parent))
from ios_settings import settings  # noqa: E402


def need(condition, message):
    if not condition:
        sys.exit(f"iOS extension verification failed: {message}")


def parse_strings_keys(path: Path) -> set[str]:
    text = path.read_text(encoding="utf-8")
    return set(re.findall(r'^\s*"([^"]+)"\s*=', text, flags=re.MULTILINE))


def main():
    pbxproj = (ROOT / "iosApp/iosApp.xcodeproj/project.pbxproj").read_text(encoding="utf-8")
    # Ensure ios_settings.py still parses the single deployment target cleanly.
    debug_cfg = settings("debug")
    release_cfg = settings("release")
    need(debug_cfg["floor"] == release_cfg["floor"], "Deployment floor mismatch")

    for target in (
        "PassVault",
        "PassVaultCredentialProvider",
        "PassVaultWidget",
        "PassVaultCredentialProviderTests",
    ):
        need(f"name = {target};" in pbxproj, f"Missing PBXNativeTarget {target} in project.pbxproj")

    need("Embed App Extensions" in pbxproj, "Missing Embed App Extensions copy phase in project.pbxproj")
    need("PassVaultCredentialProvider.appex in Embed App Extensions" in pbxproj,
         "PassVaultCredentialProvider.appex not embedded")
    need("PassVaultWidget.appex in Embed App Extensions" in pbxproj,
         "PassVaultWidget.appex not embedded")

    for bundle_id in (
        "com.passvault.ios.debug.CredentialProvider",
        "com.passvault.ios.CredentialProvider",
        "com.passvault.ios.debug.Widget",
        "com.passvault.ios.Widget",
        "com.passvault.ios.debug.CredentialProviderTests",
        "com.passvault.ios.CredentialProviderTests",
    ):
        need(f"PRODUCT_BUNDLE_IDENTIFIER = {bundle_id};" in pbxproj,
             f"Missing bundle identifier {bundle_id} in project.pbxproj")

    # Verify Credential Provider Info.plist & entitlements.
    cp_dir = ROOT / "iosApp/PassVaultCredentialProvider"
    cp_info = plistlib.loads((cp_dir / "Info.plist").read_bytes())
    ext = cp_info.get("NSExtension") or {}
    need(ext.get("NSExtensionPointIdentifier") == "com.apple.authentication-services-credential-provider-ui",
         "Invalid CredentialProvider NSExtensionPointIdentifier")
    need(ext.get("NSExtensionPrincipalClass") == "$(PRODUCT_MODULE_NAME).CredentialProviderViewController",
         "Invalid CredentialProvider NSExtensionPrincipalClass")
    caps = (ext.get("NSExtensionAttributes") or {}).get("ASCredentialProviderExtensionCapabilities") or {}
    for cap in ("ProvidesPasswords", "ProvidesPasskeys", "ProvidesOneTimeCodes"):
        need(caps.get(cap) is True, f"CredentialProvider missing capability {cap}")

    rel_ent = plistlib.loads((cp_dir / "Provider.entitlements").read_bytes())
    dbg_ent = plistlib.loads((cp_dir / "Provider.Debug.entitlements").read_bytes())
    need(rel_ent.get("com.apple.security.application-groups") == ["group.com.passvault.ios.provider"],
         "Release provider App Group mismatch")
    need(dbg_ent.get("com.apple.security.application-groups") == ["group.com.passvault.ios.debug.provider"],
         "Debug provider App Group mismatch")
    need(rel_ent.get("com.apple.developer.default-data-protection") == "NSFileProtectionComplete",
         "Release provider missing NSFileProtectionComplete")
    need(dbg_ent.get("com.apple.developer.default-data-protection") == "NSFileProtectionComplete",
         "Debug provider missing NSFileProtectionComplete")

    # Verify Widget Info.plist & entitlements.
    widget_dir = ROOT / "iosApp/PassVaultWidget"
    widget_info = plistlib.loads((widget_dir / "Info.plist").read_bytes())
    need((widget_info.get("NSExtension") or {}).get("NSExtensionPointIdentifier") == "com.apple.widgetkit-extension",
         "Invalid WidgetKit NSExtensionPointIdentifier")
    plistlib.loads((widget_dir / "PassVaultWidget.entitlements").read_bytes())

    # Verify EN/AR localization parity across both extensions.
    for ext_dir, filenames in (
        (cp_dir, ("InfoPlist.strings", "Localizable.strings")),
        (widget_dir, ("AppShortcuts.strings", "Localizable.strings")),
    ):
        for fname in filenames:
            en_keys = parse_strings_keys(ext_dir / "en.lproj" / fname)
            ar_keys = parse_strings_keys(ext_dir / "ar.lproj" / fname)
            need(en_keys and en_keys == ar_keys,
                 f"Localization key mismatch in {ext_dir.name}/{fname}: en={sorted(en_keys)} ar={sorted(ar_keys)}")

    # Verify Safari Web Extension native handler sources exist.
    need((ROOT / "browser-extension/safari/SafariWebExtensionHandler.swift").is_file(),
         "Missing SafariWebExtensionHandler.swift")
    need((ROOT / "browser-extension/safari/SafariWebExtensionHandler.m").is_file(),
         "Missing SafariWebExtensionHandler.m")

    print(json.dumps({
        "status": "ok",
        "deployment_target": release_cfg["floor"],
        "targets": [
            "PassVault",
            "PassVaultCredentialProvider",
            "PassVaultWidget",
            "PassVaultCredentialProviderTests",
        ],
        "safari_handler": "present",
    }, indent=2))


if __name__ == "__main__":
    main()
