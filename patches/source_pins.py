import re

from core import (
    _run_steps, add_first_arg, find_calls, find_funs, indent_of, insert_after_line, line_end, line_start,
    mask, match_close, one, reindent,
)
from strings import ICON


# ---------------------------------------------------------------- pinned sources

PINNED_SOURCES = r'''package @@PKG@@

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import @@BUNDLE_PKG@@.PatchBundleSource
import @@BUNDLE_PKG@@.RemotePatchBundle
import @@PREFS_PKG@@.PreferencesManager
@@STATE_IMPORT@@
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.util.Locale

/**
 * What a pin is remembered by. A remote source gets a new uid each time it is added, so it is
 * known by its link, which adding it again brings back. A local source's uid comes off the hash
 * of its file, so the same file added again keeps it.
 */
internal fun pinKey(source: PatchBundleSource): String = when (source) {
    is RemotePatchBundle -> "url:" + source.endpoint.lowercase(Locale.US)
    else -> "uid:" + source.uid
}

/** The sources pinned to the top of the Sources list. */
@Stable
internal class PinnedSources(
    val keys: Set<String>,
    private val onToggle: (PatchBundleSource) -> Unit
) {
    fun isPinned(source: PatchBundleSource): Boolean = pinKey(source) in keys

    fun toggle(source: PatchBundleSource) = onToggle(source)

    /** Pinned sources first; the sort is stable, so each group keeps the order it came in. */
    fun pinnedFirst(sources: List<PatchBundleSource>): List<PatchBundleSource> =
        if (keys.isEmpty()) sources else sources.sortedByDescending { isPinned(it) }
}

@Composable
internal fun rememberPinnedSources(): PinnedSources {
    val prefs: PreferencesManager = koinInject()
    val keys by prefs.pinnedSourceKeys.getAsState()
    val scope = rememberCoroutineScope()
    return remember(keys) {
        PinnedSources(keys) { source ->
            val key = pinKey(source)
            val updated = if (key in keys) keys - key else keys + key
            scope.launch { prefs.pinnedSourceKeys.update(updated) }
        }
    }
}
'''


PIN_BUTTON = '''// Pin button, which keeps the source at the top of the list. Pinned, the pill is lit and its
// crossed pin offers to unpin
val pinVerb = stringResource(
    if (actions.isPinned) R.string.sources_management_unpin else R.string.sources_management_pin
)
val pinDesc = pinVerb + " " + bundle.displayTitle
ActionPillButton(
    onClick = actions.onTogglePin,
    icon = if (actions.isPinned) @@UNPIN@@ else @@PIN@@,
    contentDescription = pinDesc,
    tooltip = pinVerb,
    colors = if (actions.isPinned) ActionPillColors.primary() else ActionPillColors.neutral()
)'''


PIN_MARK = '''if (pinned) {
    // Says the source is pinned to the top of the list, folded or opened
    Icon(
        imageVector = @@PIN_MARK@@,
        contentDescription = null,
        tint = cardStyle.subtitleColor,
        modifier = Modifier.size(18.dp)
    )
}'''


PIN_STATE_DESC = '''if (actions.isPinned) {
    append(", ")
    append(pinnedState)
}'''


def pin_state(src):
    m = mask(src)
    if re.search(r"\brememberPinnedSources\s*\(", m):
        return src
    return insert_after_line(
        src, m, r"^[ \t]*val\s+isManualSort\s*=[^\n]*$",
        "// Sources the user pinned, which lead the list whatever the sort mode\nval pins = rememberPinnedSources()")


