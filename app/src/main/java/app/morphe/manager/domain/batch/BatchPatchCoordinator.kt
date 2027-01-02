/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.batch

import android.app.Application
import android.util.Log
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.morphe.manager.ManagerApplication
import app.morphe.manager.R
import app.morphe.manager.data.platform.Filesystem
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.domain.apk.InstalledApkInfo
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.apk.RunApks
import app.morphe.manager.domain.apk.SavedApkInfo
import app.morphe.manager.domain.apk.SelectedApp
import app.morphe.manager.domain.installer.ApkInstaller
import app.morphe.manager.domain.installer.InstallResult
import app.morphe.manager.domain.installer.InstallerManager
import app.morphe.manager.domain.manager.AfterPatching
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.repository.SourceMuteRepository
import app.morphe.manager.domain.selection.RunRecorder
import app.morphe.manager.domain.worker.PatcherWorker
import app.morphe.manager.domain.worker.WorkerRepository
import app.morphe.manager.notification.CompletionSound
import app.morphe.manager.notification.OngoingContent
import app.morphe.manager.notification.PatchingNotifications
import app.morphe.manager.patcher.progress.PatchRunProgress
import app.morphe.manager.service.ForegroundWork
import app.morphe.manager.util.AppCoroutineScope
import app.morphe.manager.util.Options
import app.morphe.manager.util.PatchSelection
import app.morphe.patcher.apk.SplitArchive
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "Morphe BatchPatcher"

/**
 * Drives a batch patch run: one app at a time, no user interaction between items.
 *
 * The coordinator lives on the application scope rather than in a ViewModel because a run
 * takes minutes per app and must survive navigating away from the batch screen. Only the
 * patcher itself runs in [PatcherWorker], which keeps the foreground service and wakelock
 * that the single-app flow already relies on.
 */
