#!/usr/bin/env bash
# Verify a signed PassVault App Store archive and IPA without Apple host tools.
#
# Runs on the ubuntu-24.04 store job (archive assembled by
# scripts/apple-linux/assemble-ios-xcarchive.py from the rcodesign-signed IPA) and on a
# maintainer Mac (verify-ios-release-signing.sh): plist values through plist-get.py, the
# embedded profile through `openssl cms`, signatures through rcodesign verify plus
# verify-macos-signature.py (certificate, team, entitlements), and Mach-O UUIDs from
# LC_UUID. Optional IOS_SIGNING_SHA1 pins the signing certificate.

set -euo pipefail

repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
reviewed_entitlements="$repository_root/iosApp/iosApp/iosApp.entitlements"
plist_get=(python3 -I "$repository_root/scripts/apple-linux/plist-get.py")
signature_tool=(python3 -I "$repository_root/scripts/apple-linux/verify-macos-signature.py")

for tool in python3 openssl rcodesign unzip; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "$tool is required to verify the exported iOS artifact." >&2
        exit 1
    fi
done

if [[ $# -ne 8 ]]; then
    echo "Usage: $0 <archive> <ipa> <team-id> <bundle-id> <profile-uuid> <version> <build-number> <link-map>" >&2
    exit 2
fi

if [[ ! -f "$reviewed_entitlements" || -L "$reviewed_entitlements" ]]; then
    echo "The reviewed iOS entitlements file is missing or unsafe." >&2
    exit 1
fi

archive_path="$1"
ipa_path="$2"
expected_team="$3"
expected_bundle="$4"
expected_profile_uuid="$5"
expected_version="$6"
expected_build="$7"
link_map="$8"

case "${EXPORT_COMPLIANCE_STATUS:-}" in
    EXEMPT_APPROVED) expected_encryption=false ;;
    NON_EXEMPT_APPROVED) expected_encryption=true ;;
    *)
        echo "Approved export compliance is required for artifact verification." >&2
        exit 1
        ;;
esac

archive_app="$archive_path/Products/Applications/PassVault.app"
if [[ ! -d "$archive_app" || ! -f "$ipa_path" || ! -f "$link_map" ]]; then
    echo "The signed archive, exported IPA, or link map is missing." >&2
    exit 1
fi

# LC_UUID of every slice as "UUID (arch)" lines, like `dwarfdump --uuid`.
macho_uuids() {
    python3 -I - "$1" <<'PY'
import struct
import sys
import uuid

data = open(sys.argv[1], "rb").read()
arches = {0x0100000C: "arm64", 0x01000007: "x86_64"}
slices = []
if struct.unpack_from(">I", data, 0)[0] == 0xCAFEBABE:
    for index in range(struct.unpack_from(">I", data, 4)[0]):
        slices.append(struct.unpack_from(">iiIII", data, 8 + index * 20)[2])
else:
    slices.append(0)
for offset in slices:
    magic, cpu, _sub, _type, ncmds = struct.unpack_from("<IiiII", data, offset)
    if magic != 0xFEEDFACF:
        sys.exit("not a 64-bit Mach-O")
    cursor = offset + 32
    for _ in range(ncmds):
        cmd, size = struct.unpack_from("<II", data, cursor)
        if cmd == 0x1B:
            print(str(uuid.UUID(bytes=data[cursor + 8:cursor + 24])).upper(),
                  f"({arches.get(cpu, hex(cpu))})")
        cursor += size
PY
}

verification_root="$(mktemp -d "${TMPDIR:-/tmp}/passvault-ios-export-verify.XXXXXX")"
chmod 700 "$verification_root"
cleanup() {
    if [[ "$verification_root" == "${TMPDIR:-/tmp}"/passvault-ios-export-verify.* &&
        -d "$verification_root" ]]; then
        find "$verification_root" -type f -exec chmod 600 {} + 2>/dev/null || true
        rm -rf -- "$verification_root"
    fi
}
trap cleanup EXIT

unzip -q "$ipa_path" -d "$verification_root/ipa"
if find "$verification_root/ipa" -type l -print -quit | grep -q .; then
    echo "The IPA contains a symbolic link." >&2
    exit 1
fi
ipa_app_count="$(find "$verification_root/ipa/Payload" -mindepth 1 -maxdepth 1 \
    -type d -name '*.app' | wc -l | tr -d ' ')"
if [[ "$ipa_app_count" != 1 ]]; then
    echo "The IPA must contain exactly one application bundle." >&2
    exit 1
fi
ipa_app="$(find "$verification_root/ipa/Payload" -mindepth 1 -maxdepth 1 \
    -type d -name '*.app' -print -quit)"

# The leaf (signer) certificate of the main executable's CMS signature, as PEM.
signer_certificate() {
    python3 -I - "${signature_tool[2]}" \
        "$1/$("${plist_get[@]}" "$1/Info.plist" CFBundleExecutable)" <<'PY'
import importlib.util
import subprocess
import sys

spec = importlib.util.spec_from_file_location("signature", sys.argv[1])
tool = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tool)
from pathlib import Path

