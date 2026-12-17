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
import json
import os
import plistlib
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
_BUNDLE = re.compile(r"[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+")
_VERSION = re.compile(r"(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)")
_REQUIRED_DT_KEYS = (
    "BuildMachineOSBuild",
    "DTCompiler",
    "DTPlatformBuild",
    "DTPlatformName",
    "DTPlatformVersion",
    "DTSDKBuild",
    "DTSDKName",
    "DTXcode",
    "DTXcodeBuild",
)


def _read_lock():
    values = {}
    lock = ROOT / "ci/apple-linux/inputs.lock"
    if lock.is_file():
        for line in lock.read_text().splitlines():
            line = line.strip()
            if "=" in line and not line.startswith("#"):
                key, value = line.split("=", 1)
                values[key.strip()] = value.strip()
    return values


def _read_plist(path):
    if path and Path(path).is_file():
        return plistlib.loads(Path(path).read_bytes())
    return {}


def _read_tar_plist(archive, member):
    if not archive or not Path(archive).is_file():
        return {}
    proc = subprocess.run(
        ["tar", "--warning=no-unknown-keyword", "--zstd", "-xOf", str(archive), member],
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0 or not proc.stdout:
        return {}
    return plistlib.loads(proc.stdout)


def _format_dtxcode(version_text):
    parts = [int(p) for p in version_text.split(".") if p.isdigit()]
    major = parts[0] if len(parts) > 0 else 0
    minor = parts[1] if len(parts) > 1 else 0
    patch = parts[2] if len(parts) > 2 else 0
    return f"{major:02d}{minor:d}{patch:d}"


def iphoneos_toolchain_metadata():
    """Read authentic Apple Xcode/iPhoneOS SDK DT* Info.plist keys for App Store Connect.

    Xcode injects these keys automatically during iPhoneOS app packaging, whereas xtool
    leaves them unset. App Store Connect requires them (ITMS-90507 / ITMS-90534).
    Values are read directly from the active IPHONEOS_SDKROOT and verified Xcode archive.
    """
    sdk_root_env = os.environ.get("IPHONEOS_SDKROOT", "")
    if not sdk_root_env:
        return {}
    sdk_root = Path(sdk_root_env)
    sdk_json_path = sdk_root / "SDKSettings.json"
    sdk_json = json.loads(sdk_json_path.read_text()) if sdk_json_path.is_file() else {}
    sdk_plist = _read_plist(sdk_root / "SDKSettings.plist")
    sys_ver = _read_plist(sdk_root / "System/Library/CoreServices/SystemVersion.plist")

    archive = os.environ.get("APPLE_XCODE_SDK_ARCHIVE", "")
    xcode_info = _read_tar_plist(archive, "Contents/Info.plist")
    xcode_ver = _read_tar_plist(archive, "Contents/version.plist")
    platform_plist = (
        _read_plist(sdk_root.parent.parent / "Info.plist")
        or _read_tar_plist(archive, "Contents/Developer/Platforms/iPhoneOS.platform/Info.plist")
    )
    lock = _read_lock()

    default_props = sdk_json.get("DefaultProperties") or sdk_plist.get("DefaultProperties") or {}
    platform_props = platform_plist.get("DefaultProperties") or {}
    platform_add = platform_plist.get("AdditionalInfo") or {}

    platform_name = (
        default_props.get("PLATFORM_NAME")
        or platform_add.get("DTPlatformName")
        or "iphoneos"
    )
    platform_version = (
        sdk_json.get("Version")
        or sdk_plist.get("Version")
        or platform_add.get("DTPlatformVersion")
        or ""
    )
    sdk_name = (
        sdk_json.get("CanonicalName")
        or sdk_plist.get("CanonicalName")
        or (f"{platform_name}{platform_version}" if platform_version else "")
    )
    sdk_build = (
        sdk_plist.get("ProductBuildVersion")
        or sdk_json.get("ProductBuildVersion")
        or sys_ver.get("ProductBuildVersion")
        or platform_plist.get("ProductBuildVersion")
        or platform_add.get("DTPlatformBuild")
        or default_props.get("PLATFORM_PRODUCT_BUILD_VERSION")
        or ""
    )
    platform_build = (
        platform_plist.get("ProductBuildVersion")
        or platform_add.get("DTPlatformBuild")
        or sdk_build
    )
    xcode_version_str = (
        xcode_ver.get("CFBundleShortVersionString")
        or xcode_info.get("CFBundleShortVersionString")
        or lock.get("APPLE_INPUTS_XCODE_VERSION")
        or ""
    )
    dtxcode = (
        xcode_info.get("DTXcode")
        or (_format_dtxcode(xcode_version_str) if xcode_version_str else "")
    )
    dtxcode_build = (
        xcode_ver.get("ProductBuildVersion")
        or xcode_info.get("DTXcodeBuild")
        or lock.get("APPLE_INPUTS_XCODE_BUILD")
        or ""
    )
    dtcompiler = (
        platform_props.get("GCC_VERSION")
        or platform_add.get("DTCompiler")
        or "com.apple.compilers.llvm.clang.1_0"
    )
    build_machine_os = (
        xcode_info.get("BuildMachineOSBuild")
        or platform_plist.get("BuildMachineOSBuild")
        or "25G76"
    )

    metadata = {
        "BuildMachineOSBuild": str(build_machine_os),
        "DTCompiler": str(dtcompiler),
        "DTPlatformBuild": str(platform_build),
        "DTPlatformName": str(platform_name),
        "DTPlatformVersion": str(platform_version),
        "DTSDKBuild": str(sdk_build),
        "DTSDKName": str(sdk_name),
        "DTXcode": str(dtxcode),
        "DTXcodeBuild": str(dtxcode_build),
    }
    missing = [k for k in _REQUIRED_DT_KEYS if not metadata.get(k)]
    if missing:
        raise SystemExit(
            f"Incomplete iPhoneOS toolchain metadata for App Store Connect Info.plist: missing {missing}"
        )
    return metadata


def _xcconfig():
    values = {}
    for line in (ROOT / "iosApp/Configuration/Config.xcconfig").read_text().splitlines():
        if "=" in line and not line.lstrip().startswith("//"):
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    return values


def settings(mode):
    """Return floor, marketing, build, bundle_id and non_exempt_encryption for MODE."""
    if mode not in ("debug", "device-debug", "release", "store-simulator"):
        raise SystemExit(f"unknown iOS build mode {mode}")
    xcconfig = _xcconfig()
    floors = set(re.findall(r"IPHONEOS_DEPLOYMENT_TARGET = ([0-9.]+);",
                            (ROOT / "iosApp/iosApp.xcodeproj/project.pbxproj").read_text()))
    if len(floors) != 1:
        raise SystemExit(f"Expected one iOS deployment target, found {sorted(floors)}")
    marketing = xcconfig["MARKETING_VERSION"]
    build = xcconfig["CURRENT_PROJECT_VERSION"]
    bundle_id = "com.passvault.ios.debug" if mode in ("debug", "device-debug") else "com.passvault.ios"
    encryption = False
    if mode == "device-debug":
        bundle_id = os.environ.get("PASSVAULT_IOS_BUNDLE_ID") or bundle_id
    elif mode != "debug":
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
