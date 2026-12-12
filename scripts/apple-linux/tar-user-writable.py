"""Copy a tar stream from stdin to stdout, adding the owner-write bit to every member.

Xcode ships its SDK files read-only, and the harvested archive keeps those modes. darwinkit's
setup-apple-sdk rewrites .tbd stubs in place after extraction and fails on read-only files
(https://github.com/ios-linux/darwinkit/issues/6). Streaming the archive through this filter
keeps names, hard links, symlinks, times and PAX records unchanged, without extracting it.

    zstd -dc in.tar.zst | python3 -I tar-user-writable.py | zstd -o out.tar.zst
"""
import sys
import tarfile

BUFSIZE = 1 << 20


def main() -> int:
    count = 0
    with tarfile.open(fileobj=sys.stdin.buffer, mode="r|", bufsize=BUFSIZE) as src, tarfile.open(
        fileobj=sys.stdout.buffer, mode="w|", format=tarfile.PAX_FORMAT, bufsize=BUFSIZE
    ) as dst:
        for member in src:
            if not member.issym():
                member.mode |= 0o200
            dst.addfile(member, src.extractfile(member) if member.isfile() else None)
            count += 1
    print(f"tar_user_writable members={count}", file=sys.stderr)
    return 0 if count else 1


if __name__ == "__main__":
    sys.exit(main())
