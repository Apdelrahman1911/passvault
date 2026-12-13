#!/usr/bin/env bash
# Stage a password-protected PKCS#12 Apple signing identity for rcodesign on a Linux runner.
#
#   printf '%s\n' "$password" | stage-apple-signing-identity.sh P12 OUT_DIR
#
# Replaces the macOS keychain import: rcodesign reads the identity from OUT_DIR/identity.p12
# and its password from OUT_DIR/p12-password (both 0600 in a 0700 directory on the ephemeral
# runner; the caller deletes OUT_DIR when signing is done). The password arrives on standard
# input and reaches OpenSSL over an inherited file descriptor, never argv or the environment.
# The certificate and private key must match and the certificate must be currently valid.
# Writes OUT_DIR/certificate.pem and prints the certificate SHA-1 and SHA-256 fingerprints.
set +x
set -euo pipefail
if [[ $# -ne 2 ]]; then
    echo "Usage: $0 <pkcs12-path> <out-dir>" >&2
    exit 2
fi
pkcs12_path="$1"
out_dir="$2"
repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ ! -f "$pkcs12_path" || -L "$pkcs12_path" ]]; then
    echo "The PKCS#12 input must be a regular, non-symlink file." >&2
    exit 1
fi
if [[ -e "$out_dir" || -L "$out_dir" ]]; then
    echo "The signing identity directory must not exist yet." >&2
    exit 1
fi
pkcs12_password="$(cat)"
if [[ -z "$pkcs12_password" || "$pkcs12_password" == *$'\n'* ||
    "$pkcs12_password" == *$'\r'* || ${#pkcs12_password} -gt 4096 ]]; then
    echo "The PKCS#12 password must be one non-empty line of at most 4096 characters." >&2
    exit 1
fi
# shellcheck disable=SC1091 # Resolved from the runtime repository root.
source "$repository_root/scripts/lib/pkcs12-validation.sh"
if ! passvault_select_openssl; then
    echo "OpenSSL is required to stage the Apple signing identity." >&2
    exit 1
fi
openssl_binary="$PASSVAULT_OPENSSL_BINARY"
umask 077
cleanup() {
    pkcs12_password=""
    unset pkcs12_password
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

read_pkcs12() {
    "$openssl_binary" pkcs12 -legacy -in "$pkcs12_path" \
        -passin fd:3 "$@" 3<<<"$pkcs12_password"
}
if ! read_pkcs12 -info -noout >/dev/null 2>&1; then
    echo "The PKCS#12 input or password is invalid or unsupported." >&2
    exit 1
fi
certificate_public_key_sha256="$({
    read_pkcs12 -clcerts -nokeys 2>/dev/null |
        "$openssl_binary" x509 -pubkey -noout 2>/dev/null |
        "$openssl_binary" pkey -pubin -outform DER 2>/dev/null |
        sha256sum | awk '{ print $1 }'
} || true)"
private_public_key_sha256="$({
    read_pkcs12 -nocerts -nodes 2>/dev/null |
        "$openssl_binary" pkey -pubout -outform DER 2>/dev/null |
        sha256sum | awk '{ print $1 }'
} || true)"
if [[ ! "$certificate_public_key_sha256" =~ ^[0-9a-f]{64}$ ||
    "$certificate_public_key_sha256" != "$private_public_key_sha256" ]]; then
    echo "The PKCS#12 certificate and private key do not match." >&2
    exit 1
fi

install -d -m 700 "$out_dir"
read_pkcs12 -clcerts -nokeys 2>/dev/null |
    "$openssl_binary" x509 -out "$out_dir/certificate.pem" 2>/dev/null
if ! "$openssl_binary" x509 -in "$out_dir/certificate.pem" -checkend 0 -noout >/dev/null; then
    echo "The Apple signing certificate is expired." >&2
    exit 1
fi
install -m 600 "$pkcs12_path" "$out_dir/identity.p12"
printf '%s' "$pkcs12_password" > "$out_dir/p12-password"
chmod 600 "$out_dir/p12-password"
pkcs12_password=""
unset pkcs12_password

fingerprint() {
    "$openssl_binary" x509 -in "$out_dir/certificate.pem" -noout -fingerprint "-$1" |
        sed 's/^[^=]*=//' | tr -cd '0-9A-Fa-f' | tr '[:lower:]' '[:upper:]'
}
echo "CERTIFICATE_SHA1=$(fingerprint sha1)"
echo "CERTIFICATE_SHA256=$(fingerprint sha256)"
