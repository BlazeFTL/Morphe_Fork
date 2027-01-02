/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.morphe.manager.R
import app.morphe.manager.domain.apk.AppDataResolver
import app.morphe.manager.domain.apk.AppDataSource
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.installer.InstallerManager
import app.morphe.manager.domain.installer.RootInstaller
import app.morphe.manager.domain.manager.AfterPatching
import app.morphe.manager.domain.manager.AutoUpdates
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.manager.RootPatchMode
import app.morphe.manager.domain.manager.ScheduleInterval
import app.morphe.manager.domain.repository.InstalledAppRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.repository.PatchOptionsRepository
import app.morphe.manager.domain.repository.PatchSelectionRepository
import app.morphe.manager.domain.repository.SelectionSetRepository
import app.morphe.manager.domain.repository.SelectionSetSummary
import app.morphe.manager.domain.repository.displayedOptionValues
import app.morphe.manager.domain.selection.CopyTarget
import app.morphe.manager.domain.selection.SelectionCopy
import app.morphe.manager.patcher.runtime.jvm.JvmInstallation
import app.morphe.manager.network.api.AccessTokens
import app.morphe.manager.notification.MessageAction
import app.morphe.manager.notification.UpdateNotificationDelivery
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.ui.model.SavedSelection
import app.morphe.manager.ui.model.SourcePatchEntries
import app.morphe.manager.ui.model.patchEntries
import app.morphe.manager.util.ApkDownloadHelperContract
import app.morphe.manager.util.AppCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * An app with saved patch selections or sets: its name as resolved for display, where that came
 * from, how many patches each source it has a selection from holds, by source uid, and its sets.
 *
 * @param packageName What its selections are saved under.
 * @param patchedApp The app its patches are made for, another one only where this is a clone.
 */
@Immutable
data class SelectionApp(
    val packageName: String,
    val patchedApp: String,
    val displayName: String,
    val dataSource: AppDataSource,
    val bundles: Map<Int, Int>,
    val sets: List<SelectionSetSummary>
) {
    /** What it takes from the source [bundleUid], for another selection to be copied into. */
    fun copyTarget(bundleUid: Int, sourceName: String) = CopyTarget(
        packageName = patchedApp,
        appName = displayName,
        bundleUid = bundleUid,
        sourceName = sourceName,
        configurationKey = packageName
    )
}

/** An installed APK download helper as the trust list shows it. Trust is per app, not per activity. */
@Immutable
data class ApkDownloadHelperApp(
    val packageName: String,
    val label: String,
    // Version and install source are what tell two helpers apart, null where the system has none
    val versionName: String? = null,
    val installerLabel: String? = null
)

