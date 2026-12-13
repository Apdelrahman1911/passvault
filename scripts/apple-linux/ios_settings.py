"""Expected PassVault iOS bundle settings for the Linux (xtool) builds.

Shared by render-xtool-yml.py and verify-ios-bundle.py so the rendered project and the
structural check cannot drift. Defaults come from iosApp/Configuration/Config.xcconfig
and the Xcode project's single IPHONEOS_DEPLOYMENT_TARGET. A store upload
(mobile-store-release.yml) overrides the release identity from the environment:

    PASSVAULT_IOS_MARKETING_VERSION      canonical X.Y.Z marketing version
    PASSVAULT_IOS_BUILD_VERSION          App Store build number (1..2100000000)
    PASSVAULT_IOS_BUNDLE_ID              App Store bundle ID (release modes only)
    PASSVAULT_IOS_NON_EXEMPT_ENCRYPTION  true|false (ITSAppUsesNonExemptEncryption)

The debug simulator host always uses com.passvault.ios.debug and the checked-in versions.
"""
import os
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
_BUNDLE = re.compile(r"[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+")
_VERSION = re.compile(r"(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)")


def _xcconfig():
    values = {}
    for line in (ROOT / "iosApp/Configuration/Config.xcconfig").read_text().splitlines():
        if "=" in line and not line.lstrip().startswith("//"):
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    return values


def settings(mode):
    """Return floor, marketing, build, bundle_id and non_exempt_encryption for MODE."""
    if mode not in ("debug", "release", "store-simulator"):
        raise SystemExit(f"unknown iOS build mode {mode}")
    xcconfig = _xcconfig()
    floors = set(re.findall(r"IPHONEOS_DEPLOYMENT_TARGET = ([0-9.]+);",
                            (ROOT / "iosApp/iosApp.xcodeproj/project.pbxproj").read_text()))
    if len(floors) != 1:
        raise SystemExit(f"Expected one iOS deployment target, found {sorted(floors)}")
    marketing = xcconfig["MARKETING_VERSION"]
    build = xcconfig["CURRENT_PROJECT_VERSION"]
    bundle_id = "com.passvault.ios.debug" if mode == "debug" else "com.passvault.ios"
    encryption = False
    if mode != "debug":
        marketing = os.environ.get("PASSVAULT_IOS_MARKETING_VERSION") or marketing
        build = os.environ.get("PASSVAULT_IOS_BUILD_VERSION") or build
        bundle_id = os.environ.get("PASSVAULT_IOS_BUNDLE_ID") or bundle_id
        flag = os.environ.get("PASSVAULT_IOS_NON_EXEMPT_ENCRYPTION", "false")
        if flag not in ("true", "false"):
            raise SystemExit("PASSVAULT_IOS_NON_EXEMPT_ENCRYPTION must be true or false")
        encryption = flag == "true"
    if not _VERSION.fullmatch(marketing):
        raise SystemExit("The iOS marketing version must be canonical X.Y.Z")
    if not (build.isdigit() and not build.startswith("0") and int(build) <= 2_100_000_000):
        raise SystemExit("The iOS build version must be an integer from 1 through 2100000000")
    if not _BUNDLE.fullmatch(bundle_id):
        raise SystemExit("The iOS bundle ID is malformed")
    return {"floor": floors.pop(), "marketing": marketing, "build": build,
            "bundle_id": bundle_id, "non_exempt_encryption": encryption}
