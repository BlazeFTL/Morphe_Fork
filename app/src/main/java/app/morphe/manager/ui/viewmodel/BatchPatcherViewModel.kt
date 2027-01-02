/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.SavedStateHandleSaveableApi
import androidx.lifecycle.viewmodel.compose.saveable
import app.morphe.manager.R
import app.morphe.manager.domain.apk.DownloadedApkFinder
import app.morphe.manager.domain.apk.GivenApk
import app.morphe.manager.domain.apk.InstalledApkInfo
import app.morphe.manager.domain.apk.LocalApkSources
import app.morphe.manager.domain.apk.RunApks
import app.morphe.manager.domain.apk.SavedApkInfo
import app.morphe.manager.domain.batch.*
import app.morphe.manager.domain.bundles.AppVersionCatalog
import app.morphe.manager.domain.bundles.BundledAppTarget
import app.morphe.manager.domain.bundles.patchableBy
import app.morphe.manager.domain.bundles.recommendedEntry
import app.morphe.manager.domain.installer.RootInstaller
import app.morphe.manager.domain.manager.DownloadUrlResolver
import app.morphe.manager.domain.manager.HomeAppButtonPreferences
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.InstalledAppRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.repository.SelectionSetRepository
import app.morphe.manager.domain.repository.SourceMuteRepository
import app.morphe.manager.domain.selection.PatchChanges
import app.morphe.manager.domain.selection.PatchTarget
import app.morphe.manager.domain.selection.SavedPatchConfiguration
import app.morphe.manager.domain.worker.PatcherWorker
import app.morphe.manager.domain.worker.WorkerRepository
import app.morphe.manager.notification.UpdateNotificationDelivery
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.patcher.patch.*
import app.morphe.manager.ui.model.ApkRequest
import app.morphe.manager.ui.model.DownloadedApkLookup
import app.morphe.manager.ui.model.PatchedApp
import app.morphe.manager.ui.model.PostPatchPrompts
import app.morphe.manager.ui.model.SourceQuestion
import app.morphe.manager.ui.model.createApkDownloadHelperRequest
import app.morphe.manager.ui.model.helperSignatureCheckAvailable
import app.morphe.manager.ui.model.message
import app.morphe.manager.ui.model.navigation.Screen
import app.morphe.patcher.patch.compareVersions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Screen-level wrapper around [BatchPatchCoordinator].
 *
 * The run itself lives in the coordinator on the application scope, so leaving and reopening
 * the batch screen keeps a queue going. This ViewModel only owns screen state, such as which
 * of the apps is being set up on the screens over it.
 *
 * @param queue The screen it belongs to, which the steps of setting an app up open over.
 * @param guard Asks what stands against patching before the queue is planned.
 */
