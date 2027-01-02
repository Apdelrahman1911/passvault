"""Inspect Apple code signatures on Linux (the codesign --display checks PassVault relies on).

    python3 -I verify-macos-signature.py --adhoc [--require-runtime|--forbid-runtime] --tree PassVault.app
    python3 -I verify-macos-signature.py --identity "Developer ID Application: N (TEAMID)" \
        --team TEAMID --require-runtime --require-timestamp \
        [--tree PassVault.app] [--file F ...] [--dmg PassVault.dmg [--require-ticket]] [--report JSON]
    python3 -I verify-macos-signature.py --certificate-sha1 HEX --team TEAMID \
        --file Payload/PassVault.app/PassVault --entitlements-out signed-entitlements.plist

Every Mach-O slice must carry an embedded signature superblob with a CodeDirectory.
--adhoc requires an empty CMS blob (ad-hoc). Otherwise the CMS signature must hold the
identity's certificate, the CodeDirectory team must match --team, and with
--require-timestamp the signer must carry an RFC 3161 timestamp token. --require-runtime
checks the hardened-runtime flag. Entitlements that weaken the hardened runtime are
refused. For a UDIF disk image the signature comes from the koly trailer, and
--require-ticket asks for a stapled notarization ticket. --certificate-sha1 pins the
signing certificate by its SHA-1 fingerprint instead of (or as well as) its common name,
which the iOS App Store job uses for its Apple Distribution identity; --entitlements-out
writes the single --file's signed entitlements as an XML plist (codesign -d --entitlements).
Every CodeDirectory's page hashes and embedded special-slot hashes (requirements,
entitlements) must match the Mach-O slice, which is the whole integrity check for an ad-hoc
signature (rcodesign 0.29 verify rejects an empty CMS blob). CMS validity for certificate
signatures is `rcodesign verify`'s job; this script checks the policy that codesign --display
showed.
"""
import argparse
import hashlib
import json
import os
import plistlib
import struct
import subprocess
import sys
from pathlib import Path

CSMAGIC_EMBEDDED_SIGNATURE = 0xFADE0CC0
CSMAGIC_CODEDIRECTORY = 0xFADE0C02
CSMAGIC_EMBEDDED_ENTITLEMENTS = 0xFADE7171
CSMAGIC_BLOBWRAPPER = 0xFADE0B01
CSSLOT_CODEDIRECTORY = 0
CSSLOT_ENTITLEMENTS = 5
CSSLOT_SIGNATURESLOT = 0x10000
CSSLOT_TICKETSLOT = 0x10002
CSSLOT_ALTERNATE_CODEDIRECTORIES = range(0x1000, 0x1005)
# Special slots whose blobs live in the superblob (Info.plist and CodeResources are external).
EMBEDDED_SPECIAL_SLOTS = (2, 5, 7)
CD_HASHES = {1: ("sha1", 20), 2: ("sha256", 32), 3: ("sha256", 20), 4: ("sha384", 48)}
CS_RUNTIME = 0x10000
CS_ADHOC = 0x2
LC_CODE_SIGNATURE = 0x1D
MH_MAGIC_64 = 0xFEEDFACF
FAT_MAGIC = 0xCAFEBABE
FAT_MAGIC_64 = 0xCAFEBABF
# DER of id-smime-aa-timeStampToken (1.2.840.113549.1.9.16.2.14).
TIMESTAMP_OID = bytes.fromhex("060b2a864886f70d010910020e")
FORBIDDEN_TRUE = (
    "com.apple.security.get-task-allow",
    "com.apple.security.cs.allow-unsigned-executable-memory",
    "com.apple.security.cs.disable-library-validation",
)


class Failure(Exception):
    pass


def superblob(blob, where):
    if len(blob) < 12:
        raise Failure(f"{where}: truncated code signature")
    magic, length, count = struct.unpack_from(">III", blob, 0)
    if magic != CSMAGIC_EMBEDDED_SIGNATURE or length > len(blob) or count > 64:
        raise Failure(f"{where}: invalid embedded signature superblob")
    slots = {}
    for index in range(count):
        slot, offset = struct.unpack_from(">II", blob, 12 + index * 8)
        if offset + 8 > length:
            raise Failure(f"{where}: signature slot outside the superblob")
        blob_magic, blob_length = struct.unpack_from(">II", blob, offset)
        if blob_length < 8 or offset + blob_length > length:
            raise Failure(f"{where}: invalid signature blob length")
        slots.setdefault(slot, (blob_magic, blob[offset:offset + blob_length]))
    return slots


