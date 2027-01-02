/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.screen.home

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.morphe.manager.R
import app.morphe.manager.domain.selection.CopyTarget
import app.morphe.manager.patcher.patch.PatchBundleInfo
import app.morphe.manager.ui.screen.shared.*
import app.morphe.manager.ui.viewmodel.PatchSelectionEditor
import app.morphe.manager.ui.viewmodel.SelectionActions
import app.morphe.manager.ui.viewmodel.SourceActions
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.rounded.*

/**
 * Header button opening a menu of what is done to the selection of [editor] as a whole: the filter
 * leaving only the selected patches in view, what the open source is switched to, then what switches
 * every source at once. What is in effect carries a check, and a change can be undone from the
 * message about it.
 *
 * The filter marks the button while it is on, as it hides patches the page has.
 *
 * @param openSource The source whose tab is open.
 * @param namesSources Whether the app has other sources too, so the menu says which of them an entry
 *   acts on.
 * @param onCopy Opens what the open source can copy its selection from.
 * @param onUniversalEnabled Called as the universal patches of a source are turned on, for the list
 *   to show them.
 */
@Composable
internal fun SelectionsAction(
    editor: PatchSelectionEditor,
    openSource: PatchBundleInfo.Scoped?,
    namesSources: Boolean,
    onCopy: (CopyTarget) -> Unit,
    onUniversalEnabled: (bundleUid: Int) -> Unit
) {
    var isOpen by remember { mutableStateOf(false) }
    var isNamingSet by rememberSaveable { mutableStateOf(false) }
    // The source whose universal patches are asked about before they are all turned on
    var universalAskedFor by rememberSaveable { mutableStateOf<Int?>(null) }
    val sets by editor.sets.collectAsStateWithLifecycle(initialValue = emptyList())
    // The menu keeps showing what it opened on, as moving a check would resize it while it fades
    val actions = rememberLatest(if (isOpen) editor.actionsFor(openSource, sets) else null)
    val isNarrowed = editor.selectedOnly != null
    val shown = stringResource(
        if (isNarrowed) R.string.expert_mode_selected_only_on else R.string.expert_mode_selected_only_off
    )

    Box {
        TitleAction(
            icon = MaterialSymbols.Rounded.Checklist,
            contentDescription = stringResource(R.string.selection_panel_title),
            onClick = { isOpen = true },
            modifier = Modifier.semantics { stateDescription = shown },
            style = TitleActionStyle.Toggle,
            active = isOpen,
            marked = isNarrowed
        )
        if (actions != null) {
            SelectionsMenu(
                expanded = isOpen,
                actions = actions,
                namesSources = namesSources,
                editor = editor,
                onCopy = onCopy,
                onEnableUniversal = { universalAskedFor = it },
                onSaveSet = { isNamingSet = true },
                onClose = { isOpen = false }
            )
        }
    }

    if (isNamingSet) {
        SaveSelectionSetDialog(
            suggestedName = editor.nameForSet(sets),
            takenNames = sets.mapTo(mutableSetOf()) { it.name },
            onConfirm = { name ->
                isNamingSet = false
                editor.saveSet(name)
            },
            onDismiss = { isNamingSet = false }
        )
    }

    universalAskedFor?.let { bundleUid ->
        ConfirmDialog(
            title = stringResource(R.string.expert_mode_universal_all_warning_title),
            message = stringResource(R.string.expert_mode_universal_all_warning_message),
            primaryText = stringResource(R.string.enable),
            isPrimaryDestructive = false,
            onConfirm = {
                universalAskedFor = null
                editor.enableAll(bundleUid)
                onUniversalEnabled(bundleUid)
            },
            onDismiss = { universalAskedFor = null }
        )
    }
}

