import re

from core import (
    _single_fun, add_first_arg, add_last_param, annotation_start, enclosing_fun, ensure_import, find_calls,
    imp, indent_of, mask, match_close, note, reindent,
)


def comp_param(name):
    def fn(src):
        m, f = _single_fun(src, name)
        if not f:
            return None
        return add_last_param(src, m, f, "onLongClick: (() -> Unit)? = null,", r"\bonLongClick\b")
    return fn


def comp_optin(src):
    m, f = _single_fun(src, "SurfaceCard")
    if not f:
        return None
    st = annotation_start(src, f.start)
    header = src[st:f.start]
    if "ExperimentalFoundationApi" in header:
        return src
    mo = re.search(r"@OptIn\(([^)]*)\)", header)
    if mo:
        a = st + mo.start(1)
        b = st + mo.end(1)
        return src[:a] + src[a:b].rstrip() + ", ExperimentalFoundationApi::class" + src[b:]
    return src[:st] + indent_of(src, st) + "@OptIn(ExperimentalFoundationApi::class)\n" + src[st:]


def comp_click(src):
    m, f = _single_fun(src, "SurfaceCard")
    if not f or f.bo is None:
        return None
    body_m = m[f.bo:f.bc + 1]
    if "combinedclickable" in body_m.lower():
        return src
    rxs = re.compile(
        r"if\s*\(\s*onClick\s*!=\s*null\s*\)\s*\{(\s*)Modifier\.shapedClickable\(([^()]*)\)(\s*)\}\s*else\s*Modifier")
    h = rxs.search(body_m)
    if h and re.search(r"\bonClick\s*=\s*onClick\b", h.group(2)):
        args = h.group(2).strip()
        shape_arg = args.split(",")[0].strip()
        if "=" not in shape_arg:
            en = ", enabled = enabled" if re.search(r"\benabled\s*=\s*enabled\b", args) else ""
            new = ("if (onLongClick != null) {" + h.group(1)
                   + "Modifier.shapedCombinedClickable(" + shape_arg + en
                   + ", onLongClick = onLongClick, onClick = onClick ?: {})"
                   + h.group(3) + "} else if (onClick != null) {" + h.group(1)
                   + "Modifier.shapedClickable(" + args + ")"
                   + h.group(3) + "} else Modifier")
            a, b = f.bo + h.start(), f.bo + h.end()
            return src[:a] + new + src[b:]
    rx0 = re.compile(
        r"if\s*\(\s*onClick\s*!=\s*null\s*\)\s*\{(\s*)Modifier\.shapedClickable\(\s*([^,()]+?)\s*,\s*enabled\s*=\s*enabled\s*,\s*onClick\s*=\s*onClick\s*\)(\s*)\}\s*else\s*Modifier")
    h = rx0.search(body_m)
    if h:
        new = ("if (onClick != null || onLongClick != null) {" + h.group(1)
               + "Modifier.shapedCombinedClickable(" + h.group(2)
               + ", enabled = enabled, onLongClick = onLongClick, onClick = onClick ?: {})"
               + h.group(3) + "} else Modifier")
        a, b = f.bo + h.start(), f.bo + h.end()
        return src[:a] + new + src[b:]
    rx1 = re.compile(
        r"if\s*\(\s*onClick\s*!=\s*null\s*\)\s*\{(\s*)Modifier\.clickable\(\s*enabled\s*=\s*enabled\s*,\s*onClick\s*=\s*onClick\s*\)(\s*)\}\s*else\s*Modifier")
    h = rx1.search(body_m)
    if h:
        new = ("if (onClick != null || onLongClick != null) {" + h.group(1)
               + "Modifier.combinedClickable(enabled = enabled, onClick = onClick ?: {}, onLongClick = onLongClick)"
               + h.group(2) + "} else Modifier")
        a, b = f.bo + h.start(), f.bo + h.end()
        return src[:a] + new + src[b:]
    rx2 = re.compile(r"Modifier\.clickable\(\s*enabled\s*=\s*enabled\s*,\s*onClick\s*=\s*onClick\s*\)")
    h = rx2.search(body_m)
    if not h:
        return None
    note("SurfaceCard: click modifier shape changed, long-press works only when onClick is set")
    a, b = f.bo + h.start(), f.bo + h.end()
    return (src[:a] + "Modifier.combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)"
            + src[b:])


