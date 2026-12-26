"""Assemble the four-platform visual gallery bundle from collected evidence.

Usage:
    python -m e2e.build_gallery_index --input-dir <dir> --output-dir <dir> \\
        --commit <sha> [--run-url <url>]

``<input-dir>`` contains one subdirectory per platform (``linux``, ``windows``,
``android``, ``ios``), each with ``screenshots/*.png``, ``evidence.json`` and an
optional ``gallery_audit.json``.  The output is self-contained: platform image
directories, ``GALLERY_INDEX.md``, ``index.html`` and ``manifest.json``.
"""
import argparse
import html
import json
import shutil
import struct
from datetime import datetime, timezone
from pathlib import Path

from e2e.check_result import GALLERY_SCREENS

PLATFORMS = ("linux", "windows", "android", "ios")
PLATFORM_NAMES = {
    "linux": "Linux",
    "windows": "Windows",
    "android": "Android",
    "ios": "iOS (x86sim)",
}
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
SCREEN_TITLES = {
    "01-welcome": "Welcome",
    "02-onboarding-create-vault": "Onboarding · Create vault",
    "03-onboarding-confirm-password": "Onboarding · Confirm password",
    "04-onboarding-security-overview": "Onboarding · Security overview",
    "05-vault-empty": "Empty vault",
    "06-credential-create-form": "Credential create form",
    "07-typed-item-create-form": "Typed item create form",
    "08-typed-item-detail": "Typed item detail",
    "09-vault-home-populated": "Vault home (populated)",
    "10-credential-detail": "Credential detail",
    "11-credential-edit": "Credential edit",
    "12-add-custom-field-dialog": "Add custom field dialog",
    "13-discard-changes-dialog": "Discard changes dialog",
    "14-credential-detail-totp": "Credential detail · TOTP & revealed",
    "15-delete-credential-dialog": "Delete credential dialog",
    "16-favorites-filtered": "Favorites filtered",
    "17-search-results": "Search results",
    "18-search-no-results": "Search · No results",
    "19-new-folder-dialog": "New folder dialog",
    "20-folders-view": "Folders view",
    "21-delete-folder-dialog": "Delete folder dialog",
    "22-two-factor-codes": "2FA / TOTP codes hub",
    "23-generator-password": "Generator · Password",
    "24-generator-passphrase": "Generator · Passphrase",
    "25-generator-username": "Generator · Username & rules",
    "26-health-overview": "Health overview",
    "27-health-weak": "Health: weak passwords",
    "28-health-duplicates": "Health: duplicates",
    "29-health-duplicate-dialog": "Health: duplicate group dialog",
    "30-health-old": "Health: old passwords",
    "31-settings-main": "Settings",
    "32-settings-vault-info-dialog": "Settings · Vault info dialog",
    "33-settings-appearance-light": "Appearance (light)",
    "34-settings-appearance-dark": "Appearance (dark)",
    "35-vault-home-dark": "Vault home (dark)",
    "36-settings-arabic-rtl": "Settings — Arabic (RTL)",
    "37-vault-home-arabic-rtl": "Vault home — Arabic (RTL)",
    "38-backup-create-tab": "Backup & restore · Create",
    "39-backup-restore-tab": "Backup & restore · Restore",
    "40-data-management": "Data management",
    "41-export-vault": "Export vault",
    "42-import-vault": "Import vault",
    "43-migration-wizard": "Migration wizard",
    "44-security-settings": "Security settings",
    "45-change-password-dialog": "Change master password dialog",
    "46-advanced-security": "Advanced security",
    "47-trash": "Encrypted trash",
    "48-recovery-kit": "Recovery kit panel",
    "49-emergency-access": "Emergency access panel",
    "50-audit-log": "Persistent audit log panel",
    "51-scheduled-backups": "Scheduled backups panel",
    "52-sync-devices": "Sync & devices",
    "53-encrypted-sharing": "Encrypted sharing panel",
    "54-developer-tools": "Developer tools",
    "55-dev-vault-profiles": "Developer vault profiles panel",
    "56-lock-screen": "Lock screen",
    "57-unlock-error": "Unlock · Wrong password error",
    "58-unlock-forgot-dialog": "Unlock · Forgot password dialog",
    "59-multi-vault-create": "Multi-vault · Create vault",
    "60-multi-vault-switched": "Multi-vault · Switched",
    "61-item-type-dropdown-open": "Item type selector menu",
    "62-typed-item-expiry-picker": "Typed item · Expiration date picker",
}