def verify_hashes(slots, code, where):
    """Check every CodeDirectory's code-page and embedded special-slot hashes against `code`."""
    directories = [slots[slot][1] for slot in (CSSLOT_CODEDIRECTORY, *CSSLOT_ALTERNATE_CODEDIRECTORIES)
                   if slot in slots and slots[slot][0] == CSMAGIC_CODEDIRECTORY]
    if not directories:
        raise Failure(f"{where}: CodeDirectory is missing")
    for directory in directories:
        if len(directory) < 44:
            raise Failure(f"{where}: truncated CodeDirectory")
        version = struct.unpack_from(">I", directory, 8)[0]
        hash_offset, _, special, slots_count, limit = struct.unpack_from(">IIIII", directory, 16)
        size, kind, _, page_shift = struct.unpack_from(">BBBB", directory, 36)
        if version >= 0x20300 and len(directory) >= 64:
            limit = struct.unpack_from(">Q", directory, 56)[0] or limit
        if kind not in CD_HASHES or CD_HASHES[kind][1] != size:
            raise Failure(f"{where}: unsupported CodeDirectory hash type {kind}")
        algorithm = CD_HASHES[kind][0]
        if hash_offset < special * size or hash_offset + slots_count * size > len(directory) or limit > len(code):
            raise Failure(f"{where}: CodeDirectory hashes are out of range")
        page = 1 << page_shift if page_shift else max(limit, 1)
        expected_pages = (limit + page - 1) // page
        if slots_count != expected_pages:
            raise Failure(f"{where}: CodeDirectory covers {slots_count} pages, the code has {expected_pages}")
        for index in range(slots_count):
            start = index * page
            digest = hashlib.new(algorithm, code[start:min(start + page, limit)]).digest()[:size]
            if digest != directory[hash_offset + index * size:hash_offset + (index + 1) * size]:
                raise Failure(f"{where}: code page {index} does not match its signed hash")
        for slot in EMBEDDED_SPECIAL_SLOTS:
            if slot > special:
                continue
            recorded = directory[hash_offset - slot * size:hash_offset - (slot - 1) * size]
            if slot in slots:
                if hashlib.new(algorithm, slots[slot][1]).digest()[:size] != recorded:
                    raise Failure(f"{where}: signature slot {slot} does not match its signed hash")
            elif recorded.strip(b"\0"):
                raise Failure(f"{where}: signature slot {slot} is signed but missing")


def describe(slots, where):
    if CSSLOT_CODEDIRECTORY not in slots or slots[CSSLOT_CODEDIRECTORY][0] != CSMAGIC_CODEDIRECTORY:
        raise Failure(f"{where}: CodeDirectory is missing")
    directory = slots[CSSLOT_CODEDIRECTORY][1]
    version, flags = struct.unpack_from(">II", directory, 8)
    ident_offset = struct.unpack_from(">I", directory, 20)[0]
    identifier = directory[ident_offset:directory.index(b"\0", ident_offset)].decode()
    team = None
    if version >= 0x20200 and len(directory) >= 52:
        team_offset = struct.unpack_from(">I", directory, 48)[0]
        if team_offset:
            team = directory[team_offset:directory.index(b"\0", team_offset)].decode()
    cms = b""
    if CSSLOT_SIGNATURESLOT in slots:
        magic, wrapper = slots[CSSLOT_SIGNATURESLOT]
        if magic != CSMAGIC_BLOBWRAPPER:
            raise Failure(f"{where}: unexpected CMS wrapper")
        cms = wrapper[8:]
    entitlements = {}
    if CSSLOT_ENTITLEMENTS in slots:
        magic, blob = slots[CSSLOT_ENTITLEMENTS]
        if magic != CSMAGIC_EMBEDDED_ENTITLEMENTS:
            raise Failure(f"{where}: unexpected entitlements blob")
        entitlements = plistlib.loads(blob[8:])
    return {
        "identifier": identifier,
        "team": team,
        "flags": flags,
        "runtime": bool(flags & CS_RUNTIME),
        "adhoc": bool(flags & CS_ADHOC) or not cms,
        "cms": cms,
        "ticket": CSSLOT_TICKETSLOT in slots,
        "entitlements": entitlements,
    }