def comp_pass(src):
    m, f = _single_fun(src, "SettingsItemCard")
    if not f or f.bo is None:
        return None
    calls = find_calls(m, "SurfaceCard", f.bo, f.bc)
    if len(calls) != 1:
        return None
    return add_first_arg(src, m, calls[0], "onLongClick = onLongClick,", r"\bonLongClick\s*=")


COMPONENT_EDITS = [
    ("imports ExperimentalFoundationApi", imp("androidx.compose.foundation.ExperimentalFoundationApi")),
    ("imports combinedClickable", imp("androidx.compose.foundation.combinedClickable")),
    ("SurfaceCard onLongClick param", comp_param("SurfaceCard")),
    ("SurfaceCard OptIn", comp_optin),
    ("SurfaceCard click modifier", comp_click),
    ("SettingsItemCard onLongClick param", comp_param("SettingsItemCard")),
    ("SettingsItemCard passes onLongClick", comp_pass),
]


# ---------------------------------------------------------------- PatchCard

def card_params(src):
    m, f = _single_fun(src, "PatchCard")
    if not f:
        return None
    return add_last_param(
        src, m, f, "isFavorite: Boolean = false,\nonToggleFavorite: (() -> Unit)? = null,", r"\bisFavorite\b")


def card_longclick(src):
    m, f = _single_fun(src, "PatchCard")
    if not f or f.bo is None:
        return None
    calls = find_calls(m, "SettingsItemCard", f.bo, f.bc)
    if len(calls) != 1:
        return None
    return add_first_arg(
        src, m, calls[0], "onLongClick = favoriteLongClick(patch.isUniversal, onToggleFavorite),", r"\bfavoriteLongClick\b")


STAR = """if (patch.isUniversal && onToggleFavorite != null) {
    FavoriteStarButton(
        patchName = patch.displayName,
        isFavorite = isFavorite,
        onClick = onToggleFavorite
    )
}"""


def card_star(src):
    m, f = _single_fun(src, "PatchCard")
    if not f or f.bo is None:
        return None
    body = m[f.bo:f.bc + 1]
    if "FavoriteStarButton(" in body:
        return src
    h = re.search(r"\bif\s*\(\s*buildsClone\s*\)\s*\{", body)
    if h:
        ob = f.bo + h.end() - 1
        cb = match_close(m, ob)
        ind = indent_of(src, f.bo + h.start())
        return src[:cb + 1] + "\n" + reindent(STAR, ind) + src[cb + 1:]
    for lp in find_calls(m, "Text", f.bo, f.bc):
        rp = match_close(m, lp)
        if "patch.displayName" in src[lp:rp]:
            ind = indent_of(src, lp)
            note("PatchCard: badge block not found, star placed after the name text")
            return src[:rp + 1] + "\n" + reindent(STAR, ind) + src[rp + 1:]
    return None


# ---------------------------------------------------------------- ExpertModeDialog

