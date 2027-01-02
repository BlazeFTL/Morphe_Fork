/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.apk

import android.app.Application
import android.net.Uri
import android.os.Build
import android.util.Log
import app.morphe.manager.data.platform.Filesystem
import app.morphe.manager.domain.repository.OriginalApkRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.patcher.split.SplitApkInspector
import app.morphe.manager.patcher.split.SplitApkPreparer
import app.morphe.manager.util.LOG_TAG
import app.morphe.manager.util.UNSPECIFIED_VERSION
import app.morphe.manager.util.copyApkInto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

/** What came of reading an APK or split archive the user gave, see [RunApks.read]. */
sealed interface GivenApk {
    /**
     * An APK to patch an app from.
     *
     * @param app The app in it, with the copy made of the file.
     * @param label The name the APK gives the app, where it has one.
     * @param certificates Certificate fingerprints of the file, null where the sources declare none to
     *   check them against.
     */
    data class Usable(
        val app: SelectedApp,
        val label: String?,
        val certificates: Set<String>?
    ) : GivenApk

    /** A file no app is patched from. */
    enum class Refused : GivenApk {
        /** Nothing came from where the file is. */
        UNREADABLE,

        /** The file is neither an APK nor a split archive. */
        NOT_AN_APK,

        /** The file is a patched build, which is never patched again. */
        ALREADY_PATCHED,

        /** Copying or reading the file failed. */
        IO_ERROR
    }
}

/**
 * Gets the APK of a run ready from wherever it comes: a file the user gives, the saved original, or
 * the app installed on the device. Whether the app can be patched from it is left to the caller, see
 * [apkFileProblems].
 *
 * Copies go to [Filesystem.uiTempDir] rather than the cache directory, which Android may clear even
 * mid-patch.
 */
class RunApks(
    private val app: Application,
    private val pm: PM,
    private val filesystem: Filesystem,
    private val localApkSources: LocalApkSources,
    private val originalApkRepository: OriginalApkRepository,
    private val patchBundleRepository: PatchBundleRepository
) {
    /**
     * Copies the file at [uri] and reads it as an app. Supports both single APK and split APK
     * archives (`apkm`, `apks`, `xapk`).
     */
    suspend fun read(uri: Uri): GivenApk = try {
        copied(
            copy = { uri.copyApkInto(filesystem.uiTempDir, "temp_apk", app.contentResolver) },
            holds = { it is GivenApk.Usable }
        ) { file -> if (file == null) GivenApk.Refused.UNREADABLE else describe(file) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(LOG_TAG, "Failed to read the given APK", e)
        GivenApk.Refused.IO_ERROR
    }

    // A split archive is read through its base module, deleted after the call, so all there is to
    // read of it is read at once
    private suspend fun describe(file: File): GivenApk =
        SplitApkInspector.withRepresentativeApk(source = file, workspace = filesystem.uiTempDir) { apk ->
            val packageInfo = pm.getPackageInfo(apk)
            val identity = pm.getApkIdentity(apk, packageInfo, resolveLabel = true)
            when {
                identity == null -> {
                    Log.w(LOG_TAG, "Given file ${file.name} could not be parsed as an APK")
                    GivenApk.Refused.NOT_AN_APK
                }

                localApkSources.isPatchedApk(apk, identity.packageName) -> GivenApk.Refused.ALREADY_PATCHED

                else -> GivenApk.Usable(
                    app = SelectedApp(
                        packageName = identity.packageName,
                        version = identity.versionName?.takeUnless { it.isBlank() } ?: UNSPECIFIED_VERSION,
                        versionCode = identity.versionCode,
                        file = file,
                        temporary = true
                    ),
                    label = packageInfo?.readableLabel(app.packageManager) ?: identity.label,
                    certificates = if (
                        apkSignatureCheckable(Build.VERSION.SDK_INT, declaredSignatures(identity.packageName))
                    ) pm.getApkFileSignatureHashes(apk) else null
                )
            }
        }

    /**
     * The installed [packageName] as [apk] describes it, copied into a file of its own in
     * [directory]. Throws when it has gone from the device.
     */
    suspend fun copyInstalled(
        packageName: String,
        apk: InstalledApkInfo,
        directory: File = filesystem.uiTempDir
    ): SelectedApp = copied(
        copy = {
            directory.mkdirs()
            SplitApkPreparer.copyInstalledApp(packageName, apk.apkPath, apk.splitPaths, directory)
        }
    ) { file ->
        SelectedApp(
            packageName = packageName,
            version = apk.version,
            versionCode = apk.versionCode,
            file = file,
            temporary = true,
            fromInstalledDevice = true
        )
    }

    /**
     * The original APK saved for [packageName], marked as used, or null when its file is gone.
     * The file is the saved one itself, never deleted with the run.
     */
    suspend fun useSaved(packageName: String, apk: SavedApkInfo): SelectedApp? = withContext(Dispatchers.IO) {
        val file = File(apk.filePath)
        if (!file.exists()) return@withContext null
        originalApkRepository.markUsed(packageName)
        SelectedApp(
            packageName = packageName,
            version = apk.version,
            versionCode = apk.versionCode,
            file = file,
            temporary = false
        )
    }

    /** Certificate fingerprints of [file], read through its base module where it is a split archive. */
    suspend fun certificates(file: File): Set<String> = withContext(Dispatchers.IO) {
        SplitApkInspector.withRepresentativeApk(
            source = file,
            workspace = filesystem.uiTempDir,
            block = pm::getApkFileSignatureHashes
        )
    }

    /**
     * Has [use] make what was asked for of the file [copy] writes. Nobody else knows of that file, so it
     * is deleted unless what the caller gets [holds] it. A caller gone by then gets nothing.
     */
    private suspend fun <F : File?, T> copied(
        copy: () -> F,
        holds: (T) -> Boolean = { true },
        use: suspend (F) -> T
    ): T {
        var file: File? = null
        var isHeld = false
        try {
            return withContext(Dispatchers.IO) { use(copy().also { file = it }) }.also { isHeld = holds(it) }
        } finally {
            if (!isHeld) withContext(NonCancellable + Dispatchers.IO) { file?.delete() }
        }
    }

    private fun declaredSignatures(packageName: String) =
        patchBundleRepository.appMetadata.value[packageName]?.signatures
}
