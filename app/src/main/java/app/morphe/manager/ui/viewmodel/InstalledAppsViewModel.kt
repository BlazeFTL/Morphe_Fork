/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.content.pm.PackageInfo
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.morphe.manager.domain.apk.InstalledApkInfo
import app.morphe.manager.domain.apk.LocalApkSources
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.apk.isSystemApp
import app.morphe.manager.util.LOG_TAG
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** An installed app entry shown in the universal-patch app picker. */
data class InstalledAppPickerItem(
    val packageName: String,
    val label: String,
    val packageInfo: PackageInfo,
    val isSystemApp: Boolean,
    val info: InstalledApkInfo
)

/** The apps on the device that can be patched with universal patches. */
class InstalledAppsViewModel(
    private val app: Application,
    private val pm: PM,
    private val localApkSources: LocalApkSources
) : ViewModel() {
    /** The apps by label, null until they are read. */
    val apps: StateFlow<List<InstalledAppPickerItem>?>
        field = MutableStateFlow<List<InstalledAppPickerItem>?>(null)

    init {
        viewModelScope.launch {
            apps.value = try {
                installedApps()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Failed to load installed apps", e)
                emptyList()
            }
        }
    }

    private suspend fun installedApps(): List<InstalledAppPickerItem> = withContext(Dispatchers.IO) {
        val candidates = pm.getInstalledPackages()
            .mapNotNull { pkgInfo ->
                if (pkgInfo.packageName == app.packageName) return@mapNotNull null
                val info = InstalledApkInfo.of(pkgInfo, pm) ?: return@mapNotNull null
                InstalledAppPickerItem(
                    packageName = pkgInfo.packageName,
                    label = with(pm) { pkgInfo.label() },
                    packageInfo = pkgInfo,
                    isSystemApp = pkgInfo.applicationInfo?.isSystemApp == true,
                    info = info
                )
            }
        // A patched build is no app to patch, it is the app's own install
        val patched = localApkSources.patchedInstalls(candidates.map { it.packageInfo })
        candidates
            .filterNot { it.packageName in patched }
            .sortedBy { it.label.lowercase() }
    }
}