def png_dimensions(raw):
    if not isinstance(raw, (bytes, bytearray)) or len(raw) < 33 or not raw.startswith(PNG_SIGNATURE):
        raise ValueError("Invalid screenshot")
    if raw[12:16] != b"IHDR" or int.from_bytes(raw[8:12], "big") != 13:
        raise ValueError("Invalid screenshot")
    return struct.unpack(">II", raw[16:24])


def _load_json(path):
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return data if isinstance(data, dict) else None


def _screen_title(screen_id):
    if screen_id in SCREEN_TITLES:
        return SCREEN_TITLES[screen_id]
    parts = screen_id.split("-", 1)
    name = parts[1] if len(parts) == 2 else screen_id
    title = name.replace("-", " ").title()
    return title.replace("Rtl", "RTL").replace("Ios", "iOS")


def _plural(count, word):
    return f"{count} {word}" + ("" if count == 1 else "s")


def _platform_images(root):
    screens = {}
    screenshots = Path(root) / "screenshots"
    directory = screenshots if screenshots.is_dir() else Path(root)
    if not directory.is_dir():
        return screens
    for path in sorted(directory.glob("*.png")):
        screen_id = path.stem
        if screen_id not in GALLERY_SCREENS:
            continue
        try:
            raw = path.read_bytes()
            width, height = png_dimensions(raw)
        except (OSError, ValueError):
            continue
        screens[screen_id] = {
            "source": path,
            "width": width,
            "height": height,
            "bytes": len(raw),
        }
    return screens


def collect(input_dir):
    """Read all platform directories, ignoring anything outside the allowlist."""
    input_dir = Path(input_dir)
    platforms = {}
    for platform in PLATFORMS:
        root = input_dir / platform
        platforms[platform] = {
            "screens": _platform_images(root),
            "evidence": _load_json(root / "evidence.json"),
            "audit": _load_json(root / "gallery_audit.json"),
        }
    return platforms


def _audit_summary(audit):
    audit = audit or {}
    screens = audit.get("screens") or []
    issues = sum(len(item.get("issues") or ()) for item in screens if isinstance(item, dict))
    warnings = sum(len(item.get("warnings") or ()) for item in screens if isinstance(item, dict))
    skipped = audit.get("skipped") or []
    return {
        "issues": issues,
        "warnings": warnings,
        "skipped": len(skipped),
        "rtl": [
            item for item in screens
            if isinstance(item, dict)
            and isinstance(item.get("rtl"), dict)
            and item["rtl"].get("checked")
        ],
    }


def _copy_images(platforms, output_dir, clean=True):
    output_dir = Path(output_dir)
    for platform in PLATFORMS:
        target = output_dir / platform
        target.mkdir(parents=True, exist_ok=True)
        if clean:
            for stale in target.glob("*.png"):
                if stale.stem in GALLERY_SCREENS:
                    stale.unlink()
        for screen_id, image in platforms[platform]["screens"].items():
            destination = target / f"{screen_id}.png"
            if image["source"].resolve() != destination.resolve():
                shutil.copyfile(image["source"], destination)


def _evidence_summary(evidence):
    if not isinstance(evidence, dict):
        return None
    checkpoints = evidence.get("cases")
    return {
        "mode": evidence.get("mode"),
        "commit": evidence.get("commit"),
        "platform": evidence.get("platform"),
        "checkpoints": len(checkpoints) if isinstance(checkpoints, list) else None,
        "screenshots": len(evidence.get("screenshots") or ()),
    }


