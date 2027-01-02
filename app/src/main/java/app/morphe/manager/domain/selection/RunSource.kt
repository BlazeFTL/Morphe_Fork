/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.selection

import app.morphe.manager.patcher.patch.PatchBundleInfo
import kotlinx.serialization.Serializable

/**
 * A source a run is offered, as it was when the run was set up. The run is recorded from it, as a
 * source updated meanwhile is not the one the app was patched from.
 *
 * @param patchNames Every patch the source has for the app, saved as the seen snapshot after a
 *   successful run so the next one can tell a genuinely new patch from one the user deselected.
 * @param renamingPatchNames Those of [patchNames] that build the app under a package name of
 *   their own, which is what a run needs to know to tell a copy of the app from the app itself.
 * @param leftOutPatchNames Those of [patchNames] the run does not select on its own, see
 *   [PatchBundleInfo.Scoped.patchesLeftOut].
 * @param otherBuildPatchNames Patches the source has for other builds of the app, see
 *   [PatchBundleInfo.Scoped.otherBuildPatches].
 * @param missingPatcher See [PatchBundleInfo.missingPatcher].
 */
@Serializable
data class RunSource(
    val uid: Int,
    val name: String,
    val version: String?,
    val patchNames: Set<String>,
    val renamingPatchNames: Set<String>,
    val leftOutPatchNames: Set<String> = emptySet(),
    val otherBuildPatchNames: Set<String> = emptySet(),
    val missingPatcher: String? = null
)

/** This source as a run is offered it, [allowIncompatible] when the run reaches patches for other app versions. */
fun PatchBundleInfo.Scoped.toRunSource(allowIncompatible: Boolean) = RunSource(
    uid = uid,
    name = name,
    version = version,
    patchNames = patches.mapTo(mutableSetOf()) { it.name },
    renamingPatchNames = patches
        .filter { it.declaresPackageName }
        .mapTo(mutableSetOf()) { it.name },
    leftOutPatchNames = patchesLeftOut(allowIncompatible),
    otherBuildPatchNames = otherBuildPatches,
    missingPatcher = missingPatcher
)