cms = tool.macho_signatures(Path(sys.argv[2]))[0]["cms"]
pem = subprocess.run(["openssl", "pkcs7", "-inform", "DER", "-print_certs"], input=cms,
                     capture_output=True, check=True).stdout
# The signer is the certificate that issued no other certificate in the chain
# (Apple's WWDR intermediate and root each issued the next one down).
certificates = []
for block in pem.split(b"-----END CERTIFICATE-----")[:-1]:
    certificate = block[block.index(b"-----BEGIN CERTIFICATE-----"):] + b"-----END CERTIFICATE-----\n"
    names = subprocess.run(["openssl", "x509", "-noout", "-subject", "-issuer", "-nameopt", "RFC2253"],
                           input=certificate, capture_output=True, check=True).stdout.decode().splitlines()
    certificates.append((certificate, names[0].split("=", 1)[1], names[1].split("=", 1)[1]))
leaves = [cert for cert, subject, _ in certificates
          if not any(issuer == subject and other_subject != subject
                     for _, other_subject, issuer in certificates)]
if len(leaves) != 1:
    sys.exit("The signature has no single leaf signing certificate.")
sys.stdout.buffer.write(leaves[0])
PY
}

signer_sha1() {
    signer_certificate "$1" | openssl x509 -noout -fingerprint -sha1 | sed 's/^[^=]*=//' | tr -d ':'
}

