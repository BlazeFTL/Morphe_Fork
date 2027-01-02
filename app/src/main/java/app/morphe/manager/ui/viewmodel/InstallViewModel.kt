/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.morphe.manager.R
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.data.room.apps.installed.reinstallsByMount
import app.morphe.manager.domain.apk.AppDataResolver
import app.morphe.manager.domain.apk.LocalApkSources
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.apk.PackageOwner
import app.morphe.manager.domain.installer.*
import app.morphe.manager.domain.manager.AfterPatching
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.InstalledAppRepository
import app.morphe.manager.domain.repository.OriginalApkRepository
import app.morphe.manager.notification.OngoingContent
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.service.ForegroundWork
import app.morphe.manager.ui.model.ConflictAnswer
import app.morphe.manager.ui.model.InstallConflictReason
import app.morphe.manager.ui.model.InstallState
import app.morphe.manager.ui.model.PatchedApp
import app.morphe.manager.ui.model.UnavailableInstallerAnswer
import app.morphe.manager.ui.model.installConflictReason
import app.morphe.manager.util.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a running mount install is doing, in the words its button shows. */
@get:StringRes
val MountStage.labelRes: Int
    get() = when (this) {
        MountStage.RESTORING_STOCK -> R.string.mount_stage_restoring_stock
        MountStage.COPYING -> R.string.mount_stage_copying
        MountStage.MOUNTING -> R.string.mounting_ellipsis
    }

/**
 * Centralized view model for all installation operations, mounting/unmounting and exporting.
 * Handles installation with support for multiple installers (Standard, Shizuku, Root, External).
 */