def macho_signatures(path):
    data = path.read_bytes()
    magic_be = struct.unpack_from(">I", data, 0)[0]
    slices = []
    if magic_be in (FAT_MAGIC, FAT_MAGIC_64):
        count = struct.unpack_from(">I", data, 4)[0]
        wide = magic_be == FAT_MAGIC_64
        for index in range(count):
            if wide:
                _, _, offset, size, _, _ = struct.unpack_from(">iiQQII", data, 8 + index * 32)
            else:
                _, _, offset, size, _ = struct.unpack_from(">iiIII", data, 8 + index * 20)
            slices.append((offset, size))
    else:
        slices.append((0, len(data)))
    results = []
    for offset, size in slices:
        if struct.unpack_from("<I", data, offset)[0] != MH_MAGIC_64:
            raise Failure(f"{path}: not a 64-bit Mach-O slice")
        ncmds = struct.unpack_from("<I", data, offset + 16)[0]
        cursor = offset + 32
        signature = None
        for _ in range(ncmds):
            cmd, cmdsize = struct.unpack_from("<II", data, cursor)
            if cmd == LC_CODE_SIGNATURE:
                dataoff, datasize = struct.unpack_from("<II", data, cursor + 8)
                signature = data[offset + dataoff:offset + dataoff + datasize]
            cursor += cmdsize
        if signature is None:
            raise Failure(f"{path}: unsigned Mach-O (no LC_CODE_SIGNATURE)")
        slots = superblob(signature, str(path))
        verify_hashes(slots, data[offset:offset + dataoff], str(path))
        results.append(describe(slots, str(path)))
    return results


def dmg_signature(path):
    with path.open("rb") as handle:
        handle.seek(-512, os.SEEK_END)
        koly = handle.read(512)
        if koly[:4] != b"koly":
            raise Failure(f"{path}: not a UDIF disk image")
        offset, size = struct.unpack_from(">QQ", koly, 296)
        if not size:
            raise Failure(f"{path}: the disk image is unsigned")
        handle.seek(offset)
        blob = handle.read(size)
    return describe(superblob(blob, str(path)), str(path))


def is_macho(path):
    with path.open("rb") as handle:
        head = handle.read(4)
    return len(head) == 4 and (struct.unpack("<I", head)[0] == MH_MAGIC_64 or
                               struct.unpack(">I", head)[0] in (FAT_MAGIC, FAT_MAGIC_64))


_CERTIFICATES = {}


def certificate_sha1s(cms):
    """SHA-1 fingerprints of every certificate in a CMS SignedData blob (via OpenSSL)."""
    if cms not in _CERTIFICATES:
        listed = subprocess.run(["openssl", "pkcs7", "-inform", "DER", "-print_certs"], input=cms,
                                capture_output=True, check=False)
        if listed.returncode:
            raise Failure("the CMS signature carries no readable certificates")
        fingerprints = set()
        for block in listed.stdout.split(b"-----END CERTIFICATE-----")[:-1]:
            pem = block[block.index(b"-----BEGIN CERTIFICATE-----"):] + b"-----END CERTIFICATE-----\n"
            der = subprocess.run(["openssl", "x509", "-outform", "DER"], input=pem,
                                 capture_output=True, check=True).stdout
            fingerprints.add(hashlib.sha1(der).hexdigest().upper())
        _CERTIFICATES[cms] = fingerprints
    return _CERTIFICATES[cms]


