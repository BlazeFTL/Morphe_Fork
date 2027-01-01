import re
import textwrap

from core import indent_of, mask, match_close, reindent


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
import androidx.compose.material3.MaterialTheme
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
import @@NS@@.R
import @@SELUTILS_PKG@@.PatchSelectionUtils.hasUniversalToEnable
import @@PATCHINFO_PKG@@.PatchInfo
import @@BUNDLEINFO_PKG@@.PatchBundleInfo
import @@LOCKSTATE_PKG@@.PatchLockState
import @@SHARED_PKG@@.*
import @@EDITOR_PKG@@.PatchSelectionEditor
@@TOAST_IMPORT@@
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.rounded.*
import org.koin.compose.koinInject

/**
 * The row of buttons under the source tabs of the patch page: enable all, the recommended patches,
 * the saved selection, the selection panel and disable all. Each acts on the source whose tab is
 * open, and stays in place, grayed out while there is nothing for it to do.
 *
 * Enabling all is staged like the one in the selection panel: the regular patches first, the
 * universal ones on the next tap and after a warning.
 */
@Composable
internal fun ExpertSelectionBar(
    editor: PatchSelectionEditor,
    bundle: PatchBundleInfo.Scoped,
    patches: List<Pair<PatchInfo, Boolean>>,
    onExpandUniversal: (bundleUid: Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val messages = koinInject<UserMessages>()
    val pendingUniversal = stringResource(R.string.expert_mode_enable_all_universal_pending)
    var showUniversalAllWarning by remember { mutableStateOf(false) }

    val holdsUniversal = editor.selectAllHoldsUniversal(bundle.uid, patches)
    val canEnableMore = patches.any {
        !it.second && editor.lockState(it.first) !is PatchLockState.LockedOff
    }
    val canDisable = patches.any {
        it.second && editor.lockState(it.first) != PatchLockState.LockedOn
    }
    val warnOnUniversalAll = !holdsUniversal && patches.hasUniversalToEnable(editor::lockState)

    val selectAll = {
        if (!holdsUniversal) onExpandUniversal(bundle.uid)
        editor.selectAll(bundle.uid, patches)
        // Nothing on screen may change with this tap, so it says what the next one does
        if (holdsUniversal) messages.show(pendingUniversal)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = Defaults.SpaceSmall),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
    ) {
        BarPill(
            icon = MaterialSymbols.Rounded.Done_all,
            contentDescription = stringResource(R.string.enable_all),
            onClick = { if (warnOnUniversalAll) showUniversalAllWarning = true else selectAll() },
            enabled = canEnableMore
        )
        BarPill(
            icon = MaterialSymbols.Rounded.Recommend,
            contentDescription = stringResource(R.string.expert_mode_recommended),
            onClick = { editor.resetToDefault(bundle.uid) }
        )
        BarPill(
            icon = MaterialSymbols.Rounded.History,
            contentDescription = stringResource(R.string.expert_mode_saved_selection),
            onClick = { editor.restoreSaved() },
            enabled = editor.hasSavedSelection
        )
        BarPill(
            icon = MaterialSymbols.Rounded.Content_copy,
            contentDescription = stringResource(R.string.selection_panel_title),
            onClick = { editor.panel.toggle() },
            active = editor.panel.isOpen
        )
        BarPill(
            icon = MaterialSymbols.Rounded.Remove_done,
            contentDescription = stringResource(R.string.disable_all),
            onClick = { editor.deselectAll(bundle.uid, patches) },
            destructive = true,
            enabled = canDisable
        )
    }

    if (showUniversalAllWarning) {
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
    val shownContent = if (enabled) content
    else MaterialTheme.colorScheme.onSurface.copy(alpha = Defaults.DISABLED_ALPHA)
    var pill = Modifier
        .width(56.dp)
        .height(30.dp)
        .clip(CircleShape)
        .background(shownContainer)
    if (destructive && enabled) pill = pill.border(1.dp, content.copy(alpha = 0.45f), CircleShape)
    if (active && enabled) pill = pill.border(1.dp, HeaderControlDefaults.activeBorder(), CircleShape)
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


def expert_bar_all(src):
    # Puts the selection bar under the source tabs, in the header of the patch page
    m = mask(src)
    if "ExpertSelectionBar(" in m:
        return src
    hits = list(re.finditer(
        r"^([ \t]*)if\s*\(\s*hasTabs\s*&&\s*displayedBundles\.isNotEmpty\(\)\s*\)\s*\{", m, re.M))
    if len(hits) != 1:
        return None
    h = hits[0]
    close = match_close(m, h.end() - 1)
    if close < 0:
        return None
    bar = textwrap.dedent("""\
        openBundle?.let { headBundle ->
            // Acts on the source whose tab is open, on the patches the filters left in view
            ExpertSelectionBar(
                editor = editor,
                bundle = headBundle,
                patches = filteredPatchesByUid[headBundle.uid].orEmpty(),
                onExpandUniversal = { patchSections.setExpanded(it, UNIVERSAL_GROUP_KEY, true) }
            )
        }""")
    return src[:close + 1] + "\n" + reindent(bar, h.group(1)) + src[close + 1:]