def _manifest(platforms, commit, run_url, generated_at):
    entries = []
    for screen_id in sorted(GALLERY_SCREENS):
        images = {}
        for platform in PLATFORMS:
            image = platforms[platform]["screens"].get(screen_id)
            if image:
                images[platform] = {
                    "path": f"{platform}/{screen_id}.png",
                    "width": image["width"],
                    "height": image["height"],
                    "bytes": image["bytes"],
                }
        entries.append({
            "id": screen_id,
            "order": int(screen_id.split("-", 1)[0]),
            "title": _screen_title(screen_id),
            "images": images,
        })
    audit = {}
    for platform in PLATFORMS:
        findings = platforms[platform]["audit"] or {}
        audit[platform] = {
            "summary": _audit_summary(findings),
            "screens": findings.get("screens") or [],
            "skipped": findings.get("skipped") or [],
        }
    return {
        "schema": 1,
        "mode": "gallery",
        "commit": commit,
        "run_url": run_url,
        "generated_at": generated_at,
        "platforms": [
            {
                "id": platform,
                "name": PLATFORM_NAMES[platform],
                "screenshots": len(platforms[platform]["screens"]),
                "coverage": f"{len(platforms[platform]['screens'])}/{len(GALLERY_SCREENS)}",
                "evidence": _evidence_summary(platforms[platform]["evidence"]),
                "audit": _audit_summary(platforms[platform]["audit"]),
            }
            for platform in PLATFORMS
        ],
        "screens": entries,
        "audit": audit,
    }


