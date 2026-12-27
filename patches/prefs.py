import re

from core import (
    add_first_arg, doc_start, find_funs, fun_end, indent_of, insert_after_line, insert_before_line, line_end,
    mask, one, reindent,
)


# ---------------------------------------------------------------- PreferencesManager

def prefs_decl(name, text, anchors):
    def fn(src):
        m = mask(src)
        if re.search(r"\bval\s+%s\s*=" % name, m):
            return src
        for a in anchors:
            r = insert_after_line(src, m, a, text)
            if r is not None:
                return r
        return None
    return fn


def prefs_snapshot_field(src):
    m = mask(src)
    if re.search(r"\bval\s+favoriteUniversalPatches\s*:", m):
        return src
    text = "val favoriteUniversalPatches: Set<String>? = null,"
    r = insert_before_line(src, m, r"^[ \t]*val\s+useExpertMode\s*:\s*Boolean\?\s*=\s*null\b[^\n]*$", text)
    if r is not None:
        return r
    h = re.search(r"\bdata\s+class\s+SettingsSnapshot\s*\(\s*\n", m)
    if not h:
        return None
    return src[:h.end()] + indent_of(src, h.end()) + text + "\n" + src[h.end():]


def prefs_export(src):
    m = mask(src)
    if re.search(r"\bfavoriteUniversalPatches\s*=\s*favoriteUniversalPatches\.get\(", m):
        return src
    text = "favoriteUniversalPatches = favoriteUniversalPatches.get().takeIf { it.isNotEmpty() },"
    r = insert_before_line(src, m, r"^[ \t]*useExpertMode\s*=\s*useExpertMode\.get\(\)\s*,?[ \t]*$", text)
    if r is not None:
        return r
    h = re.search(r"\bfun\s+exportSettings\s*\([^)]*\)[^=\n{]*=\s*SettingsSnapshot\s*\(", m)
    if not h:
        return None
    return add_first_arg(src, m, h.end() - 1, text)


def prefs_restricted(src):
    m = mask(src)
    if re.search(r"\bfavoriteUniversalPatches\s*=\s*favoriteUniversalPatches\.takeIf", m):
        return src
    text = "favoriteUniversalPatches = favoriteUniversalPatches.takeIf { patching },"
    r = insert_before_line(src, m, r"^[ \t]*useExpertMode\s*=\s*useExpertMode\.takeIf\s*\{[^\n]*$", text)
    return r


def prefs_restore(src):
    m = mask(src)
    if re.search(r"\bsnapshot\.favoriteUniversalPatches\b", m):
        return src
    text = "snapshot.favoriteUniversalPatches?.let { favoriteUniversalPatches.value = it }"
    r = insert_after_line(src, m, r"^[ \t]*snapshot\.useExpertMode\?\.let\s*\{[^\n]*\}[ \t]*$", text)
    if r is not None:
        return r
    return insert_after_line(
        src, m, r"^[ \t]*(?:suspend\s+)?fun\s+importSettings\s*\([^)]*\)[^=\n{]*=\s*edit\s*\{[ \t]*$", text, extra="    ")


PREFS_EDITS = [
    ("favorites pref declaration", prefs_decl(
        "favoriteUniversalPatches",
        '\n/** Names of universal patches favorited by the user, displayed at the top of universal patch sections. */\nval favoriteUniversalPatches = stringSetPreference("favorite_universal_patches", emptySet())',
        [r"^[ \t]*val\s+useExpertMode\s*=[^\n]*$"])),
    ("pinned sources pref declaration", prefs_decl(
        "pinnedSourceKeys",
        '\n/** Keys (see pinKey) of the sources pinned to the top of the Sources list. Local to the device, not part of a settings export. */\n'
        'val pinnedSourceKeys = stringSetPreference("pinned_source_keys", emptySet())',
        [r"^[ \t]*val\s+sourceBundleSortMode\s*=[^\n]*$", r"^[ \t]*val\s+useExpertMode\s*=[^\n]*$"])),
    ("skip signing pref declaration", prefs_decl(
        "skipApkSigning",
        '\n/** Leave patched APKs unsigned; the original META-INF signature files stay in the output. */\nval skipApkSigning = booleanPreference("skip_apk_signing", false)',
        [r"^[ \t]*val\s+stripUnusedNativeLibs\s*=[^\n]*$", r"^[ \t]*val\s+useExpertMode\s*=[^\n]*$"])),
    ("patch update interval prefs", prefs_decl(
        "patchUpdateIntervalHours",
        '\n/** Hours between automatic patch update checks at launch: 0 (every launch, like stock), 3, 6, 12 or 24. */\n'
        'val patchUpdateIntervalHours = intPreference("patch_update_interval_hours", 3)\n\n'
        '/** Epoch millis of the last automatic patch update check at launch. */\n'
        'val lastPatchUpdateCheck = longPreference("last_patch_update_check", 0L)',
        [r"^[ \t]*val\s+updateCheckInterval\s*=[^\n]*$", r"^[ \t]*val\s+useExpertMode\s*=[^\n]*$"])),
    ("SettingsSnapshot field", prefs_snapshot_field),
    ("export", prefs_export),
    ("restrictedTo", prefs_restricted),
    ("restore", prefs_restore),
]


# ---------------------------------------------------------------- SettingsViewModel

def vm_edit(src):
    m = mask(src)
    if re.search(r"\bfun\s+setSkipApkSigning\b", m):
        return src
    text = ("\n/** Leaves patched APKs unsigned, keeping the original META-INF signature files. */\n"
            "fun setSkipApkSigning(enabled: Boolean) = viewModelScope.launch {\n"
            "    prefs.skipApkSigning.update(enabled)\n}")
    f = one(find_funs(m, "setStripUnusedNativeLibs"))
    if f:
        ind = indent_of(src, f.start)
        e = line_end(src, fun_end(m, f))
        return src[:e] + "\n" + reindent(text, ind) + src[e:]
    f = one(find_funs(m, "setGitHubPat"))
    if f:
        s = doc_start(src, f.start)
        ind = indent_of(src, f.start)
        return src[:s] + reindent(text.lstrip("\n"), ind) + "\n\n" + src[s:]
    return None
