import re
import textwrap

from core import find_funs, indent_of, mask, match_close, one, reindent


def bundles_app_first(src):
    m = mask(src)
    h = re.search(r"\bfun\s+List<[^\n]*>\.listedWith\s*\(", m)
    if not h:
        return None
    lo = h.end() - 1
    nxt = m.find("\n    /**", lo)
    hi = len(m) if nxt < 0 else nxt
    region = m[lo:hi]
    if re.search(r"\bbundle\.incompatible\.isNotEmpty\(\)", region):
        return src
    hits = list(re.finditer(
        r"(?:compareByDescending<[^\n]*>|\.thenByDescending)\s*\{\s*[\[(]\s*bundle,\s*_\s*[\])]\s*->\s*bundle\.targetsVersion\s*\}", region))
    if len(hits) != 1:
        return None
    a, b = lo + hits[0].start(), lo + hits[0].end()
    ind = indent_of(src, a)
    old = src[a:b]
    cond = "bundle.compatible.isNotEmpty() || bundle.incompatible.isNotEmpty()"
    if old.startswith("compareByDescending"):
        new = (
            "// A bundle with a patch of its own for the app, not only universal ones, comes ahead of the rest\n"
            + ind + old.replace("bundle.targetsVersion", cond) + "\n"
            + ind + "    .thenByDescending { [bundle, _] -> bundle.targetsVersion }"
        )
        return src[:a] + new + src[b:]
    lead = src.rfind("\n", 0, a) + 1
    pre = src[lead:a]
    if pre.strip():
        return None
    new = (
        pre + "// A bundle with a patch of its own for the app, not only universal ones, comes ahead of the rest\n"
        + pre + ".thenByDescending { [bundle, _] -> " + cond + " }\n"
        + pre + ".thenByDescending { [bundle, _] -> bundle.targetsVersion }"
    )
    return src[:lead] + new + src[b:]


EXPERT_SELECTION_BAR = r'''package @@PKG@@

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import @@SHARED_PKG@@.*
@@TOAST_IMPORT@@
import app.morphe.manager.R
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.rounded.*
import org.koin.compose.koinInject

/**
 * The row of buttons under the source tabs of the expert patch dialog: enable all, the recommended
 * patches, the saved selection, the selection panel and disable all. Each acts on the source whose
 * tab is open, and stays in place, grayed out while there is nothing for it to do.
 *
 * Enabling all is staged like the one in the selection panel: the regular patches first, the
 * universal ones on the next tap and after a warning.
 */
@Composable
fun ExpertSelectionBar(
    canEnableMore: Boolean,
    canDisable: Boolean,
    holdsUniversalPatches: Boolean,
    warnOnUniversalAll: Boolean,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
    canApplyRecommended: Boolean,
    onApplyRecommended: () -> Unit,
    hasSavedSelection: Boolean,
    onRestoreSaved: () -> Unit,
    panelOpen: Boolean,
    onTogglePanel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val messages = koinInject<UserMessages>()
    val pendingUniversal = stringResource(R.string.expert_mode_enable_all_universal_pending)
    var showUniversalAllWarning by remember { mutableStateOf(false) }

    val selectAll = {
        onSelectAll()
        // Nothing on screen may change with this tap, so it says what the next one does
        if (holdsUniversalPatches) messages.show(pendingUniversal)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = Defaults.SpaceSmall),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
    ) {
        BarPill(
            icon = MaterialSymbols.Rounded.Done_all,
            contentDescription = stringResource(R.string.expert_mode_enable_all),
            onClick = { if (warnOnUniversalAll) showUniversalAllWarning = true else selectAll() },
            enabled = canEnableMore
        )
        BarPill(
            icon = MaterialSymbols.Rounded.Recommend,
            contentDescription = stringResource(R.string.expert_mode_recommended),
            onClick = onApplyRecommended,
            enabled = canApplyRecommended
        )
        BarPill(
            icon = MaterialSymbols.Rounded.History,
            contentDescription = stringResource(R.string.expert_mode_saved_selection),
            onClick = onRestoreSaved,
            enabled = hasSavedSelection
        )
        BarPill(
            icon = MaterialSymbols.Rounded.Content_copy,
            contentDescription = stringResource(R.string.selection_panel_title),
            onClick = onTogglePanel,
            active = panelOpen
        )
        BarPill(
            icon = MaterialSymbols.Rounded.Remove_done,
            contentDescription = stringResource(R.string.expert_mode_disable_all),
            onClick = onDeselectAll,
            destructive = true,
            enabled = canDisable
        )
    }

    DialogHost(visible = showUniversalAllWarning) {
        ConfirmDialog(
            title = stringResource(R.string.expert_mode_universal_all_warning_title),
            message = stringResource(R.string.expert_mode_universal_all_warning_message),
            primaryText = stringResource(R.string.enable),
            isPrimaryDestructive = false,
            onDismiss = { showUniversalAllWarning = false },
            onConfirm = {
                showUniversalAllWarning = false
                selectAll()
            }
        )
    }
}

/** A small pill of the bar, filled as a header control is and with its icon centered. */
@Composable
private fun BarPill(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    active: Boolean = false,
    destructive: Boolean = false
) {
    val container = HeaderControlDefaults.container(active = active)
    val content = if (destructive) destructiveColor() else HeaderControlDefaults.content(container)
    val shownContainer = if (enabled) container else container.copy(alpha = container.alpha * Defaults.DISABLED_ALPHA)
    val shownContent = if (enabled) content else dialogTextColor().copy(alpha = Defaults.DISABLED_ALPHA)
    var pill = Modifier
        .width(56.dp)
        .height(30.dp)
        .clip(CircleShape)
        .background(shownContainer)
    if (destructive && enabled) pill = pill.border(1.dp, content.copy(alpha = 0.45f), CircleShape)
    val edge = HeaderControlDefaults.activeBorder(active = active)
    if (edge != null && enabled) pill = pill.border(1.dp, edge, CircleShape)
    IconTooltip(text = contentDescription) {
        Box(
            modifier = pill
                .semantics {
                    this.contentDescription = contentDescription
                    role = Role.Button
                }
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = shownContent, modifier = Modifier.size(Defaults.IconSizeSmall))
        }
    }
}
'''