def check(info, where, args, code=True):
    if args.adhoc:
        if info["cms"]:
            raise Failure(f"{where}: expected an ad-hoc signature")
    else:
        if info["adhoc"] or not info["cms"]:
            raise Failure(f"Unexpected signer on nested code: {where} (ad-hoc)")
        if args.identity and args.identity.encode() not in info["cms"]:
            raise Failure(f"Unexpected signer on nested code: {where}")
        if args.certificate_sha1 and args.certificate_sha1 not in certificate_sha1s(info["cms"]):
            raise Failure(f"Unexpected signer on nested code: {where} (certificate fingerprint)")
        if code and info["team"] != args.team:
            raise Failure(f"Unexpected Apple team on nested code: {where}")
        if args.require_timestamp and TIMESTAMP_OID not in info["cms"]:
            raise Failure(f"Secure timestamp is missing from nested code: {where}")
    if code and args.require_runtime and not info["runtime"]:
        raise Failure(f"Hardened Runtime is missing from nested code: {where}")
    if code and args.forbid_runtime and info["runtime"]:
        raise Failure(
            f"Hardened Runtime must not be set on an ad-hoc build (breaks macOS AMFI dylib loading): {where}"
        )
    for key in FORBIDDEN_TRUE:
        if info["entitlements"].get(key) is True:
            raise Failure(f"Forbidden macOS hardened-runtime exception on: {where} ({key})")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--adhoc", action="store_true")
    parser.add_argument("--identity")
    parser.add_argument("--team")
    parser.add_argument("--require-runtime", action="store_true")
    parser.add_argument("--forbid-runtime", action="store_true")
    parser.add_argument("--require-timestamp", action="store_true")
    parser.add_argument("--tree", type=Path, action="append", default=[])
    parser.add_argument("--file", type=Path, action="append", default=[])
    parser.add_argument("--dmg", type=Path)
    parser.add_argument("--require-ticket", action="store_true")
    parser.add_argument("--report", type=Path)
    parser.add_argument("--certificate-sha1")
    parser.add_argument("--entitlements-out", type=Path)
    args = parser.parse_args()
    signed = bool(args.identity or args.certificate_sha1)
    if args.adhoc == signed:
        parser.error("give exactly one of --adhoc or --identity/--certificate-sha1")
    if args.require_runtime and args.forbid_runtime:
        parser.error("--require-runtime and --forbid-runtime are mutually exclusive")
    if signed and not args.team:
        parser.error("--team is required for a signed identity")
    if args.identity and (not args.identity.startswith("Developer ID Application:") or
                          f"({args.team})" not in args.identity):
        parser.error("--identity must be a Developer ID Application identity ending in (--team)")
    if args.certificate_sha1 is not None:
        args.certificate_sha1 = "".join(c for c in args.certificate_sha1 if c.isalnum()).upper()
        if len(args.certificate_sha1) != 40 or any(c not in "0123456789ABCDEF" for c in args.certificate_sha1):
            parser.error("--certificate-sha1 must be a SHA-1 fingerprint")
    if args.entitlements_out and (len(args.file) != 1 or args.tree or args.dmg):
        parser.error("--entitlements-out needs exactly one --file")
    report = {"macho": [], "dmg": None}
    try:
        files = list(args.file)
        for tree in args.tree:
            if not tree.is_dir() or tree.is_symlink():
                raise Failure(f"{tree}: a real directory is required")
            found = [path for path in sorted(tree.rglob("*"))
                     if path.is_file() and not path.is_symlink() and is_macho(path)]
            if not found:
                raise Failure(f"{tree}: contains no Mach-O code")
            files += found
        for path in files:
            for info in macho_signatures(path):
                check(info, str(path), args)
                if args.entitlements_out:
                    args.entitlements_out.write_bytes(plistlib.dumps(info["entitlements"]))
                report["macho"].append({"path": str(path), "identifier": info["identifier"],
                                        "team": info["team"], "runtime": info["runtime"],
                                        "adhoc": info["adhoc"]})
        if args.dmg:
            info = dmg_signature(args.dmg)
            check(info, str(args.dmg), args, code=False)
            if args.require_ticket and not info["ticket"]:
                raise Failure(f"{args.dmg}: no stapled notarization ticket")
            report["dmg"] = {"path": str(args.dmg), "ticket": info["ticket"], "adhoc": info["adhoc"]}
    except (Failure, OSError, ValueError, struct.error) as error:
        sys.exit(f"macOS signature verification failed: {error}")
    if args.report:
        args.report.write_text(json.dumps(report, indent=2) + "\n")
    print(f"Verified {len(report['macho'])} signed Mach-O slice(s)"
          + (" and the disk image signature" if args.dmg else "") + ".")


if __name__ == "__main__":
    main()
