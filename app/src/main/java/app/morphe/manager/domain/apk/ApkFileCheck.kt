/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.apk

import android.os.Build
import app.morphe.manager.patcher.patch.BundleAppMetadata
import app.morphe.patcher.apk.ApkManifest
import app.morphe.patcher.apk.SplitArchive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * What is wrong with [file], the APK or split archive to patch an app from, in the order the user is
 * asked about it. Each problem is looked for only once the one before it is collected.
 *
 * @param packageName The app [file] is of, null where that could not be read.
 * @param expectedPackage The app to patch, null where [file] settles it.
 * @param metadata What the sources declare for the app.
 * @param isSaved Whether [file] is the original kept from an earlier run.
 * @param certificates Reads the certificate fingerprints of [file], null where it does not open.
 */
internal fun apkFileProblems(
    file: File,
    packageName: String?,
    expectedPackage: String?,
    metadata: BundleAppMetadata?,
    isSaved: Boolean,
    certificates: suspend () -> Set<String>?
): Flow<ApkProblem.OfFile> = flow {
    if (packageName != null && expectedPackage != null && packageName != expectedPackage) {
        emit(ApkProblem.WrongPackage(packageName))
    }

    // Native code the device cannot run fails the install only after the whole run, so it is asked
    // about before the rest. Not refused, as the app may be meant for another device
    val foreignAbis = ApkArchitectureResolver.abisForeignToDevice(file)
    if (foreignAbis.isNotEmpty()) emit(ApkProblem.ForeignAbi(foreignAbis, Build.SUPPORTED_ABIS.toList()))

    // The same goes for a version of Android the device does not have, which a patch may still lower
    val minSdk = minSdkOf(file)
    if (minSdk != null && minSdk > Build.VERSION.SDK_INT) {
        emit(ApkProblem.NewerAndroid(minSdk, Build.VERSION.SDK_INT))
    }

    // The rest was settled when the file was picked, and the signature of a copy merged or stripped
    // since no longer verifies
    if (isSaved) return@flow

    // Ahead of the signature, which a split archive is unpacked to read
    if (metadata?.requiresFullApk == true && withContext(Dispatchers.IO) { SplitArchive.isSplitArchive(file) }) {
        emit(ApkProblem.SplitArchive)
    }

    apkSignatureProblem(Build.VERSION.SDK_INT, metadata?.signatures) { certificates() }?.let { emit(it) }
}

/** The lowest Android API level [file] runs on, null where it declares none or cannot be read. */
private suspend fun minSdkOf(file: File): Int? = withContext(Dispatchers.IO) {
    try {
        ApkManifest.of(file).minSdkVersion
    } catch (_: IOException) {
        null
    }
}

/**
 * Whether an APK of an app the sources [declared] these certificates for has anything to be
 * checked against on [sdkInt], see [apkSignatureProblem]. Only then are its certificates worth reading.
 */
internal fun apkSignatureCheckable(sdkInt: Int, declared: Set<String>?): Boolean =
    sdkInt > Build.VERSION_CODES.Q && !declared.isNullOrEmpty()

/**
 * Checks an APK against the certificates the sources [declared] for its app, reading its
 * certificate fingerprints through [hashes] only when there is something to check. Null where the
 * APK is taken as is.
 *
 * Answered permissively wherever it cannot be answered at all: [sdkInt] 29 and below cannot read
 * certificates out of an archive, an app no source declares certificates for has nothing to be
 * checked against, and null hashes mean the archive would not open, which says nothing either
 * way. Empty hashes are the opposite case: the archive opened and no signature in it verified.
 */
internal inline fun apkSignatureProblem(
    sdkInt: Int,
    declared: Set<String>?,
    hashes: () -> Set<String>?
): ApkProblem.InvalidSignature? {
    if (!apkSignatureCheckable(sdkInt, declared)) return null
    val read = hashes() ?: return null
    return if (read.any { it in declared.orEmpty() }) {
        null
    } else {
        ApkProblem.InvalidSignature(expectedCertificates = declared.orEmpty(), apkCertificates = read)
    }
}