def pin_order(src):
    m = mask(src)
    if re.search(r"\bpins\.pinnedFirst\s*\(", m):
        return src
    rx = (r"(val\s+visibleSources\s*=\s*remember\()([^()\n]*)(\)\s*\{[ \t]*\n)"
          r"([ \t]*)(list\.arrange\([^\n]*\))[ \t]*\n")
    hits = list(re.finditer(rx, m))
    if len(hits) == 1:
        h = hits[0]
        ind = h.group(4)
        call = src[h.start(5):h.end(5)]
        new = (h.group(1) + h.group(2) + ", pins, state.isReordering" + h.group(3)
               + ind + "val arranged = " + call + "\n"
               + ind + "// Pinned sources lead, except while reordering, where a drag moves list positions,\n"
               + ind + "// and while searching, where the results are ranked by relevance\n"
               + ind + "if (state.isReordering || search.isFiltering) arranged else pins.pinnedFirst(arranged)\n")
        return src[:h.start()] + new + src[h.end():]
    legacy = (r"(val\s+orderedSources\s*=\s*remember\()localOrder,\s*sources,\s*sourceSortMode(\)\s*\{[ \t]*\n)"
              r"([ \t]*)sources\.sortedForSourceSort\(sourceSortMode,\s*localOrder\)[ \t]*\n")
    hits = list(re.finditer(legacy, m))
    if len(hits) != 1:
        return None
    h = hits[0]
    ind = h.group(3)
    new = (h.group(1) + "localOrder, sources, sourceSortMode, pins, state.isReordering" + h.group(2)
           + ind + "val sorted = sources.sortedForSourceSort(sourceSortMode, localOrder)\n"
           + ind + "// Pinned sources lead, except while reordering, where a drag moves list positions\n"
           + ind + "if (state.isReordering) sorted else pins.pinnedFirst(sorted)\n")
    return src[:h.start()] + new + src[h.end():]


def pin_alphabet(src):
    m = mask(src)
    hits = list(re.finditer(r"\bval\s+alphabetScrollMode\s*=\s*!search\.isFiltering\s*&&", m))
    if len(hits) != 1:
        return None
    e = hits[0].end()
    if re.match(r"\s*(?:orderedSources|visibleSources)\.none\b", m[e:]):
        return src
    listed = "visibleSources" if re.search(r"\bval\s+visibleSources\b", m) else "orderedSources"
    # The rail reads positions off a list in name order, which pinned sources at the top break
    return src[:e] + " " + listed + ".none { pins.isPinned(it) } &&" + src[e:]


def pin_actions_class(src):
    m = mask(src)
    cm = re.search(r"\bclass\s+SourceCardActions\s*\(", m)
    if not cm:
        return None
    lp = cm.end() - 1
    rp = match_close(m, lp)
    if rp < 0:
        return None
    if re.search(r"\bval\s+onTogglePin\b", m[lp:rp]):
        return src
    hits = list(re.finditer(r"^([ \t]*)val\s+onDisable\s*:\s*\(\)\s*->\s*Unit\s*,[ \t]*$", m[lp:rp], re.M))
    if len(hits) != 1:
        return None
    ind = hits[0].group(1)
    a = lp + hits[0].start()
    return src[:a] + ind + "val isPinned: Boolean,\n" + ind + "val onTogglePin: () -> Unit,\n" + src[a:]


def pin_actions_call(src):
    m = mask(src)
    calls = [lp for lp in find_calls(m, "SourceCardActions")
             if not re.search(r"\bclass\s+$", m[:m.rfind("SourceCardActions", 0, lp)])]
    if len(calls) != 1:
        return None
    lp = calls[0]
    rp = match_close(m, lp)
    if rp < 0:
        return None
    if re.search(r"\bonTogglePin\s*=", m[lp:rp]):
        return src
    hits = list(re.finditer(r"^([ \t]*)onDisable\s*=[^\n]*$", m[lp:rp], re.M))
    if len(hits) != 1:
        return None
    ind = hits[0].group(1)
    a = lp + hits[0].start()
    return (src[:a] + ind + "isPinned = pins.isPinned(bundle),\n"
            + ind + "onTogglePin = { pins.toggle(bundle) },\n" + src[a:])


def pin_button(src):
    m = mask(src)
    f = one(find_funs(m, "BundleManagementCard"))
    if not f or f.bo is None:
        return None
    if re.search(r"\bactions\.onTogglePin\b", m[f.bo:f.bc]):
        return src
    calls = [lp for lp in find_calls(m, "ActionPillButton", f.bo, f.bc)
             if re.search(r"\bonClick\s*=\s*actions\.onDisable\b", m[lp:match_close(m, lp)])]
    if len(calls) != 1:
        return None
    start = m.rfind("ActionPillButton", 0, calls[0])
    ls = line_start(src, start)
    if src[ls:start].strip():
        return None
    if ls > 0:
        pls = line_start(src, ls - 1)
        if src[pls:ls].strip().startswith("//"):
            ls = pls
    ind = indent_of(src, start)
    text = PIN_BUTTON.replace("@@PIN@@", ICON["PIN"]).replace("@@UNPIN@@", ICON["UNPIN"])
    return src[:ls] + reindent(text, ind) + "\n\n" + src[ls:]