/** The menu of [SelectionsAction], any entry of which closes it. */
@Composable
private fun SelectionsMenu(
    expanded: Boolean,
    actions: SelectionActions,
    namesSources: Boolean,
    editor: PatchSelectionEditor,
    onCopy: (CopyTarget) -> Unit,
    onEnableUniversal: (bundleUid: Int) -> Unit,
    onSaveSet: () -> Unit,
    onClose: () -> Unit
) {
    fun closing(action: () -> Unit): () -> Unit = {
        onClose()
        action()
    }

    AppDropdownMenu(expanded = expanded, onDismissRequest = onClose) {
        AppDropdownMenuItem(
            text = stringResource(R.string.expert_mode_selected_only),
            onClick = closing(editor::toggleSelectedOnly),
            leadingIcon = MaterialSymbols.Rounded.Filter_alt,
            selected = actions.isNarrowed,
            // Still switchable off after the last patch is turned off in the narrowed list
            enabled = actions.isNarrowed || !actions.isEmpty
        )
        MenuDivider()

        actions.source?.let { source ->
            if (namesSources) MenuCaption(source.bundle.name)
            SourceEntries(
                actions = source,
                onApplyRecommended = closing { editor.resetToDefault(source.bundle.uid) },
                onEnableAll = closing {
                    if (source.enablesUniversal) {
                        onEnableUniversal(source.bundle.uid)
                    } else {
                        editor.enableAll(source.bundle.uid)
                    }
                },
                onDisableAll = closing { editor.disableAll(source.bundle.uid) },
                onCopy = closing { onCopy(editor.copyTarget(source.bundle)) }
            )
            MenuDivider()
        }

        if (namesSources) MenuCaption(stringResource(R.string.expert_mode_all_sources))
        actions.isSaved?.let { isSaved ->
            AppDropdownMenuItem(
                text = stringResource(R.string.expert_mode_saved_selection),
                onClick = closing(editor::restoreSaved),
                leadingIcon = MaterialSymbols.Rounded.History,
                selected = isSaved
            )
        }
        actions.sets.forEach { [set, isInEffect] ->
            AppDropdownMenuItem(
                text = set.name,
                onClick = closing { editor.applySet(set) },
                leadingIcon = MaterialSymbols.Rounded.Bookmark,
                value = pluralStringResource(R.plurals.patch_count, set.patchCount, set.patchCount.toString()),
                selected = isInEffect,
                // One whose patches are all gone from the sources would only clear the selection
                enabled = set.patchCount > 0
            )
        }
        AppDropdownMenuItem(
            text = stringResource(R.string.selection_set_save),
            onClick = closing(onSaveSet),
            leadingIcon = MaterialSymbols.Rounded.Bookmark_add,
            enabled = !actions.isEmpty
        )
    }
}

/**
 * What the open source is switched to. Its universal patches are turned on in a step of their own,
 * once every patch made for the app is, as enabling them all is a common cause of conflicts.
 */
@Composable
private fun SourceEntries(
    actions: SourceActions,
    onApplyRecommended: () -> Unit,
    onEnableAll: () -> Unit,
    onDisableAll: () -> Unit,
    onCopy: () -> Unit
) {
    AppDropdownMenuItem(
        text = stringResource(R.string.expert_mode_recommended),
        onClick = onApplyRecommended,
        leadingIcon = MaterialSymbols.Rounded.Recommend,
        selected = actions.isRecommended
    )
    AppDropdownMenuItem(
        text = stringResource(
            if (actions.enablesUniversal) R.string.expert_mode_enable_all_universal else R.string.enable_all
        ),
        onClick = onEnableAll,
        leadingIcon = MaterialSymbols.Rounded.Done_all,
        enabled = actions.canEnable
    )
    AppDropdownMenuItem(
        text = stringResource(R.string.disable_all),
        onClick = onDisableAll,
        leadingIcon = MaterialSymbols.Rounded.Remove_done,
        enabled = actions.canDisable
    )
    AppDropdownMenuItem(
        text = stringResource(R.string.expert_mode_copy_selection),
        onClick = onCopy,
        leadingIcon = MaterialSymbols.Rounded.Content_copy
    )
}