@OptIn(SavedStateHandleSaveableApi::class)
class BatchPatcherViewModel(
    private val navigator: Navigator,
    private val queue: Screen.BatchPatcher,
    savedState: SavedStateHandle,
    private val app: Application,
    private val messages: UserMessages,
    val guard: RunGuard,
    private val runApks: RunApks,
    private val coordinator: BatchPatchCoordinator,
    private val workerRepository: WorkerRepository,
    private val installedAppRepository: InstalledAppRepository,
    private val patchBundleRepository: PatchBundleRepository,
    private val savedConfiguration: SavedPatchConfiguration,
    private val sourceMuteRepository: SourceMuteRepository,
    private val downloadUrlResolver: DownloadUrlResolver,
    private val versionCatalog: AppVersionCatalog,
    private val localApkSources: LocalApkSources,
    private val prefs: PreferencesManager,
    private val homeAppButtonPrefs: HomeAppButtonPreferences,
    updateDelivery: UpdateNotificationDelivery,
    downloadedApkFinder: DownloadedApkFinder,
    rootInstaller: RootInstaller,
    private val selectionSetRepository: SelectionSetRepository
) : ViewModel(), RunSetup {
    val state = coordinator.state

    /** Whether the screen of the queue is still open, rather than on its way out. */
    val isOpen by derivedStateOf { queue in navigator.screens }

    private val steps = RunSteps(navigator, queue, onLeft = ::endSetup)

    // The app being set up through the steps open, null while none are
    private var setUpItem: BatchPatchItem? = null

    /** Settings the queue screen reads, edited elsewhere. */
    val useExpertMode = prefs.useExpertMode
    val autoDownloadApkHelpers = prefs.autoDownloadApkHelpersInBatch

    /** Notification and tour prompts raised once the queue installs or saves an app. */
    val postPatchPrompts = PostPatchPrompts(prefs, updateDelivery, viewModelScope)

    /**
     * Whether the queue is the one this screen was opened for, kept when the system restores the screen.
     * Until then it may still be that of an earlier screen.
     */
    var isPlanned by savedState.saveable { mutableStateOf(false) }
        private set

    /**
     * Adds the apps the screen was opened with to the queue being prepared, unless the [guard] has the
     * user turn that down. A run that has an outcome is kept for its own apps, and replaced for any
     * others. A screen the system brought back keeps any run, as retrying one leaves it fewer apps than
     * the screen was opened with.
     */
    private suspend fun plan() {
        // Two cards can stand for the same install, such as a mount and a renamed build of one
        // app, and the queue lists each install once
        val targets = queue.targets.distinctBy { it.id }
        val current = coordinator.current()
        val isKept = when (current?.phase) {
            BatchPhase.RUNNING -> true
            BatchPhase.FINISHED -> isPlanned || (current.hasOutcome && current.targets == targets)
            else -> false
        }
        if (isKept) {
            isPlanned = true
            return
        }

        suspend fun enqueue() {
            isPlanned = true
            if (current?.phase == BatchPhase.FINISHED) coordinator.clear()
            coordinator.enqueue(targets)
        }
        if (isPlanned) enqueue() else if (!guard.pass(start = ::enqueue)) navigator.closeAll { it == queue }
    }

    /**
     * What is known of the APK of one queued app: which versions the sources cover, and what is
     * already on the device to patch from.
     */
    private data class ApkChoice(
        val item: BatchPatchItem,
        override val compatibleVersions: List<BundledAppTarget>,
        override val savedApk: SavedApkInfo?,
        override val installedApk: InstalledApkInfo?,
        override val installedVersion: String?,
        val hasStockInstall: Boolean,
        val recommended: BundledAppTarget?,
        override val selectedVersion: BundledAppTarget?,
        override val hiddenSources: Int,
        override val downloadUrl: String? = null
    ) : ApkRequest {
        override val packageName get() = item.packageName
        override val appName get() = item.appName
        override val recommendedVersion get() = recommended?.target
        override val lacksMountTarget get() = item.useMount && !hasStockInstall
    }

    private var apkChoice: ApkChoice? by mutableStateOf(null)

    override val apkRequest: ApkRequest? get() = apkChoice

    /**
     * Shows where the APK of [item] comes from, asking simple mode which source to patch from first
     * the way the single-app flow does: the source settles which versions are worth looking for.
     */
    fun beginApkChoice(item: BatchPatchItem) {
        takeOver(item)
        viewModelScope.launch {
            if (!prefs.useExpertMode.get()) {
                val choices = withContext(Dispatchers.IO) {
                    patchBundleRepository.simpleSourceChoices(item.packageName)
                }
                if (choices.size > 1) {
                    sourceQuestion = SourceQuestion(
                        packageName = item.packageName,
                        appName = item.appName,
                        choices = choices,
                        versions = versionCatalog.loadedCompatibleVersions()[item.packageName].orEmpty(),
                        picked = item.chosenBundleUid
                    )
                    advanceTo(Screen.SourceChoice(queue))
                    return@launch
                }
            }
            showApkChoice(item, item.chosenBundleUid)
        }
    }

    /** Leaves [item] to the user, so the automatic pass does not ask for it again. */
    private fun takeOver(item: BatchPatchItem) {
        autoDownloadTried += item.id
        autoDownload = null
        setUpItem = item
    }

    /** Opens [step] in place of those the app went through so far. */
    private fun advanceTo(step: Screen.RunStep) = steps.advanceTo(step, origin = queue)

    /** Ends the setup of an app, once it is done or the user has gone back to the queue. */
    private fun endSetup() {
        setUpItem = null
        sourceQuestion = null
        apkChoice = null
        patchChoice = null
        downloadRedirectJob?.cancel()
        downloadedApk.clear()
        steps.closeAll()
    }

    /**
     * Shows where the APK of [item] comes from, covering the versions of [bundleUid] alone when given.
     * Looking into the APKs on hand can take a while for an installed app, which is checked for
     * being the stock one, so the screen says it is busy meanwhile.
     */
    private suspend fun showApkChoice(item: BatchPatchItem, bundleUid: Int?) = apkWork.during {
        val allCompatible = versionCatalog.loadedCompatibleVersions()[item.packageName].orEmpty()
        val compatible = allCompatible.filter { it.bundleUid == bundleUid }.ifEmpty { allCompatible }
        // The version the newer version badge and the automatic pass name, out of every one shown
        val recommended = item.patchSourceTargets(compatible).recommendedEntry()
        val expertMode = prefs.useExpertMode.get()
        val device = withContext(Dispatchers.IO) {
            localApkSources.installed(item.packageName)
        }
        apkChoice = ApkChoice(
            item = item,
            compatibleVersions = compatible,
            savedApk = withContext(Dispatchers.IO) { localApkSources.saved(item.packageName) },
            // The installed source is an expert-mode offer, and only for a version the
            // patches target: the two conditions the single-app flow puts on the button
            installedApk = device.apk.takeIf { expertMode }.patchableBy(compatible),
            installedVersion = device.version,
            hasStockInstall = device.hasStockInstall,
            recommended = recommended,
            selectedVersion = recommended,
            hiddenSources = patchBundleRepository.hiddenSourceCount(item.packageName)
        )
        advanceTo(Screen.ApkSource(queue))
    }

    override fun selectVersion(version: BundledAppTarget) {
        apkChoice = apkChoice?.copy(selectedVersion = version)
    }

    override fun useSavedApk() = useApkOnHand(preferInstalled = false)

    override fun useInstalledApk() = useApkOnHand(preferInstalled = true)

    /**
     * Keeps the APK already on hand, re-resolving in case the user switched between the two. The
     * steps stay open until the answer is in, so the editor it may lead to takes over from them.
     */
    private fun useApkOnHand(preferInstalled: Boolean) {
        val item = setUpItem ?: return
        val resolution = coordinator.useSource(item.id, preferInstalled)
        viewModelScope.launch { settleGivenApk(item.id, resolution) }
    }

    /** The source version the APK is searched at, which names the build and form factor the patches need. */
    private fun searchTarget(item: BatchPatchItem, version: String?, compatible: List<BundledAppTarget>) =
        compatible.firstOrNull {
            it.target.version == version && (item.chosenBundleUid == null || it.bundleUid == item.chosenBundleUid)
        }

    // The redirect being resolved, given up for the next one when the user comes back for another version
    private var downloadRedirectJob: Job? = null

    /**
     * The unfollowed search URL is published first and replaced once the redirect resolves,
     * which is what tells the screen the destination is not known yet.
     */
    override fun openDownload() {
        val choice = apkChoice ?: return
        val item = choice.item
        val version = choice.requestedVersion
        val target = searchTarget(item, version, choice.compatibleVersions)
        apkChoice = choice.copy(downloadUrl = downloadUrlResolver.apiSearchUrl(item.packageName, version, target))
        // A helper starting on its own could keep bringing the same wrong APK
        steps.open(Screen.ApkDownload(queue, opensHelper = !item.hasWrongApk))

        downloadRedirectJob?.cancel()
        downloadRedirectJob = viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                val uids = item.chosenBundleUid?.let(::listOf) ?: item.bundles.map { it.uid }
                val patchSources = patchBundleRepository.patchSourceHeaders(item.packageName, uids)
                downloadUrlResolver.resolve(item.packageName, version, patchSources, target)
            }
            apkChoice = apkChoice?.copy(downloadUrl = resolved)
        }
    }

    /**
     * An APK the queue asks a helper for on its own. It has no screen of its own and is dropped by
     * [stopAutoDownload] rather than left waiting.
     *
     * @param launched True once it was handed to a helper.
     */
    data class AutoDownloadRequest(
        val item: BatchPatchItem,
        val version: String?,
        val compatible: List<BundledAppTarget>,
        val launched: Boolean = false
    )

    var autoDownload: AutoDownloadRequest? by mutableStateOf(null)
        private set

    /** A queued app the automatic pass would fetch an APK for, with the versions it may ask for. */
    private data class AutoDownloadCandidate(
        val item: BatchPatchItem,
        val newest: BundledAppTarget?,
        val compatible: List<BundledAppTarget>
    )

    /** What the automatic pass does next, worked out from the state of the screen. */
    private sealed interface AutoDownloadStep {
        data object Wait : AutoDownloadStep
        data object StartQueue : AutoDownloadStep
        data class Request(val candidate: AutoDownloadCandidate) : AutoDownloadStep
    }

    /** Queued apps the pass would fetch an APK for, in queue order, null until the catalog is read. */
    private var autoDownloadCandidates: List<AutoDownloadCandidate>? by mutableStateOf(null)

    /** Why the pass leaves each app it cannot fetch for, by item id, see [autoDownloadSkip]. */
    private var autoDownloadSkips by mutableStateOf(emptyMap<String, AutoDownload>())

    private var autoDownloadEnabled by mutableStateOf(false)

    /** Apps the pass already asked for or the user took over, so one download cannot repeat. */
    private var autoDownloadTried by mutableStateOf(emptySet<String>())

    /** True once the pass was stopped, until another queue is planned. */
    private var autoDownloadStopped by mutableStateOf(false)

    /** Whether a trusted helper can take an automatic request, null while helpers are looked up. */
    private var autoHelperAvailable: Boolean? by mutableStateOf(null)

    /** True while a Start press waits on the automatic downloads before the queue begins. */
    var autoStartPending by mutableStateOf(false)
        private set

    /** Whether Start goes through the automatic downloads at all. */
    private val autoDownloadRuns: Boolean
        get() = autoDownloadEnabled && autoHelperAvailable == true && !autoDownloadStopped

    /** Ids of the apps the pass is still to fetch an APK for. */
    private val pendingAutoDownloads: Set<String>
        get() = if (!autoDownloadRuns) emptySet() else autoDownloadCandidates.orEmpty()
            .mapNotNullTo(mutableSetOf()) { it.item.id.takeUnless { id -> id in autoDownloadTried } }

    private val hasAutoDownloadWork: Boolean
        get() = pendingAutoDownloads.isNotEmpty()

    /** Apps Start would leave behind, as nothing they could be patched from is on hand or on its way. */
    fun leftOut(current: BatchRunState): List<BatchPatchItem> {
        val pending = pendingAutoDownloads
        return current.items.filter { it.state.needsAttention && it.id !in pending }
    }

    /** Why the pass will not fetch an APK for [item], null where it will or there is nothing to say. */
    internal fun autoDownloadSkip(item: BatchPatchItem): AutoDownload? =
        autoDownloadSkips[item.id]?.takeIf { autoDownloadRuns }

    /** Whether Start has anything to do: apps ready to patch, or apps the pass can fetch an APK for. */
    fun canStart(current: BatchRunState): Boolean =
        current.phase == BatchPhase.PREFLIGHT && !autoStartPending &&
                (current.runnable.isNotEmpty() || hasAutoDownloadWork)

    /** Takes what the screen found out about the trusted helpers, null while it is still looking. */
    fun updateAutoHelperAvailability(available: Boolean?) {
        autoHelperAvailable = available
    }

    private fun nextAutoDownloadStep(): AutoDownloadStep {
        if (!autoStartPending) return AutoDownloadStep.Wait
        // A helper is an activity of its own, so the next app is asked for only once nothing
        // else holds the screen
        if (autoDownload != null || isProcessingApk || navigator.screens.last() != queue) return AutoDownloadStep.Wait
        if (!autoDownloadEnabled || autoDownloadStopped || autoHelperAvailable == false) {
            return AutoDownloadStep.StartQueue
        }
        val candidates = autoDownloadCandidates
        if (autoHelperAvailable == null || candidates == null) return AutoDownloadStep.Wait
        val next = candidates.firstOrNull { it.item.id !in autoDownloadTried }
            ?: return AutoDownloadStep.StartQueue
        return AutoDownloadStep.Request(next)
    }

    private fun requestAutoDownload(candidate: AutoDownloadCandidate) {
        autoDownloadTried += candidate.item.id
        autoDownload = AutoDownloadRequest(
            item = candidate.item,
            version = candidate.newest?.target?.version,
            compatible = candidate.compatible
        )
    }

    /** Marks the automatic request as handed to a helper, so coming back cannot start it twice. */
    fun onAutoDownloadLaunched() {
        autoDownload = autoDownload?.copy(launched = true)
    }

    /** Drops an automatic request the screen could not hand to a helper, leaving the app for the user. */
    fun cancelAutoDownload() {
        autoDownload = null
    }

    /** Ends the pass, leaving every app still waiting for a download to the user. */
    fun stopAutoDownload() {
        if (!autoStartPending && autoDownload == null) return
        cancelAutoDownload()
        autoStartPending = false
        autoDownloadStopped = true
        messages.show(R.string.batch_patch_auto_download_stopped)
    }

    override fun onHelperDismissed() {
        if (autoDownload != null) stopAutoDownload()
    }

    override val downloadedApk = DownloadedApkLookup(downloadedApkFinder) { apk ->
        useApk(Uri.fromFile(apk.file))
    }

    /**
     * Hands the download page to the browser or the clipboard and leaves a step behind that waits
     * for the file.
     *
     * The file picker deliberately waits there for a tap rather than opening straight away:
     * the browser is coming to the front at this moment, and Android does not let a
     * backgrounded app reliably start anything on top of it.
     */
    override fun leaveForDownload(handOff: (url: String) -> Boolean) {
        val choice = apkChoice ?: return
        val url = choice.downloadUrl ?: return
        if (handOff(url)) {
            downloadedApk.expect(choice.item.packageName)
            steps.open(Screen.ApkFile(queue))
        } else {
            messages.show(R.string.sources_management_failed_to_open_url)
        }
    }

    /** What a helper is asked for: the APK the automatic pass needs, or the one being set up. */
    private val helperRequest: AutoDownloadRequest?
        get() = autoDownload ?: apkChoice?.let { AutoDownloadRequest(it.item, it.requestedVersion, it.compatibleVersions) }

    override val helperSignatureCheckAvailable: Boolean
        get() = helperRequest?.let {
            helperSignatureCheckAvailable(patchBundleRepository.appMetadata.value[it.item.packageName])
        } == true

    /** Build the request for an APK download helper, describing the original APK of the queued app. */
    override fun createApkDownloadHelperIntent(component: ComponentName): Intent? {
        val search = helperRequest ?: return null
        val packageName = search.item.packageName

        return createApkDownloadHelperRequest(
            component = component,
            callerPackage = app.packageName,
            packageName = packageName,
            appName = search.item.appName,
            versionName = search.version,
            compatible = search.compatible,
            metadata = patchBundleRepository.appMetadata.value[packageName],
            stockInstallRequired = search.item.useMount &&
                    search.item.source !is BatchApkSource.Installed,
            webSearchUrl = downloadUrlResolver.apiSearchUrl(
                packageName,
                search.version,
                searchTarget(search.item, search.version, search.compatible)
            ),
            fallbackWebUrl = downloadUrlResolver.webSearchUrl(packageName, search.version)
        )
    }

    /**
     * Takes the archive a helper downloaded for the queued app, which then goes through the same
     * package, version and signature checks an attached file does.
     */
    override fun onHelperApkReceived(uri: Uri) {
        val automatic = autoDownload ?: return useApk(uri)
        autoDownload = null
        attachApk(automatic.item.id, uri, fetched = true)
    }

    override fun onHelperInstalledAppChosen(packageName: String) {
        val item = helperRequest?.item ?: return
        if (packageName != item.packageName) {
            // The helper answered about an app the queue never asked to patch
            messages.show(R.string.home_apk_helper_wrong_package)
            onHelperDismissed()
            return
        }

        autoDownload = null
        // Re-resolved rather than taken on the helper's word: an installed app is only accepted
        // while it still looks like the stock one, see BatchPlanResolver
        val resolution = coordinator.useSource(item.id, preferInstalled = true)
        viewModelScope.launch { settleGivenApk(item.id, resolution) }
    }

    private val apkWork = BusyCount()

    /**
     * True while the APKs on hand for a queued app are looked into, or one given to it is read and
     * the app resolved against it.
     */
    val isProcessingApk: Boolean get() = apkWork.isBusy

    /**
     * Waits for [itemId] to be resolved against the APK just given to it. When none of its
     * patches is selected, the editor opens next, as the single-app flow opens the selection after
     * the APK, so the app is not left for the user to find the editor for. Otherwise, the steps
     * are closed, having waited for the answer.
     *
     * @param confirm whether the user chose the APK, which is then confirmed with a message.
     */
    private suspend fun settleGivenApk(itemId: String, resolution: Job?, confirm: Boolean = true) = apkWork.during {
        resolution?.join()
        // Another APK given to the app meanwhile settles all this itself
        if (resolution?.isCancelled == true) return@during
        val item = state.value?.items?.firstOrNull { it.id == itemId }?.takeIf { resolution != null }
        // The card changes little for an APK of the version it already had, so the choice is confirmed
        if (confirm && item?.source != null) messages.show(R.string.batch_patch_apk_selected)
        if (item?.state == BatchItemState.NO_SELECTION && item.source != null) {
            openEdit(item)
        } else if (setUpItem?.id == itemId) {
            endSetup()
        }
    }

    override var patchChoice: PatchSelectionEditor? by mutableStateOf(null)
        private set

    /**
     * Opens the editor for [item], scoping the patch list to the exact APK version the queue
     * resolved so the user never sees patches that could not run against it anyway.
     */
    fun beginEdit(item: BatchPatchItem) {
        takeOver(item)
        viewModelScope.launch { openEdit(item) }
    }

    private suspend fun openEdit(item: BatchPatchItem) {
        val source = item.source ?: return
        val bundles = patchBundleRepository
            .offeredBundleInfo(item.packageName, source.version, source.versionCode) { source.formFactor() }
            .filter { it.enabled }
        val changes = if (prefs.useExpertMode.get()) {
            savedConfiguration.changes(item.configurationKey, bundles, item.forceVersionMismatch)
        } else {
            null
        }

        setUpItem = item
        patchChoice = PatchSelectionEditor(
            scope = viewModelScope,
            messages = messages,
            setRepository = selectionSetRepository,
            packageName = item.packageName,
            appName = item.appName,
            configurationKey = item.configurationKey,
            allBundles = bundles,
            savedSelection = item.selection,
            savedOptions = item.options,
            // What was picked in the queue is there to go back to before any run saved it
            isFirstRun = changes == null && !item.selectionEdited,
            changes = changes ?: PatchChanges(),
            // Same rule the plan was resolved with, see BatchPlanResolver
            allowIncompatible = item.forceVersionMismatch,
            // The plan was resolved against this app's install target and APK, so the editor has to
            // lock patches by the same rules the run will be executed with
            target = PatchTarget(
                installerType = installerTypeFor(item.useMount),
                apkArchitecture = source.apkArchitecture(),
                ignoresRules = false
            )
        )
        advanceTo(Screen.PatchChoice(queue))
    }

    override var sourceQuestion: SourceQuestion? by mutableStateOf(null)
        private set

    /**
     * Patches the app from [bundleUid] and moves on to its APK. [rememberChoice] keeps the app
     * from the other sources the same way the single-app question does. The question stays up
     * until the APK one takes over from it.
     */
    override fun chooseSource(bundleUid: Int, rememberChoice: Boolean) {
        val item = setUpItem ?: return
        val question = sourceQuestion ?: return
        coordinator.chooseSource(item.id, bundleUid)
        viewModelScope.launch {
            if (rememberChoice) {
                val offered = question.choices.mapTo(mutableSetOf()) { [bundle, _] -> bundle.uid }
                sourceMuteRepository.keepOnly(item.packageName, bundleUid, offered)
            }
            showApkChoice(item, bundleUid)
        }
    }

    override fun confirmPatches() {
        val item = setUpItem ?: return
        val choice = patchChoice ?: return
        coordinator.updateSelection(item.id, choice.selection, choice.options, choice.patchesMissingOptions)
        endSetup()
    }

    override fun useApk(uri: Uri?) {
        val item = setUpItem ?: return
        if (uri != null) attachApk(item.id, uri, fetched = false)
    }

    /**
     * Gives [itemId] the APK at [uri]. A file no app is patched from leaves it with what it had. One
     * [fetched] by the automatic pass is also dropped where it leaves nothing to patch, see
     * [BatchPatchCoordinator.attachFetchedApk].
     */
    private fun attachApk(itemId: String, uri: Uri, fetched: Boolean) {
        viewModelScope.launch {
            apkWork.during {
                val apk = when (val given = runApks.read(uri)) {
                    is GivenApk.Refused -> {
                        messages.show(given.message)
                        return@during
                    }

                    is GivenApk.Usable -> BatchApkSource.UserFile(
                        file = given.app.file,
                        version = given.app.version,
                        versionCode = given.app.versionCode,
                        packageName = given.app.packageName,
                        certificates = given.certificates
                    )
                }
                if (!fetched) {
                    settleGivenApk(itemId, coordinator.attachApk(itemId, apk))
                    return@during
                }
                val resolution = coordinator.attachFetchedApk(itemId, apk)
                resolution?.join()
                val item = state.value?.items?.firstOrNull { it.id == itemId }
                if (resolution?.isCancelled == false && (item?.source as? BatchApkSource.UserFile)?.file != apk.file) {
                    // The automatic pass moves on through the queue, so the message names its app
                    messages.show(R.string.batch_patch_auto_download_kept, item?.appName.orEmpty())
                } else {
                    // Nobody chose this APK, the card updating is all the pass needs to show
                    settleGivenApk(itemId, resolution, confirm = false)
                }
            }
        }
    }

    fun toggleExcluded(itemId: String) = coordinator.toggleExcluded(itemId)

    /** Whether the device can mount builds, which is when the install target is worth asking about. */
    val canMount = rootInstaller.isDeviceRooted()

    fun setInstallTarget(itemId: String, useMount: Boolean) = coordinator.setInstallTarget(itemId, useMount)

    /**
     * Has [item] patched despite the warning on its card. Confirmed with a message because the card
     * only drops its notice, which does not say what was just taken on. An app with another warning
     * to answer is not queued yet, so its card speaks for itself.
     */
    fun accept(item: BatchPatchItem) {
        val resolution = coordinator.accept(item.id, item.state) ?: return
        viewModelScope.launch {
            resolution.join()
            if (state.value?.items?.firstOrNull { it.id == item.id }?.state != BatchItemState.READY) return@launch
            messages.show(
                when (item.state) {
                    BatchItemState.FOREIGN_ABI -> R.string.batch_patch_accept_foreign_abi_done
                    BatchItemState.NEWER_ANDROID -> R.string.batch_patch_accept_newer_android_done
                    BatchItemState.UNVERIFIED_SIGNATURE -> R.string.batch_patch_accept_signature_done
                    else -> R.string.batch_patch_force_version_done
                }
            )
        }
    }

    /** Opens the page on the update of this app that a source of [item] waits for. */
    fun showManagerUpdate(item: BatchPatchItem) {
        val source = item.outdatedFor ?: return
        navigator.open(Screen.ManagerOutdated(source.uid, source.name, source.missingPatcher.orEmpty()))
    }

    /** Deselects what [item] has picked for other versions of the app, as the editor would. */
    fun deselectOtherVersions(item: BatchPatchItem) =
        coordinator.updateSelection(item.id, item.selectionForVersion(), item.options, item.patchesMissingOptions)

    fun setPolicy(policy: BatchInstallPolicy) = coordinator.setPolicy(policy)

    fun markAutoInstallStarted() = coordinator.markAutoInstallStarted()

    private fun markInstalled(itemId: String, installedPackageName: String) =
        coordinator.markInstallResult(
            itemId = itemId,
            outcome = BatchInstallOutcome.INSTALLED,
            installedPackageName = installedPackageName
        )

    private fun markInstallFailed(itemId: String, message: String?) =
        coordinator.markInstallResult(itemId, BatchInstallOutcome.FAILED, message)

    /** Starts the queue, first fetching the APKs the automatic pass finds missing or behind. */
    fun start() {
        if (autoStartPending) return
        viewModelScope.launch {
            // The patcher works on one app at a time, and the queue would end the run under way
            if (workerRepository.isActive<PatcherWorker>()) {
                messages.show(R.string.patcher_in_progress)
                return@launch
            }
            // One still waiting for an answer would end the queue in turn once it gets that
            navigator.closeAll { it is Screen.Patcher }
            if (hasAutoDownloadWork) autoStartPending = true else coordinator.start()
        }
    }

    fun cancel() {
        cancelAutoDownload()
        autoStartPending = false
        coordinator.cancel()
    }

    fun keep() = coordinator.keep()

    fun clear() {
        cancelAutoDownload()
        autoStartPending = false
        coordinator.clear()
    }

    /** Ends the automatic pass with the screen it goes on for, and a run whose results the user is done with. */
    private fun onBack() {
        stopAutoDownload()
        if (isPlanned && state.value?.phase == BatchPhase.FINISHED) clear()
    }

    fun retryUnfinished() = coordinator.retryUnfinished()

    /**
     * What installs each patched app of [state] still to be installed, by item. Apps already on
     * the device drop out, so "Install all" means what is left and a card that is done stops
     * offering the button.
     *
     * Keyed by item rather than by package: an app queued in several cloned copies produces one
     * request per copy, and they all share the package name they were cloned from.
     */
    fun installRequests(state: BatchRunState?): Map<String, InstallRequest> =
        state?.patchedItems.orEmpty().mapNotNull { item ->
            if (item.installOutcome == BatchInstallOutcome.INSTALLED) return@mapNotNull null
            val build = item.patchedBuild ?: return@mapNotNull null
            item.id to InstallRequest(
                app = PatchedApp(build.exportData.packageName, item.packageName, item.shownName),
                file = build.file,
                builtForMount = item.useMount,
                // The run leaves it behind for this alone
                stockApk = (item.source as? BatchApkSource.UserFile)?.file?.takeIf { item.useMount },
                patchedFromInstalled = item.source is BatchApkSource.Installed,
                onPersistApp = { packageName, installType ->
                    coordinator.recordInstall(item, packageName, installType)
                },
                onInstalled = { installedPackage ->
                    markInstalled(item.id, installedPackage)
                    installedAppRepository.notifyAppStateChanged(installedPackage)
                },
                onFailed = { message -> markInstallFailed(item.id, message) }
            )
        }.toMap()

    // Last in the class, as the pass reads state declared all over it
    init {
        navigator.onBackFrom(queue, ::onBack)
        viewModelScope.launch { plan() }
        viewModelScope.launch {
            prefs.autoDownloadApkHelpersInBatch.flow.collect { autoDownloadEnabled = it }
        }
        viewModelScope.launch {
            combine(
                state,
                versionCatalog.compatibleVersions,
                patchBundleRepository.appMetadata,
                homeAppButtonPrefs.ignoredVersions,
                installedAppRepository.getAll()
            ) { current, catalog, metadata, ignored, installs ->
                val allowUnverifiable = prefs.autoDownloadUnverifiableApkHelpers.get()
                val candidates = mutableListOf<AutoDownloadCandidate>()
                val skips = mutableMapOf<String, AutoDownload>()
                current?.takeIf { it.phase == BatchPhase.PREFLIGHT }?.items.orEmpty().forEach { item ->
                    val compatible = item.patchSourceTargets(catalog[item.packageName].orEmpty())
                    val newest = compatible.recommendedEntry()
                    when (val decision = item.autoDownload(
                        newest = newest,
                        canVerifySignature = helperSignatureCheckAvailable(metadata[item.packageName]),
                        ignoredVersion = ignored[item.packageName],
                        patchedVersion = installs.replacedBy(item.id)
                            .maxOfWithOrNull(Comparator(::compareVersions)) { it.version },
                        allowUnverifiable = allowUnverifiable
                    )) {
                        AutoDownload.FETCH -> candidates += AutoDownloadCandidate(item, newest, compatible)
                        AutoDownload.SKIP -> Unit
                        // Worth telling only where a download would have helped: an app that
                        // cannot run, or one patched from an older version
                        else -> if (item.state.needsAttention || item.newerVersion != null) {
                            skips[item.id] = decision
                        }
                    }
                }
                candidates to skips
            }.collect { [candidates, skips] ->
                autoDownloadCandidates = candidates
                autoDownloadSkips = skips
            }
        }
        viewModelScope.launch {
            snapshotFlow { nextAutoDownloadStep() }.collect { step ->
                when (step) {
                    AutoDownloadStep.Wait -> Unit
                    AutoDownloadStep.StartQueue -> {
                        autoStartPending = false
                        coordinator.start()
                    }
                    is AutoDownloadStep.Request -> requestAutoDownload(step.candidate)
                }
            }
        }
    }
}
