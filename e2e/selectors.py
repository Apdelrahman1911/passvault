"""Resolve PassVault resource IDs or unique localized semantics in a fresh tree."""
# unittest discover -s e2e adds this directory ahead of the standard library.
if __name__ == "selectors":
    import runpy
    import sysconfig
    from pathlib import Path
    globals().update(runpy.run_path(str(Path(sysconfig.get_path("stdlib")) / "selectors.py")))
else:
    from functools import lru_cache
    from pathlib import Path
    import xml.etree.ElementTree as ET

    TAGS = {
        "ui_get_started": ("onboard.next",), "ui_continue": ("onboard.next", "onboard.finish"),
        "ui_create_encrypted_vault": ("onboard.next",),
        "ui_master_password": ("onboard.password", "unlock.password"),
        "ui_confirm_password": ("onboard.confirmPassword",), "ui_unlock_vault": ("unlock.submit",),
        "ui_add_credential": ("vault.create",), "ui_title": ("credential.title",),
        "ui_username": ("credential.username",), "ui_password_optional": ("credential.password",),
        "ui_totp_setup_key_or_uri": ("totp.secret",), "ui_totp_add": ("totp.save",),
        "ui_totp_code": ("totp.code",), "ui_copy_verification_code": ("totp.copy",),
        "action_save": ("credential.save",), "ui_edit_credential": ("credential.edit",),
        "action_delete": ("dialog.confirm",),
        "ui_delete_credential": ("credential.delete",), "ui_copy_value": ("credential.copyPassword",),
        "ui_show_value": ("credential.reveal",), "ui_hide_value": ("credential.reveal",),
        "action_favorite": ("vault.rowFavorite",), "nav_favorites": ("vault.filter.favorites",),
        "ui_all": ("vault.filter.all",), "ui_two_factor_codes": ("nav.twoFactor",),
        "ui_close_search": ("vault.searchClose",), "ui_new_folder": ("vault.folder.add",),
        "ui_all_folders": ("vault.folder.all",), "ui_delete_folder": ("vault.folder.delete",),
        "ui_folder_name": ("vault.folder.name",), "ui_password_generator": ("nav.generator",),
        "ui_new": ("generator.regenerate",), "ui_open_password_health": ("generator.health",),
        "ui_passphrase": ("generator.mode.passphrase",),
        "exp_generate": ("generator.alias.generate",),
        "ui_add_custom_field": ("credential.custom.add",),
        "ui_create_backup": ("backup.export",), "ui_restore_backup": ("backup.import",),
        "action_export": ("backup.export",), "action_import": ("backup.import",),
        "workspace_type_login": ("secret.type",),
        "item_expiry_toggle": ("typed.expiry.toggle",),
        "ui_auto_lock": ("settings.autoLock",), "ui_lock_vault": ("nav.lock",),
        "ui_light": ("settings.theme.light",), "ui_dark": ("settings.theme.dark",),
        "ui_system_default": ("settings.theme.system",),
        "ui_language_arabic": ("settings.lang.ar",), "ui_language_english": ("settings.lang.en",),
        "mcp_token_name": ("mcp.tokenName",),
        "mcp_ttl_never": ("mcp.ttl.NEVER",),
        "mcp_preset_full": ("mcp.preset.FULL_CONTROL",),
        "mcp_create_token": ("mcp.create",),
        "mcp_master_password": ("mcp.confirmPassword",),
        "mcp_copy_token": ("mcp.copyToken",),
        "mcp_done": ("mcp.revealDone",),
        "mcp_copy_config": ("mcp.copyConfig",),
        "mcp_revoke_all": ("mcp.revokeAll",),
    }

    PASSWORD_KEYS = frozenset({
        "ui_master_password",
        "ui_confirm_password",
        "ui_password_optional",
        "ui_password",
        "ui_totp_setup_key_or_uri",
        "mcp_master_password",
    })

    ROLE_ALIASES = {
        "button": frozenset({"button", "push button", "axbutton", "xcuielementtypebutton"}),
        "textbox": frozenset({
            "textbox", "text", "entry", "password text", "edit", "editbar",
            "textfield", "securetextfield", "textarea", "searchfield",
            "axtextfield", "axsecuretextfield", "axtextarea", "axsearchfield",
            "xcuielementtypetextfield", "xcuielementtypesecuretextfield", "xcuielementtypesearchfield",
        }),
        "slider": frozenset({"slider", "axslider", "xcuielementtypeslider"}),
        "tab": frozenset({"tab", "page tab", "axtab", "xcuielementtypetab"}),
        "radio": frozenset({"radio", "radio button", "radiobutton", "axradiobutton", "xcuielementtyperadiobutton"}),
    }

    def role_matches(node, role):
        if not role:
            return True
        aliases = ROLE_ALIASES.get(role, frozenset({role}))
        for raw in (node.get("canonical_role"), node.get("role")):
            if isinstance(raw, str) and raw.strip().lower() in aliases:
                return True
        if role == "textbox" and (node.get("properties") or {}).get("editable") is True:
            return True
        return False

    @lru_cache
    def labels(language):
        values = {"en": "values", "ar": "values-ar"}[language]
        base = Path(__file__).resolve().parents[1] / "core/designsystem/src/commonMain/composeResources"
        return {item.attrib["name"]: item.text for item in ET.parse(base / values / "strings.xml").findall("string")}

    def resolve(nodes, key, language="en", role=None, literal=False, substitution=None, unique=True):
        strings = labels(language)
        label = key if literal else strings[key]
        if substitution:
            label = label.replace("%1$s", strings[substitution])
        visible = [n for n in nodes if n.get("visible", True) and not n.get("occluded") and not n.get("offscreen")]
        by_id = {n["id"]: n for n in visible}
        tags = {key, *TAGS.get(key, ())}
        if key == "ui_search_credentials":
            tags.add("vault.query" if role == "textbox" else "vault.searchOpen")
        elif key == "ui_copy_value" and substitution == "ui_totp_code":
            tags = {"totp.copy"}
        elif key == "ui_username" and role == "tab":
            tags = {"generator.mode.username"}
        tagged = [n for n in visible if not literal and
                  tags.intersection(((n.get("resource_id") or "").split(":id/")[-1], n.get("accessibility_id")))]
        def value_matches(value):
            if not isinstance(value, str):
                return False
            if label == value:
                return True
            for line in value.splitlines():
                if label == line or label in (part.strip() for part in line.split(",")):
                    return True
            return False

        named = [n for n in visible if any(value_matches(value) for value in
                 (n.get("name"), n.get("label"), n.get("text"), n.get("value")))]
        matches = tagged or named
        if role and not tagged:
            typed = {}
            for candidate in named:
                seen = set()
                while candidate and candidate["id"] not in seen:
                    seen.add(candidate["id"])
                    if role_matches(candidate, role):
                        typed[candidate["id"]] = candidate
                        break
                    candidate = by_id.get(candidate.get("parent_id"))
            if not typed and named and role == "textbox":
                # Compose Desktop can expose a text field's label as a sibling/descendant
                # separate from the editable textbox node. Check sibling under parent first,
                # then fall back to a unique visible textbox when the expected label is shown.
                parent_ids = {c.get("parent_id") for c in named if c.get("parent_id")}
                for n in visible:
                    if n.get("parent_id") in parent_ids and role_matches(n, role):
                        typed[n["id"]] = n
                if not typed:
                    textboxes = [n for n in visible if role_matches(n, role)]
                    if len(textboxes) == 1:
                        typed[textboxes[0]["id"]] = textboxes[0]
            if typed or role in ("textbox", "slider"):
                matches = list(typed.values())
        if not matches and role == "textbox" and not literal and key in PASSWORD_KEYS:
            # Accessibility drivers redact name/text/id/children on password fields (Windows JAB and
            # Linux AT-SPI set properties.password=True; macOS AX omits properties and emits an unnamed
            # textfield/securetextfield; ui-test-actions' x86sim backend sets properties.password=True
            # with the placeholder label "Secure field"). Never match nodes carrying a non-matching
            # resource_id/accessibility_id (Android/iOS).
            matches = [
                n for n in visible
                if role_matches(n, role)
                and not n.get("resource_id")
                and not n.get("accessibility_id")
                and (
                    (n.get("properties") or {}).get("password") is True
                    or not (n.get("name") or n.get("label"))
                )
                and (
                    (n.get("properties") or {}).get("password") is True
                    or str(n.get("role") or "").strip().lower() in (
                        "securetextfield", "textfield", "password text",
                        "axsecuretextfield", "xcuielementtypesecuretextfield",
                    )
                )
            ]
            if len(matches) > 1 and key == "ui_password_optional":
                # CredentialEditScreen renders Password (optional) above any secondary masked TOTP field.
                matches = [min(matches, key=lambda n: (
                    (n.get("bounds") or {}).get("y", 10**9),
                    (n.get("bounds") or {}).get("x", 10**9),
                ))]
            elif len(matches) > 1 and key == "ui_totp_setup_key_or_uri":
                # CredentialEditScreen renders the TOTP setup secret below Password (optional).
                matches = [max(matches, key=lambda n: (
                    (n.get("bounds") or {}).get("y", -1),
                    (n.get("bounds") or {}).get("x", -1),
                ))]
        if len(matches) > 1 and key == "ui_system_default" and role == "radio":
            # AppearanceSettingsScreen renders "System default" in both Theme (top) and Language (bottom).
            matches = [min(matches, key=lambda n: (
                (n.get("bounds") or {}).get("y", 10**9),
                (n.get("bounds") or {}).get("x", 10**9),
            ))]
        if len(matches) > 1 and key in {
            "health_tab_overview", "health_tab_weak", "health_tab_duplicates", "health_tab_old",
        } and role == "tab":
            # PasswordHealthScreen renders its tab selector above summary cards and credential strength badges
            # (e.g. "Weak" appears both as a tab and as a password strength label). On macOS AX, selectable
            # tabs may not expose AXTab, so narrow to interactive controls if any and pick the top-most match.
            controls = [
                n for n in matches
                if role_matches(n, "tab") or role_matches(n, "radio") or role_matches(n, "button")
            ]
            pool = controls or matches
            matches = [min(pool, key=lambda n: (
                (n.get("bounds") or {}).get("y", 10**9),
                (n.get("bounds") or {}).get("x", 10**9),
            ))]
        if len(matches) > 1 and key == "item_trash" and role == "button":
            # ExpansionPage.AdvancedSecurity renders TrashControls above BulkControls; both expose a "Trash" button.
            matches = [min(matches, key=lambda n: (
                (n.get("bounds") or {}).get("y", 10**9),
                (n.get("bounds") or {}).get("x", 10**9),
            ))]
        if len(matches) > 1 and key == "item_to_trash" and role == "button":
            # ConfirmItemAction keeps its trigger button behind the confirmation dialog; both are labeled "Move to trash".
            # Additionally, TypedItemDetailView renders both a TopAppBar icon button (tagged credential.delete) and a
            # body action row labeled "Move to trash". Prefer dialog.confirm, then the button aligned with Cancel when a
            # dialog is open, then the TopAppBar credential.delete button (or top-most trigger).
            confirm_tagged = [
                n for n in matches
                if "dialog.confirm" in ((n.get("resource_id") or "").split(":id/")[-1], n.get("accessibility_id"))
            ]
            if len(confirm_tagged) == 1:
                matches = confirm_tagged
            else:
                cancels = [
                    n["bounds"] for n in visible if n.get("bounds") and role_matches(n, "button")
                    and strings["action_cancel"] in (n.get("label"), n.get("name"), n.get("text"))
                ]
                if cancels:
                    cancel_y = cancels[0]["y"] + cancels[0]["height"] / 2
                    matches = [min(matches, key=lambda n: abs(
                        ((n.get("bounds") or {}).get("y", 10**9) + (n.get("bounds") or {}).get("height", 0) / 2) - cancel_y
                    ))]
                else:
                    delete_tagged = [
                        n for n in matches
                        if "credential.delete" in ((n.get("resource_id") or "").split(":id/")[-1], n.get("accessibility_id"))
                    ]
                    if len(delete_tagged) == 1:
                        matches = delete_tagged
                    else:
                        matches = [min(matches, key=lambda n: (
                            (n.get("bounds") or {}).get("y", 10**9),
                            (n.get("bounds") or {}).get("x", 10**9),
                        ))]
        if len(matches) > 1 and key in {"ui_add_credential", "ui_password_generator", "action_settings"}:
            # Expanded layouts expose the same actions in header, empty state, and navigation dock/rail.
            # Scope to the navigation dock row (horizontal) or rail column (vertical) containing Home.
            homes = [n["bounds"] for n in visible if n.get("bounds") and
                     strings["ui_home"] in (n.get("label"), n.get("name"), n.get("text"))]
            dock = [
                node for node in matches
                if "y" in (node.get("bounds") or {}) and any(
                    home["y"] <= node["bounds"]["y"] + node["bounds"]["height"] / 2 <= home["y"] + home["height"]
                    for home in homes
                )
            ]
            if len(dock) == 1:
                matches = dock
            else:
                rail = [
                    node for node in matches
                    if "x" in (node.get("bounds") or {}) and any(
                        home["x"] <= node["bounds"]["x"] + node["bounds"]["width"] / 2 <= home["x"] + home["width"]
                        for home in homes
                    )
                ]
                if len(rail) == 1:
                    matches = rail
                elif key == "ui_add_credential":
                    # Header button and empty-state CTA both open CredentialCreate; pick the top-most button.
                    matches = [min(matches, key=lambda n: (
                        (n.get("bounds") or {}).get("y", 10**9),
                        (n.get("bounds") or {}).get("x", 10**9),
                    ))]
        if len(matches) > 1 and not tagged:
            exact = [
                n for n in matches
                if any(
                    isinstance(v, str) and v == label
                    for v in (n.get("name"), n.get("label"), n.get("text"), n.get("value"))
                )
            ]
            if exact:
                matches = exact
        if len(matches) > 1 and not tagged:
            match_ids = {n["id"] for n in matches if "id" in n}

            def has_matched_ancestor(node):
                cur = by_id.get(node.get("parent_id"))
                seen = {node.get("id")}
                while cur and cur.get("id") not in seen:
                    if cur.get("id") in match_ids:
                        return True
                    seen.add(cur.get("id"))
                    cur = by_id.get(cur.get("parent_id"))
                return False

            collapsed = [n for n in matches if not has_matched_ancestor(n)]
            if collapsed:
                matches = collapsed
        if len(matches) > 1 and unique:
            raise ValueError("Ambiguous UI selector")
        return matches[0] if matches else None