def _markdown(platforms, commit, run_url, generated_at):
    lines = [
        "# PassVault visual gallery",
        "",
        f"- Commit: `{commit}`",
    ]
    if run_url:
        lines.append(f"- Run: {run_url}")
    lines += [
        f"- Generated: {generated_at}",
        f"- Screens per platform: {len(GALLERY_SCREENS)}",
        "- Open [index.html](index.html) for the visual gallery.",
        "- Machine-readable [manifest.json](manifest.json).",
        "",
        "## Platform summary",
        "",
        "| Platform | Captured | Coverage | Audit issues | Warnings | Skipped |",
        "| --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for platform in PLATFORMS:
        captured = len(platforms[platform]["screens"])
        summary = _audit_summary(platforms[platform]["audit"])
        lines.append(
            f"| {PLATFORM_NAMES[platform]} | {captured} | {captured}/{len(GALLERY_SCREENS)} | "
            f"{summary['issues']} | {summary['warnings']} | {summary['skipped']} |"
        )
    lines += [
        "",
        "## Screen coverage",
        "",
        "| # | Screen | Linux | Windows | Android | iOS |",
        "| ---: | --- | --- | --- | --- | --- |",
    ]
    for screen_id in sorted(GALLERY_SCREENS):
        cells = []
        for platform in PLATFORMS:
            image = platforms[platform]["screens"].get(screen_id)
            if image:
                cells.append(
                    f"[{image['width']}×{image['height']}]({platform}/{screen_id}.png)"
                )
            else:
                cells.append("—")
        lines.append(
            f"| {int(screen_id.split('-', 1)[0])} | {_screen_title(screen_id)} | "
            + " | ".join(cells) + " |"
        )
    lines += ["", "## Automated layout, clipping and RTL audit", ""]
    for platform in PLATFORMS:
        audit = platforms[platform]["audit"] or {}
        summary = _audit_summary(audit)
        lines.append(f"### {PLATFORM_NAMES[platform]}")
        lines.append("")
        if not audit:
            lines.append("No gallery audit was uploaded for this platform.")
        elif not summary["issues"] and not summary["warnings"] and not summary["skipped"]:
            lines.append("No layout, clipping or RTL defects detected.")
        else:
            for item in audit.get("screens") or []:
                if not isinstance(item, dict):
                    continue
                issues = item.get("issues") or []
                warnings = item.get("warnings") or []
                rtl = item.get("rtl") or {}
                if issues or warnings or rtl.get("checked"):
                    bits = []
                    for issue in issues:
                        bits.append(str(issue.get("kind") or "issue"))
                    for warning in warnings:
                        bits.append("warning: " + str(warning.get("kind") or "warning"))
                    if rtl.get("checked"):
                        bits.append("RTL mirrored: " + ("yes" if rtl.get("ok") else "no"))
                    lines.append(
                        f"- `{item.get('screen')}` — " + ", ".join(bits)
                    )
            skipped = audit.get("skipped") or []
            for item in skipped:
                if isinstance(item, dict):
                    lines.append(
                        f"- Skipped `{item.get('screen')}` "
                        f"({item.get('checkpoint')}, {item.get('reason')})"
                    )
            if summary["issues"] == 0 and summary["warnings"] == 0 and summary["skipped"] == 0:
                lines.append("No layout, clipping or RTL defects detected.")
        lines.append("")
    return "\n".join(lines).rstrip() + "\n"


def _html(platforms, commit, run_url, generated_at):
    total_screens = len(GALLERY_SCREENS)
    captured = {platform: len(platforms[platform]["screens"]) for platform in PLATFORMS}
    summaries = {platform: _audit_summary(platforms[platform]["audit"]) for platform in PLATFORMS}
    total_issues = sum(item["issues"] for item in summaries.values())
    total_warnings = sum(item["warnings"] for item in summaries.values())
    total_skipped = sum(item["skipped"] for item in summaries.values())
    issue_kinds = {}
    total_warning_kinds = {}
    for platform in PLATFORMS:
        for item in (platforms[platform]["audit"] or {}).get("screens") or []:
            if not isinstance(item, dict):
                continue
            for issue in item.get("issues") or []:
                kind = str(issue.get("kind") or "issue")
                issue_kinds[kind] = issue_kinds.get(kind, 0) + 1
            for warning in item.get("warnings") or []:
                kind = str(warning.get("kind") or "warning")
                total_warning_kinds[kind] = total_warning_kinds.get(kind, 0) + 1

    def e(value):
        return html.escape(str(value), quote=True)

    filters = "".join(
        f'<label class="filter"><input type="checkbox" data-platform-filter="{p}" checked> '
        f'<span class="dot {p}"></span>{e(PLATFORM_NAMES[p])}</label>'
        for p in PLATFORMS
    )
    summary_cards = "".join(
        f'<div class="stat"><span class="stat-value">{captured[p]}</span>'
        f'<span class="stat-label">{e(PLATFORM_NAMES[p])} screens</span></div>'
        for p in PLATFORMS
    )
    audit_pills = "".join(
        f'<span class="pill issue">{e(kind)} <b>{count}</b></span>'
        for kind, count in sorted(issue_kinds.items())
    )
    audit_pills += "".join(
        f'<span class="pill warn">warning: {e(kind)} <b>{count}</b></span>'
        for kind, count in sorted(total_warning_kinds.items())
    )
    audit_pills = audit_pills or '<span class="pill clean">No automated defects</span>'
    platform_badges = "".join(
        f'<span class="badge"><span class="dot {p}"></span>{e(PLATFORM_NAMES[p])} '
        f'{captured[p]}/{total_screens}'
        + (f' · {_plural(summaries[p]["issues"], "issue")}' if summaries[p]["issues"] else "")
        + "</span>"
        for p in PLATFORMS
    )
    sections = []
    for screen_id in sorted(GALLERY_SCREENS):
        cells = []
        for platform in PLATFORMS:
            image = platforms[platform]["screens"].get(screen_id)
            findings = None
            for item in (platforms[platform]["audit"] or {}).get("screens") or []:
                if isinstance(item, dict) and item.get("screen") == screen_id:
                    findings = item
                    break
            issues = len((findings or {}).get("issues") or ())
            warnings = len((findings or {}).get("warnings") or ())
            rtl = (findings or {}).get("rtl") or {}
            badge = ""
            if issues:
                badge = f'<span class="pill issue">{_plural(issues, "issue")}</span>'
            elif warnings:
                badge = f'<span class="pill warn">{_plural(warnings, "warning")}</span>'
            elif rtl.get("checked"):
                badge = (
                    '<span class="pill clean">RTL mirrored</span>'
                    if rtl.get("ok") else '<span class="pill issue">RTL not mirrored</span>'
                )
            if image:
                rel = f"{platform}/{screen_id}.png"
                cells.append(
                    f'<figure class="shot" data-platform="{platform}">'
                    f'<a href="{rel}" class="zoom" data-caption="{e(_screen_title(screen_id))} on {e(PLATFORM_NAMES[platform])}">'
                    f'<img src="{rel}" width="{image["width"]}" height="{image["height"]}" '
                    f'alt="{e(PLATFORM_NAMES[platform])} screenshot of {e(_screen_title(screen_id))}" loading="lazy">'
                    f'</a><figcaption><span class="platform-name">{e(PLATFORM_NAMES[platform])}</span>'
                    f'<span class="dim">{image["width"]}×{image["height"]}</span>{badge}</figcaption></figure>'
                )
            else:
                cells.append(
                    f'<figure class="shot missing" data-platform="{platform}">'
                    f'<div class="missing-box">Not captured</div>'
                    f'<figcaption><span class="platform-name">{e(PLATFORM_NAMES[platform])}</span>'
                    f'<span class="dim">—</span>{badge}</figcaption></figure>'
                )
        sections.append(
            f'<section class="screen" id="{screen_id}" data-screen="{screen_id}">'
            f'<div class="screen-head"><h2><span class="num">{int(screen_id.split("-", 1)[0])}</span> '
            f'{e(_screen_title(screen_id))}</h2><code>{screen_id}</code></div>'
            f'<div class="grid">{"".join(cells)}</div></section>'
        )
    run = f'<a href="{e(run_url)}" rel="noreferrer">workflow run</a>' if run_url else "local run"
    return f"""<!doctype html>
<html lang="en" data-theme="dark">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>PassVault visual gallery</title>
<style>
:root {{
  color-scheme: dark;
  --bg: #0b1017;
  --surface: #121a24;
  --surface-2: #182331;
  --border: #263445;
  --text: #e8eef7;
  --muted: #94a6bb;
  --accent: #6ea8fe;
  --good: #54d6a0;
  --bad: #ff7a90;
  --warn: #f5c76a;
  --shadow: 0 18px 45px rgba(0,0,0,.36);
}}
html[data-theme="light"] {{
  color-scheme: light;
  --bg: #f4f7fb;
  --surface: #ffffff;
  --surface-2: #eef3fa;
  --border: #d8e2ee;
  --text: #17202c;
  --muted: #5f7085;
  --accent: #245fc4;
  --good: #087f5b;
  --bad: #b4233d;
  --warn: #8a5a00;
  --shadow: 0 18px 45px rgba(22,42,70,.14);
}}
* {{ box-sizing: border-box; }}
html, body {{ margin: 0; min-height: 100%; }}
body {{
  background: radial-gradient(1200px 500px at 12% -8%, color-mix(in srgb, var(--accent) 20%, transparent), transparent 70%), var(--bg);
  color: var(--text);
  font: 15px/1.55 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Ubuntu, Cantarell, sans-serif;
}}
a {{ color: var(--accent); }}
.wrap {{ max-width: 1680px; margin: 0 auto; padding: 30px 26px 70px; }}
header.top {{ display: flex; flex-wrap: wrap; gap: 18px; align-items: end; justify-content: space-between; margin-bottom: 22px; }}
h1 {{ font-size: clamp(26px, 3vw, 42px); letter-spacing: -.03em; margin: 0 0 4px; }}
.sub {{ color: var(--muted); }}
.controls {{ display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }}
button, .filter {{
  background: var(--surface); border: 1px solid var(--border); color: var(--text);
  border-radius: 999px; padding: 8px 13px; font: inherit; cursor: pointer;
}}
button:hover, .filter:hover {{ border-color: var(--accent); }}
.filters {{ display: flex; flex-wrap: wrap; gap: 8px; }}
.filter {{ display: inline-flex; align-items: center; gap: 7px; user-select: none; }}
.filter input {{ accent-color: var(--accent); }}
.dot {{ width: 9px; height: 9px; border-radius: 50%; display: inline-block; background: var(--muted); }}
.dot.linux {{ background: #e9b44c; }} .dot.windows {{ background: #4aa8ff; }}
.dot.android {{ background: #59d98d; }} .dot.ios {{ background: #d6a4ff; }}
.stats {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 12px; margin: 18px 0; }}
.stat {{ background: var(--surface); border: 1px solid var(--border); border-radius: 16px; padding: 14px 16px; box-shadow: var(--shadow); }}
.stat-value {{ display: block; font-size: 26px; font-weight: 750; }}
.stat-label {{ color: var(--muted); font-size: 13px; }}
.badges, .pills {{ display: flex; flex-wrap: wrap; gap: 8px; margin: 12px 0 18px; }}
.badge, .pill {{ display: inline-flex; align-items: center; gap: 6px; background: var(--surface-2); border: 1px solid var(--border); border-radius: 999px; padding: 5px 10px; font-size: 12.5px; }}
.pill.issue {{ color: var(--bad); border-color: color-mix(in srgb, var(--bad) 50%, var(--border)); }}
.pill.warn {{ color: var(--warn); border-color: color-mix(in srgb, var(--warn) 50%, var(--border)); }}
.pill.clean {{ color: var(--good); border-color: color-mix(in srgb, var(--good) 45%, var(--border)); }}
.screen {{ background: var(--surface); border: 1px solid var(--border); border-radius: 22px; padding: 18px; margin: 18px 0; box-shadow: var(--shadow); }}
.screen-head {{ display: flex; flex-wrap: wrap; gap: 10px; align-items: baseline; justify-content: space-between; margin-bottom: 12px; }}
.screen h2 {{ margin: 0; font-size: 19px; letter-spacing: -.01em; }}
.screen code {{ color: var(--muted); font-size: 12px; }}
.num {{ display: inline-grid; place-items: center; min-width: 30px; height: 30px; border-radius: 10px; background: var(--surface-2); border: 1px solid var(--border); font-size: 13px; color: var(--accent); }}
.grid {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(230px, 1fr)); gap: 12px; }}
.shot {{ margin: 0; background: var(--surface-2); border: 1px solid var(--border); border-radius: 14px; overflow: hidden; }}
.shot a {{ display: flex; align-items: center; justify-content: center; height: clamp(260px, 46vh, 540px); background: #05080d; overflow: hidden; }}
.shot img {{ width: 100%; height: 100%; object-fit: contain; display: block; transition: transform .18s ease; }}
.shot a:hover img {{ transform: scale(1.025); }}
figcaption {{ display: flex; flex-wrap: wrap; gap: 7px; align-items: center; padding: 8px 10px; font-size: 12px; }}
.platform-name {{ font-weight: 650; }}
.dim {{ color: var(--muted); margin-right: auto; }}
.missing-box {{ height: clamp(260px, 46vh, 540px); display: grid; place-items: center; color: var(--muted); background: repeating-linear-gradient(135deg, transparent 0 12px, color-mix(in srgb, var(--border) 45%, transparent) 12px 13px); }}
.missing {{ opacity: .72; }}
body.hide-linux .shot[data-platform="linux"], body.hide-windows .shot[data-platform="windows"],
body.hide-android .shot[data-platform="android"], body.hide-ios .shot[data-platform="ios"] {{ display: none; }}
dialog {{ border: 1px solid var(--border); border-radius: 18px; padding: 12px; background: var(--surface); color: var(--text); max-width: min(96vw, 1200px); box-shadow: var(--shadow); }}
dialog::backdrop {{ background: rgba(0,0,0,.72); backdrop-filter: blur(4px); }}
dialog img {{ display: block; max-width: 100%; max-height: 82vh; margin: 0 auto; border-radius: 10px; background: #05080d; }}
.dialog-bar {{ display: flex; gap: 10px; align-items: center; justify-content: space-between; padding: 2px 4px 10px; }}
.dialog-bar span {{ color: var(--muted); font-size: 13px; }}
.close {{ border-radius: 10px; padding: 6px 10px; }}
@media (max-width: 620px) {{
  .wrap {{ padding: 20px 12px 50px; }}
  .screen {{ padding: 12px; border-radius: 16px; }}
  .grid {{ grid-template-columns: 1fr; }}
  .shot a, .missing-box {{ height: 62vh; }}
}}
</style>
</head>
<body>
<div class="wrap">
<header class="top">
  <div>
    <h1>PassVault visual gallery</h1>
    <div class="sub">Commit <code>{e(commit)}</code> · {run} · generated {e(generated_at)} · <a href="GALLERY_INDEX.md">Markdown index</a> · <a href="manifest.json">Manifest</a></div>
  </div>
  <div class="controls">
    <div class="filters">{filters}</div>
    <button id="theme" type="button" aria-label="Toggle dark and light theme">Dark / light</button>
  </div>
</header>
<div class="badges">{platform_badges}</div>
<div class="stats">
  {summary_cards}
  <div class="stat"><span class="stat-value">{total_screens}</span><span class="stat-label">ordered screens</span></div>
  <div class="stat"><span class="stat-value">{total_issues}</span><span class="stat-label">layout defects</span></div>
  <div class="stat"><span class="stat-value">{total_warnings}</span><span class="stat-label">audit warnings</span></div>
</div>
<div class="pills">{audit_pills}<span class="pill">{total_skipped} optional skips</span></div>
<main>
{''.join(sections)}
</main>
</div>
<dialog id="lightbox">
  <div class="dialog-bar"><span id="caption"></span><button class="close" id="close" type="button">Close</button></div>
  <img id="zoomed" alt="Full size screenshot">
</dialog>
<script>
(function () {{
  var root = document.documentElement;
  var saved = null;
  try {{ saved = localStorage.getItem('pv-gallery-theme'); }} catch (e) {{}}
  if (saved === 'light' || saved === 'dark') root.dataset.theme = saved;
  else if (window.matchMedia && window.matchMedia('(prefers-color-scheme: light)').matches) root.dataset.theme = 'light';
  document.getElementById('theme').addEventListener('click', function () {{
    root.dataset.theme = root.dataset.theme === 'light' ? 'dark' : 'light';
    try {{ localStorage.setItem('pv-gallery-theme', root.dataset.theme); }} catch (e) {{}}
  }});
  document.querySelectorAll('[data-platform-filter]').forEach(function (box) {{
    box.addEventListener('change', function () {{
      document.body.classList.toggle('hide-' + box.dataset.platformFilter, !box.checked);
    }});
  }});
  var dialog = document.getElementById('lightbox');
  var zoomed = document.getElementById('zoomed');
  var caption = document.getElementById('caption');
  document.querySelectorAll('a.zoom').forEach(function (link) {{
    link.addEventListener('click', function (event) {{
      event.preventDefault();
      zoomed.src = link.getAttribute('href');
      caption.textContent = link.dataset.caption || '';
      if (dialog.showModal) dialog.showModal(); else window.open(link.href, '_blank', 'noopener');
    }});
  }});
  document.getElementById('close').addEventListener('click', function () {{ dialog.close(); }});
  dialog.addEventListener('click', function (event) {{ if (event.target === dialog) dialog.close(); }});
  dialog.addEventListener('close', function () {{ zoomed.removeAttribute('src'); }});
}})();
</script>
</body>
</html>
"""


def build_gallery(input_dir, output_dir, commit, run_url=None):
    """Build the index bundle and return its manifest."""
    input_dir = Path(input_dir)
    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    platforms = collect(input_dir)
    _copy_images(platforms, output_dir, clean=input_dir.resolve() != output_dir.resolve())
    generated_at = datetime.now(timezone.utc).replace(microsecond=0).isoformat()
    manifest = _manifest(platforms, commit, run_url, generated_at)
    (output_dir / "manifest.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    (output_dir / "GALLERY_INDEX.md").write_text(
        _markdown(platforms, commit, run_url, generated_at), encoding="utf-8")
    (output_dir / "index.html").write_text(
        _html(platforms, commit, run_url, generated_at), encoding="utf-8")
    return manifest


def main(argv=None):
    parser = argparse.ArgumentParser(description="Build the PassVault visual gallery bundle")
    parser.add_argument("--input-dir", required=True, help="directory with platform subdirectories")
    parser.add_argument("--output-dir", required=True, help="directory for the gallery bundle")
    parser.add_argument("--commit", required=True, help="source commit SHA")
    parser.add_argument("--run-url", default=None, help="optional CI run URL")
    args = parser.parse_args(argv)
    build_gallery(args.input_dir, args.output_dir, args.commit, args.run_url)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
