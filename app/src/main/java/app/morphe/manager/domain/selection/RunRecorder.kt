/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

@file:UseSerializers(FileSerializer::class)

package app.morphe.manager.domain.selection

import android.content.pm.PackageInfo
import android.util.Log
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.data.room.apps.installed.SelectionPayload
import app.morphe.manager.domain.apk.ApkExportData
import app.morphe.manager.domain.apk.ExportNameFormatter
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.apk.SelectedApp
import app.morphe.manager.domain.apk.exportData
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.InstalledAppRepository
import app.morphe.manager.domain.repository.OriginalApkRepository
import app.morphe.manager.patcher.patch.PatchSourceRef
import app.morphe.manager.util.FileSerializer
import app.morphe.manager.util.Options
import app.morphe.manager.util.PatchSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.UseSerializers
import java.io.File

private const val TAG = "Morphe RunRecorder"

/**
 * A run of the patcher, as [RunRecorder] keeps it. Settled by the time the run starts, since its sources
 * may be updated before what it built is installed.
 *
 * @param packageName The app the run patched, which the build may no longer be named after.
 * @param selection The patches the run applied.
 * @param options The options as they were set up, fields the user cleared included.
 * @param selectedByHand Whether the user picked [selection], rather than simple mode.
 * @param sources The sources the run was offered, those it took nothing from included.
 */
@Serializable
data class RecordedRun(
    val packageName: String,
    val appName: String,
    val version: String,
    val selection: PatchSelection,
    // Their values can be of any type, and nothing reads them once the run is recorded
    @Transient val options: Options = emptyMap(),
    val selectedByHand: Boolean,
    val sources: List<RunSource>,
    val useMount: Boolean
) {
    /** The sources [selection] takes patches from, which alone the app is patched from. */
    val patchSources: List<PatchSourceRef>
        get() = sources.filter { it.uid in selection.keys }.map { PatchSourceRef(it.name, it.version) }

    /**
     * Whether building the app under [resultPackageName] made a copy of it rather than the install
     * the app itself has, see [producesClone].
     */
    fun producesCloneAs(resultPackageName: String) = producesClone(
        originalPackageName = packageName,
        resultPackageName = resultPackageName,
        selection = selection,
        declaresPackageName = { bundleUid, patchName ->
            sources.any { it.uid == bundleUid && patchName in it.renamingPatchNames }
        }
    )

    /** What the build is recorded as patched with. */
    val payload
        get() = SelectionPayload(
            sources.mapNotNull { source ->
                val patches = selection[source.uid] ?: return@mapNotNull null
                SelectionPayload.BundleSelection(
                    bundleUid = source.uid,
                    patches = patches.toList(),
                    bundleName = source.name,
                    bundleVersion = source.version
                )
            }
        )
}

/**
 * The APK a run built, with what it is named by once it leaves the manager.
 *
 * @param file The copy kept in the patched APK list, or the run's own output while there is none.
 * @param kept Whether [file] is that copy, which outlives the run.
 * @param packageInfo The APK as the run built it, which shows the name and icon a patch gave it.
 *   Null where the APK could not be read.
 */
@Serializable
data class PatchedBuild(
    val file: File,
    val exportData: ApkExportData,
    val kept: Boolean,
    @Transient val packageInfo: PackageInfo? = null
) {
    val exportFileName get() = ExportNameFormatter.format(exportData)
}

/**
 * Keeps what a run leaves behind once its APK is built: the original it patched, the build, and the
 * patches and options set up for it. The single-app flow and the queue both end here, so a run
 * leaves the same either way.
 */
