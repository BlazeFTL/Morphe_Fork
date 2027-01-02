/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.morphe.manager.data.room.apps.installed.InstalledApp
import app.morphe.manager.domain.repository.InstalledAppRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.repository.PatchOptionsRepository
import app.morphe.manager.domain.selection.appliedPatches
import app.morphe.manager.ui.model.SourcePatchEntries
import app.morphe.manager.ui.model.appliedBundles
import app.morphe.manager.ui.model.patchEntries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

/** What went into the app patched here that is installed as [packageName]. */
class AppliedPatchesViewModel(
    packageName: String,
    private val app: Application,
    installedAppRepository: InstalledAppRepository,
    patchBundleRepository: PatchBundleRepository,
    private val optionsRepository: PatchOptionsRepository
) : ViewModel() {
    /** The patches by the source they came from, those it no longer has dimmed. Null until read. */
    val sources: StateFlow<List<SourcePatchEntries>?> = combine(
        installedAppRepository.getAsFlow(packageName),
        // Waited for, or every patch would read as one its source no longer has
        patchBundleRepository.snapshot.filterNotNull()
    ) { installedApp, sources -> installedApp?.let { patchesOf(it, sources) }.orEmpty() }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private suspend fun patchesOf(
        installedApp: InstalledApp,
        sources: PatchBundleRepository.SourcesSnapshot
    ): List<SourcePatchEntries> = installedApp.appliedBundles(sources, app.resources).map { [uid, bundle] ->
        // Read for the app the patches were picked for, so keys match what was stored
        val offered = sources.patchesFor(installedApp.originalPackageName, uid)
        // What the source no longer has goes last, listed under the names it was stored by
        val [known, missing] = installedApp.appliedPatches[uid].orEmpty().sorted().partition { it in offered }
        SourcePatchEntries(
            uid = uid,
            name = bundle.title,
            version = bundle.version,
            // Options are stored under the selection key, which is suffixed on duplicate names
            entries = patchEntries(
                keys = known + missing,
                options = optionsRepository.getDisplayedOptions(installedApp.originalPackageName, uid),
                displayName = { offered[it]?.displayName },
                dimmed = { it !in offered }
            )
        )
    }
}