class SettingsViewModel(
    val prefs: PreferencesManager,
    private val installerManager: InstallerManager,
    private val rootInstaller: RootInstaller,
    private val selectionRepository: PatchSelectionRepository,
    private val setRepository: SelectionSetRepository,
    private val optionsRepository: PatchOptionsRepository,
    private val patchBundleRepository: PatchBundleRepository,
    private val installedAppRepository: InstalledAppRepository,
    private val appDataResolver: AppDataResolver,
    private val pm: PM,
    tokens: AccessTokens,
    private val appContext: Context,
    private val updateDelivery: UpdateNotificationDelivery,
    jvmInstallation: JvmInstallation,
    private val messages: UserMessages,
    private val appScope: AppCoroutineScope
) : ViewModel() {
    /** Whether this device can patch in the embedded JVM at all. */
    val jvmRuntimeAvailable = jvmInstallation.isAvailable

    /** True when Google Play Services is available; FCM handles notifications on these devices. */
    val hasGms: Boolean get() = updateDelivery.hasGms

    /** True when POST_NOTIFICATIONS is granted (always true below Android 13). */
    fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    /**
     * Called when the user flips the manager prereleases switch.
     * Syncs FCM topics and triggers the update check via [onCheckUpdate].
     */
    fun toggleManagerPrereleases(onCheckUpdate: () -> Unit) = viewModelScope.launch {
        prefs.useManagerPrereleases.update(!prefs.useManagerPrereleases.get())
        updateDelivery.sync()
        onCheckUpdate()
    }

    /**
     * Called when the user flips the background notifications switch.
     * Optimistically enables and shows the permission dialog if needed; onPermissionResult reverts if denied.
     */
    fun toggleBackgroundNotifications(onShowPermissionDialog: () -> Unit) = viewModelScope.launch {
        val newValue = !prefs.backgroundUpdateNotifications.get()
        prefs.backgroundUpdateNotifications.update(newValue)
        // Delivery is set up once the permission is granted, see onNotificationPermissionResult
        if (newValue && !hasNotificationPermission()) onShowPermissionDialog() else updateDelivery.sync()
    }

    /**
     * Handles the Android runtime permission result after the rationale dialog.
     * Reverts the optimistic pref update if the user denied the permission.
     */
    fun onNotificationPermissionResult(granted: Boolean) = viewModelScope.launch {
        if (!granted) prefs.backgroundUpdateNotifications.update(false)
        updateDelivery.sync()
    }

    /** User canceled the permission rationale dialog - revert the optimistic pref. */
    fun onNotificationPermissionDismissed() = viewModelScope.launch {
        prefs.backgroundUpdateNotifications.update(false)
    }

    /** Persists the selected update check interval and reschedules the worker on non-GMS devices. */
    fun selectUpdateInterval(interval: ScheduleInterval) = viewModelScope.launch {
        prefs.updateCheckInterval.update(interval)
        updateDelivery.sync()
    }

    fun setAutoUpdates(mode: AutoUpdates) = viewModelScope.launch {
        prefs.autoUpdates.update(mode)
    }

    fun toggleShowGamesButton(current: Boolean) = viewModelScope.launch {
        prefs.showGamesButton.update(!current)
    }

    /**
     * Turns the external batch patch entry point on or off. Disabling it also forgets every
     * app that was trusted before, so re-enabling starts from a clean allowlist.
     */
    fun toggleExternalBatchPatch(current: Boolean) = viewModelScope.launch {
        val enabled = !current
        prefs.externalBatchPatchEnabled.update(enabled)
        if (!enabled) prefs.externalBatchPatchAllowlist.update(emptySet())
    }

    /** Turns Expert mode on or off. On, it brings Morphe's own file picker along, unless the user has set that one. */
    fun setExpertMode(enabled: Boolean) = viewModelScope.launch {
        prefs.useExpertMode.update(enabled)
        if (enabled && !prefs.customFilePickerUserConfigured.get()) {
            prefs.useCustomFilePicker.update(true)
        }
    }

    fun setJvmRuntime(enabled: Boolean) = viewModelScope.launch {
        prefs.useJvmRuntime.update(enabled)
    }

    /** Enables/disables native library stripping for plain APKs, and simultaneously split APK filtering for split bundles. */
    fun setStripUnusedNativeLibs(enabled: Boolean) = viewModelScope.launch {
        prefs.stripUnusedNativeLibs.update(enabled)
    }

    val accessTokens = tokens.savedTokens

    val rejectedTokenHosts = tokens.rejectedHosts

    fun setAfterPatching(action: AfterPatching) = viewModelScope.launch {
        prefs.afterPatching.update(action)
    }

    fun setNoMountOnly(enabled: Boolean) = viewModelScope.launch {
        prefs.noMountOnly.update(enabled)
    }

    fun setAutoUninstallWithShizuku(enabled: Boolean) = viewModelScope.launch {
        prefs.autoUninstallWithShizuku.update(enabled)
    }

    fun setIgnoreInstallTargetRules(enabled: Boolean) = viewModelScope.launch {
        prefs.ignoreInstallTargetRules.update(enabled)
    }

    /** Whether the device has root, which the patch mode and the rules tied to it depend on. */
    fun isDeviceRooted() = rootInstaller.isDeviceRooted()

    suspend fun isMagisk() = rootInstaller.isMagisk()

    fun setUseCustomFilePicker(enabled: Boolean) = viewModelScope.launch {
        prefs.useCustomFilePicker.update(enabled)
        prefs.customFilePickerUserConfigured.update(true)
    }

    /**
     * The APK download helpers installed on the device, one per app. Kept here rather than looked
     * up by each page that lists them, so a page coming back shows them at once instead of growing
     * a row under a scroll it restored, see [refreshApkDownloadHelpers].
     */
    val apkDownloadHelpers: StateFlow<List<ApkDownloadHelperApp>>
        field = MutableStateFlow(emptyList<ApkDownloadHelperApp>())

    /** Looks the installed helpers up again, as one may have come or gone since the last look. */
    fun refreshApkDownloadHelpers() = viewModelScope.launch {
        apkDownloadHelpers.value = withContext(Dispatchers.IO) {
            ApkDownloadHelperContract.findHelpers(appContext)
                .distinctBy { it.componentName.packageName }
                .map { helper ->
                    val packageName = helper.componentName.packageName
                    val installer = pm.getInstallerPackageName(packageName)
                    ApkDownloadHelperApp(
                        packageName = packageName,
                        label = helper.label,
                        versionName = pm.getPackageInfo(packageName)?.versionName,
                        installerLabel = installer?.let { pm.getApplicationInfo(it) }
                            ?.loadLabel(pm.application.packageManager)?.toString()
                            ?: installer
                    )
                }
        }
    }

    fun setApkDownloadHelperTrusted(packageName: String, trusted: Boolean) = viewModelScope.launch {
        val current = prefs.trustedApkDownloadHelpers.get()
        prefs.trustedApkDownloadHelpers.update(if (trusted) current + packageName else current - packageName)
    }

    fun setOpenApkDownloadHelperDirectly(enabled: Boolean) = viewModelScope.launch {
        prefs.openApkDownloadHelperDirectly.update(enabled)
    }

    fun setAutoDownloadApkHelpersInBatch(enabled: Boolean) = viewModelScope.launch {
        prefs.autoDownloadApkHelpersInBatch.update(enabled)
    }

    fun setAutoDownloadUnverifiableApkHelpers(enabled: Boolean) = viewModelScope.launch {
        prefs.autoDownloadUnverifiableApkHelpers.update(enabled)
    }

    fun setPatcherCompletionSound(enabled: Boolean) = viewModelScope.launch {
        prefs.patcherCompletionSound.update(enabled)
    }

    fun setPatcherSuccessSoundUri(uri: String) = viewModelScope.launch {
        prefs.patcherSuccessSoundUri.update(uri)
    }

    fun setPatcherErrorSoundUri(uri: String) = viewModelScope.launch {
        prefs.patcherErrorSoundUri.update(uri)
    }

    /** Asks for root access when [token] installs with root, then saves it. */
    fun confirmInstallerSelection(token: InstallerManager.Token) =
        viewModelScope.launch(Dispatchers.IO) {
            if (token.usesRoot) runCatching { rootInstaller.hasRootAccess() }
            installerManager.updatePreferredToken(token)
        }

    /** Asks for root access when [mode] can mount, then saves it. */
    fun setRootPatchMode(mode: RootPatchMode) = viewModelScope.launch(Dispatchers.IO) {
        if (mode != RootPatchMode.STANDARD) runCatching { rootInstaller.hasRootAccess() }
        prefs.rootPatchMode.update(mode)
    }

    /**
     * The installers to pick from, the preferred one always among them, and empty until first
     * read. Followed only while something shows them.
     */
    val installerEntries: StateFlow<List<InstallerManager.Entry>> = installerManager.preferredEntries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), installerManager.knownEntries.orEmpty())

    init {
        // Read once ahead of the page listing them, so it opens with its list rather than
        // growing one a moment later
        viewModelScope.launch { installerEntries.first { it.isNotEmpty() } }
    }

    /**
     * The preferred installer as its settings row shows it. Read on first use rather than left
     * empty until then, as a row that fills in a moment later would shift the ones under it.
     */
    val preferredInstallerEntry: StateFlow<InstallerManager.Entry> by lazy {
        installerManager.preferredEntry.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            installerManager.describeEntry(installerManager.getPreferredToken())
        )
    }

    fun parseInstallerToken(preference: String): InstallerManager.Token =
        installerManager.parseToken(preference)

    /** Summary flow: packageName → (bundleUid → patchCount) */
    val selectionsSummary: StateFlow<Map<String, Map<Int, Int>>> =
        selectionRepository.getSelectionsSummaryFlow()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Every set kept for any app. */
    val selectionSets: StateFlow<List<SelectionSetSummary>> =
        setRepository.summaries.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * The apps with saved selections or sets, each with its name resolved and in name order, emitted
     * once every name of a summary is in, so a list of them opens already in its order. Cold, so the
     * names are resolved for whoever collects it now rather than kept from an earlier look.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun selectionApps(): Flow<List<SelectionApp>> =
        combine(selectionRepository.getSelectionsSummaryFlow(), setRepository.summaries, ::Pair)
            .mapLatest { [summary, sets] ->
                val setsByPackage = sets.groupBy { it.packageName }
                coroutineScope {
                    (summary.keys + setsByPackage.keys).map { packageName ->
                        async {
                            val data = appDataResolver.resolveAppData(packageName)
                            SelectionApp(
                                packageName = packageName,
                                patchedApp = installedAppRepository.patchedAppOf(packageName),
                                displayName = data.displayName,
                                dataSource = data.source,
                                bundles = summary[packageName].orEmpty(),
                                sets = setsByPackage[packageName].orEmpty()
                            )
                        }
                    }.awaitAll()
                }.sortedBy { it.displayName.lowercase(Locale.ROOT) }
            }
            .flowOn(Dispatchers.IO)

    fun deleteSet(set: SelectionSetSummary) = viewModelScope.launch {
        setRepository.delete(set.uid)
        messages.show(R.string.selection_set_deleted, set.name)
    }

    /** Names [set] [name], in place of any other set of its app under that name. */
    fun renameSet(set: SelectionSetSummary, name: String) = viewModelScope.launch {
        setRepository.rename(set, name)
        messages.show(R.string.selection_set_renamed, name)
    }

    /** Bundle uid → bundle name */
    val bundleNames: StateFlow<Map<Int, String>> =
        patchBundleRepository.sources
            .map { bundles -> bundles.associate { it.uid to it.name } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    // The apps left out of a source survive every reset here: they shape the home screen, and have
    // pages of their own to change them on
    fun resetAllSelections() = viewModelScope.launch(Dispatchers.IO) {
        selectionRepository.reset()
        optionsRepository.reset()
    }

    fun resetSelectionsForPackages(packageNames: Collection<String>) = viewModelScope.launch(Dispatchers.IO) {
        packageNames.forEach { packageName ->
            selectionRepository.resetSelectionForPackage(packageName)
            optionsRepository.resetOptionsForPackage(packageName)
        }
    }

    fun resetSelectionsForPackageBundle(packageName: String, bundleUid: Int) =
        viewModelScope.launch(Dispatchers.IO) {
            selectionRepository.resetSelectionForPackageAndBundle(packageName, bundleUid)
            optionsRepository.resetOptionsForPackageAndBundle(packageName, bundleUid)
        }

    /** Counts total options across all packages (used by the "reset all" confirmation dialog). */
    suspend fun loadTotalOptionsCount(): Int = withContext(Dispatchers.IO) {
        val packages = optionsRepository.getPackagesWithSavedOptions().first()
        packages.sumOf { optionsRepository.getOptionsCountForPackage(it) }
    }

    /** Loads the options count for a specific package+bundle (used by bundle confirmation dialog). */
    suspend fun loadOptionsCountForBundle(packageName: String, bundleUid: Int): Int =
        withContext(Dispatchers.IO) {
            optionsRepository.getOptionsCountForBundle(packageName, bundleUid)
        }

    /** What [selection] holds, source by source, those it holds nothing from left out. */
    suspend fun loadSavedPatches(selection: SavedSelection): List<SourcePatchEntries> = withContext(Dispatchers.IO) {
        when (selection) {
            is SavedSelection.Source -> listOfNotNull(
                savedPatches(
                    packageName = selection.packageName,
                    bundleUid = selection.bundleUid,
                    patchList = selectionRepository.exportForPackageAndBundle(selection.packageName, selection.bundleUid),
                    rawOptions = optionsRepository.exportOptionsForBundle(selection.packageName, selection.bundleUid)
                )
            )

            is SavedSelection.Set -> setRepository.stored(selection.uid)?.let { stored ->
                (stored.patches.keys + stored.options.keys).mapNotNull { bundleUid ->
                    savedPatches(
                        packageName = stored.packageName,
                        bundleUid = bundleUid,
                        patchList = stored.patches[bundleUid].orEmpty(),
                        rawOptions = stored.options[bundleUid].orEmpty()
                    )
                }
            }.orEmpty()
        }
    }

    /**
     * [patchList] and [rawOptions] saved from [bundleUid], named as the bundle names them today,
     * or null where both are empty.
     */
    private suspend fun savedPatches(
        packageName: String,
        bundleUid: Int,
        patchList: List<String>,
        rawOptions: Map<String, Map<String, String>>
    ): SourcePatchEntries? {
        // Options outlive their patch being deselected, so those are listed too, dimmed as not in effect
        val keys = (patchList + rawOptions.keys).distinct()
        if (keys.isEmpty()) return null
        val selected = patchList.toSet()
        val snapshot = patchBundleRepository.awaitSnapshot()
        val patchInfos = snapshot.patchesFor(installedAppRepository.patchedAppOf(packageName), bundleUid)
        val source = snapshot.sources.find { it.uid == bundleUid }
        return SourcePatchEntries(
            uid = bundleUid,
            name = source?.name
                ?: appContext.getString(R.string.settings_system_patch_selection_source_format, bundleUid.toString()),
            patchCount = patchList.size,
            entries = patchEntries(
                keys = keys,
                options = rawOptions.displayedOptionValues(),
                displayName = { patchInfos[it]?.displayName },
                dimmed = { it !in selected }
            )
        )
    }

    /** Replaces the saved selection [copy] goes into, and its options, with what the copy brings. */
    fun copySelection(copy: SelectionCopy) = viewModelScope.launch {
        val key = copy.into.configurationKey
        val uid = copy.into.bundleUid
        val formerPatches = selectionRepository.exportForPackageAndBundle(key, uid)
        val formerOptions = optionsRepository.exportOptionsForBundle(key, uid)
        selectionRepository.importForPackageAndBundle(key, uid, copy.patches.toList())
        // Written even when empty, which clears the former options along with the selection
        optionsRepository.saveOptions(key, mapOf(uid to copy.options))

        val undo = MessageAction(R.string.undo) {
            // The message can outlive the page, which ends the scope of this model
            appScope.launch {
                selectionRepository.importForPackageAndBundle(key, uid, formerPatches)
                optionsRepository.importOptionsForBundle(key, uid, formerOptions)
            }
        }
        messages.showCount(R.plurals.expert_mode_copy_from_bundle_done, copy.patches.size, undo)
    }
}
