/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.screen.shared

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import app.morphe.manager.R
import app.morphe.manager.domain.repository.SelectionSetSummary
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.rounded.*

/**
 * Asks for the name to keep a selection under as a set, which is [suggestedName] at first.
 *
 * @param takenNames The sets the app has, see [SelectionSetNameDialog].
 */
@Composable
fun SaveSelectionSetDialog(
    suggestedName: String,
    takenNames: Set<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) = SelectionSetNameDialog(
    title = stringResource(R.string.selection_set_save),
    description = stringResource(R.string.selection_set_save_description),
    confirmText = stringResource(R.string.save),
    initialName = suggestedName,
    takenNames = takenNames,
    onConfirm = onConfirm,
    onDismiss = onDismiss
)

/**
 * Asks for a new name for [set], prefilled with its own.
 *
 * @param takenNames The sets the app has, see [SelectionSetNameDialog].
 */
@Composable
fun RenameSelectionSetDialog(
    set: SelectionSetSummary,
    takenNames: Set<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) = SelectionSetNameDialog(
    title = stringResource(R.string.selection_set_rename_title),
    description = stringResource(R.string.selection_set_rename_description),
    confirmText = stringResource(R.string.rename),
    initialName = set.name,
    takenNames = takenNames - set.name,
    // Its own name is no rename at all, so the button waits for another
    isUsable = { it != set.name },
    onConfirm = onConfirm,
    onDismiss = onDismiss
)

/**
 * Asks for the name of a set, [initialName] at first. A name another set of the app goes by,
 * [takenNames], replaces that set, which the button says before it does.
 */
@Composable
private fun SelectionSetNameDialog(
    title: String,
    description: String,
    confirmText: String,
    initialName: String,
    takenNames: Set<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    isUsable: (String) -> Boolean = { true }
) {
    val name = rememberTextFieldState(initialName)
    val trimmed = name.text.trim().toString()

    TextInputDialog(
        title = title,
        description = description,
        text = name,
        label = stringResource(R.string.selection_set_name),
        leadingIcon = MaterialSymbols.Rounded.Bookmark,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        confirmText = if (trimmed in takenNames) stringResource(R.string.selection_set_replace) else confirmText,
        confirmEnabled = trimmed.isNotEmpty() && isUsable(trimmed),
        onConfirm = { onConfirm(trimmed) },
        onDismiss = onDismiss
    )
}

/** Asks before [set] is deleted, which cannot be undone. */
@Composable
fun DeleteSelectionSetDialog(
    set: SelectionSetSummary,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    ConfirmDialog(
        title = stringResource(R.string.selection_set_delete_title),
        message = stringResource(R.string.selection_set_delete_message, set.name),
        primaryText = stringResource(R.string.delete),
        onConfirm = onConfirm,
        onDismiss = onDismiss
    )
}
