"""Per-user registration for a separately installed, trusted PassVault broker."""
import argparse
import json
import os
from pathlib import Path
import platform
import re
import tempfile

HOST = "com.passvault.native_messaging"
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("action", choices=["install", "uninstall"])
parser.add_argument("browser", choices=["chrome", "edge", "firefox"])
parser.add_argument("--host", type=Path)
parser.add_argument("--extension-id", help="Published Chrome Web Store or Edge Add-ons ID")
args = parser.parse_args()
system = {"Linux": "linux", "Darwin": "macos", "Windows": "windows"}[platform.system()]
browser = args.browser
vendors = {"chrome": "Google/Chrome", "edge": "Microsoft Edge", "firefox": "Mozilla"}
registry = {"chrome": r"Google\Chrome", "edge": r"Microsoft\Edge", "firefox": "Mozilla"}
if system == "windows":
    import winreg
    directory = Path(os.environ["LOCALAPPDATA"]) / "PassVault" / "NativeMessagingHosts" / browser
    regpath = "Software\\" + registry[browser] + "\\NativeMessagingHosts\\" + HOST
elif system == "macos":
    directory = Path.home() / "Library/Application Support" / vendors[browser] / "NativeMessagingHosts"
else:
    directory = (Path.home() / ".mozilla/native-messaging-hosts" if browser == "firefox" else
                 Path(os.getenv("XDG_CONFIG_HOME", Path.home() / ".config")) /
                 {"chrome": "google-chrome", "edge": "microsoft-edge"}[browser] / "NativeMessagingHosts")
manifest = directory / (HOST + ".json")
if args.action == "uninstall":
    if system == "windows":
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, regpath) as key:
                if winreg.QueryValueEx(key, "")[0] != str(manifest):
                    parser.error("Registration belongs to another installation")
            winreg.DeleteKey(winreg.HKEY_CURRENT_USER, regpath)
        except FileNotFoundError:
            pass
    manifest.unlink(missing_ok=True)
else:
    if not args.host or not args.host.is_absolute() or not args.host.is_file() or not os.access(args.host, os.X_OK):
        parser.error("Specify the absolute executable path of the installed broker")
    executable = args.host.resolve(strict=True)
    if system != "windows":
        for path in (executable, *executable.parents):
            if path.stat().st_mode & 0o022 or path.stat().st_uid not in (0, os.getuid()):
                parser.error("Broker path must be protected against modification by other users")
    data = json.loads(Path(__file__).with_name(f"{HOST}.{browser}.{system}.json").read_text())
    data["path"] = str(executable)
    if browser != "firefox":
        if not re.fullmatch("[a-p]{32}", args.extension_id or ""):
            parser.error("Specify the exact signed extension ID with --extension-id")
        data["allowed_origins"] = [f"chrome-extension://{args.extension_id}/"]
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=directory, delete=False) as fp:
        json.dump(data, fp, indent=2)
    os.replace(fp.name, manifest)
    if system == "windows":
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, regpath) as key:
            winreg.SetValueEx(key, "", 0, winreg.REG_SZ, str(manifest))