def _dialog_step(cur):
    m = mask(cur)
    calls = [lp for lp in find_calls(m, "PatchCard") if not re.search(r"\bisFavorite\b", m[lp:match_close(m, lp)])]
    if not calls:
        return cur, False
    lp = calls[0]
    f = enclosing_fun(m, lp)
    if not f:
        return None, False
    body = m[f.bo:f.bc + 1]
    if not re.search(r"\bval\s+patchFavorites\s*=\s*rememberFavoritePatches\(\)", body):
        if re.search(r"\bpatchFavorites\b", body):
            return None, False
        mm = re.match(r"(?:[ \t]*\n)+", cur[f.bo + 1:f.bc])
        if not mm:
            return None, False
        s = f.bo + 1 + mm.end()
        ind = indent_of(cur, s)
        cur = cur[:s] + ind + "val patchFavorites = rememberFavoritePatches()\n" + cur[s:]
        return cur, True
    groups = find_calls(m, "rememberPatchGroups", f.bo, f.bc)
    if groups and "favoritesFirst" not in cur[groups[0]:match_close(m, groups[0])]:
        g = groups[0]
        gr = match_close(m, g)
        am = m[g + 1:gr]
        mm = re.search(r"(\bpatches\s*=\s*)([^,\n]+?)(\s*,)", am)
        if mm:
            expr = cur[g + 1 + mm.start(2):g + 1 + mm.end(2)]
            lam = re.search(r"\binfoOf\s*=\s*(\{[^\n]*\})", am)
            lam_txt = cur[g + 1 + lam.start(1):g + 1 + lam.end(1)] if lam else "{ (patch, _) -> patch }"
            new = ("patches = remember(" + expr + ", patchFavorites) { patchFavorites.favoritesFirst(" + expr + ") "
                   + lam_txt + " }")
            a, b = g + 1 + mm.start(1), g + 1 + mm.end(2)
            return cur[:a] + new + cur[b:], True
        note("ExpertModeDialog: rememberPatchGroups arguments changed, favorites will not float to the top")
    elif not groups:
        note("ExpertModeDialog: rememberPatchGroups call not found, favorites will not float to the top")
    rp = match_close(m, lp)
    pm = re.search(r"\bpatch\s*=\s*(\w+)", m[lp + 1:rp])
    if not pm:
        return None, False
    pv = pm.group(1)
    text = "isFavorite = patchFavorites.isFavorite(%s),\nonToggleFavorite = { patchFavorites.toggle(%s) }," % (pv, pv)
    r = add_first_arg(cur, m, lp, text, r"\bisFavorite\b")
    return r, r is not None


def make_dialog_edit(helper_pkg):
    def fn(src):
        cur = src
        if not find_calls(mask(cur), "PatchCard"):
            return None
        for _ in range(60):
            nxt, progressed = _dialog_step(cur)
            if nxt is None:
                return None
            cur = nxt
            if not progressed:
                break
        else:
            return None
        cur = ensure_import(cur, helper_pkg + ".rememberFavoritePatches")
        cur = ensure_import(cur, "androidx.compose.runtime.remember") if cur is not None else None
        return cur
    return fn


FAVORITE_PATCHES = r'''package @@PKG@@

import androidx.compose.foundation.layout.size
@@ICON_IMPORTS@@
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import @@NS@@.R
import @@PREFS_PKG@@.PreferencesManager
import @@PATCHINFO_PKG@@.PatchInfo
@@TOAST_IMPORT@@
@@STATE_IMPORT@@
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Stable
internal class FavoritePatches(
    val names: Set<String>,
    private val onToggle: (PatchInfo) -> Unit
) {
    fun isFavorite(patch: PatchInfo): Boolean =
        patch.isUniversal && (patch.name in names || patch.displayName in names)

    fun toggle(patch: PatchInfo) = onToggle(patch)

    fun <T> favoritesFirst(items: List<T>, infoOf: (T) -> PatchInfo): List<T> =
        if (names.isEmpty()) items else items.sortedByDescending { isFavorite(infoOf(it)) }
}

@Composable
internal fun rememberFavoritePatches(): FavoritePatches {
    val prefs: PreferencesManager = koinInject()
    val names by prefs.favoriteUniversalPatches.getAsState()
    @@TOAST_DECL@@
    val scope = rememberCoroutineScope()
    return remember(names) {
        FavoritePatches(names) { patch ->
            val wasFavorite = patch.name in names || patch.displayName in names
            val updated = if (wasFavorite) names - patch.name - patch.displayName else names + patch.name
            scope.launch { prefs.favoriteUniversalPatches.update(updated) }
            @@TOAST_CALL@@
        }
    }
}

@Composable
internal fun favoriteLongClick(enabled: Boolean, onToggle: (() -> Unit)?): (() -> Unit)? {
    val haptic = LocalHapticFeedback.current
    if (!enabled || onToggle == null) return null
    return {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onToggle()
    }
}

@Composable
internal fun FavoriteStarButton(
    patchName: String,
    isFavorite: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val actionLabel = stringResource(
        if (isFavorite) R.string.remove_from_favorites else R.string.add_to_favorites
    )
    val description = "$patchName, $actionLabel"
    IconButton(
        onClick = onClick,
        modifier = modifier
            .size(28.dp)
            .semantics { contentDescription = description }
    ) {
        Icon(
            imageVector = if (isFavorite) @@ICON_STAR_FILLED@@ else @@ICON_STAR_OUTLINE@@,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (isFavorite) Color(0xFFFFB300) else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        )
    }
}
'''
