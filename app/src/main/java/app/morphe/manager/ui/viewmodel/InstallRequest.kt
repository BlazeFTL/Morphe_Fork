/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.data.room.apps.installed.InstalledApp
import app.morphe.manager.domain.installer.InstallerManager
import app.morphe.manager.ui.model.InstallState
import app.morphe.manager.ui.model.PatchedApp
import java.io.File

/**
 * An APK to install, or to mount over its stock app, through an [InstallViewModel] on its own or in an
 * [InstallQueue].
 *
 * @param app The app as the questions about it name it. Its package is the one [file] installs as.
 * @param record The tracked app a saved patched APK belongs to, which decides with the preferred
 *   installer whether it is mounted. Null for an APK that belongs to no record.
 * @param builtForMount Whether [file] was patched for a root mount, which only works mounted over the
 *   original package whatever the record or the preferred installer say.
 * @param stockApk The APK [file] was patched from, which a mount restores the stock app with where no
 *   original is kept.
 * @param deletesStockApk Whether [stockApk] is a copy kept for the mount alone, deleted once it is done.
 * @param patchedFromInstalled Whether [file] was patched from the app as it is installed here, whose
 *   key is bound to differ.
 * @param isAutomatic Whether it starts on its own right after patching, where nobody is there to answer.
 * @param showsOutcome Whether the screen it is started from shows itself how it ended. A failure is then
 *   told by no message, and a conflict nobody expected is left to [InstallViewModel.settleConflict]
 *   rather than asked about on a page of its own.
 * @param onPersistApp Records the app once it is installed as a package, and returns whether it did.
 * @param onInstalled Told the package installed.
 * @param onFailed Told why an attempt ended without an install, null where the user backed out of it,
 *   for callers that show the state of each app instead of relying on the messages alone.
 */
class InstallRequest(
    val app: PatchedApp,
    val file: File,
    val record: InstalledApp? = null,
    val builtForMount: Boolean = false,
    val stockApk: File? = null,
    val deletesStockApk: Boolean = true,
    val patchedFromInstalled: Boolean = false,
    val isAutomatic: Boolean = false,
    val showsOutcome: Boolean = false,
    val onPersistApp: suspend (packageName: String, installType: InstallType) -> Boolean,
    val onInstalled: (installedPackageName: String) -> Unit = {},
    val onFailed: (message: String?) -> Unit = {}
) {
    /** Whether [conflict] is a step on the way rather than a failure, as it was bound to come up. */
    fun expects(conflict: InstallState.Conflict): Boolean = patchedFromInstalled && conflict.isInstalledKey
}

/** The installer the user picks for the installs that share it: a single one, or all of a queue. */
class InstallerPick internal constructor() {
    /** The one picked, null while the installs go through the preferred one. */
    internal var token: InstallerManager.Token? = null

    /** Whether the user backed out of picking, which leaves every install still to come undone. */
    internal var isDeclined = false

    /** How many installs go through it. */
    internal var installs = 0
}

/**
 * A [request] on its way, with what the user settled for it so far.
 *
 * @param mounts Whether it is mounted rather than installed.
 * @param pick What it is installed through, unless it is mounted.
 */
class InstallRun internal constructor(
    val request: InstallRequest,
    val mounts: Boolean,
    internal val pick: InstallerPick
) {
    init {
        if (!mounts) pick.installs++
    }

    /**
     * Whether the signature check is left to the platform, for rooted devices where a module removes
     * the verification.
     */
    internal var ignoresSignature = false
}
