"""Read one value from a property list on Linux (stands in for plutil -extract / PlistBuddy).

    python3 -I plist-get.py FILE KEY[:KEY|:INDEX...]
    python3 -I plist-get.py --lint FILE

Scalars print raw (booleans as true/false, dates as YYYY-MM-DDTHH:MM:SSZ, data as base64).
Arrays print one element per line. A missing key exits 1 without output.
"""
import base64
import datetime
import plistlib
import sys


def render(value):
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, datetime.datetime):
        if value.tzinfo is not None:
            value = value.astimezone(datetime.timezone.utc).replace(tzinfo=None)
        return value.strftime("%Y-%m-%dT%H:%M:%SZ")
    if isinstance(value, bytes):
        return base64.b64encode(value).decode()
    if isinstance(value, (dict, list)):
        raise TypeError("container")
    return str(value)


def main(argv):
    if len(argv) == 3 and argv[1] == "--lint":
        with open(argv[2], "rb") as handle:
            plistlib.load(handle)
        return 0
    if len(argv) != 3:
        sys.exit("usage: plist-get.py FILE KEY[:KEY...] | --lint FILE")
    with open(argv[1], "rb") as handle:
        value = plistlib.load(handle)
    for part in argv[2].split(":"):
        if isinstance(value, list) and part.isdigit() and int(part) < len(value):
            value = value[int(part)]
        elif isinstance(value, dict) and part in value:
            value = value[part]
        else:
            return 1
    try:
        if isinstance(value, list):
            for item in value:
                print(render(item))
        else:
            print(render(value))
    except TypeError:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
