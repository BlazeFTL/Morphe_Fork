import re

from core import ensure_import


# ---------------------------------------------------------------- resources / gradle

def strings_edit(entries, anchor_name):
    def fn(src):
        missing = [x for n, x in entries if 'name="%s"' % n not in src]
        if not missing:
            return src
        h = re.search(r'^([ \t]*)<string\s+name="%s"[^\n]*</string>[ \t]*$' % re.escape(anchor_name), src, re.M)
        if h:
            block = "\n".join(h.group(1) + x for x in missing)
            return src[:h.end()] + "\n" + block + src[h.end():]
        k = src.rfind("</resources>")
        if k < 0:
            return None
        return src[:k] + "\n".join("    " + x for x in missing) + "\n" + src[k:]
    return fn


ICONS_MATERIAL = {
    "IMPORTS": ("import androidx.compose.material.icons.Icons\n"
                "import androidx.compose.material.icons.filled.*\n"
                "import androidx.compose.material.icons.outlined.*"),
    "ADV_IMPORTS": ("import androidx.compose.material.icons.Icons\n"
                    "import androidx.compose.material.icons.outlined.LockOpen"),
    "FILE_OPEN": "Icons.Outlined.FileOpen",
    "ADD": "Icons.Outlined.Add",
    "SCHEDULE": "Icons.Outlined.Schedule",
    "CHECK": "Icons.Outlined.Check",
    "LOCK_OPEN": "Icons.Outlined.LockOpen",
    "STAR_FILLED": "Icons.Filled.Star",
    "STAR_OUTLINE": "Icons.Outlined.StarBorder",
    "PIN": "Icons.Outlined.PushPin",
    "UNPIN": "Icons.Outlined.PushPin",
    "PIN_MARK": "Icons.Filled.PushPin",
}


# Newer upstream draws its icons from the Material Symbols library instead
ICONS_SYMBOLS = {
    "IMPORTS": ("import com.composables.icons.materialsymbols.MaterialSymbols\n"
                "import com.composables.icons.materialsymbols.rounded.*\n"
                "import com.composables.icons.materialsymbols.roundedfilled.*"),
    "ADV_IMPORTS": ("import com.composables.icons.materialsymbols.MaterialSymbols\n"
                    "import com.composables.icons.materialsymbols.rounded.*"),
    "FILE_OPEN": "MaterialSymbols.Rounded.File_open",
    "ADD": "MaterialSymbols.Rounded.Add",
    "SCHEDULE": "MaterialSymbols.Rounded.Schedule",
    "CHECK": "MaterialSymbols.Rounded.Check",
    "LOCK_OPEN": "MaterialSymbols.Rounded.Lock_open",
    "STAR_FILLED": "MaterialSymbols.RoundedFilled.Star",
    "STAR_OUTLINE": "MaterialSymbols.Rounded.Star",
    "PIN": "MaterialSymbols.Rounded.Push_pin",
    "UNPIN": "MaterialSymbols.Rounded.Keep_off",
    "PIN_MARK": "MaterialSymbols.RoundedFilled.Push_pin",
}


ICON = dict(ICONS_MATERIAL)


def icon_imports(src):
    out = src
    for line in ICON["ADV_IMPORTS"].split("\n"):
        out = ensure_import(out, line[len("import "):])
        if out is None:
            return None
    return out


FAVORITE_STRINGS = [
    ("expert_mode_favorite_added", '<string name="expert_mode_favorite_added">%s added to favorites</string>'),
    ("expert_mode_favorite_removed", '<string name="expert_mode_favorite_removed">%s removed from favorites</string>'),
    ("add_to_favorites", '<string name="add_to_favorites">Add to favorites</string>'),
    ("remove_from_favorites", '<string name="remove_from_favorites">Remove from favorites</string>'),
]


SIGNING_STRINGS = [
    ("settings_advanced_skip_signing", '<string name="settings_advanced_skip_signing">Skip APK signing</string>'),
    ("settings_advanced_skip_signing_description",
     '<string name="settings_advanced_skip_signing_description">Leave patched APKs unsigned. You can still save or send them to the selected installer, but Android normally rejects unsigned APKs</string>'),
]


APK_BUTTON_STRINGS = [
    ("floating_select_apk", '<string name="floating_select_apk">Select APK</string>'),
    ("floating_add_source", '<string name="floating_add_source">Add source</string>'),
]


PATCH_INTERVAL_STRINGS = [
    ("settings_patch_update_interval", '<string name="settings_patch_update_interval">Patch update check</string>'),
    ("settings_patch_update_interval_value", '<string name="settings_patch_update_interval_value">Every %1$d hours</string>'),
    ("settings_patch_update_interval_description",
     '<string name="settings_patch_update_interval_description">Patches are checked when the app opens. With an interval, the check is skipped if one ran recently or while offline</string>'),
    ("settings_patch_update_interval_on_launch", '<string name="settings_patch_update_interval_on_launch">On app launch</string>'),
    ("settings_patch_update_interval_on_launch_description",
     '<string name="settings_patch_update_interval_on_launch_description">Checks every time the app starts, like stock Morphe</string>'),
]


SELECTION_STRINGS = [
    ("expert_mode_enable_all", '<string name="expert_mode_enable_all">Enable all</string>'),
    ("expert_mode_disable_all", '<string name="expert_mode_disable_all">Disable all</string>'),
]


PIN_STRINGS = [
    ("sources_management_pin", '<string name="sources_management_pin">Pin to top</string>'),
    ("sources_management_unpin", '<string name="sources_management_unpin">Unpin</string>'),
    ("sources_management_source_pinned", '<string name="sources_management_source_pinned">Pinned</string>'),
]


OUR_STRINGS = [n for n, _ in FAVORITE_STRINGS + SIGNING_STRINGS + APK_BUTTON_STRINGS + PATCH_INTERVAL_STRINGS + SELECTION_STRINGS + PIN_STRINGS]