verify_app() {
    local label="$1"
    local app="$2"
    local plist="$app/Info.plist"
    local embedded_profile="$app/embedded.mobileprovision"
    local profile_plist="$verification_root/$label-profile.plist"
    local entitlements="$verification_root/$label-entitlements.plist"
    local bundle version build encryption profile_uuid
    local get_task_allow beta_reports profile_expiration profile_expiration_epoch

    "$repository_root/scripts/verify-legal-notice-bundle.sh" "$app" >/dev/null
    local signature_args=(--team "$expected_team")
    if [[ -n "${IOS_SIGNING_SHA1:-}" ]]; then
        signature_args+=(--certificate-sha1 "$IOS_SIGNING_SHA1")
    else
        signature_args+=(--certificate-sha1 "$(signer_sha1 "$app")")
    fi
    "${signature_tool[@]}" "${signature_args[@]}" --tree "$app" \
        --report "$verification_root/$label-signatures.json" >/dev/null
    while IFS= read -r -d '' code; do
        rcodesign verify "$code" >/dev/null 2>&1 || {
            echo "$label contains code whose signature does not verify: ${code#"$app"/}" >&2
            exit 1
        }
    done < <(python3 -I -c 'import json, sys
for entry in json.load(open(sys.argv[1]))["macho"]:
    sys.stdout.write(entry["path"] + "\0")' "$verification_root/$label-signatures.json")
    bundle="$("${plist_get[@]}" "$plist" CFBundleIdentifier)"
    version="$("${plist_get[@]}" "$plist" CFBundleShortVersionString)"
    build="$("${plist_get[@]}" "$plist" CFBundleVersion)"
    encryption="$("${plist_get[@]}" "$plist" ITSAppUsesNonExemptEncryption)"
    [[ "$bundle" == "$expected_bundle" ]]
    [[ "$version" == "$expected_version" ]]
    [[ "$build" == "$expected_build" ]]
    [[ "$encryption" == "$expected_encryption" ]]
    if "${plist_get[@]}" "$plist" ITSEncryptionExportComplianceCode >/dev/null 2>&1; then
        echo "$label contains an unexpected export-compliance code." >&2
        exit 1
    fi

    openssl cms -verify -noverify -inform DER -in "$embedded_profile" \
        -out "$profile_plist" 2>/dev/null
    profile_uuid="$("${plist_get[@]}" "$profile_plist" UUID)"
    [[ "$profile_uuid" == "$expected_profile_uuid" ]]
    get_task_allow="$("${plist_get[@]}" "$profile_plist" Entitlements:get-task-allow)"
    beta_reports="$("${plist_get[@]}" "$profile_plist" Entitlements:beta-reports-active)"
    profile_expiration="$("${plist_get[@]}" "$profile_plist" ExpirationDate)"
    profile_expiration_epoch="$(python3 -I -c 'import datetime, sys
print(int(datetime.datetime.strptime(sys.argv[1], "%Y-%m-%dT%H:%M:%SZ")
          .replace(tzinfo=datetime.timezone.utc).timestamp()))' "$profile_expiration" 2>/dev/null || true)"
    if [[ "$get_task_allow" != false || "$beta_reports" != true ||
        -z "$profile_expiration_epoch" || "$profile_expiration_epoch" -le "$(date -u '+%s')" ]] ||
       "${plist_get[@]}" "$profile_plist" ProvisionedDevices >/dev/null 2>&1 ||
       [[ "$("${plist_get[@]}" "$profile_plist" ProvisionsAllDevices 2>/dev/null || true)" == true ]]; then
        echo "$label does not contain a current App Store distribution profile." >&2
        exit 1
    fi

    "${signature_tool[@]}" "${signature_args[@]}" \
        --file "$app/$("${plist_get[@]}" "$plist" CFBundleExecutable)" \
        --entitlements-out "$entitlements" >/dev/null
    python3 "$repository_root/scripts/verify-ios-entitlements.py" \
        "$reviewed_entitlements" \
        "$entitlements" \
        "$expected_team" \
        "$expected_bundle" \
        > "$verification_root/$label-normalized-entitlements.json"

    signer_certificate "$app" > "$verification_root/$label-cert.pem"
    openssl x509 -in "$verification_root/$label-cert.pem" \
        -fingerprint -sha1 -noout | sed 's/^[^=]*=//' | tr '[:lower:]' '[:upper:]' \
        > "$verification_root/$label-sha1"
    openssl x509 -in "$verification_root/$label-cert.pem" \
        -fingerprint -sha256 -noout | sed 's/^[^=]*=//' | tr '[:lower:]' '[:upper:]' \
        > "$verification_root/$label-sha256"
}

verify_app archive "$archive_app"
verify_app ipa "$ipa_app"

if ! cmp -s \
    "$verification_root/archive-normalized-entitlements.json" \
    "$verification_root/ipa-normalized-entitlements.json"; then
    echo "The archive and exported IPA entitlement sets differ." >&2
    exit 1
fi

cmp -s "$verification_root/archive-sha1" "$verification_root/ipa-sha1"
cmp -s "$verification_root/archive-sha256" "$verification_root/ipa-sha256"

archive_executable="$archive_app/$("${plist_get[@]}" "$archive_app/Info.plist" CFBundleExecutable)"
ipa_executable="$ipa_app/$("${plist_get[@]}" "$ipa_app/Info.plist" CFBundleExecutable)"
libsodium_live_symbols="$(LC_ALL=C awk '
    /^# Symbols:/ { live = 1; next }
    /^# Dead Stripped Symbols:/ { live = 0 }
    live && /sodium|crypto_aead_xchacha20poly1305|crypto_pwhash_argon2id/ { count++ }
    END { print count + 0 }
' "$link_map")"
if [[ ! "$libsodium_live_symbols" =~ ^[0-9]+$ || "$libsodium_live_symbols" -le 0 ]]; then
    echo "The signed archive link map lacks live libsodium implementation evidence." >&2
    exit 1
fi

# App Store export strips symbol names, so verify that the stripped IPA executable
# is the same Mach-O build whose archive contains the live libsodium implementation.
macho_uuids "$archive_executable" > "$verification_root/archive-uuids"
macho_uuids "$ipa_executable" > "$verification_root/ipa-uuids"
if [[ ! -s "$verification_root/archive-uuids" ]] ||
   ! cmp -s "$verification_root/archive-uuids" "$verification_root/ipa-uuids"; then
    echo "The archive and exported IPA Mach-O identifiers do not match." >&2
    exit 1
fi

# The archived dSYM must describe the same Mach-O build (Xcode's dSYM/UUID pairing).
archive_dsym="$archive_path/dSYMs/PassVault.app.dSYM/Contents/Resources/DWARF/PassVault"
if [[ -f "$archive_dsym" ]]; then
    macho_uuids "$archive_dsym" > "$verification_root/dsym-uuids"
    if ! cmp -s "$verification_root/archive-uuids" "$verification_root/dsym-uuids"; then
        echo "The archived dSYM does not match the signed executable." >&2
        exit 1
    fi
fi

ipa_sha256="$(sha256sum "$ipa_path" | awk '{ print $1 }')"
printf 'IOS_EXPORTED_ARTIFACT=PASS\n'
printf 'MARKETING_VERSION=%s\n' "$expected_version"
printf 'BUILD_NUMBER=%s\n' "$expected_build"
printf 'BUNDLE_ID=%s\n' "$expected_bundle"
printf 'TEAM_ID=%s\n' "$expected_team"
printf 'PROFILE_UUID=%s\n' "$expected_profile_uuid"
printf 'SIGNING_CERTIFICATE_SHA1=%s\n' "$(<"$verification_root/ipa-sha1")"
printf 'SIGNING_CERTIFICATE_SHA256=%s\n' "$(<"$verification_root/ipa-sha256")"
printf 'INFO_PLIST_NON_EXEMPT_ENCRYPTION=%s\n' "$expected_encryption"
printf 'EXPORT_COMPLIANCE_CODE=ABSENT\n'
printf 'MACHO_UUID_MATCH=PASS\n'
printf 'LIBSODIUM_IMPLEMENTATION=PRESENT_IN_VERIFIED_ARCHIVE\n'
printf 'LIBSODIUM_LIVE_LINK_SYMBOLS=%s\n' "$libsodium_live_symbols"
printf 'IPA_SHA256=%s\n' "$ipa_sha256"