class RunRecorder(
    private val pm: PM,
    private val prefs: PreferencesManager,
    private val savedConfiguration: SavedPatchConfiguration,
    private val installedAppRepository: InstalledAppRepository,
    private val originalApkRepository: OriginalApkRepository
) {
    /**
     * Keeps what [run] made of [input] as [apk]. The build is recorded as saved right away, so one
     * the user walks away from is not lost.
     *
     * Each part is kept on its own. What fails to be, as on full storage, costs the run neither
     * the rest nor its result.
     *
     * @param apk Becomes the copy kept of the build, and is left in place where none is.
     * @param originalKept Whether the worker kept the APK it merged from [input], which is the better
     *   one for a later run.
     * @return The build, or null when [apk] is gone.
     */
    suspend fun record(
        run: RecordedRun,
        input: SelectedApp,
        apk: File,
        originalKept: Boolean
    ): PatchedBuild? = toTheEnd {
        if (!originalKept) keeping("original APK", run) { saveOriginal(run, input) }

        val build = read(run, apk) ?: return@toTheEnd null
        keeping("patches", run) { saveConfiguration(run, build) }

        val copy = keeping("patched APK", run) {
            recordBuild(run, build, build.exportData.packageName, InstallType.SAVED, moveApk = true)
        }
        if (copy == null) build else build.copy(file = copy, kept = true)
    }

    /** Records [build] again as what [installType] made of it under [packageName]. */
    suspend fun recordInstall(run: RecordedRun, build: PatchedBuild, packageName: String, installType: InstallType) {
        toTheEnd { recordBuild(run, build, packageName, installType, moveApk = false) }
    }

    /**
     * Runs [block] to its end whatever becomes of the caller, or the records would not tell what was
     * built and installed. It switches threads on the inside, as a canceled caller coming back from
     * another one would lose the result.
     */
    private suspend fun <T> toTheEnd(block: suspend CoroutineScope.() -> T): T =
        withContext(NonCancellable) { withContext(Dispatchers.IO, block) }

    /**
     * The build [run] left at [apk], named by the APK itself, since a patch may give it a name,
     * version or package of its own. Null when it is gone.
     */
    private suspend fun read(run: RecordedRun, apk: File): PatchedBuild? {
        if (!apk.exists()) return null

        val info = pm.getPackageInfo(apk)
        // One the platform refuses, as it is for a newer Android, is still named by its manifest
        val identity = if (info == null) pm.getApkIdentity(apk, packageInfo = null, resolveLabel = true) else null
        val packageName = info?.packageName ?: identity?.packageName ?: run.packageName
        val isClone = run.producesCloneAs(packageName)
        val exportData = info?.let { pm.exportData(it, run.patchSources, isClone, run.version) }
            ?: ApkExportData(
                appName = identity?.label ?: run.appName,
                packageName = packageName,
                appVersion = identity?.versionName?.takeUnless { it.isBlank() } ?: run.version,
                sources = run.patchSources,
                isClone = isClone
            )
        return PatchedBuild(apk, exportData, kept = false, packageInfo = info)
    }

    /**
     * Keeps the input for patching the app again. A split archive is kept as it is only where the
     * worker does not hand over the APK it merged: for a mount, as the stock app it restores is
     * installed from the signed splits, and for an archive with OBB files, which that APK lacks.
     */
    private suspend fun saveOriginal(run: RecordedRun, input: SelectedApp) {
        if (!input.file.exists()) {
            Log.w(TAG, "The input of ${run.packageName} is gone, its original is not kept")
            return
        }
        originalApkRepository.saveIfNotKept(
            packageName = run.packageName,
            sourceFile = input.file,
            fallbackVersion = input.version,
            moveSource = input.temporary,
            forMount = run.useMount
        )
    }

    /**
     * Saves what the run was set up with for the install it built, as every install of an app keeps
     * its own. Only expert mode reads it back, so a run of simple mode leaves it as it is.
     */
    private suspend fun saveConfiguration(run: RecordedRun, build: PatchedBuild) {
        if (!run.selectedByHand || !prefs.useExpertMode.get()) return
        savedConfiguration.save(
            configurationKey = with(build.exportData) { builtConfigurationKey(run.packageName, packageName, isClone) },
            selection = run.selection,
            options = run.options,
            sources = run.sources
        )
    }

    private suspend fun recordBuild(
        run: RecordedRun,
        build: PatchedBuild,
        packageName: String,
        installType: InstallType,
        moveApk: Boolean
    ): File? = installedAppRepository.recordPatchedBuild(
        apk = build.file,
        currentPackageName = packageName,
        originalPackageName = run.packageName,
        isClone = run.producesCloneAs(packageName),
        version = build.exportData.appVersion ?: run.version,
        installType = installType,
        patchedWith = run.payload,
        moveApk = moveApk
    )

    private inline fun <T> keeping(what: String, run: RecordedRun, block: () -> T): T? =
        runCatching(block)
            .onFailure { Log.w(TAG, "Failed to keep the $what of ${run.packageName}", it) }
            .getOrNull()
}