class BatchPatchCoordinator(
    private val app: Application,
    private val fs: Filesystem,
    private val pm: PM,
    private val prefs: PreferencesManager,
    private val resolver: BatchPlanResolver,
    private val workerRepository: WorkerRepository,
    private val runApks: RunApks,
    private val recorder: RunRecorder,
    private val patchBundleRepository: PatchBundleRepository,
    private val sourceMuteRepository: SourceMuteRepository,
    private val installerManager: InstallerManager,
    private val apkInstaller: ApkInstaller,
    private val json: Json,
    private val scope: AppCoroutineScope,
    private val foregroundWork: ForegroundWork
) {
    private val workManager = WorkManager.getInstance(app)

    val state: StateFlow<BatchRunState?>
        field = MutableStateFlow<BatchRunState?>(null)

    private val runStore = BatchRunStore(fs.batchRunFile, json)

    // Brings back the run an earlier process left
    private val restoring = scope.launch(Dispatchers.IO) {
        runStore.read(pm::getPackageInfo)?.let { state.compareAndSet(null, it) }
    }

    private var runJob: Job? = null

    // Held by whatever plans or runs the queue until it is over, as a run stopped by the user still
    // finishes the app it was on, and would write that into the queue after it
    private val turn = Mutex()

    private var activeWorkId: UUID? = null

    // Keeps the queue in the foreground between the workers of its apps
    @Volatile
    private var foregroundHold: ForegroundWork.Hold? = null

    // The latest re-resolve per item, so an older one finishing last cannot undo the user's newer pick
    private val resolveJobs = ConcurrentHashMap<String, Job>()

    // Once this process has planned, storage only mirrors its state and may lag behind a clear
    @Volatile
    private var hasPlanned = false

    /** Workspace for APKs copied out of installed apps and for patcher output. */
    private val workspace: File get() = fs.uiTempDir.resolve("batch")

    /** True while the queue is patching, used to block a competing single-app run. */
    val isRunning: Boolean get() = state.value?.isActive == true

    /** The queue waiting to be started as last stored, which outlives the process unlike [state]. */
    val savedQueue: StateFlow<SavedBatchQueue?> = prefs.batchQueue.flow
        .map(::decodeQueue)
        .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // Leading empty states are skipped: they only mean nothing was planned in this process,
        // and a queue stored by an earlier one has to survive until it is picked back up
        scope.launch {
            state
                .map { it?.savedQueue }
                .distinctUntilChanged()
                .dropWhile { it == null }
                .collect { queue -> prefs.batchQueue.update(queue?.let { json.encodeToString(it) }.orEmpty()) }
        }

        scope.launch(Dispatchers.IO) {
            restoring.join()
            state.map { it?.savedRun }.distinctUntilChanged().collect(runStore::write)
        }

        // The plan offers each app the sources it is not kept from, so a change to that, made
        // from the queue or anywhere else, is answered by planning the affected apps again
        scope.launch {
            var previous: Map<String, Set<Int>>? = null
            sourceMuteRepository.mutedSources.collect { muted ->
                val last = previous
                previous = muted
                if (last == null) return@collect
                val changed = (last.keys + muted.keys).filterTo(mutableSetOf()) { last[it] != muted[it] }
                if (changed.isNotEmpty()) refreshApps { it.packageName in changed }
            }
        }

        // The same for the sources themselves, updated or switched on and off while the queue waits. A
        // plan waits for them to be read, so the first read of them changes nothing
        scope.launch {
            patchBundleRepository.snapshot
                .mapNotNull { it?.enabledInfo }
                .distinctUntilChanged()
                .drop(1)
                .collect { refreshApps { true } }
        }
    }

    /** The queue as it stands, once the run an earlier process may have left is back. */
    suspend fun current(): BatchRunState? {
        restoring.join()
        return state.value
    }

    /**
     * Adds [targets] to the queue being prepared, or plans a new one around them. A queue stored
     * before the process died is planned again first, so the apps added to it earlier stay.
     *
     * @param keep Whether the queue is stored from the start, for apps added without opening its
     *   screen, which is what asks about keeping it otherwise.
     */
    fun enqueue(targets: List<BatchTarget>, keep: Boolean = false) {
        if (isRunning) return
        // Planning still under way finishes first, so its apps are there to add to
        runJob = launchInTurn {
            val current = current()
            when (current?.phase) {
                BatchPhase.PREFLIGHT -> append(current, targets, keep)
                BatchPhase.PLANNING, BatchPhase.RUNNING -> Unit
                null, BatchPhase.FINISHED -> {
                    val saved = if (hasPlanned) null else decodeQueue(prefs.batchQueue.get())
                    planFresh(
                        targets = (saved?.targets.orEmpty() + targets).distinctBy { it.id },
                        policy = saved?.policy ?: prefs.batchInstallPolicy.get(),
                        excludedIds = saved?.excluded.orEmpty(),
                        kept = keep || saved != null
                    )
                }
            }
        }
    }

    private fun launchInTurn(block: suspend () -> Unit) = scope.launch { turn.withLock { block() } }

    private suspend fun planFresh(
        targets: List<BatchTarget>,
        policy: BatchInstallPolicy,
        excludedIds: Set<String>,
        kept: Boolean
    ) {
        fun BatchPatchItem.withExclusion() = if (id in excludedIds) excluded() else this

        hasPlanned = true
        discardGivenApks(state.value)
        state.value = BatchRunState(
            items = targets.map { placeholder(it).withExclusion() },
            phase = BatchPhase.PLANNING,
            policy = policy,
            kept = kept
        )
        val items = resolver.resolve(targets).map { it.withExclusion() }
        state.update { it.copy(items = items, phase = BatchPhase.PREFLIGHT) }
    }

    /** Resolves only the apps [current] does not hold yet, leaving what the user set up on the rest. */
    private suspend fun append(current: BatchRunState, targets: List<BatchTarget>, keep: Boolean) {
        if (keep) keep()
        val queued = current.items.mapTo(mutableSetOf()) { it.id }
        val added = targets.distinctBy { it.id }.filter { it.id !in queued }
        if (added.isEmpty()) return

        state.update { it.copy(items = it.items + added.map(::placeholder), phase = BatchPhase.PLANNING) }
        val resolved = resolver.resolve(added).associateBy { it.id }
        state.update { state ->
            state.copy(items = state.items.map { resolved[it.id] ?: it }, phase = BatchPhase.PREFLIGHT)
        }
    }

    private fun decodeQueue(stored: String): SavedBatchQueue? {
        if (stored.isBlank()) return null
        return runCatching { json.decodeFromString<SavedBatchQueue>(stored) }
            .onFailure { Log.w(TAG, "Failed to decode the saved batch queue", it) }
            .getOrNull()
            ?.takeIf { it.targets.isNotEmpty() }
    }

    /**
     * Plans the queued apps [isAffected] again while the queue is being prepared, once planning under
     * way is over. An app the user gives another answer about meanwhile is left to that.
     */
    private suspend fun refreshApps(isAffected: (BatchPatchItem) -> Boolean) = turn.withLock {
        val current = state.value?.takeIf { it.phase == BatchPhase.PREFLIGHT } ?: return@withLock
        val stale = current.items.filter { isAffected(it) && resolveJobs[it.id]?.isActive != true }
        if (stale.isEmpty()) return@withLock

        val refreshed = coroutineScope {
            stale.map { item -> async { item to replan(item) } }.awaitAll()
        }.associateBy { [item, _] -> item.id }

        state.update { state ->
            if (state.phase != BatchPhase.PREFLIGHT) return@update state
            state.copy(
                items = state.items.map { item ->
                    refreshed[item.id]?.takeIf { [planned, _] -> planned == item }?.second ?: item
                }
            )
        }
    }

    /**
     * Plans [item] again with everything the user chose for it, still left out of the run if the user
     * left it out.
     */
    private suspend fun replan(item: BatchPatchItem): BatchPatchItem {
        val resolved = resolver.refresh(item)
        return if (item.state == BatchItemState.EXCLUDED) resolved.excluded() else resolved
    }

    /** Plans one queued app again with [resolve], provided it is still in [expectedState] when given. */
    private fun reresolveItem(
        itemId: String,
        expectedState: BatchItemState? = null,
        resolve: suspend (item: BatchPatchItem) -> BatchPatchItem
    ): Job? {
        val current = state.value ?: return null
        if (current.phase != BatchPhase.PREFLIGHT) return null
        val item = current.items.firstOrNull { it.id == itemId } ?: return null
        if (expectedState != null && item.state != expectedState) return null

        val job = scope.launch {
            val resolved = resolve(item)
            // The queue may have started meanwhile, and an item it runs must not be swapped out
            state.update { state ->
                if (state.phase != BatchPhase.PREFLIGHT) return@update state
                state.copy(items = state.items.map { if (it.id == itemId) resolved else it })
            }
            discardUnlessHeld(itemId, item.source)
        }
        resolveJobs.put(itemId, job)?.cancel()
        return job
    }

    /** Re-resolves a single item against an [apk] the user gave, which the queue deletes once it is done with it. */
    fun attachApk(itemId: String, apk: BatchApkSource.UserFile) =
        giveApk(itemId, apk) { item -> resolver.reattach(item, apk) }

    /**
     * Re-resolves one item against an [apk] fetched for it without the user picking the file. An app
     * that had an APK already keeps it where the fetched one leaves nothing to patch, since the user
     * never chose to give up the one that worked.
     */
    fun attachFetchedApk(itemId: String, apk: BatchApkSource.UserFile) =
        giveApk(itemId, apk) { item ->
            val attached = resolver.reattach(item, apk)
            val usable = attached.state == BatchItemState.READY || attached.state == BatchItemState.NO_SELECTION
            if (usable || item.source == null) attached else item
        }

    /** Plans one queued app with [resolve] against [apk], which is deleted unless the app ends up with it. */
    private fun giveApk(
        itemId: String,
        apk: BatchApkSource.UserFile,
        resolve: suspend (item: BatchPatchItem) -> BatchPatchItem
    ): Job? {
        val job = reresolveItem(itemId, resolve = resolve)
        if (job == null) apk.file.delete() else job.invokeOnCompletion { discardUnlessHeld(itemId, apk) }
        return job
    }

    /** Deletes [apk] where it is a file the user gave that the app [itemId] is not patched from. */
    private fun discardUnlessHeld(itemId: String, apk: BatchApkSource?) {
        if (apk !is BatchApkSource.UserFile) return
        val held = state.value?.items?.firstOrNull { it.id == itemId }?.source
        if ((held as? BatchApkSource.UserFile)?.file != apk.file) apk.file.delete()
    }

    /**
     * Deletes the APKs the user gave the apps of [run] that were never patched. One that was is either
     * gone by now or is what a mount still restores the stock app from.
     */
    private fun discardGivenApks(run: BatchRunState?) = run?.items.orEmpty()
        .filter { it.state != BatchItemState.SUCCEEDED }
        .forEach { (it.source as? BatchApkSource.UserFile)?.file?.delete() }

    /** Re-resolves one item against the APK the user picked, saved original or installed app. */
    fun useSource(itemId: String, preferInstalled: Boolean) =
        reresolveItem(itemId) { item -> resolver.useSource(item, preferInstalled) }

    /**
     * Patches one queued app for the install target the user picked, the question a rooted device
     * asks before a single-app patch. Planned again, patches picked by hand included, since those
     * available differ per target.
     */
    fun setInstallTarget(itemId: String, useMount: Boolean) =
        reresolveItem(itemId) { item -> replan(item.copy(useMount = useMount, selectionEdited = false)) }

    /** Toggles an item between excluded and its resolved state. */
    fun toggleExcluded(itemId: String) {
        state.update { state ->
            if (state.phase != BatchPhase.PREFLIGHT) return@update state
            state.copy(
                items = state.items.map { item ->
                    when {
                        item.id != itemId -> item
                        item.state == BatchItemState.EXCLUDED -> item.included()
                        else -> item.excluded()
                    }
                }
            )
        }
    }

    /**
     * Has one item patched despite the [warning] it is blocked by, mirroring the single-app warnings.
     *
     * The item is resolved again rather than just flipped to runnable, because everything the run
     * needs was left unresolved while the file was in question. Accepting a version also brings in
     * the patches that declare a different one. Without them the app would be patched with nothing
     * but the universal patches.
     */
    fun accept(itemId: String, warning: BatchItemState) = reresolveItem(itemId, warning, resolver::accept)

    /**
     * Replaces what one queued app will be patched with, after the user edited it on the
     * preflight screen. Deselecting everything leaves nothing to run until a patch is picked again.
     *
     * @param missingOptions See [BatchPatchItem.patchesMissingOptions].
     */
    fun updateSelection(
        itemId: String,
        selection: PatchSelection,
        options: Options,
        missingOptions: PatchSelection
    ) {
        state.update { state ->
            if (state.phase != BatchPhase.PREFLIGHT) return@update state
            state.copy(
                items = state.items.map { item ->
                    if (item.id != itemId) return@map item

                    val edited = item.copy(
                        selection = selection,
                        options = options,
                        patchesMissingOptions = missingOptions,
                        selectedByHand = true,
                        selectionEdited = true
                    )
                    edited.copy(state = edited.stateForSelection(item.state))
                }
            )
        }
    }

    /**
     * Patches one queued app from a single source, the question simple mode answers before a
     * single-app patch. The app is planned again from it, so its version warnings and patches
     * are that source's own.
     *
     * The choice is written before planning starts, so the refresh that remembering it sets off
     * reads it as well.
     */
    fun chooseSource(itemId: String, bundleUid: Int) {
        state.update { state ->
            if (state.phase != BatchPhase.PREFLIGHT) return@update state
            state.copy(
                items = state.items.map { item ->
                    if (item.id == itemId) item.copy(chosenBundleUid = bundleUid, selectionEdited = false) else item
                }
            )
        }
        reresolveItem(itemId, resolve = ::replan)
    }

    /** Sets what this queue does once patched, remembered as the starting point of the next one. */
    fun setPolicy(policy: BatchInstallPolicy) {
        state.update { it.copy(policy = policy) }
        scope.launch { prefs.batchInstallPolicy.update(policy) }
    }

    /** Keeps the queue that has not started yet for later, stored until it is started or cleared. */
    fun keep() {
        state.update { if (it.isPending) it.copy(kept = true) else it }
    }

    fun markAutoInstallStarted() {
        state.update { it.copy(autoInstallStarted = true) }
    }

    /** Records the build of [item] as what [installType] made of it under [packageName], false where it has none. */
    suspend fun recordInstall(item: BatchPatchItem, packageName: String, installType: InstallType): Boolean {
        recorder.recordInstall(item.run, item.patchedBuild ?: return false, packageName, installType)
        return true
    }

    /** Records what the installer did with one patched app, for the summary to show. */
    fun markInstallResult(
        itemId: String,
        outcome: BatchInstallOutcome,
        message: String? = null,
        installedPackageName: String? = null
    ) {
        state.update { state ->
            state.copy(
                items = state.items.map { item ->
                    if (item.id == itemId) {
                        item.copy(
                            installOutcome = outcome,
                            installMessage = message,
                            installedPackageName = installedPackageName ?: item.installedPackageName
                        )
                    } else {
                        item
                    }
                }
            )
        }
    }

    /** Starts the queue. Items that are not [BatchItemState.READY] are left untouched. */
    fun start() {
        val current = state.value ?: return
        if (current.phase != BatchPhase.PREFLIGHT) return
        if (current.runnable.isEmpty()) return

        runJob?.cancel()
        // A run canceled before it started never gets to close its own
        foregroundHold?.close()
        // Taken while the app is still on screen, the last moment the system grants it
        val hold = foregroundWork.hold(
            OngoingContent(app.getText(R.string.batch_patch_title), app.getText(R.string.patcher_notification_text))
        ).also { foregroundHold = it }
        runJob = launchInTurn {
            state.update { it.copy(phase = BatchPhase.RUNNING) }
            try {
                runQueue()
            } catch (e: CancellationException) {
                state.update { it.stopped() }
                throw e
            } finally {
                withContext(NonCancellable) {
                    activeWorkId = null
                    installUnattendedIfRequested()
                    hold.close()
                    state.update { it.stopped().copy(finishedInForeground = ManagerApplication.isInForeground) }
                    announceCompletion()
                }
            }
        }
    }

    /** Cancels the active item and marks everything still queued as canceled. */
    fun cancel() {
        activeWorkId?.let(workManager::cancelWorkById)
        runJob?.cancel()
        runJob = null
        foregroundHold?.close()
        state.update { it.stopped() }
    }

    /**
     * Drops a finished run or a queue that was never started. The workspace is kept until the
     * next run starts so patched APKs stay installable while the summary is still open.
     */
    fun clear() {
        if (isRunning) return
        runJob?.cancel()
        runJob = null
        discardGivenApks(state.value)
        state.value = null
    }

    /**
     * Plans the apps that failed or were canceled again as a queue of their own, keeping what the
     * user set up on each: the APK, the source, an accepted warning and an edited selection.
     */
    fun retryUnfinished() {
        if (isRunning) return
        val current = state.value ?: return
        val unfinished = current.items.filter {
            it.state == BatchItemState.FAILED || it.state == BatchItemState.CANCELLED
        }
        if (unfinished.isEmpty()) return

        runJob?.cancel()
        runJob = launchInTurn {
            discardGivenApks(current.copy(items = current.items - unfinished.toSet()))
            state.value = BatchRunState(
                items = unfinished.map { placeholder(it.target) },
                phase = BatchPhase.PLANNING,
                policy = current.policy
            )
            val items = unfinished.map { resolver.refresh(it) }
            state.update { it.copy(items = items, phase = BatchPhase.PREFLIGHT) }
        }
    }

    /**
     * Installs what the run produced before the queue reports itself finished, for a run the
     * user left. The batch screen installs from its own summary, but only while it is on
     * screen: it stops collecting the run once the activity is stopped, so a queue that ended
     * in the background would sit there until the manager came back.
     *
     * Installing here rather than there is only possible without a confirmation dialog, so a
     * run the user is watching keeps going through the summary, which shows its progress.
     */
    private suspend fun installUnattendedIfRequested() {
        val state = state.value ?: return
        if (state.policy != BatchInstallPolicy.INSTALL_AFTER) return
        if (ManagerApplication.isInForeground) return

        installPatchedUnattended(state.patchedItems)
    }

    /**
     * Installs [items] through root or Shizuku, the installers that never ask, and records what
     * happened on the run. Whatever does not go in stays on the summary, where the user
     * installs it through the interactive installer.
     */
    private suspend fun installPatchedUnattended(items: List<BatchPatchItem>) {
        // Left to the summary, which asks for the installer first
        if (prefs.afterPatching.get() == AfterPatching.ASK_INSTALLER) return
        val token = installerManager.getPreferredToken()
        if (!token.isSilent || !installerManager.availability(token).available) {
            Log.d(TAG, "Preferred installer cannot install unattended")
            return
        }

        for (item in items) {
            if (item.installOutcome == BatchInstallOutcome.INSTALLED) continue
            // A mount build is only of use mounted over its app, which the summary does
            if (item.useMount) continue
            val build = item.patchedBuild?.takeIf { it.file.exists() } ?: continue
            val file = build.file
            // Read from the build when it was patched, which a patch may have renamed
            val targetPackage = build.exportData.packageName

            val plan = installerManager.planFor(token, file, targetPackage)
            val result = runCatching { apkInstaller.install(plan, file, targetPackage) }.getOrElse { error ->
                Log.w(TAG, "Unattended install failed for $targetPackage", error)
                null
            }

            if (result !is InstallResult.Success) continue

            recordInstall(item, targetPackage, plan.installType)
            markInstallResult(
                itemId = item.id,
                outcome = BatchInstallOutcome.INSTALLED,
                installedPackageName = targetPackage
            )
        }
    }

    /**
     * Reports a finished queue once, instead of once per app: a queue of eight would otherwise
     * ping eight times, and no single app finishing is something the user can act on.
     */
    private suspend fun announceCompletion() {
        val state = state.value ?: return
        if (!state.hasOutcome) return

        CompletionSound.announce(
            context = app,
            prefs = prefs,
            succeeded = state.succeeded > 0,
            // A queue stopped before its end closes quietly rather than sounding like a result
            playTone = !state.wasStopped
        ) { silent ->
            PatchingNotifications.showBatchResult(
                context = app,
                patched = state.succeeded,
                failed = state.failed,
                skipped = state.skipped,
                stopped = state.wasStopped,
                silent = silent
            )
        }
    }

    private suspend fun runQueue() {
        // Leftovers from a previous run are dropped here rather than when it finished, so its
        // patched APKs stayed installable for as long as the summary was on screen
        withContext(Dispatchers.IO) {
            runCatching { workspace.deleteRecursively() }
            workspace.mkdirs()
        }

        while (true) {
            val current = state.value ?: return
            val index = current.items.indexOfFirst { it.state.isRunnable }
            if (index < 0) return

            // A queue runs for long enough for its sources to be updated, and for an installed app to
            // be, so an app is planned again where it would not be patched as it was
            val planned = current.items[index]
            val item = if (resolver.isCurrent(planned)) planned else replan(planned)
            if (!item.state.isRunnable) {
                updateItem(index) { item }
                continue
            }

            val running = item.copy(state = BatchItemState.RUNNING)
            updateItem(index) { running }
            runItem(index, running)
        }
    }

    private suspend fun runItem(index: Int, item: BatchPatchItem) {
        // Published before the APK is prepared: copying one takes seconds, and until a run of
        // its own exists the screen would still be showing the previous app's finished steps
        val runProgress = withContext(Dispatchers.IO) {
            PatchRunProgress(
                context = app,
                scope = scope,
                totalPatches = item.patchCount,
                splitStepActive = item.source?.isSplitArchive() == true
            )
        }
        runProgress.startStallWatch()
        state.update { it.copy(activeIndex = index, activeRun = runProgress, preparingNext = false) }

        val selectedApp = withContext(Dispatchers.IO) { materialize(item) }
        if (selectedApp == null) {
            runProgress.stopStallWatch()
            updateItem(index) {
                it.copy(
                    state = BatchItemState.FAILED,
                    message = app.getString(R.string.batch_patch_source_unavailable)
                )
            }
            markRunOver()
            return
        }

        // Named after the item rather than the app, so two clones of it never share a path
        val outputFile = workspace.resolve("${item.id}.apk")

        val args = PatcherWorker.Args(
            input = selectedApp,
            output = outputFile.path,
            selectedPatches = item.selection,
            options = item.options,
            logger = runProgress.logger,
            onPatchCompleted = { runProgress.onPatchCompleted() },
            onPatchFailed = runProgress::onPatchFailed,
            onPatchingRestarted = { runProgress.onRestart() },
            onProgress = runProgress::onProgress,
            onTaskProgress = runProgress::onTaskProgress,
            patchSources = item.run.patchSources,
            announceCompletion = false,
            queuePosition = state.value?.let { it.position to it.total },
            useMount = item.useMount
        )

        val workId = workerRepository.launchExpedited<PatcherWorker, PatcherWorker.Args>(args)
        activeWorkId = workId
        var succeeded = false

        try {
            val finished = workManager.getWorkInfoByIdFlow(workId).first { it?.state?.isFinished == true }
            // The run stays as the active one, over as it is, until the next app has its own. Said
            // ahead of retaining the APKs, which takes seconds the run has no step for
            markRunOver()
            // The notification is the queue's again now that the worker is done, saying what comes next
            val preparingNext = state.value?.preparingNext == true
            foregroundHold?.update(
                OngoingContent(
                    app.getText(R.string.batch_patch_title),
                    app.getText(if (preparingNext) R.string.batch_patch_preparing_next else R.string.patcher_notification_text)
                )
            )

            when (finished?.state) {
                WorkInfo.State.SUCCEEDED -> {
                    val build = recorder.record(
                        run = item.run,
                        input = selectedApp,
                        apk = outputFile,
                        originalKept = finished.outputData.getBoolean(PatcherWorker.ORIGINAL_KEPT_KEY, false)
                    )
                    succeeded = true
                    updateItem(index) {
                        it.copy(state = BatchItemState.SUCCEEDED, patchedBuild = build, message = null)
                    }
                }

                WorkInfo.State.CANCELLED -> updateItem(index) { it.copy(state = BatchItemState.CANCELLED) }

                else -> {
                    val failure = finished?.outputData
                        ?.getString(PatcherWorker.FAILURE_MESSAGE_KEY)
                        ?.lineSequence()
                        ?.firstOrNull { it.isNotBlank() }
                    updateItem(index) {
                        it.copy(state = BatchItemState.FAILED, message = failure, failedPatch = runProgress.state.value.failedPatch)
                    }
                }
            }
        } finally {
            // Cancelling the queue cancels this coroutine mid-wait, and the stall watch runs on
            // the application scope, so it would otherwise poll forever
            withContext(NonCancellable) {
                activeWorkId = null
                runProgress.stopStallWatch()
                // The log goes with the run, so what the summary has to say of it is taken now
                val report = runProgress.report()
                updateItem(index) { it.copy(report = report) }
                withContext(Dispatchers.IO) { cleanupInput(item, selectedApp, succeeded) }
            }
        }
    }

    /**
     * The APK [item] is patched from, null where it is gone. Installed apps are copied into the
     * workspace here rather than during planning so excluded items never pay the cost.
     */
    private suspend fun materialize(item: BatchPatchItem): SelectedApp? = try {
        when (val source = item.source) {
            is BatchApkSource.SavedOriginal -> runApks.useSaved(
                item.packageName, SavedApkInfo(source.file.path, source.version, source.versionCode)
            )

            is BatchApkSource.UserFile -> SelectedApp(
                packageName = item.packageName,
                version = source.version,
                versionCode = source.versionCode,
                file = source.file,
                temporary = true
            ).takeIf { source.file.exists() }

            is BatchApkSource.Installed -> runApks.copyInstalled(
                packageName = item.packageName,
                apk = InstalledApkInfo(
                    version = source.version,
                    versionCode = source.versionCode,
                    apkPath = source.apkPath,
                    splitPaths = source.splitPaths
                ),
                directory = workspace
            )

            null -> null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Failed to prepare the APK of ${item.packageName}", e)
        null
    }

    /** Whether the source needs merging, known before it is copied into the workspace. */
    private fun BatchApkSource.isSplitArchive(): Boolean = when (this) {
        is BatchApkSource.Installed -> isSplit
        is BatchApkSource.SavedOriginal -> SplitArchive.isSplitArchive(file)
        is BatchApkSource.UserFile -> SplitArchive.isSplitArchive(file)
    }

    /** Deletes the copy of the APK [item] was patched from, once no later step of the queue takes it. */
    private fun cleanupInput(item: BatchPatchItem, selectedApp: SelectedApp, succeeded: Boolean) {
        if (!selectedApp.temporary) return
        // A file the user gave is there for a retry until its app is patched, and for a mount it is what
        // the stock app is restored from. An installed app is still on the device for both
        val stillNeeded = item.source is BatchApkSource.UserFile && (!succeeded || item.useMount)
        if (!stillNeeded) selectedApp.file.delete()
    }

    /** Marks the active run as over, with more apps to come or not. */
    private fun markRunOver() {
        state.update { it.copy(preparingNext = it.runnable.isNotEmpty()) }
    }

    private fun placeholder(target: BatchTarget) = BatchPatchItem(
        target = target,
        appName = target.packageName,
        source = null,
        selection = emptyMap(),
        options = emptyMap(),
        bundles = emptyList(),
        state = BatchItemState.NEEDS_APK
    )

    private fun updateItem(index: Int, transform: (BatchPatchItem) -> BatchPatchItem) {
        state.update { state ->
            state.copy(
                items = state.items.mapIndexed { i, item -> if (i == index) transform(item) else item }
            )
        }
    }

    /**
     * Applies [transform] only when a run exists. Progress callbacks arrive from the patcher
     * worker's own coroutines, so the compare-and-set loop below keeps concurrent updates
     * from overwriting each other.
     */
    private inline fun MutableStateFlow<BatchRunState?>.update(
        transform: (BatchRunState) -> BatchRunState
    ) {
        while (true) {
            val current = value ?: return
            val updated = transform(current)
            if (compareAndSet(current, updated)) return
        }
    }
}
