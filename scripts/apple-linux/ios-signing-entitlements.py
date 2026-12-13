"""Build the App Store signing entitlements for the Linux (rcodesign) iOS signer.

    python3 -I scripts/apple-linux/ios-signing-entitlements.py \
        REVIEWED.entitlements PROFILE.plist TEAM_ID BUNDLE_ID OUT.plist

Replaces what Xcode's export does on macOS: expand the reviewed entitlements
(iosApp/iosApp/iosApp.entitlements), add the release identity
(application-identifier, com.apple.developer.team-identifier) and the App Store
distribution properties (get-task-allow false, beta-reports-active true), and refuse any
value the embedded provisioning profile does not grant. A profile string ending in "*"
grants every value with that prefix, as on Apple's side. The result is then pinned again
by scripts/verify-ios-entitlements.py on the signed binary.
"""
import importlib.util
import plistlib
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
_spec = importlib.util.spec_from_file_location("verify_ios_entitlements",
                                               ROOT / "scripts/verify-ios-entitlements.py")
policy = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(policy)


def granted(value, grant):
    if isinstance(grant, str) and grant.endswith("*") and isinstance(value, str):
        return value.startswith(grant[:-1])
    if isinstance(value, list):
        grants = grant if isinstance(grant, list) else [grant]
        return all(any(granted(item, option) for option in grants) for item in value)
    return policy.values_match(value, grant)


def main(argv):
    if len(argv) != 6:
        print("Usage: ios-signing-entitlements.py <reviewed> <profile-plist> <team-id> <bundle-id> <out>",
              file=sys.stderr)
        return 2
    reviewed_path, profile_path, team_id, bundle_id, out = argv[1:]
    try:
        if not policy.TEAM_ID_PATTERN.fullmatch(team_id) or not policy.BUNDLE_ID_PATTERN.fullmatch(bundle_id):
            raise policy.EntitlementError("The Apple Team ID or bundle identifier is invalid.")
        reviewed = policy.load_plist(Path(reviewed_path), "reviewed")
        entitlements = policy.expand_reviewed_value(reviewed, team_id, bundle_id)
        profile = plistlib.loads(Path(profile_path).read_bytes())
        grants = profile.get("Entitlements")
        if not isinstance(grants, dict):
            raise policy.EntitlementError("The provisioning profile has no Entitlements dictionary.")
        required = {
            "application-identifier": f"{team_id}.{bundle_id}",
            "com.apple.developer.team-identifier": team_id,
            "get-task-allow": False,
            "beta-reports-active": True,
        }
        for key, value in required.items():
            if key in entitlements and not policy.values_match(entitlements[key], value):
                raise policy.EntitlementError(f"Reviewed entitlement '{key}' conflicts with the release identity.")
            entitlements[key] = value
        for key, value in sorted(entitlements.items()):
            if key not in grants:
                raise policy.EntitlementError(f"The provisioning profile does not grant '{key}'.")
            if key in ("get-task-allow", "beta-reports-active"):
                exact = policy.values_match(grants[key], value)
            else:
                exact = granted(value, grants[key])
            if not exact:
                raise policy.EntitlementError(f"The provisioning profile does not grant the '{key}' value.")
    except (policy.EntitlementError, OSError, plistlib.InvalidFileException, ValueError) as error:
        print(error, file=sys.stderr)
        return 1
    Path(out).write_bytes(plistlib.dumps(entitlements, fmt=plistlib.FMT_XML, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
