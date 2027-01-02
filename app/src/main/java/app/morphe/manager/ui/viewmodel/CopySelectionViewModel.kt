/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.morphe.manager.R
import app.morphe.manager.domain.selection.CopySelectionCandidate
import app.morphe.manager.domain.selection.CopyTarget
import app.morphe.manager.domain.selection.SelectionCopies
import app.morphe.manager.domain.selection.SelectionCopy
import app.morphe.manager.notification.UserMessages
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The selections that the one in [target] can be copied from. */
class CopySelectionViewModel(
    private val target: CopyTarget,
    private val copies: SelectionCopies,
    private val messages: UserMessages
) : ViewModel() {
    /** The most useful first, see [SelectionCopies.candidatesFor]. Null until read. */
    val candidates: StateFlow<List<CopySelectionCandidate>?> = flow { emit(copies.candidatesFor(target)) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Hands [onCopy] what [candidate] brings into the target. */
    fun pick(candidate: CopySelectionCandidate, onCopy: (SelectionCopy) -> Unit) = viewModelScope.launch {
        val copy = copies.read(candidate, target)
        // A run in the background can have saved over it since it was listed
        if (copy != null) onCopy(copy) else messages.show(R.string.expert_mode_copy_from_bundle_no_patches)
    }
}