class InstallViewModel(
    private val app: Application,
    private val messages: UserMessages,
    private val pm: PM,
    private val rootInstaller: RootInstaller,
    private val sessionInstaller: SessionInstaller,
    private val installerManager: InstallerManager,
    private val apkInstaller: ApkInstaller,
    private val prefs: PreferencesManager,
    private val appDataResolver: AppDataResolver,
    private val localApkSources: LocalApkSources,
    private val originalApkRepository: OriginalApkRepository,
    private val installedAppRepository: InstalledAppRepository,
    private val applicationScope: AppCoroutineScope,
    private val foregroundWork: ForegroundWork
) : ViewModel() {
    /** The [installer] an install was to go through, and the [reason] it cannot, where that is known. */
    data class UnavailableInstaller(
        val installer: InstallerManager.Entry,
        @StringRes val reason: Int?
    )

    /** The [conflict] that keeps [app] from being installed, see [InstallRequest.expects] for [isExpected]. */
    data class AppConflict(
        val app: PatchedApp,
        val conflict: InstallState.Conflict,
        val isExpected: Boolean
    )

    /**
     * A mount install about to put back an older stock version of [label] than the one installed.
     * Android keeps the app data across the downgrade, which an app that migrated it when updating
     * may no longer open.
     */
    data class MountDowngrade(
        val packageName: String,
        val label: String,
        val installedVersion: String,
        val stockVersion: String
    )

    /**
     * Mount operation state.
     */
    enum class MountOperation { UNMOUNTING, MOUNTING }

    private data class MountStockCandidate(
        val file: File,
        val info: PackageInfo
    )

    private data class MountInstallInputs(
        val patchedInfo: PackageInfo,
        val installedInfo: PackageInfo?,
        val stockFiles: List<File>
    )

    var installState by mutableStateOf<InstallState>(InstallState.Ready)
        private set

    var installedPackageName by mutableStateOf<String?>(null)
        private set

    /** Which installer to use for an app, named by its package. */
    val installerChoice = InstallQuestion<String, InstallerManager.Token>()

    /** How to go on without the installer picked. */
    val installerUnavailable = InstallQuestion<UnavailableInstaller, UnavailableInstallerAnswer>()

    /** Whether the stock app a mount restores may be older than the one installed. */
    val mountDowngrade = InstallQuestion<MountDowngrade, Boolean>()

    /** What to do about a conflict the screen does not show itself, see [InstallRequest.showsConflicts]. */
    val conflict = InstallQuestion<AppConflict, ConflictAnswer>()

    private val questions = listOf(installerChoice, installerUnavailable, mountDowngrade, conflict)

    /** Whether an install waits for the user to answer a question of its own. */
    val asksUser: Boolean get() = questions.any { it.subject != null }

    /** Installs one after another through this installer, see [InstallQueue]. */
    val installQueue = InstallQueue(this, app, messages)

    var mountOperation: MountOperation? by mutableStateOf(null)
        private set

    // The installs under way, with all they ask in between
    private var job: Job? = null
    private var foreground: ForegroundWork.Hold? = null

    // The install [installState] is about, for a conflict its screen shows to be settled
    private var shownRun: InstallRun? = null

    /**
     * Starts [work], the install of one app or of several, and ends in the state it returns. Does
     * nothing while an earlier one goes on.
     *
     * It outlives the screen, as the system keeps installing after the user walks away, and a result
     * left unrecorded shows the app as never patched. It is held in the foreground as [title] too,
     * since the system ends a process left without one.
     */
    internal fun start(@StringRes title: Int, work: suspend () -> InstallState) {
        // A second tap lands before the first one's checks are through
        if (job?.isActive == true) return
        // Taken here rather than in the coroutine, while the screen that started it is still up
        val hold = foregroundWork.hold(OngoingContent(app.getText(title)))
        foreground = hold
        job = applicationScope.launch(Dispatchers.Main.immediate) { hold.use { installState = work() } }
    }

    override fun onCleared() {
        // Nobody is left to answer, while an install the system is busy with goes on to its end
        questions.forEach { it.answer(null) }
    }

    /**
     * Asks about [subject] and returns the answer, null where the user backs out or has left the screen.
     * Nothing is installing meanwhile, so neither the state nor the foreground says so.
     */
    private suspend fun <S : Any, T : Any> InstallQuestion<S, T>.askUser(subject: S): T? {
        val hold = foreground ?: return null
        if (!viewModelScope.isActive) return null
        installState = InstallState.Ready
        return hold.letGoDuring { ask(subject) }
    }

    /** Reads the installers before the page offering them is opened, so that it opens with its list. */
    private fun readInstallersAhead(): Job = viewModelScope.launch { installerManager.preferredEntries.first() }

    /** Brings back the system dialog an [InstallState.Installing.awaitingConfirmation] install waits on. */
    fun reopenInstaller() = sessionInstaller.reopenConfirmation()

    /** Gives up on an [InstallState.Installing.awaitingConfirmation] install, as dismissing its dialog would. */
    fun cancelAwaitingInstall() = sessionInstaller.cancelConfirmation()

    /** Installs or mounts the app of [request]. */
    fun install(request: InstallRequest) {
        val run = runOf(request)
        start(run.title) {
            shownRun = run
            settle(run, attempt(run))
        }
    }

    /** [request] on its way, decided once whether it is mounted. */
    internal fun runOf(request: InstallRequest) = InstallRun(
        request = request,
        mounts = request.builtForMount || request.record?.reinstallsByMount(installerManager.mountsByDefault()) == true
    )

    private val InstallRun.title: Int
        @StringRes get() = if (mounts) R.string.mounting_ellipsis else R.string.installing_ellipsis

    /**
     * Installs or mounts the app of [run], asking what its installer needs answered on the way. Returns
     * how it ended: in a conflict where an app is in its way, and ready again where the user backed out.
     */
    internal suspend fun attempt(run: InstallRun): InstallState {
        foreground?.update(OngoingContent(app.getText(run.title)))
        val state = try {
            if (run.mounts) mountBuild(run.request) else installBuild(run)
        } catch (_: InstallCancelledException) {
            InstallState.Ready
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Install failed", e)
            InstallState.Error(app.getString(R.string.install_app_fail, e.simpleMessage() ?: e.javaClass.simpleName))
        }
        when (state) {
            is InstallState.Installed -> run.request.onInstalled(state.packageName)
            is InstallState.Conflict -> run.request.onFailed(state.hint.text(app.resources))
            is InstallState.Error -> run.request.onFailed(state.message)
            else -> run.request.onFailed(null)
        }
        return state
    }

    /**
     * Asks about the conflict [run] ended in, and about each that comes up once it is settled, until the
     * app is installed, fails, or is left at that. Any other [state] is returned as it is.
     */
    internal suspend fun settle(run: InstallRun, state: InstallState): InstallState {
        var current = state
        while (current is InstallState.Conflict) {
            val isExpected = run.request.expects(current)
            if (run.request.showsConflicts && !isExpected) break
            val answer = conflict.askUser(AppConflict(run.request.app, current, isExpected)) ?: return InstallState.Ready
            // Asked about once, so an uninstall given up on leaves the install to be started again
            if (!makeWay(run, current, answer)) return InstallState.Ready
            current = attempt(run)
        }
        return current
    }

    /**
     * Settles the conflict [installState] shows and goes on with the install. It stays shown where its
     * uninstall is given up on.
     */
    fun settleConflict(answer: ConflictAnswer) {
        val shown = installState as? InstallState.Conflict ?: return
        val run = shownRun ?: return
        start(run.title) { if (makeWay(run, shown, answer)) settle(run, attempt(run)) else shown }
    }

    /** Makes way for [run] as [answer] has it, false where the app in its way stays after all. */
    private suspend fun makeWay(run: InstallRun, conflict: InstallState.Conflict, answer: ConflictAnswer): Boolean {
        // Once an app is gone, its signature has nothing left to conflict with
        run.ignoresSignature = answer == ConflictAnswer.IGNORE_SIGNATURE
        return run.ignoresSignature || uninstall(conflict.packageName, run)
    }

    /** Installs the app of [run] through the installer picked for it or the preferred one. */
    private suspend fun installBuild(run: InstallRun): InstallState {
        val request = run.request
        if (run.installer == null && !request.isAutomatic && prefs.afterPatching.get() == AfterPatching.ASK_INSTALLER) {
            run.installer = pickInstaller(request.app) ?: return InstallState.Ready
        }
        installState = InstallState.Installing()

        // APK metadata reads parse the archive on disk; keep them off the main thread
        val packageInfo = withContext(Dispatchers.IO) {
            pm.requirePackageInfo(request.file, PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS)
        }
        conflictAhead(run, packageInfo)?.let { return it }
        val plan = planFor(run, packageInfo.packageName) ?: return InstallState.Ready
        return installThrough(plan, run, packageInfo.packageName)
    }

    /** The installer the user picks for [app], null where they back out. */
    private suspend fun pickInstaller(app: PatchedApp): InstallerManager.Token? {
        // The page reads them again itself, so those known are enough to open it at once
        if (installerManager.knownEntries == null) {
            // Only the wait is bounded, as a check for root can't be canceled midway
            val read = readInstallersAhead()
            withTimeoutOrNull(INSTALLERS_READ_WAIT) { read.join() }
        }
        return installerChoice.askUser(app.originalPackageName)
    }

    /**
     * How the app of [run] is installed as [packageName]. Where its installer is unavailable the user is
     * asked how to go on: a retry goes through that same installer, and a choice of another offers every
     * one in its place, for this install alone. Null where they back out.
     */
    private suspend fun planFor(run: InstallRun, packageName: String): InstallerManager.InstallPlan? {
        while (true) {
            // Plan resolution probes installer availability on disk; keep off main
            val resolved = withContext(Dispatchers.IO) {
                installerManager.resolvePlanWithStatus(run.request.file, packageName, tokenOverride = run.installer)
            }
            Log.d(TAG, "Resolved plan: ${resolved.plan::class.java.simpleName}")
            val token = resolved.preferredToken
            // Any other installer is stood in for by the fallback
            if (!resolved.preferredUnavailable || !(token.usesShizuku || token.usesRoot)) return resolved.plan

            val installer = withContext(Dispatchers.IO) { installerManager.describeEntry(token) }
            Log.d(TAG, "${installer.label} unavailable, asking how to go on")
            readInstallersAhead()
            val answer = installerUnavailable.askUser(UnavailableInstaller(installer, resolved.unavailabilityReason))
            run.installer = when (answer) {
                UnavailableInstallerAnswer.RETRY -> token
                UnavailableInstallerAnswer.CHOOSE_ANOTHER -> pickInstaller(run.request.app)
                null -> null
            } ?: return null
            installState = InstallState.Installing()
        }
    }

    /**
     * Installs the app of [run] as [packageName] through [plan]. The install itself is the same for every
     * caller, see [ApkInstaller].
     */
    private suspend fun installThrough(
        plan: InstallerManager.InstallPlan,
        run: InstallRun,
        packageName: String
    ): InstallState {
        val external = plan as? InstallerManager.InstallPlan.External
        external?.let { messages.show(R.string.installer_external_launched, it.installerLabel) }

        return when (val result = showingConfirmation { apkInstaller.install(plan, run.request.file, packageName) }) {
            InstallResult.Success -> {
                val recorded = run.request.onPersistApp(packageName, plan.installType)
                external?.let { messages.show(R.string.installer_external_success, it.installerLabel) }
                installed(packageName, recorded)
            }
            is InstallResult.Conflict -> conflictReported(run, packageName, result.message)
            is InstallResult.Failure -> when {
                result.message.isSignatureRejection() -> conflictReported(run, packageName, result.message)
                plan.token.usesShizuku -> InstallState.Error(formatShizukuInstallError(result.message))
                else -> installFailed(result.message)
            }
            is InstallResult.Unconfirmed ->
                InstallState.Error(app.getString(R.string.installer_external_timeout, result.installerLabel))
        }
    }

    /**
     * Runs [work] with [installState] telling while it waits on a system dialog. Only a session and an
     * uninstall wait on one they can lose, what goes through anything else reports its state alone.
     */
    private suspend fun <R> showingConfirmation(work: suspend () -> R): R = coroutineScope {
        val confirmation = launch {
            sessionInstaller.awaitingConfirmation.collect {
                installState = InstallState.Installing(awaitingConfirmation = it)
            }
        }
        work().also { confirmation.cancel() }
    }

    /**
     * Installs with root/mount.
     */
    private suspend fun mountBuild(request: InstallRequest): InstallState {
        val outputFile = request.file
        val packageName = request.app.originalPackageName
        installState = InstallState.Installing()
        var recorded = false
        var recordCreated = false
        // Until the new module is staged, a failure leaves the one already there untouched
        val hadModule = runCatching { rootInstaller.hasModuleCopies(packageName) }.getOrDefault(false)
        var moduleStaged = false

        try {
            val inputs = withContext(Dispatchers.IO) {
                val patchedInfo = pm.requirePackageInfo(outputFile)
                val savedOriginal = originalApkRepository.get(packageName)?.filePath?.let(::File)

                MountInstallInputs(
                    patchedInfo = patchedInfo,
                    installedInfo = pm.getPackageInfo(packageName),
                    stockFiles = listOfNotNull(request.stockApk, savedOriginal).filter { it.exists() }.distinct()
                )
            }

            val packageInfo = inputs.patchedInfo
            var stockInfo = inputs.installedInfo
            val label = with(pm) { packageInfo.label() }
            val patchedVersion = packageInfo.versionName?.takeUnless { it.isBlank() } ?: "unknown"
            // Bind mount only replaces the APK file, so matching versionName is enough;
            // versionCodes routinely differ across split-APK variants of the same release.
            fun PackageInfo.matchesPatched() =
                packageName == this.packageName &&
                        versionName == patchedVersion

            // Either file can be a split archive, read through its base module, so they are
            // only read when the installed app does not already match or does not read as stock
            suspend fun findRestorableStock() = withContext(Dispatchers.IO) {
                inputs.stockFiles.firstNotNullOfOrNull { file ->
                    rootInstaller.readStockInfo(file)
                        ?.takeIf { it.matchesPatched() }
                        ?.let { MountStockCandidate(file, it) }
                }
            }
            val restorableStock = if (stockInfo?.matchesPatched() == true) null else findRestorableStock()

            // Only worth waiting for when nothing here can restore the stock app, since the
            // install below reinstalls a matching one and waits for it on its own. The APK a fresh
            // build came from is that version already, so it never needs the wait
            if (request.stockApk == null && restorableStock == null && stockInfo != null && !stockInfo.matchesPatched()) {
                stockInfo = waitForInstalledStockVersion(
                    packageName = packageName,
                    versionName = patchedVersion
                ) ?: stockInfo
            }

            val stockMatchesPatched = stockInfo?.matchesPatched() == true

            val stockCandidate = restorableStock.takeUnless { stockMatchesPatched }

            // Check version mismatch for mount
            val stockVersion = stockInfo?.versionName
            if (stockInfo != null && !stockMatchesPatched && stockCandidate == null) {
                return InstallState.Error(
                    app.getString(
                        R.string.mount_version_mismatch_message,
                        patchedVersion,
                        stockVersion ?: "unknown"
                    )
                )
            }

            // Check for base APK - app must be installed for mount
            if (stockInfo == null) {
                if (stockCandidate == null || packageInfo.splitNames.isNotEmpty()) {
                    return InstallState.Error(app.getString(R.string.installer_hint_generic))
                }
            }

            // The stock app is installed again with downgrades allowed, so an older one only goes
            // over a newer install once the user agrees to it
            if (!allowsStock(label, stockInfo, stockCandidate?.info)) return InstallState.Ready

            // Install as root. The build is recorded once the module is staged, and before it
            // is switched in, so the record never trails what the module mounts at boot
            rootInstaller.install(
                outputFile,
                stockCandidate?.file,
                packageName,
                patchedVersion,
                label,
                repairStock = { findRestorableStock()?.file },
                onStage = { installState = InstallState.Installing(it) },
                onStaged = {
                    val hadRecord = installedAppRepository.get(packageName) != null
                    recorded = request.onPersistApp(packageInfo.packageName, InstallType.MOUNT)
                    recordCreated = recorded && !hadRecord
                    moduleStaged = true
                }
            )

            // Mount
            installState = InstallState.Installing(MountStage.MOUNTING)
            rootInstaller.mount(packageName)

            // Drop only caller-owned temporary inputs; persistent saved originals must survive
            // for future root mount updates.
            if (request.deletesStockApk) request.stockApk?.delete()

            return installed(packageName, recorded)
        } catch (e: Exception) {
            Log.e(TAG, "Mount install failed", e)

            // The previous module still mounts its own build at the next boot, or stays unmounted
            // when the installed app no longer matches it
            if (moduleStaged || !hadModule) {
                try {
                    rootInstaller.uninstall(packageName)
                } catch (_: Exception) {}
            }

            // The module is gone, so a record this attempt created would describe nothing,
            // while one that was already there keeps the saved build to install again
            if (recordCreated) {
                try {
                    installedAppRepository.get(packageName)?.let { installedAppRepository.delete(it) }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to remove the record of the failed mount", e)
                }
            }
            return mountFailed(e)
        }
    }

    /**
     * Puts a mount another version replaced back from the copies its root module keeps, for an app
     * whose saved builds are gone, see [RootInstaller.restoreFromModule].
     */
    fun restoreMountFromModule(packageName: String, version: String) = start(R.string.mounting_ellipsis) {
        installState = InstallState.Installing()
        try {
            val installed = withContext(Dispatchers.IO) { pm.getPackageInfo(packageName) }
            val stock = rootInstaller.moduleStockInfo(packageName)
            val label = installed?.let { with(pm) { it.label() } } ?: packageName
            if (!allowsStock(label, installed, stock)) return@start InstallState.Ready

            rootInstaller.restoreFromModule(packageName, version) { installState = InstallState.Installing(it) }
            installState = InstallState.Installing(MountStage.MOUNTING)
            rootInstaller.mount(packageName)
            installed(packageName)
        } catch (e: Exception) {
            // The module is kept, as it holds the only copies to try again from
            Log.e(TAG, "Mount restore failed", e)
            mountFailed(e)
        }
    }

    /**
     * Whether a mount install may put [stock] in place of the [installed] app, which it does with
     * downgrades allowed. The user is asked about one that is older.
     */
    private suspend fun allowsStock(label: String, installed: PackageInfo?, stock: PackageInfo?): Boolean {
        if (installed == null || stock == null || pm.getVersionCode(stock) >= pm.getVersionCode(installed)) return true
        Log.i(TAG, "Mount restores an older stock version of ${installed.packageName} - asking first")
        val allowed = mountDowngrade.askUser(
            MountDowngrade(
                packageName = installed.packageName,
                label = label,
                installedVersion = installed.versionName ?: "unknown",
                stockVersion = stock.versionName ?: "unknown"
            )
        ) == true
        if (allowed) installState = InstallState.Installing()
        return allowed
    }

    private fun mountFailed(e: Exception) = when (e) {
        is StockAppInstallException -> InstallState.Error(app.getString(R.string.mount_stock_restore_failed_message))
        is StockApkMismatchException -> InstallState.Error(app.getString(R.string.mount_stock_mismatch_message))
        else -> installFailed(e.simpleMessage() ?: e.javaClass.simpleName)
    }

    /**
     * Mount app (for root installer).
     */
    fun mount(packageName: String, version: String) = viewModelScope.launch {
        if (!stockMatchesMount(packageName, version)) return@launch
        runMountOperation(R.string.failed_to_mount, "Failed to mount") { mountStep(packageName) }
    }

    /**
     * Unmount app (for root installer).
     */
    fun unmount(packageName: String) = viewModelScope.launch {
        runMountOperation(R.string.failed_to_unmount, "Failed to unmount") { unmountStep(packageName) }
    }

    /**
     * Remount app (unmount then mount).
     */
    fun remount(packageName: String, version: String) = viewModelScope.launch {
        if (!stockMatchesMount(packageName, version)) return@launch
        runMountOperation(R.string.failed_to_mount, "Failed to remount") {
            unmountStep(packageName)
            mountStep(packageName)
        }
    }

    /**
     * Whether the installed stock app is the [version] a mount was built for, reporting the
     * mismatch otherwise, as a mount over another version would not run.
     */
    private suspend fun stockMatchesMount(packageName: String, version: String): Boolean {
        val stockVersion = getInstalledStockVersion(packageName, version)
        if (stockVersion == null || stockVersion == version) return true
        installState = InstallState.Error(app.getString(R.string.mount_version_mismatch_message, version, stockVersion))
        return false
    }

    private suspend fun runMountOperation(
        @StringRes failureMessage: Int,
        logMessage: String,
        steps: suspend () -> Unit
    ) {
        try {
            steps()
        } catch (e: Exception) {
            messages.show(failureMessage, e.simpleMessage())
            Log.e(TAG, logMessage, e)
        } finally {
            mountOperation = null
        }
    }

    private suspend fun mountStep(packageName: String) {
        mountOperation = MountOperation.MOUNTING
        messages.show(R.string.mounting_ellipsis)
        rootInstaller.mount(packageName)
        messages.show(R.string.mounted)
    }

    private suspend fun unmountStep(packageName: String) {
        mountOperation = MountOperation.UNMOUNTING
        messages.show(R.string.unmounting_ellipsis)
        rootInstaller.unmount(packageName)
        messages.show(R.string.unmounted)
    }

    /**
     * Uninstalls [packageName] for the app of [run] to take its place, silently where that goes through
     * Shizuku. False where the user keeps the app or the system refuses.
     */
    private suspend fun uninstall(packageName: String, run: InstallRun): Boolean {
        installState = InstallState.Installing()
        return try {
            // Removed outside the manager since the conflict came up, it leaves nothing to uninstall
            val isHere = withContext(Dispatchers.IO) { pm.packageOwner(packageName) } == PackageOwner.USER
            if (isHere && !(run.goesThroughShizuku() && uninstallWithShizuku(packageName))) {
                showingConfirmation { sessionInstaller.uninstall(packageName) }
            }
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // A dismissed dialog says enough by itself, while a refusal is reported
            if (e !is UninstallCancelledException) messages.show(R.string.uninstall_app_fail, e.simpleMessage())
            false
        }
    }

    /**
     * Uninstalls [packageName], which another key signed, where the settings have an automatic install
     * through Shizuku do so unasked. False where it is still in the way.
     */
    private suspend fun uninstallUnasked(packageName: String, run: InstallRun): Boolean {
        if (!run.request.isAutomatic) return false
        if (!prefs.autoUninstallWithShizuku.get()) return false
        if (!run.goesThroughShizuku()) return false
        // Only a package held by this user is removed by an uninstall here
        if (withContext(Dispatchers.IO) { pm.packageOwner(packageName) } != PackageOwner.USER) return false

        Log.i(TAG, "Auto-uninstalling $packageName before Shizuku auto-install")
        return uninstallWithShizuku(packageName)
    }

    /** Uninstalls [packageName] without a dialog, false where it is still there after that. */
    private suspend fun uninstallWithShizuku(packageName: String): Boolean =
        when (val result = sessionInstaller.uninstallShizuku(packageName)) {
            UninstallResult.Success -> waitUntilPackageRemoved(packageName).also { removed ->
                if (!removed) Log.w(TAG, "Shizuku uninstall reported success but $packageName is still installed")
            }
            is UninstallResult.Failure -> {
                Log.w(TAG, "Shizuku uninstall failed for $packageName: ${result.message}")
                withContext(Dispatchers.IO) { pm.getPackageInfo(packageName) == null }
            }
        }

    private suspend fun waitUntilPackageRemoved(packageName: String): Boolean {
        val timeoutAt = SystemClock.uptimeMillis() + UNINSTALL_VERIFY_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < timeoutAt) {
            if (withContext(Dispatchers.IO) { pm.getPackageInfo(packageName) == null }) {
                return true
            }
            delay(UNINSTALL_VERIFY_POLL_MS.milliseconds)
        }
        return withContext(Dispatchers.IO) { pm.getPackageInfo(packageName) == null }
    }

    /** Whether Shizuku is there to uninstall with for an install that goes through it. */
    private suspend fun InstallRun.goesThroughShizuku(): Boolean =
        (installer ?: installerManager.getPreferredToken()).usesShizuku && withContext(Dispatchers.IO) {
            sessionInstaller.shizukuAvailability().available
        }

    /** Opens [packageName], the app just installed unless another is named. */
    fun openApp(packageName: String? = installedPackageName) {
        packageName?.let { pm.launch(it) }
    }

    private suspend fun getInstalledStockVersion(packageName: String, expectedVersion: String): String? {
        val currentVersion = withContext(Dispatchers.IO) {
            pm.getPackageInfo(packageName)?.versionName
        }
        if (currentVersion == null || currentVersion == expectedVersion) return currentVersion

        return waitForInstalledStockVersion(packageName, expectedVersion)?.versionName ?: currentVersion
    }

    private suspend fun waitForInstalledStockVersion(
        packageName: String,
        versionName: String
    ): PackageInfo? {
        var matchingInfo: PackageInfo? = null
        withTimeoutOrNull(STOCK_INSTALL_SETTLE_TIMEOUT) {
            while (matchingInfo == null) {
                val info = withContext(Dispatchers.IO) { pm.getPackageInfo(packageName) }
                if (info?.versionName == versionName) {
                    matchingInfo = info
                } else {
                    delay(STOCK_INSTALL_SETTLE_POLL)
                }
            }
        }
        return matchingInfo
    }

    /** Reports [packageName] as installed, and tells the user when no record of it was [recorded]. */
    private fun installed(packageName: String, recorded: Boolean = true): InstallState {
        installedPackageName = packageName
        appDataResolver.invalidate(packageName)
        if (!recorded) messages.show(R.string.install_app_not_recorded, long = true)
        return InstallState.Installed(packageName)
    }

    private fun installFailed(reason: String?) = InstallState.Error(
        app.getString(R.string.install_app_fail, reason ?: app.getString(R.string.patcher_unknown_error))
    )

    private fun formatShizukuInstallError(message: String?): String {
        val raw = message?.takeIf { it.isNotBlank() }
        val lower = raw.orEmpty().lowercase()
        val summary = when {
            "permission" in lower || "denied" in lower ->
                app.getString(R.string.installer_shizuku_error_permission)
            "timed out" in lower || "timeout" in lower ->
                app.getString(R.string.installer_shizuku_error_timeout)
            "downgrade" in lower ->
                app.getString(R.string.installer_shizuku_error_downgrade)
            "update_incompatible" in lower ||
                    "signatures do not match" in lower ||
                    "signature" in lower ->
                app.getString(R.string.installer_shizuku_error_signature)
            "invalid_apk" in lower ||
                    "parse_error" in lower ||
                    "failed to parse" in lower ->
                app.getString(R.string.installer_shizuku_error_invalid_apk)
            "user_restricted" in lower ||
                    "failed_user" in lower ||
                    "profile" in lower ->
                app.getString(R.string.installer_shizuku_error_user_profile)
            else -> raw ?: app.getString(R.string.patcher_unknown_error)
        }

        return if (raw != null && raw != summary) {
            app.getString(R.string.installer_shizuku_install_fail_with_details, summary, raw)
        } else {
            app.getString(R.string.installer_shizuku_install_fail, summary)
        }
    }

    /**
     * What keeps the APK of [run], described by [packageInfo], from being installed, as far as it shows
     * without trying. Null where nothing does.
     */
    private suspend fun conflictAhead(run: InstallRun, packageInfo: PackageInfo): InstallState.Conflict? {
        val apk = run.request.file
        val packageName = packageInfo.packageName
        val existingInfo = withContext(Dispatchers.IO) { pm.getPackageInfo(packageName) }

        // Check version - can't downgrade
        if (existingInfo != null && pm.getVersionCode(packageInfo) < pm.getVersionCode(existingInfo)) {
            Log.i(TAG, "Version downgrade detected - showing conflict")
            return conflictWith(packageName, apk)
        }
        if (run.ignoresSignature) return null

        // Check signature mismatch before launching the installer - avoids
        // INSTALL_FAILED_UPDATE_INCOMPATIBLE from the system PackageInstaller. A copy in
        // another profile or the archive blocks the install as much as one installed here
        val mismatch = withContext(Dispatchers.IO) { pm.hasSignatureMismatch(packageName, apk) }
        if (mismatch && !uninstallUnasked(packageName, run)) {
            Log.i(TAG, "Signature mismatch detected for $packageName - showing conflict")
            return signatureConflict(run, packageName)
        }

        // Apps of the original developer can hold permissions it declares, which only one signer may
        val holders = withContext(Dispatchers.IO) { pm.foreignPermissionHolders(packageInfo, apk) }
        return permissionConflict(holders)?.also {
            Log.i(TAG, "Permissions of $packageName are held by ${holders.map { it.packageName }}")
        }
    }

    /** What the system turned the APK of [run] down for with [message], a conflict where an app is in its way. */
    private suspend fun conflictReported(run: InstallRun, packageName: String, message: String?): InstallState {
        Log.i(TAG, "Signature conflict for $packageName")
        val permissionConflict = if (message.isPermissionRejection()) permissionConflict(run.request.file, message) else null
        return when {
            permissionConflict != null -> permissionConflict
            withContext(Dispatchers.IO) { pm.packageOwner(packageName) } != null -> signatureConflict(run, packageName)
            // The system compared it with a copy it doesn't show here, which another user or profile holds
            message.isCertificateRejection() -> InstallState.Conflict(packageName, owner = PackageOwner.ELSEWHERE)
            // A package the system does not know at all - not a real signature conflict (e.g. renamed package)
            else -> installFailed(message)
        }
    }

    /**
     * The conflict of [run] with [packageName], offering the signature bypass only when the certificates
     * are the actual blocker, the device has root, and the current attempt did not already skip
     * the check. Reading the signatures beats parsing installer output, because the platform
     * reports downgrades and certificate mismatches through the same conflict status.
     */
    private suspend fun signatureConflict(run: InstallRun, packageName: String): InstallState.Conflict {
        val apk = run.request.file
        val canIgnore = !run.ignoresSignature && withContext(Dispatchers.IO) {
            rootInstaller.hasRootAccess() && pm.hasSignatureMismatch(packageName, apk)
        }
        return conflictWith(packageName, apk, canIgnore)
    }

    /**
     * Conflict over permissions [holders] hold, or null when there are none. It names the first holder
     * this user can uninstall, so each uninstall and the retry after it move on to the next.
     */
    private suspend fun permissionConflict(holders: List<PackageInfo>): InstallState.Conflict? {
        if (holders.isEmpty()) return null
        val owned = withContext(Dispatchers.IO) {
            holders.map { it to (pm.packageOwner(it.packageName) ?: PackageOwner.USER) }
        }
        val [next, owner] = owned.firstOrNull { [_, owner] -> owner == PackageOwner.USER } ?: owned.first()
        val labels = withContext(Dispatchers.IO) { owned.map { [info, _] -> with(pm) { info.label() } } }
        return InstallState.Conflict(next.packageName, owner = owner, permissionHolders = labels)
    }

    /**
     * [permissionConflict] for the [apk] the system turned down with [message], down to the one holder
     * the message names for a permission group, which [PM.foreignPermissionHolders] leaves out.
     */
    private suspend fun permissionConflict(apk: File, message: String?): InstallState.Conflict? {
        val holders = withContext(Dispatchers.IO) {
            val info = pm.getPackageInfo(apk, PackageManager.GET_PERMISSIONS) ?: return@withContext emptyList()
            pm.foreignPermissionHolders(info, apk).ifEmpty {
                listOfNotNull(message?.let(OWNED_BY::find)?.groupValues?.get(1)?.let(pm::getKnownPackageInfo))
            }
        }
        return permissionConflict(holders)
    }

    private suspend fun conflictWith(packageName: String, apk: File, canIgnoreSignatureMismatch: Boolean = false) =
        withContext(Dispatchers.IO) {
            val keys = pm.keyConflict(packageName, apk)
            InstallState.Conflict(
                packageName,
                canIgnoreSignatureMismatch,
                owner = pm.packageOwner(packageName) ?: PackageOwner.USER,
                reason = conflictReason(packageName, apk, keysDiffer = keys != null),
                keys = keys
            )
        }

    private suspend fun conflictReason(packageName: String, apk: File, keysDiffer: Boolean): InstallConflictReason {
        val installedInfo = pm.getPackageInfo(packageName)
        val apkInfo = pm.getPackageInfo(apk)
        return installConflictReason(
            keysDiffer = keysDiffer,
            olderThanInstalled = installedInfo != null && apkInfo != null &&
                    pm.getVersionCode(apkInfo) < pm.getVersionCode(installedInfo),
            installedIsPatched = keysDiffer && localApkSources.isPatchedInstall(packageName)
        )
    }

    /**
     * True for package manager output meaning the install was rejected over differing certificates, of
     * the installed app or of an app holding permissions the patched app declares.
     */
    private fun String?.isSignatureRejection() = isCertificateRejection() || isPermissionRejection()

    private fun String?.isCertificateRejection(): Boolean {
        val text = this?.lowercase() ?: return false
        return "update_incompatible" in text || "signatures do not match" in text
    }

    private fun String?.isPermissionRejection() = this?.contains("DUPLICATE_PERMISSION", ignoreCase = true) == true

    companion object {
        private const val TAG = "Morphe Install"

        // How the system names the app holding the permission or group an install redeclares
        private val OWNED_BY = Regex("""already owned by ([\w.]+)""")
        private const val UNINSTALL_VERIFY_TIMEOUT_MS = 10_000L
        private const val UNINSTALL_VERIFY_POLL_MS = 250L
        private val STOCK_INSTALL_SETTLE_TIMEOUT = 30.seconds
        private val STOCK_INSTALL_SETTLE_POLL = 1.seconds

        // Past this a tap on Install looks ignored
        private val INSTALLERS_READ_WAIT = 300.milliseconds
    }
}
