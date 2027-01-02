/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 *
 * Original hard forked code:
 * https://github.com/Jman-Github/Universal-ReVanced-Manager/blob/597b3173a004f5a9aae54326046dd7fd4c5b7777/app/src/main/java/app/revanced/manager/ui/viewmodel/PatcherViewModel.kt
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.autoSaver
import androidx.compose.runtime.setValue
import androidx.core.os.BundleCompat
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.compose.SavedStateHandleSaveableApi
import androidx.lifecycle.viewmodel.compose.saveable
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.morphe.manager.R
import app.morphe.manager.data.platform.Filesystem
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.domain.apk.ApkArchitectureResolver
import app.morphe.manager.domain.apk.ApkFormFactorResolver
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.installer.InstallerManager
import app.morphe.manager.domain.links.AppLinksManager
import app.morphe.manager.domain.links.AppLinksStatus
import app.morphe.manager.domain.manager.PatchOptionsPreferencesManager
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.selection.PatchSelectionUtils.restrictTo
import app.morphe.manager.domain.selection.PatchSelectionUtils.validatePatchSelection
import app.morphe.manager.domain.selection.PatchedBuild
import app.morphe.manager.domain.selection.RecordedRun
import app.morphe.manager.domain.selection.RenameWarning
import app.morphe.manager.domain.selection.RunRecorder
import app.morphe.manager.domain.selection.toRunSource
import app.morphe.manager.domain.worker.PatcherWorker
import app.morphe.manager.domain.worker.WorkerRepository
import app.morphe.manager.notification.OngoingContent
import app.morphe.manager.notification.UpdateNotificationDelivery
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.patcher.patch.PatchBundleInfo
import app.morphe.manager.patcher.patch.PatchBundleInfo.Extensions.patchesByName
import app.morphe.manager.patcher.patch.PatchLockState
import app.morphe.manager.patcher.patch.PathValidationResult
import app.morphe.manager.patcher.patch.installerTypeFor
import app.morphe.manager.patcher.patch.validateOptionPaths
import app.morphe.manager.patcher.patch.withoutFailingPaths
import app.morphe.manager.patcher.progress.PatchRunLog
import app.morphe.manager.patcher.progress.PatchRunProgress
import app.morphe.manager.patcher.progress.PatchRunReport
import app.morphe.manager.patcher.progress.State
import app.morphe.manager.patcher.progress.Step
import app.morphe.manager.patcher.progress.toLogText
import app.morphe.manager.service.ForegroundWork
import app.morphe.manager.ui.model.*
import app.morphe.manager.ui.model.navigation.PatcherInput
import app.morphe.manager.ui.model.navigation.Screen
import app.morphe.manager.util.*
import app.morphe.patcher.apk.ApkManifest
import app.morphe.patcher.apk.SplitArchive
import app.morphe.patcher.patch.ApkArchitecture
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.InstallerType
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Log lines the error page already spells out field by field in its diagnostics card, dropped
 * from the log it falls back to so the same values are not read twice.
 */
private val SummarisedLogPrefixes = listOf(
    PatchRunLog.PREFIX_BUILD,
    PatchRunLog.PREFIX_DEVICE,
    PatchRunLog.PREFIX_SOURCE
)

/**
 * @param installer The installer of the screen showing this run. The patched APK goes through it
 *   whether the user or the run itself starts the install, so both report on the same screen.
 */