def pin_header_param(src):
    m = mask(src)
    f = one(find_funs(m, "BundleCardHeader"))
    if not f:
        return None
    if re.search(r"\bpinned\s*:", m[f.lp:f.rp]):
        return src
    hits = list(re.finditer(r"^([ \t]*)showChevron\s*:\s*Boolean\s*,[ \t]*$", m[f.lp:f.rp], re.M))
    if len(hits) != 1:
        return None
    e = f.lp + hits[0].end()
    return src[:e] + "\n" + hits[0].group(1) + "pinned: Boolean = false," + src[e:]


def pin_header_call(src):
    m = mask(src)
    f = one(find_funs(m, "BundleManagementCard"))
    if not f or f.bo is None:
        return None
    calls = find_calls(m, "BundleCardHeader", f.bo, f.bc)
    if len(calls) != 1:
        return None
    return add_first_arg(src, m, calls[0], "pinned = actions.isPinned,", r"\bpinned\s*=")


def pin_header_mark(src):
    m = mask(src)
    f = one(find_funs(m, "BundleCardHeader"))
    if not f or f.bo is None:
        return None
    body = m[f.bo:f.bc]
    if re.search(r"\bif\s*\(\s*pinned\s*\)", body):
        return src
    hits = list(re.finditer(r"^([ \t]*)if\s*\(\s*dragHandleModifier\s*!=\s*null\s*\)\s*\{[ \t]*$", body, re.M))
    if len(hits) != 1:
        return None
    a = f.bo + hits[0].start()
    text = PIN_MARK.replace("@@PIN_MARK@@", ICON["PIN_MARK"])
    return src[:a] + reindent(text, hits[0].group(1)) + "\n\n" + src[a:]


def pin_a11y(src):
    m = mask(src)
    f = one(find_funs(m, "BundleManagementCard"))
    if not f or f.bo is None:
        return None
    body = m[f.bo:f.bc]
    if re.search(r"\bpinnedState\b", body):
        return src
    d = list(re.finditer(r"^([ \t]*)val\s+disabledState\s*=\s*stringResource\(R\.string\.disabled\)[ \t]*$", body, re.M))
    c = list(re.finditer(
        r"\bval\s+contentDesc\s*=\s*remember\(bundle\.displayTitle,\s*isEnabled,\s*expanded,\s*folds(\)\s*\{)", body))
    if len(d) != 1 or len(c) != 1:
        return None
    # Edits go in from the bottom of the function up, so earlier offsets stay true
    cb = f.bo + c[0].end() - 1
    ce = match_close(m, cb)
    inner = m[cb:ce]
    folds = list(re.finditer(r"^([ \t]*)if\s*\(\s*folds\s*\)\s*\{", inner, re.M))
    if ce < 0 or len(folds) != 1:
        return None
    a = cb + folds[0].start()
    out = src[:a] + reindent(PIN_STATE_DESC, folds[0].group(1)) + "\n" + src[a:]
    k = f.bo + c[0].start(1)
    out = out[:k] + ", actions.isPinned" + out[k:]
    e = line_end(out, f.bo + d[0].end())
    ind = d[0].group(1)
    return out[:e] + "\n" + ind + "val pinnedState = stringResource(R.string.sources_management_source_pinned)" + out[e:]


def sources_pin_page(src):
    """Pinned sources lead the list; the card actions get the pin state and toggle."""
    return _run_steps(src, (pin_state, pin_order, pin_alphabet, pin_actions_call))


def sources_pin_card(src):
    """Pin button left of the disable button and a pin mark on the card."""
    return _run_steps(src, (pin_actions_class, pin_button, pin_header_param, pin_header_call,
                            pin_header_mark, pin_a11y))


def sources_pin(src):
    """Both halves, for a checkout that keeps the page and its card in one file."""
    return _run_steps(src, (sources_pin_page, sources_pin_card))
