/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.batch

import app.morphe.manager.domain.bundles.BundledAppTarget
import app.morphe.patcher.patch.compareVersions

/** What the automatic pass does with a queued app, and why it leaves one without the APK it needs. */
internal enum class AutoDownload {
    /** Fetches the recommended version. */
    FETCH,

    /** Nothing to fetch, or a choice the user made by hand, neither of which needs explaining. */
    SKIP,

    /** A downloaded APK could not be checked against the app's signature. */
    UNVERIFIABLE,

    /** The version to fetch is one the user turned down. */
    IGNORED_VERSION,

    /** A mount needs the stock app at the patched version, and the installed one is newer. */
    STOCK_NEWER,

    /** The patched app on the device is newer, and Android refuses an older build over it. */
    INSTALL_NEWER
}

/**
 * What the automatic pass does with [newest] for this app: fetches it where the app has no APK of the
 * right kind, one behind it, or one past it that no patch accepts. Choices the user made by hand are
 * left alone, since a new APK resolves the app from scratch.
 *
 * @param patchedVersion The newest version among the installs the run rebuilds, see [replacedBy].
 * @param allowUnverifiable Whether the user accepts APKs whose signature cannot be checked.
 */
internal fun BatchPatchItem.autoDownload(
    newest: BundledAppTarget?,
    canVerifySignature: Boolean,
    ignoredVersion: String? = null,
    patchedVersion: String? = null,
    allowUnverifiable: Boolean = false
): AutoDownload {
    // Fetched APKs are for this device, so none replaces one accepted for another
    val isForOtherDevice = BatchItemState.FOREIGN_ABI in accepted || BatchItemState.NEWER_ANDROID in accepted
    if (selectionEdited || forceVersionMismatch || isForOtherDevice) return AutoDownload.SKIP
    when (state) {
        BatchItemState.NEEDS_APK,
        BatchItemState.READY,
        BatchItemState.VERSION_MISMATCH,
        BatchItemState.FOREIGN_ABI,
        BatchItemState.NEWER_ANDROID,
        BatchItemState.SPLIT_ARCHIVE,
        BatchItemState.UNVERIFIED_SIGNATURE -> Unit
        else -> return AutoDownload.SKIP
    }
    if (!canVerifySignature && !allowUnverifiable) return AutoDownload.UNVERIFIABLE
    if (ignoredVersion != null && newest?.target?.version == ignoredVersion) return AutoDownload.IGNORED_VERSION

    // An APK of the wrong kind counts as none, whatever its version
    val source = source?.takeUnless {
        state == BatchItemState.FOREIGN_ABI || state == BatchItemState.SPLIT_ARCHIVE
    } ?: return AutoDownload.FETCH

    // Nothing names a version, so an app that has its APK has nothing to download
    val target = newest?.target ?: return AutoDownload.SKIP
    val comparison = compareVersions(source.version, target.version)
    val needsNewerAndroid = state == BatchItemState.NEWER_ANDROID
    // No later version of an app runs on an older Android than this one
    if (comparison < 0) return if (needsNewerAndroid) AutoDownload.SKIP else AutoDownload.FETCH
    // Going back a version is safe only where nothing installed has to follow
    if (comparison > 0) return when {
        state != BatchItemState.VERSION_MISMATCH && !needsNewerAndroid -> AutoDownload.SKIP
        useMount -> AutoDownload.STOCK_NEWER
        compareVersions(patchedVersion, target.version) > 0 -> AutoDownload.INSTALL_NEWER
        else -> AutoDownload.FETCH
    }

    // READY already means some patch accepts the build code, so only a mismatch can be refused
    // over it while the version itself is the newest one
    if (state != BatchItemState.VERSION_MISMATCH) return AutoDownload.SKIP

    val versionCode = source.versionCode ?: return AutoDownload.SKIP
    return if (target.supports(target.version, versionCode)) AutoDownload.SKIP else AutoDownload.FETCH
}