@OptIn(SavedStateHandleSaveableApi::class)
class PatcherViewModel(
    private val input: PatcherInput,
    private val installer: InstallViewModel,
    private val app: Application,
    private val messages: UserMessages,
    private val fs: Filesystem,
    private val pm: PM,
    private val workerRepository: WorkerRepository,
    private val patchBundleRepository: PatchBundleRepository,
    private val recorder: RunRecorder,
    private val prefs: PreferencesManager,
    private val patchOptionsPrefs: PatchOptionsPreferencesManager,
    private val installerManager: InstallerManager,
    private val appLinksManager: AppLinksManager,
    private val foregroundWork: ForegroundWork,
    updateDelivery: UpdateNotificationDelivery,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {
    /**
     * The APK this run built, set once it is kept. A patch may give it a name, icon or package of
     * its own, so the result is named by it rather than by the app the run started from.
     */
    var build by mutableStateOf<PatchedBuild?>(null)
        private set

    /**
     * The conflict the install has stopped at, where that is with the installed app this run was
     * patched from. Its key was bound to differ, so the user is asked about it on a page of its own
     * instead of the result showing a failure. Only one that an uninstall here clears, as the page
     * speaks of it.
     */
    val expectedConflict: InstallState.Conflict?
        get() = (installer.installState as? InstallState.Conflict)?.takeIf {
            selectedApp.fromInstalledDevice && !usingMountInstall && it.canUninstall &&
                    it.permissionHolders.isEmpty() && it.reason == InstallConflictReason.DIFFERENT_KEY
        }

    private val _patchingFailedChannel = Channel<Unit>(Channel.CONFLATED)

    /** Fires once a run fails, for the screen to open the error on. A recreated screen does not hear it again. */
    val patchingFailedEvent: Flow<Unit> = _patchingFailedChannel.receiveAsFlow()

    /** Whether this run installs on its own, set before the install starts so the screen shows it coming. */
    var autoInstallPending by mutableStateOf(false)
        private set

    var patchingCompletedAt: Long? = null
        private set

    var patchingCompletedInForeground: Boolean = false
        private set

    var showSuccessScreen: Boolean by mutableStateOf(false)
        private set

    var isPatching: Boolean by mutableStateOf(true)
        private set

    private val selectedApp = input.selectedApp
    val packageName = selectedApp.packageName
    val version = selectedApp.version

    /** Whether the build is mounted over the stock app rather than installed. */
    val usingMountInstall = input.useMount

    /**
     * How the finished APK differs from the install this run was aimed at, or null when it lands
     * on that install after all. The name a patch builds under exists only once it has run, so
     * the output is the only place it can be read.
     */
    private suspend fun renameWarning(): RenameWarning? {
        val target = input.targetPackageName ?: packageName
        val built = build?.exportData ?: return null
        // Patches rename an app for reasons of their own, and a build the user never asked to
        // clone is still the app's only install however it ended up named
        if (built.packageName == target || !built.isClone) return null

        return RenameWarning(
            targetPackageName = target,
            resultPackageName = built.packageName,
            // Asked of the device rather than the manager's records: what gets overwritten is
            // whatever holds the name, tracked here or not
            replacesExisting = withContext(Dispatchers.IO) { pm.getPackageInfo(built.packageName) != null }
        )
    }

    // Read once, by the preflight check, while a temporary input is still there to tell the build of
    // the app. The patches the run leaves out are named by them too
    private var scopedBundles: List<PatchBundleInfo.Scoped>? = null
    private val scopedBundlesLock = Mutex()

    /** The sources as they were when the run started, scoped to the app it started from. */
    private suspend fun scopedBundles(): List<PatchBundleInfo.Scoped> = scopedBundlesLock.withLock {
        scopedBundles ?: patchBundleRepository.scopedBundleInfo(
            packageName, version, selectedApp.versionCode
        ) { ApkFormFactorResolver.resolve(selectedApp.file) }.also { scopedBundles = it }
    }

    /**
     * Non-null when the saved selection names patches no enabled source offers anymore, which
     * the run is held on until the user says whether to go ahead without them.
     *
     * @param leavesNone Whether no other patch is left to go ahead with.
     */
    data class MissingPatchWarningState(
        val patchNames: List<String>,
        val leavesNone: Boolean
    )
    var missingPatchWarning by mutableStateOf<MissingPatchWarningState?>(null)
        private set

    /** Set once the user has agreed to patch without them, so the same question is asked once. */
    private var missingPatchesAccepted = false

    /** Goes ahead with the patches that are still there, leaving out the ones that are gone. */
    fun continueWithoutMissingPatches() {
        missingPatchesAccepted = true
        missingPatchWarning = null

        viewModelScope.launch { runPreflightCheck() }
    }

    fun dismissMissingPatchWarning() {
        missingPatchWarning = null
    }

    var batteryOptimizationDialog by mutableStateOf(false)
        private set

    /** Non-null when one or more patch option paths cannot be read before patching starts. */
    var inaccessibleOptionPaths by mutableStateOf<List<PathValidationResult>?>(null)
        private set

    fun dismissInaccessibleOptionPathsError() {
        inaccessibleOptionPaths = null
    }

    /**
     * Drops the option values behind the failing paths and resumes the check, so a run whose
     * files are gone for good goes on with the defaults the patches declare.
     */
    fun clearInaccessibleOptionPaths() {
        val failures = inaccessibleOptionPaths.orEmpty()
        inaccessibleOptionPaths = null
        run = run.copy(options = run.options.withoutFailingPaths(failures))

        viewModelScope.launch {
            // Options simple mode keeps in its settings would hand the same paths to its next run
            if (!input.selectedByHand) {
                failures.forEach { failure ->
                    patchOptionsPrefs.clearOptionValue(packageName, failure.patchName, failure.optionKey)
                }
            }

            runPreflightCheck()
        }
    }

    /**
     * Called when the user acknowledges the storage permission warning and chooses
     * to proceed anyway (e.g. after granting MANAGE_EXTERNAL_STORAGE in settings
     * and returning to the app, or if they believe the path is accessible).
     * Re-validates paths on IO dispatcher before starting the worker - if the
     * user actually granted the permission, the paths will now be readable.
     */
    fun retryAfterPermission() {
        inaccessibleOptionPaths = null
        viewModelScope.launch {
            runPreflightCheck()
        }
    }

    /**
     * Called when the user dismisses the battery optimization pre-flight dialog.
     * Marks the preference so the dialog is never shown again and resumes the preflight check.
     */
    fun onBatteryOptimizationDialogResult() {
        viewModelScope.launch {
            prefs.batteryOptimizationRequested.update(true)
            batteryOptimizationDialog = false
            runPreflightCheck()
        }
    }

    private var apkArchitecture: ApkArchitecture? = null

    /**
     * The device the patched APK is built for when it is neither a phone nor this device, which an
     * install here may take and still not start. Null for every other build.
     *
     * The APK is read only for an app the sources give a build for another device, which spares
     * nearly every run. What was built is read rather than the input, which a temporary run has
     * deleted by now.
     */
    private suspend fun resolveForeignFormFactor(): FormFactor? {
        val device = pm.deviceFormFactor()
        val declared = patchBundleRepository.awaitSnapshot().appMetadata[packageName]?.formFactors.orEmpty()
        if (declared.none { it.isForeignTo(device) }) return null
        return ApkFormFactorResolver.resolve(builtFile)?.takeIf { it.isForeignTo(device) }
    }

    // A phone build runs on the other devices well enough to install, so only the reverse counts
    private fun FormFactor.isForeignTo(device: FormFactor) = this != FormFactor.MOBILE && this != device

    /**
     * Patches the sources declare unavailable for [installerType] that the run left out, so the
     * finished app can name what it was built without instead of leaving the user to spot the
     * missing patch. One the user picked regardless of the install target is built in, so not named.
     */
    private suspend fun unavailablePatchNames(installerType: InstallerType): List<String> {
        // Kept once resolved, because the input a temporary APK was read from is gone by the time
        // the install target changes and the list is asked for again
        val architecture = apkArchitecture
            ?: ApkArchitectureResolver.resolve(selectedApp.file).also { apkArchitecture = it }

        return scopedBundles()
            .asSequence()
            .flatMap { bundle ->
                val selected = run.selection[bundle.uid].orEmpty()
                bundle.patches.filter { it.name !in selected }
            }
            .filter { it.lockState(installerType, architecture) is PatchLockState.LockedOff }
            .map { it.displayName }
            .distinct()
            .sorted()
            .toList()
    }

    /** The page on why [failure] came about, opened as soon as patching fails and from a failed install. */
    suspend fun failurePage(failure: PatcherFailure): Screen.RunFailure {
        val message = when (failure) {
            PatcherFailure.PATCHING -> failureDetails
            PatcherFailure.INSTALL -> (installer.installState as? InstallState.Error)?.message.orEmpty()
        }
        return Screen.RunFailure(failure, buildErrorInfo(), message)
    }

    /** Collects the app and bundle metadata the error is reported with. */
    private suspend fun buildErrorInfo(): PatcherErrorInfo {
        // Read from what the run started with, since a failed run leaves no output APK to name. From
        // the manifest, so a split archive is not unpacked for its base module
        val label = withContext(Dispatchers.IO) {
            runCatching { ApkManifest.of(selectedApp.file, resolveLabel = true).label }.getOrNull()
        }
        return PatcherErrorInfo(
            // A temporary input is gone once its run has ended well, by when the build is named
            appName = label ?: build?.exportData?.appName ?: packageName,
            packageName = packageName,
            appVersion = version,
            patchCount = patchCount,
            failedPatch = failedPatch,
            bundles = run.patchSources,
            stripsNativeLibs = prefs.stripUnusedNativeLibs.get()
        )
    }

    private val tempDir = savedStateHandle.saveable(key = "tempDir") {
        fs.uiTempDir.resolve("installer").also {
            it.deleteRecursively()
            it.mkdirs()
        }
    }

    private val outputFile = tempDir.resolve("output.apk")

    /** Where the APK this run built is by now. */
    val builtFile get() = build?.file ?: outputFile

    /** What that APK is saved and shared as. */
    val exportFileName get() = build?.exportFileName ?: "$packageName.apk"

    private val restoredProgress: Bundle? = savedStateHandle[KEY_PROGRESS]

    // What the worker patches with and the run is recorded as. The checks before it leave out the
    // patches the user agreed to go on without and add the sources as they are then
    private var run by mutableStateOf(
        restoredProgress?.restored<RecordedRun>(KEY_RUN)?.copy(options = input.options) ?: RecordedRun(
            packageName = packageName,
            appName = packageName,
            version = version,
            selection = input.selectedPatches,
            options = input.options,
            selectedByHand = input.selectedByHand,
            sources = emptyList(),
            useMount = input.useMount
        )
    )

    val patchCount get() = run.selection.values.sumOf { it.size }

    /**
     * Step, log and progress state of this run. Shared with the patching screens through
     * `PatchProgressSource` so the batch queue can render the very same UI, and restored from
     * [SavedStateHandle] when the process was killed while the worker kept going.
     */
    val patchRun = PatchRunProgress(
        context = app,
        scope = viewModelScope,
        totalPatches = patchCount,
        splitStepActive = SplitArchive.isSplitArchive(selectedApp.file),
        restoredSteps = restoredProgress?.let {
            BundleCompat.getParcelableArrayList(it, KEY_STEPS, Step::class.java)
        },
        restoredCompletedPatches = restoredProgress?.getInt(KEY_COMPLETED_PATCHES) ?: 0,
        restoredFailedPatch = restoredProgress?.getString(KEY_FAILED_PATCH)
    )

    /** The patch the run failed on, null while none has. */
    val failedPatch: String? get() = patchRun.state.value.failedPatch

    /** What the failed step reported, empty while the run has not failed or where it said nothing. */
    val failureMessage: String
        get() = patchRun.state.value.steps.firstOrNull { it.state == State.FAILED }?.message.orEmpty()

    /**
     * The error as its page spells it out. A failed step that says nothing falls back to
     * the patching log, so the user always has something to act on.
     */
    private val failureDetails: String
        get() = failureMessage.ifBlank {
            patchRun.report().log
                .filterNot { [_, message] -> SummarisedLogPrefixes.any { message.startsWith(it) } }
                .toLogText()
        }

    private val workManager = WorkManager.getInstance(app)
    val patcherSucceeded: StateFlow<Boolean?>
        field = MutableStateFlow<Boolean?>(null)

    /**
     * What the run logged, taken once it is over: a patch may warn up to its last moment. Null
     * until then, and for a run whose log died with its process.
     */
    var runReport: PatchRunReport? by mutableStateOf(null)
        private set

    private var observeWorkerJob: Job? = null

    private var patcherWorkerId: ParcelUuid?
        get() = savedStateHandle["patcher_worker_id"]
        set(value) {
            if (value == null) {
                savedStateHandle.remove<ParcelUuid>("patcher_worker_id")
            } else {
                savedStateHandle["patcher_worker_id"] = value
            }
        }

    private val succeeded = patcherSucceeded.filter { it == true }

    /** [resolveForeignFormFactor], read once the patched APK is there. */
    val foreignFormFactor: StateFlow<FormFactor?> = succeeded
        .map { resolveForeignFormFactor() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * [unavailablePatchNames] for the install the run builds for. Read while the screen is up
     * rather than at the run's end, which a temporary input does not live to see.
     */
    val excludedPatches: StateFlow<List<String>> =
        flow { emit(unavailablePatchNames(installerTypeFor(usingMountInstall))) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The web link selection of the app the run was installed as, null until [refreshAppLinks]
     * reads it. Re-signing drops the verified links of the original publisher, so the finished
     * app says where they open now.
     */
    var appLinksStatus by mutableStateOf<AppLinksStatus?>(null)
        private set

    /** Reads the link selection of [installedPackageName], which the system screen changes too. */
    fun refreshAppLinks(installedPackageName: String) {
        viewModelScope.launch { appLinksStatus = appLinksManager.getStatus(installedPackageName) }
    }

    /** True when the current patching step has been running for over a minute. */
    val showLongStepWarning: StateFlow<Boolean> = patchRun.showLongStepWarning

    /** Notification and tour prompts raised after a successful install or export. */
    val postPatchPrompts = PostPatchPrompts(prefs, updateDelivery, viewModelScope)

    init {
        restoreOutcome()

        // The pipeline and the outcome survive process death, so a run that continued in the
        // worker while the UI was gone comes back exactly where it was left
        savedStateHandle.setSavedStateProvider(KEY_PROGRESS) {
            val progress = patchRun.state.value
            Bundle().apply {
                putParcelableArrayList(KEY_STEPS, ArrayList(progress.steps))
                putInt(KEY_COMPLETED_PATCHES, progress.completedPatches)
                putString(KEY_FAILED_PATCH, progress.failedPatch)
                putBoolean(KEY_SUCCESS_SCREEN, showSuccessScreen)
                patcherSucceeded.value?.let { putBoolean(KEY_SUCCEEDED, it) }
                putString(KEY_RUN, Json.encodeToString(run))
                build?.let { putString(KEY_BUILD, Json.encodeToString(it)) }
            }
        }

        val existingId = patcherWorkerId?.uuid
        if (existingId != null) {
            observeWorker(existingId)
        } else {
            viewModelScope.launch { runPreflightCheck() }
        }
        patchRun.startStallWatch()
    }

    /**
     * Puts back the outcome of a run that had already finished when the process was killed.
     * Without it the screen resumes in its in-progress state and only catches up once [WorkInfo]
     * arrives, which is what makes a long-finished run flick past the log screen on the way to
     * the finished one.
     */
    private fun restoreOutcome() {
        val progress = restoredProgress ?: return
        if (!progress.containsKey(KEY_SUCCEEDED)) return

        patcherSucceeded.value = progress.getBoolean(KEY_SUCCEEDED)
        showSuccessScreen = progress.getBoolean(KEY_SUCCESS_SCREEN)
        isPatching = false
        build = progress.restored(KEY_BUILD)
        // The name and icon a patch gave the app are in the APK alone
        val apk = build?.file ?: return
        viewModelScope.launch {
            val packageInfo = withContext(Dispatchers.IO) { pm.getPackageInfo(apk) }
            build = build?.copy(packageInfo = packageInfo)
        }
    }

    /** What is stored under [key], or null where it is missing or the app was updated past it since. */
    private inline fun <reified T> Bundle.restored(key: String): T? = getString(key)?.let { stored ->
        runCatching { Json.decodeFromString<T>(stored) }
            .onFailure { Log.w(PATCHER_LOG_TAG, "Failed to restore the $key of the run", it) }
            .getOrNull()
    }

    /**
     * Runs the checks that stand between the screen and the worker, and starts the run when they
     * all pass. Nothing runs while the user answers one, so the screen is held back until it does.
     */
    private suspend fun runPreflightCheck() {
        isPatching = true
        patchRun.resumeBeforeStart()

        if (preflight()) return

        isPatching = false
        patchRun.holdBeforeStart()
    }

    /** The preflight checks themselves. False when one of them put a question on screen. */
    private suspend fun preflight(): Boolean {
        // Checked by name alone: a source that is gone, or one that dropped every patch picked
        // from it, is exactly the case a fallback to the picked names would hide
        val bundles = scopedBundles()
        val available = validatePatchSelection(input.selectedPatches, bundles.patchesByName())
        val missing = input.selectedPatches.flatMap { [uid, patches] -> patches - available[uid].orEmpty() }
        if (missing.isNotEmpty() && !missingPatchesAccepted) {
            missingPatchWarning = MissingPatchWarningState(
                patchNames = missing.distinct().sorted(),
                leavesNone = available.isEmpty()
            )
            return false
        }
        run = run.copy(
            selection = available,
            sources = bundles.filter { it.uid in input.sourceScope }.map { it.toRunSource(input.allowIncompatible) }
        )
        patchRun.setTotalPatches(patchCount)

        // Validate any file-system paths supplied as patch options before handing off to the worker
        val pathFailures = withContext(Dispatchers.IO) {
            validateOptionPaths(run.options.restrictTo(run.selection), bundles, packageName)
        }
        if (pathFailures.isNotEmpty()) {
            inaccessibleOptionPaths = pathFailures
            return false
        }

        val powerManager = app.getSystemService(PowerManager::class.java)
        if (prefs.useExpertMode.get() && !powerManager.isIgnoringBatteryOptimizations(app.packageName) && !prefs.batteryOptimizationRequested.get()) {
            batteryOptimizationDialog = true
            return false
        }

        startWorker()
        return true
    }

    // Held from the start of the run, while the screen is still up, until what it leaves is kept
    // and an auto-install has its own hold, since both follow the worker that ends its foreground
    private var foregroundHold: ForegroundWork.Hold? = null

    private fun releaseForeground() {
        foregroundHold?.close()
        foregroundHold = null
    }

    private fun startWorker() {
        releaseForeground()
        foregroundHold = foregroundWork.hold(
            OngoingContent(
                app.getText(R.string.patcher_notification_title),
                app.getText(R.string.patcher_notification_text)
            )
        )
        val workId = launchWorker()
        patcherWorkerId = ParcelUuid(workId)
        observeWorker(workId)
    }

    /** Records the build again as what an install or mount made of it. */
    private suspend fun recordInstall(packageName: String, installType: InstallType): Boolean {
        recorder.recordInstall(run, build ?: return false, packageName, installType)
        return true
    }

    /**
     * True while an APK export is in progress. Observed by UI to disable the save button.
     */
    val isSaving: StateFlow<Boolean>
        field = MutableStateFlow(false)

    fun export(uri: Uri?) = viewModelScope.launch {
        uri?.let { targetUri ->
            if (isSaving.value) return@let
            isSaving.value = true
            try {
                finishExport(app.exportFileTo(builtFile, targetUri))
            } finally {
                isSaving.value = false
            }
        }
    }

    /**
     * Shared post-export logic: shows a message and raises the post-patch prompts on success.
     * The build was already recorded when the run finished, so an export records nothing.
     */
    private suspend fun finishExport(exportSucceeded: Boolean) {
        if (!exportSucceeded) {
            messages.show(R.string.saved_app_export_failed)
            return
        }

        messages.show(R.string.save_apk_success)
        delay(2.seconds)
        postPatchPrompts.trigger()
    }

    private fun launchWorker(): UUID =
        workerRepository.launchExpedited<PatcherWorker, PatcherWorker.Args>(
            PatcherWorker.Args(
                input = selectedApp,
                output = outputFile.path,
                selectedPatches = run.selection,
                options = run.options,
                logger = patchRun.logger,
                onPatchCompleted = { patchRun.onPatchCompleted() },
                onPatchFailed = patchRun::onPatchFailed,
                onPatchingRestarted = { patchRun.onRestart() },
                onProgress = patchRun::onProgress,
                onTaskProgress = patchRun::onTaskProgress,
                patchSources = run.patchSources,
                useMount = usingMountInstall
            )
        )

    private fun observeWorker(id: UUID) {
        observeWorkerJob?.cancel()
        observeWorkerJob = viewModelScope.launch {
            workManager.getWorkInfoByIdFlow(id).collect { workInfo ->
                // An outcome restored after process death was handled already, auto-install and
                // error page included, and a pruned record says nothing new either
                if (workInfo?.state?.isFinished != false && patcherSucceeded.value != null) return@collect

                when (workInfo?.state) {
                    WorkInfo.State.SUCCEEDED -> {
                        patchRun.stopStallWatch()
                        finishRun(workInfo.outputData.getBoolean(PatcherWorker.ORIGINAL_KEPT_KEY, false))
                    }

                    WorkInfo.State.FAILED -> {
                        patchRun.stopStallWatch()
                        releaseForeground()
                        isPatching = false
                        runReport = patchRun.report()
                        patcherSucceeded.value = false
                        showSuccessScreen = true
                        _patchingFailedChannel.trySend(Unit)
                    }

                    WorkInfo.State.RUNNING,
                    WorkInfo.State.ENQUEUED,
                    WorkInfo.State.BLOCKED -> {
                        isPatching = true
                        patcherSucceeded.value = null
                    }
                    WorkInfo.State.CANCELLED -> {
                        releaseForeground()
                        patcherSucceeded.value = null
                    }
                    // Not on record yet, or pruned
                    null -> patcherSucceeded.value = null
                }
            }
        }
    }

    /**
     * Keeps what the run left behind and shows how it went.
     *
     * @param originalKept See [RunRecorder.record].
     */
    private suspend fun finishRun(originalKept: Boolean) {
        // Before the result shows, which names the app by the APK, and so an install started from it
        // records over this
        build = recorder.record(run, selectedApp, outputFile, originalKept)
        // A mount restores the stock app from it, and drops it itself once done
        if (!usingMountInstall) discardInput()

        patchingCompletedAt = System.currentTimeMillis()
        patchingCompletedInForeground = patcherSucceeded.subscriptionCount.value > 0
        isPatching = false
        runReport = patchRun.report()
        patcherSucceeded.value = true
        scheduleSuccessScreen()
        scheduleAutoInstallIfNeeded()
    }

    /** What is left of the beat the progress screen holds a finished run for. */
    private val successScreenDelay: Duration
        get() {
            val elapsed = patchingCompletedAt?.let { System.currentTimeMillis() - it } ?: 0L
            return (2000L - elapsed).coerceAtLeast(0L).milliseconds
        }

    private fun scheduleSuccessScreen() = viewModelScope.launch {
        delay(successScreenDelay)
        showSuccessScreen = true
    }

    // An install outlives this screen and reads the APK until it is done
    private var installStarted = false

    /** An install held back until the user accepts that it lands beside the app rather than on it. */
    private class HeldInstall(val warning: RenameWarning, val start: () -> Unit)

    private var heldInstall by mutableStateOf<HeldInstall?>(null)

    /** What the install waiting on the user would do to the app, null while none is waiting. */
    val heldInstallWarning: RenameWarning? get() = heldInstall?.warning

    // Asked once per run, so a retry after a failed install goes ahead without asking again
    private var renameConfirmed by savedStateHandle.saveable(
        key = "renameConfirmed",
        stateSaver = autoSaver()
    ) {
        mutableStateOf(false)
    }

    /** Whether the user turned the held install down, which leaves the build uninstalled. */
    var renameDeclined by mutableStateOf(false)
        private set

    /** Installs the patched APK, or mounts it, as this run is set up to. */
    fun installPatchedApp() {
        viewModelScope.launch { startInstall(automatic = false) }
    }

    /** Lets the held install go ahead, the rename accepted for the rest of the run. */
    fun confirmRename() {
        val held = heldInstall ?: return
        renameConfirmed = true
        heldInstall = null
        held.start()
    }

    /** Drops the held install, leaving the app as it is. */
    fun declineRename() {
        renameDeclined = true
        heldInstall = null
    }

    // Started by the run itself, an install clears a conflict by itself, since nobody is there
    // to answer for it
    private suspend fun startInstall(automatic: Boolean) {
        installStarted = true
        if (usingMountInstall) {
            installer.installMount(
                outputFile = builtFile,
                inputFile = selectedApp.file,
                inputIsTemporary = selectedApp.temporary,
                packageName = packageName,
                onPersistApp = ::recordInstall
            )
            return
        }
        val install = {
            installer.install(
                outputFile = builtFile,
                originalPackageName = packageName,
                onPersistApp = ::recordInstall,
                autoUninstallOnConflict = automatic
            )
        }
        // A fresh attempt supersedes whatever the user answered to the previous one
        renameDeclined = false
        val warning = if (renameConfirmed) null else renameWarning()
        if (warning == null) install() else heldInstall = HeldInstall(warning, install)
    }

    private fun scheduleAutoInstallIfNeeded() = viewModelScope.launch {
        // A patch is free to rename the app, and the name it built under is the one being replaced
        val target = build?.exportData?.packageName ?: packageName
        if (!installerManager.autoInstallAllowed(target, mount = usingMountInstall)) {
            releaseForeground()
            return@launch
        }
        autoInstallPending = true
        // Allowed only where no system dialog comes up, so it starts right away, whatever is on
        // screen. What it may still have to ask waits for the success screen. An install the
        // user already started takes its place
        if (installer.installState is InstallState.Ready) startInstall(automatic = true)
        // The installer owns the state from here, and an attempt that ends in nothing must not
        // leave the screen claiming an install forever
        autoInstallPending = false
        releaseForeground()
    }

    /**
     * Immediately cancels the patcher worker.
     * Called when the user confirms cancellation so the worker stops before
     * the ViewModel is cleared, preventing background CPU/RAM usage that causes UI jank.
     */
    fun cancelPatching() {
        patcherWorkerId?.uuid?.let(workManager::cancelWorkById)
    }

    // Whether the next run is set up from the input, which whoever does so deletes in turn
    private var inputHandedBack = false

    /** Leaves the input to be patched again with other patches, however this run ended. */
    fun handBackInput() {
        inputHandedBack = true
    }

    /** Deletes the input where it is a copy made for this run. */
    private fun discardInput() {
        if (selectedApp.temporary && !inputHandedBack) selectedApp.file.delete()
    }

    /**
     * Stops any patching-completion tone that might still be playing.
     * Called directly from the UI for an instant cutoff on Home tap, and again from
     * [onCleared] as a fallback for every other way of leaving the screen.
     */
    fun stopCompletionSound() {
        PatcherWorker.stopCompletionSound()
    }

    override fun onCleared() {
        patcherWorkerId?.uuid?.let(workManager::cancelWorkById)
        releaseForeground()
        // A mount restores the stock app from the input, and drops it itself once done
        if (!installStarted || !usingMountInstall) discardInput()
        stopCompletionSound()
        patchRun.stopStallWatch()

        // An install left running may still be reading the APK there, which the next run or a
        // restart clears instead
        if (!installStarted) tempDir.deleteRecursively()
    }

    private companion object {
        private const val KEY_PROGRESS = "patch_progress"
        private const val KEY_STEPS = "steps"
        private const val KEY_COMPLETED_PATCHES = "completed_patches"
        private const val KEY_FAILED_PATCH = "failed_patch"
        private const val KEY_SUCCEEDED = "succeeded"
        private const val KEY_SUCCESS_SCREEN = "success_screen"
        private const val KEY_RUN = "run"
        private const val KEY_BUILD = "build"
    }
}