def expert_panel_fields(src):
    """ExpertSelectionPanel also hands the dialog what its selection bar acts on."""
    m = mask(src)
    cm = re.search(r"\bclass\s+ExpertSelectionPanel\s*\(", m)
    if not cm:
        return None
    lp = cm.end() - 1
    rp = match_close(m, lp)
    if "onApplyRecommended" in m[lp:rp]:
        out = src
    else:
        hits = list(re.finditer(r"^([ \t]*)val\s+onToggle\s*:\s*\(\)\s*->\s*Unit\s*,[ \t]*$", m[lp:rp], re.M))
        if len(hits) != 1:
            return None
        h = hits[0]
        a, b = lp + h.start(), lp + h.end()
        ind = h.group(1)
        out = (src[:b] + "\n" + ind + "val onApplyRecommended: (bundleUid: Int) -> Unit = {},\n"
               + ind + "val hasSavedSelection: () -> Boolean = { false },\n"
               + ind + "val onRestoreSaved: () -> Unit = {}," + src[b:])
    m = mask(out)
    f = one(find_funs(m, "expertSelectionPanel"))
    if not f or f.bo is None:
        return None
    if "host::resetToDefault" in m[f.bo:f.bc]:
        return out
    hits = list(re.finditer(r"\bonToggle\s*=\s*panel::toggle\b", m[f.bo:f.bc]))
    if len(hits) != 1:
        return None
    b = f.bo + hits[0].end()
    return (out[:b] + ", onApplyRecommended = host::resetToDefault,"
            " hasSavedSelection = { host.hasSavedSelection }, onRestoreSaved = host::restoreSaved" + out[b:])


def expert_bar_header(src):
    """Puts the selection bar under the source tabs, in the header of the expert patch dialog."""
    m = mask(src)
    if "ExpertSelectionBar(" in m:
        return src
    hits = list(re.finditer(
        r"\bcontent\s*=\s*if\s*\(\s*hasMultipleBundleLayout\s*&&\s*displayedBundles\.isNotEmpty\(\)\s*\)\s*\{", m))
    if len(hits) != 1:
        return None
    h = hits[0]
    tabs_cond = "hasMultipleBundleLayout && displayedBundles.isNotEmpty()"
    ob = h.end() - 1
    ob_close = match_close(m, ob)
    t = re.match(r"\s*\{", m[ob + 1:ob_close])
    if ob_close < 0 or not t:
        return None
    ib = ob + 1 + t.end() - 1
    ib_close = match_close(m, ib)
    if ib_close < 0 or ib_close > ob_close:
        return None
    body = src[ib + 1:ib_close].rstrip().lstrip("\n")
    ind = indent_of(src, ib)
    bar = textwrap.dedent("""\
        if (selectionPanel != null && headBundle != null) {
            // Acts on the source whose tab is open, on the patches the filters left in view
            val barPatches = filteredPatchesByUid[headBundle.uid].orEmpty()
            val barHoldsUniversal = holdsUniversalPatches(headBundle.uid, barPatches)
            ExpertSelectionBar(
                canEnableMore = barPatches.any { (patch, isEnabled) ->
                    !isEnabled && lockStateOf(patch) !is PatchLockState.LockedOff
                },
                canDisable = barPatches.any { (patch, isEnabled) ->
                    isEnabled && lockStateOf(patch) != PatchLockState.LockedOn
                },
                holdsUniversalPatches = barHoldsUniversal,
                warnOnUniversalAll = !barHoldsUniversal && barPatches.hasUniversalToEnable(lockStateOf),
                onSelectAll = {
                    if (!barHoldsUniversal) patchSections.setExpanded(headBundle.uid, UNIVERSAL_GROUP_KEY, true)
                    patchActions.onSelectAll(headBundle.uid, barPatches)
                },
                onDeselectAll = { patchActions.onDeselectAll(headBundle.uid, barPatches) },
                canApplyRecommended = true,
                onApplyRecommended = { selectionPanel.onApplyRecommended(headBundle.uid) },
                hasSavedSelection = selectionPanel.hasSavedSelection(),
                onRestoreSaved = selectionPanel.onRestoreSaved,
                panelOpen = selectionPanel.isOpen,
                onTogglePanel = selectionPanel.onToggle
            )
        }""")
    inner = ("{\n" + ind + "    Column {\n"
             + ind + "        if (" + tabs_cond + ") {\n"
             + reindent(body, "        ") + "\n"
             + ind + "        }\n"
             + reindent(bar, ind + "        ") + "\n"
             + ind + "    }\n" + ind + "}")
    cond_new = "content = if (selectionPanel != null || (" + tabs_cond + ")) {"
    return src[:h.start()] + cond_new + src[h.end():ib] + inner + src[ib_close + 1:]


def expert_bar_all(src):
    out = expert_panel_fields(src)
    if out is None:
        return None
    return expert_bar_header(out)
