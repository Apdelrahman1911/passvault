"""List crash reports written by this run (newer than MARKER) for one bundle or process.

    python3 -I scripts/apple-linux/x86sim-crashes.py MARKER BUNDLE_ID PROCESS OUT_DIR

Copies matching .ips/.crash reports into OUT_DIR and exits 1 when PassVault crashed.
x86sim ships two DemoApp fixture reports (bundle dev.omarchy.demoapp); they predate the
marker and are never the app's.
"""
import json
import shutil
import sys
from pathlib import Path
import os

marker, bundle_id, process, out = sys.argv[1:]
since = Path(marker).stat().st_mtime
data = Path(os.environ["X86SIM_DATA"])
out = Path(out)
out.mkdir(parents=True, exist_ok=True)
app_reports, other = [], 0
for path in data.rglob("*"):
    if path.suffix not in (".ips", ".crash") or not path.is_file() or path.stat().st_mtime < since:
        continue
    head = path.read_text(errors="replace")[:4096]
    first = head.split("\n", 1)[0]
    try:
        meta = json.loads(first)
    except ValueError:
        meta = {}
    ours = (meta.get("bundleID") == bundle_id or meta.get("app_name") == process
            or f"Identifier:          {bundle_id}" in head or f"Process:               {process} " in head)
    if ours:
        app_reports.append(path)
        shutil.copy2(path, out / path.name)
    elif meta.get("bundleID") != "dev.omarchy.demoapp":
        other += 1
print(f"crash_reports app={len(app_reports)} other_processes={other}")
sys.exit(1 if app_reports else 0)
