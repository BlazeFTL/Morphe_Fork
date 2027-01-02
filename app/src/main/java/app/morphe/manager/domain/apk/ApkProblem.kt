/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.apk

import app.morphe.manager.domain.bundles.BundledAppTarget
import app.morphe.patcher.patch.AppTarget

/** What stands in the way of patching an app, most of it found in the APK picked for it. */
sealed interface ApkProblem {
    /** A problem of the APK file itself, whatever its version, see [apkFileProblems]. */
    sealed interface OfFile : ApkProblem

    /** Every version the sources cover needs a newer Android than the device has. */
    data object NoCompatibleVersions : ApkProblem

    /** The APK is of another app, [actualPackage]. */
    data class WrongPackage(val actualPackage: String) : OfFile

    /** The APK has native code for [apkAbis] only, none of which [deviceAbis] includes. */
    data class ForeignAbi(val apkAbis: List<String>, val deviceAbis: List<String>) : OfFile

    /** The APK needs Android API level [minSdk], while the device has [deviceSdk]. */
    data class NewerAndroid(val minSdk: Int, val deviceSdk: Int) : OfFile

    /** The APK is split, where the sources want a full one. */
    data object SplitArchive : OfFile

    /**
     * The signing certificate of the APK is not one the sources declare for the app.
     *
     * @param expectedCertificates SHA-256 fingerprints the sources declare for the app.
     * @param apkCertificates SHA-256 fingerprints of the certificates the APK verifies with.
     */
    data class InvalidSignature(
        val expectedCertificates: Set<String>,
        val apkCertificates: Set<String>
    ) : OfFile {
        /**
         * No signature of the APK verifies at all. Almost always a damaged file, or one picked
         * before its download finished, which another download fixes.
         */
        val isBroken: Boolean get() = apkCertificates.isEmpty()
    }

    /**
     * The sources do not stand behind the version of the APK.
     *
     * @param compatibleVersions The versions offered instead, each under the source that names it.
     * @param isExperimental Whether the sources mark the version experimental, rather than leave it out.
     */
    data class UnsupportedVersion(
        val version: String,
        val versionCode: Long?,
        val recommendedVersion: AppTarget?,
        val compatibleVersions: List<BundledAppTarget>,
        val isExperimental: Boolean
    ) : ApkProblem {
        /** The sources name this version and refuse only this build of it. */
        val isBuildRefused: Boolean
            get() = !isExperimental && versionCode != null &&
                    compatibleVersions.any { it.target.version == version }
    }

    /** The version of the APK is experimental, which the user has the sources offer. */
    data object ExperimentalVersion : ApkProblem
}
