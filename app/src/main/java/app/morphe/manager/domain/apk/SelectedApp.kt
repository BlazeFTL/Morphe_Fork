/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 *
 * Original hard forked code:
 * https://github.com/Jman-Github/Universal-ReVanced-Manager/blob/597b3173a004f5a9aae54326046dd7fd4c5b7777/app/src/main/java/app/revanced/manager/ui/model/SelectedApp.kt
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.manager.domain.apk

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.io.File

/**
 * The APK or split archive a run patches, with the app it is of.
 *
 * @param temporary Whether [file] is a copy made for the run, which whoever has the run deletes.
 * @param fromInstalledDevice Whether [file] is a copy of the app as it is installed here.
 */
@Parcelize
data class SelectedApp(
    val packageName: String,
    val version: String,
    val versionCode: Long? = null,
    val file: File,
    val temporary: Boolean,
    val fromInstalledDevice: Boolean = false
) : Parcelable
