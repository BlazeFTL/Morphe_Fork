/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.morphe.manager.R
import app.morphe.manager.data.room.apps.installed.InstalledApp
import app.morphe.manager.data.room.apps.installed.trackingKey
import app.morphe.manager.domain.apk.*
import app.morphe.manager.domain.batch.BatchPatchCoordinator
import app.morphe.manager.domain.bundles.*
import app.morphe.manager.domain.installer.InstallerManager
import app.morphe.manager.domain.manager.*
import app.morphe.manager.domain.repository.*
import app.morphe.manager.domain.selection.PatchSelectionUtils.restrictTo
import app.morphe.manager.domain.selection.PickedConfiguration
import app.morphe.manager.domain.selection.RunPlan
import app.morphe.manager.domain.selection.RunPlanner
import app.morphe.manager.domain.selection.RunRequest
import app.morphe.manager.domain.selection.SavedPatchConfiguration
import app.morphe.manager.domain.selection.appliedPatches
import app.morphe.manager.domain.selection.patchDeclaresPackageName
import app.morphe.manager.domain.selection.pendingConfigurationKey
import app.morphe.manager.domain.selection.selectsRename
import app.morphe.manager.domain.selection.toRunSource
import app.morphe.manager.domain.worker.PatcherWorker
import app.morphe.manager.domain.worker.WorkerRepository
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.patcher.patch.*
import app.morphe.manager.patcher.runtime.PatcherProcesses
import app.morphe.manager.ui.model.*
import app.morphe.manager.ui.model.navigation.PatcherInput
import app.morphe.manager.ui.model.navigation.Screen
import app.morphe.manager.util.*
import app.morphe.patcher.patch.AppTarget
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.firstOrNull

/**
 * What the patch flow knows of the run it sets up, from the app it was started for to where an
 * APK of it can be had. Gone once the run starts or is given up, so nothing of one run carries
 * into the next.
 *
 * @param packageName The app being patched, null for one no source names.
 * @param origin The screen the run was started from, which its first step opens over.
 * @param repatchPackageName The tracked install the run rebuilds, or null when it produces a
 *   separate one. Patching an app that is already installed keeps that install, so a run has to
 *   say which of an app's installs it is aimed at before it can replace anything.
 * @param selectedVersion The version an APK is looked for at, the recommended one until another
 *   is picked. Sources share versions, so the pick names its source too, which answers for an
 *   APK of that version.
 * @param versionPicked Whether [selectedVersion] was picked by hand rather than preselected. Only
 *   a pick by hand narrows the run to the source it was made under.
 * @param bundleUid The source picked in simple mode, which the run patches from.
 * @param installedVersion The unpatched version the device has right now, which the version list
 *   marks even when [installedApk] is not offered as a source, and which is called out when it is
 *   past every version the patches target.
 * @param stockAppInstalled Whether a mount install would have the app itself to overlay, which a
 *   patched build under the same package name is not. Null until it is looked up.
 * @param useMount Whether the build is mounted, chosen before patching on a rooted device.
 * @param allowIncompatible Whether the run reaches patches that declare other app versions.
 */
data class PatchFlowSession(
    override val packageName: String?,
    override val appName: String,
    val origin: Screen,
    val repatchPackageName: String? = null,
    override val recommendedVersion: AppTarget? = null,
    override val compatibleVersions: List<BundledAppTarget> = emptyList(),
    override val selectedVersion: BundledAppTarget? = null,
    val versionPicked: Boolean = false,
    val bundleUid: Int? = null,
    override val savedApk: SavedApkInfo? = null,
    override val installedApk: InstalledApkInfo? = null,
    override val installedVersion: String? = null,
    val stockAppInstalled: Boolean? = null,
    val useMount: Boolean = false,
    val allowIncompatible: Boolean = false,
    override val downloadUrl: String? = null,
    override val hiddenSources: Int = 0
) : ApkRequest {
    override val lacksMountTarget: Boolean get() = useMount && stockAppInstalled != true
}

/**
 * Sets up a run of the patcher for one app: finds the APK through the screens of [Screen.RunStep],
 * checks it, settles the patches, and opens the patcher on the run. Going back from the first of
 * those screens cancels the run.
 */
class PatchFlow(
    private val scope: CoroutineScope,
    private val navigator: Navigator,
    private val app: Application,
    private val messages: UserMessages,
    private val patchBundleRepository: PatchBundleRepository,
    private val sourceMuteRepository: SourceMuteRepository,
    private val savedConfiguration: SavedPatchConfiguration,
    private val prefs: PreferencesManager,
    private val installerManager: InstallerManager,
    private val batchPatchCoordinator: BatchPatchCoordinator,
    private val workerRepository: WorkerRepository,
    private val downloadUrlResolver: DownloadUrlResolver,
    private val localApkSources: LocalApkSources,
    private val apks: RunApks,
    private val versionCatalog: AppVersionCatalog,
    private val selectionSetRepository: SelectionSetRepository,
    private val patcherProcesses: PatcherProcesses,
    private val runPlanner: RunPlanner,
    /** Asks what is to be settled before a run is set up, over the screen it is started from. */
    val guard: RunGuard,
    downloadedApkFinder: DownloadedApkFinder
) : RunSetup {
    private val steps = RunSteps(navigator, queue = null, onLeft = ::cancel)

    /** The run being set up, null while there is none. */
    var session by mutableStateOf<PatchFlowSession?>(null)
        private set

    override val apkRequest: ApkRequest? get() = session

    override var sourceQuestion by mutableStateOf<SourceQuestion?>(null)
        private set

    override var patchChoice by mutableStateOf<PatchSelectionEditor?>(null)
        private set

    /**
     * Whether the user is asked to mount the build or install it, which decides the patches that apply.
     * That stays up until the run has moved on, so it is not answered twice in the meantime.
     */
    var asksInstallMode by mutableStateOf(false)
        private set

    override val downloadedApk = DownloadedApkLookup(downloadedApkFinder) { apk ->
        useApk(Uri.fromFile(apk.file))
    }

    private val apkWork = BusyCount()

    /** True while a picked APK is loaded and checked in the background. */
    val isProcessingApk: Boolean get() = apkWork.isBusy

    // The APK the run has, whose file is the flow's to delete until the patcher takes it over
    private var heldApp: SelectedApp? = null

    // What is wrong with the held APK that the user chose to patch it despite
    private var acceptedProblems = emptySet<ApkProblem>()

    // The step the run is moving on with. The screen that started it stays up until the next one
    // takes its place, so it is not answered twice in the meantime
    private var stepJob: Job? = null

    // The APK being loaded and checked, let go of along with the run
    private var apkJob: Job? = null

    // The redirect being resolved, given up for the next one when the user comes back for another version
    private var downloadRedirectJob: Job? = null

    // The file picked last, with the icon and label read from it
    private var pickedApk: GivenApk.Usable? = null

    private val appMetadata get() = patchBundleRepository.appMetadata.value

    private suspend fun isExpertMode() = prefs.useExpertMode.get()

    /**
     * Sets up a run for [packageName]. Simple mode asks for the source first where several have
     * patches for it. The screen saying where the APK comes from follows, which simple mode skips
     * where the original kept from an earlier run is the recommended version.
     *
     * @param repatchedPackageName The tracked install to rebuild. Null starts an install of its
     *   own, which is how an app that is already patched gets a second, cloned copy.
     * @param patchedFrom The sources the rebuilt install was patched from, which settle the
     *   version suggested for it, see [targetsFor].
     */
    fun start(
        packageName: String,
        repatchedPackageName: String? = null,
        patchedFrom: Set<Int> = emptySet()
    ) = startAfresh(packageName) {
        session = sessionFor(packageName, repatchedPackageName, patchedFrom)
        findApk(packageName)
    }

    /**
     * Starts setting a run up with [start], in place of the one being set up. The patcher works on one
     * app at a time and a run started meanwhile would end the one under way, so it is refused instead.
     *
     * @param packageName The app to patch, null for one only its APK tells.
     */
    private fun startAfresh(packageName: String? = null, start: suspend () -> Unit) {
        // A run still on its way to a screen gives way, or it would go on in the session of this one
        cancel()
        moveOn {
            when {
                batchPatchCoordinator.isRunning -> messages.show(R.string.batch_patch_in_progress)
                workerRepository.isActive<PatcherWorker>() -> messages.show(R.string.patcher_in_progress)
                // What is known of the run is read only now, as the user may have the sources updated first
                else -> guard.pass(packageName) {
                    // Started while the user picks the APK and patches, so patching does not wait for it
                    patcherProcesses.startAhead()
                    start()
                }
            }
        }
    }

    /** Rebuilds [app] from the app it was patched from, over the install it is tracked as. */
    fun repatch(app: InstalledApp) =
        start(app.originalPackageName, app.trackingKey, app.appliedPatches.keys)

    /**
     * What the run calls [packageName]: the name the sources give it, see
     * [PatchBundleRepository.appDisplayNames], or else the label of the file picked for it, which
     * names an app they do not.
     */
    private fun appNameFor(packageName: String): String = patchBundleRepository.appDisplayNames.value[packageName]
        ?: pickedApk?.takeIf { it.app.packageName == packageName }?.label
        ?: KnownApps.getAppName(packageName)

    /** Every version the sources cover for [packageName]. */
    private suspend fun versionsOf(packageName: String) =
        versionCatalog.loadedCompatibleVersions()[packageName].orEmpty()

    /** A fresh run for [packageName], seeded from the current bundle data. */
    private suspend fun sessionFor(
        packageName: String,
        repatchedPackageName: String? = null,
        patchedFrom: Set<Int> = emptySet()
    ): PatchFlowSession {
        val versions = versionsOf(packageName)
        // A rebuild is suggested the version its home card names, out of every one shown
        val recommended = versions.targetsFor(build = null, patchedFrom).recommendedEntry()
        return PatchFlowSession(
            packageName = packageName,
            appName = appNameFor(packageName),
            origin = navigator.screens.last(),
            repatchPackageName = repatchedPackageName,
            recommendedVersion = recommended?.target,
            compatibleVersions = versions,
            // The version list shows it picked, so it answers for the APK as a pick by hand would
            selectedVersion = recommended
        )
    }

    /** A fresh run for an app only its APK tells, called [name] until then. */
    private fun sessionForAnyApp(name: String) =
        PatchFlowSession(packageName = null, appName = name, origin = navigator.screens.last())

    /**
     * The source answering for [app]: the one picked in simple mode, or in expert mode the one the
     * version was picked under, once the APK turns out to be that version. Null leaves it to every
     * source.
     */
    private fun chosenBundleUidFor(app: SelectedApp): Int? {
        val current = session ?: return null
        current.bundleUid?.let { return it }
        // Simple mode offers no versions to pick from, so its recommended one stands for no choice
        if (!prefs.useExpertMode.getBlocking()) return null
        return current.selectedVersion?.takeIf { it.target.version == app.version }?.bundleUid
    }

    /** Opens [step] in place of those the run went through so far. */
    private fun advanceTo(step: Screen.RunStep) {
        asksInstallMode = false
        steps.advanceTo(step, origin = session?.origin ?: Screen.Home)
    }

    private suspend fun findApk(packageName: String) {
        patchBundleRepository.sourceForNewerManager(packageName)?.let { return tellManagerOutdated(it) }

        // Check if every declared version is incompatible with the current device SDK
        val versions = versionsOf(packageName).offered()
        val allIncompatible = versions.isNotEmpty() && versions.none { it.installableOnDevice() }
        if (allIncompatible) {
            showProblem(packageName, ApkProblem.NoCompatibleVersions)
            return
        }

        // In simple mode: if multiple bundles cover this package, ask the user to pick one
        // before looking for the APK so the correct recommended version is used
        if (!isExpertMode()) {
            val candidates = withContext(Dispatchers.IO) {
                patchBundleRepository.simpleSourceChoices(packageName)
            }
            if (candidates.size > 1) {
                askForSource(packageName, candidates)
                return
            }
        }

        findApkOnDevice(packageName)
    }

    /**
     * Tells that [source] waits for a newer version of this app. The run stays at its screen, where
     * something else can be picked, and is over where it has none open yet.
     */
    private fun tellManagerOutdated(source: PatchBundleInfo) {
        asksInstallMode = false
        if (steps.isEmpty) endRun()
        navigator.open(Screen.ManagerOutdated(source.uid, source.name, source.missingPatcher.orEmpty()))
    }

    /** Asks which of [choices] to patch [packageName] from. */
    private suspend fun askForSource(
        packageName: String,
        choices: List<Pair<PatchBundleInfo.Scoped, Set<String>>>
    ) {
        sourceQuestion = SourceQuestion(
            packageName = packageName,
            appName = session?.appName ?: appNameFor(packageName),
            choices = choices,
            versions = versionsOf(packageName)
        )
        advanceTo(Screen.SourceChoice())
    }

    /**
     * Called when the user picks a source in simple mode. Before the APK is known, the source
     * settles the version to look for and the search for the APK goes on with it; after, the held
     * APK is patched from it.
     */
    override fun chooseSource(bundleUid: Int, rememberChoice: Boolean) = moveOn {
        val question = sourceQuestion ?: return@moveOn
        val packageName = question.packageName
        patchBundleRepository.sourceForNewerManager(packageName, bundleUid)?.let {
            return@moveOn tellManagerOutdated(it)
        }

        // Settles the question for good rather than for this run: the sources turned down here
        // stop being offered for this app, so there is nothing left to ask next time.
        // Written before moving on, so the screen the APK comes from already counts them as hidden
        if (rememberChoice) {
            val offeredUids = question.choices.mapTo(mutableSetOf()) { [bundle, _] -> bundle.uid }
            withContext(Dispatchers.IO) {
                sourceMuteRepository.keepOnly(packageName, bundleUid, offeredUids)
            }
        }

        session = session?.copy(bundleUid = bundleUid)
        heldApp?.let { app ->
            startPatchingWithApp(app)
            return@moveOn
        }

        // Update recommended version to the one the chosen bundle will be used at
        versionsOf(packageName).filter { it.bundleUid == bundleUid }.recommendedEntry()?.let { recommended ->
            session = session?.copy(recommendedVersion = recommended.target, selectedVersion = recommended)
        }

        findApkOnDevice(packageName)
    }

    /**
     * Looks for what the device has of [packageName] already. Decides whether to auto-use the saved
     * APK or to ask where the APK comes from.
     */
    private suspend fun findApkOnDevice(packageName: String) {
        // Load saved APK (Room + AppDataResolver) and installed app (PackageManager) in
        // parallel. The device is asked about in both modes, because the version list marks the
        // installed version even where the installed APK itself is not offered as a source
        val expertMode = isExpertMode()
        coroutineScope {
            val savedJob = async(Dispatchers.IO) { localApkSources.saved(packageName) }
            val installedJob = async(Dispatchers.IO) { localApkSources.installed(packageName) }
            val hiddenJob = async(Dispatchers.IO) { patchBundleRepository.hiddenSourceCount(packageName) }
            val saved = savedJob.await()
            val hidden = hiddenJob.await()
            session = session?.copy(
                savedApk = saved,
                hiddenSources = hidden,
                useMount = installerManager.mountsByDefault()
            )
            applyInstalledAppSource(installedJob.await(), offersApk = expertMode)
        }

        val current = session ?: return
        val shouldAutoUseSaved = !expertMode &&
                current.savedApk?.isCopyOf(current.selectedVersion) == true

        if (shouldAutoUseSaved) {
            useSavedApk()
        } else {
            advanceTo(Screen.ApkSource())
        }
    }

    /**
     * Stores the installed-app lookup, keeping the APK only when its version can be patched
     * so every caller offers the installed source under the same condition. [offersApk] is what
     * the flow itself allows: simple mode hides the button rather than the app behind it.
     */
    private fun applyInstalledAppSource(source: InstalledAppSource, offersApk: Boolean = true) {
        session = session?.let { current ->
            current.copy(
                stockAppInstalled = source.hasStockInstall,
                installedVersion = source.version,
                installedApk = source.apk
                    .takeIf { offersApk }
                    .patchableBy(current.compatibleVersions)
            )
        }
    }

    override fun selectVersion(version: BundledAppTarget) {
        session = session?.copy(selectedVersion = version, versionPicked = true)
    }

    override fun useInstalledApk() {
        val packageName = session?.packageName ?: return
        val installed = session?.installedApk ?: return
        takeApk { copyOfInstalled(packageName, installed) }
    }

    /** The APK [info] describes of the installed [packageName], null where it could not be copied. */
    private suspend fun copyOfInstalled(packageName: String, info: InstalledApkInfo): SelectedApp? = try {
        apks.copyInstalled(packageName, info)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(LOG_TAG, "Failed to prepare installed APK", e)
        messages.show(R.string.home_invalid_apk_io_error)
        null
    }

    /**
     * Gives the run the APK [load] gets, in place of one it had, and goes on with it, with the flow
     * showing as busy meanwhile. Where [load] gets none, having told the user why, the run is back at
     * the screen the APK was asked for on, or over without one.
     */
    private fun takeApk(load: suspend () -> SelectedApp?) {
        apkJob = scope.launch {
            apkWork.during {
                val app = load()
                if (app != null) {
                    hold(app)
                    processSelectedApp(app)
                } else if (steps.isEmpty) {
                    endRun()
                }
            }
        }
    }

    /** Has the run keep [app] until the patcher takes it, instead of one picked before. */
    private fun hold(app: SelectedApp) {
        if (app != heldApp) heldApp?.discard()
        heldApp = app
        acceptedProblems = emptySet()
    }

    /**
     * Handles a helper result where the user installed the target app outside Morphe.
     *
     * Reached in simple mode too, where the installed source is otherwise hidden: the helper is
     * opt-in and the hand-off was confirmed, so the app store is the whole point of the request.
     */
    override fun onHelperInstalledAppChosen(packageName: String) =
        takeApk { apkInstalledByHelper(packageName) }

    /** The APK of [packageName] as a helper had it installed, null where the hand-off ends without one. */
    private suspend fun apkInstalledByHelper(packageName: String): SelectedApp? {
        val pending = session?.packageName
        if (pending != null && pending != packageName) {
            // The helper answered about an app the user never asked to patch
            messages.show(R.string.home_apk_helper_wrong_package)
            advanceTo(Screen.ApkSource())
            return null
        }

        // A hand-off through an app store can outlive Morphe, so the flow is rebuilt from the
        // bundle data. Unknown packages are refused because without their compatible versions
        // there is nothing left to check the installed build against
        if (pending == null) {
            if (versionsOf(packageName).isEmpty()) {
                messages.show(R.string.home_apk_helper_installed_unavailable)
                return null
            }
            session = sessionFor(packageName)
                .copy(savedApk = withContext(Dispatchers.IO) { localApkSources.saved(packageName) })
        }

        val source = withContext(Dispatchers.IO) { localApkSources.installed(packageName) }
        applyInstalledAppSource(source)
        val installed = session?.installedApk

        // An app store hands out the newest build, which is regularly one no bundle covers
        if (installed == null) {
            messages.show(
                if (source.apk == null) {
                    R.string.home_apk_helper_installed_unavailable
                } else {
                    R.string.home_apk_helper_installed_incompatible
                }
            )
        }
        // Continuing here would swallow the warning shown beside the installed app when its
        // certificate could not be read, so that case goes back to the user, as every one without
        // an APK does: the remaining sources stay one tap away
        if (installed == null || installed.patchStateUnknown) {
            advanceTo(Screen.ApkSource())
            return null
        }
        return copyOfInstalled(packageName, installed)
    }

    /**
     * Patches the installed app [item] with universal patches.
     * Extracts the APK (or packs splits into an archive) and sends it through the patch flow.
     */
    fun useInstalledApp(item: InstalledAppPickerItem) {
        session = session?.copy(appName = item.label)
        takeApk { copyOfInstalled(item.packageName, item.info) }
    }

    /** Starts a run of its own for the APK at [uri], which another app shared. */
    fun startForSharedApk(uri: Uri) = startAfresh { useApk(uri) }

    override fun useApk(uri: Uri?) {
        if (uri == null) return
        // A file shared to the app starts a run of its own, and so does one that comes back to the
        // app after the system had ended it
        if (session == null) session = sessionForAnyApp(name = "")
        takeApk { apkAt(uri) }
    }

    /** The APK at [uri], null where it is no APK to patch. */
    private suspend fun apkAt(uri: Uri): SelectedApp? = when (val given = apks.read(uri)) {
        is GivenApk.Usable -> {
            pickedApk = given
            // A run for any app is named by the section it started from until the file
            // says which app it is, as an installed app names it by its label
            session = session?.let { current ->
                if (current.packageName == null) {
                    current.copy(appName = appNameFor(given.app.packageName))
                } else current
            }
            given.app
        }
        is GivenApk.Refused -> {
            messages.show(given.message)
            null
        }
    }

    override fun useSavedApk() {
        val packageName = session?.packageName ?: return
        val saved = session?.savedApk ?: return
        takeApk {
            val app = apks.useSaved(packageName, saved)
            if (app == null) messages.show(R.string.home_app_info_repatch_no_original_apk)
            app
        }
    }

    /**
     * What is wrong with the file of [selectedApp], short of what the user has accepted. An app copied
     * from the device runs on it, however it is packed and signed.
     */
    private suspend fun fileProblemOf(selectedApp: SelectedApp): ApkProblem? {
        if (selectedApp.fromInstalledDevice) return null

        val knownCertificates = pickedApk?.takeIf { it.app == selectedApp }?.certificates
        return apkFileProblems(
            file = selectedApp.file,
            packageName = selectedApp.packageName,
            expectedPackage = session?.packageName,
            metadata = patchBundleRepository.awaitSnapshot().appMetadata[selectedApp.packageName],
            // Any other file is a copy made for the run
            isSaved = !selectedApp.temporary,
            certificates = { knownCertificates ?: apks.certificates(selectedApp.file) }
        ).firstOrNull { it !in acceptedProblems }
    }

    /**
     * Process selected APK file.
     *
     * This function only answers: "do any patches EXIST for this APK?"
     * The include/selection logic is handled in [startPatchingWithApp].
     */
    private suspend fun processSelectedApp(selectedApp: SelectedApp) {
        fileProblemOf(selectedApp)?.let { problem ->
            showProblem(session?.packageName ?: selectedApp.packageName, problem)
            return
        }

        // Get scoped bundles for this APK (package + version).
        // Scoped.patches contains every patch that is compatible with this packageName
        // (including universal patches, see PatchInfo.isUniversal).
        // Scoped.compatible = version matches, Scoped.incompatible = package matches but wrong version,
        // Scoped.universal = universal patches (applies to any package/version).
        val bundles = withContext(Dispatchers.IO) {
            patchBundleRepository.resolvingBundleInfo(
                selectedApp.packageName,
                selectedApp.version,
                selectedApp.versionCode,
                { ApkFormFactorResolver.resolve(selectedApp.file) },
                chosenBundleUidFor(selectedApp)
            )
        }
        val support = VersionSupport(bundles)

        if (!support.hasPatches) {
            // Named, so patches kept for another build of the app are not taken for missing ones
            messages.show(
                support.missingBuild?.buildText(
                    app.resources,
                    phone = R.string.home_no_patches_for_phone_build,
                    other = R.string.home_no_patches_for_build
                ) ?: app.getString(R.string.home_no_patches_available)
            )
            endRun()
            return
        }

        // Show the unsupported-version warning when:
        //   - version-specific patches exist for this package (incompatible list is non-empty)
        //   - BUT none of them match this APK version (compatible list is empty)
        // Universal patches do not suppress this warning - the user should still be informed
        // that the APK version is not officially supported.
        // Note: experimental versions are compatible (they pass the version check) but show an
        // additional "Experimental" badge in the warning.
        if (support.isMismatch) {
            showProblem(selectedApp.packageName, unsupportedVersion(selectedApp, support.isExperimental))
            return
        }

        // Experimental check is independent - a version can be experimental AND compatible.
        // If it is, show the appropriate warning for the sources marking it so:
        // - Experimental mode ON → ExperimentalVersion, once per app, since the
        //   patches warn inside the app about every new experimental version from then on
        // - Experimental mode OFF → UnsupportedVersion
        if (support.isExperimental) {
            val experimentalEnabledUids = prefs.bundleExperimentalVersionsEnabled.getBlocking()
            val isExperimentalModeEnabled = support.experimentalUids.any { uid ->
                uid.toString() in experimentalEnabledUids
            }
            val confirmed = isExperimentalModeEnabled &&
                    selectedApp.packageName in prefs.experimentalVersionsConfirmed.get()
            if (!confirmed) {
                showProblem(
                    selectedApp.packageName,
                    if (isExperimentalModeEnabled) {
                        ApkProblem.ExperimentalVersion
                    } else {
                        unsupportedVersion(selectedApp, isExperimental = true)
                    }
                )
                return
            }
        }

        // Patches exist and are applicable → proceed.
        // For root-capable devices, we must know the patch mode BEFORE patching
        // because it is the install target patches declare their availability against.
        // Ask for it so the user can choose.
        // For non-root devices, just proceed - installer selection happens after patching.
        startPatchingInPatchMode(selectedApp)
    }

    /**
     * The way out of a version the sources do not stand behind: what the user picked, and the
     * versions they can go for instead.
     */
    private suspend fun unsupportedVersion(
        selectedApp: SelectedApp,
        isExperimental: Boolean
    ): ApkProblem.UnsupportedVersion {
        // A chosen source answers for the APK alone
        val chosenBundleUid = chosenBundleUidFor(selectedApp)
        val offered = versionsOf(selectedApp.packageName).offered()
            .let { all -> all.filter { it.bundleUid == chosenBundleUid }.ifEmpty { all } }

        return ApkProblem.UnsupportedVersion(
            version = selectedApp.version,
            versionCode = selectedApp.versionCode,
            recommendedVersion = offered.recommended(),
            compatibleVersions = offered,
            isExperimental = isExperimental
        )
    }

    /** Puts the run for [packageName] on hold for [problem], whose screen decides how it goes on. */
    private fun showProblem(packageName: String, problem: ApkProblem) =
        advanceTo(Screen.RunProblem(packageName, session?.appName.orEmpty(), problem))

    /**
     * User chose to patch the held APK despite [problem], which goes on with the checks after it. An
     * unsupported version patches with the patches that declare other versions, while an experimental
     * one is supported and only flagged as such in the patch bundle.
     */
    fun proceedDespite(problem: ApkProblem) = moveOn {
        val app = heldApp ?: return@moveOn
        when (problem) {
            // Neither leaves anything to patch
            is ApkProblem.NoCompatibleVersions, is ApkProblem.WrongPackage -> Unit
            is ApkProblem.OfFile -> {
                acceptedProblems += problem
                processSelectedApp(app)
            }
            is ApkProblem.UnsupportedVersion -> startPatchingInPatchMode(app, allowIncompatible = true)
            is ApkProblem.ExperimentalVersion -> {
                prefs.experimentalVersionsConfirmed.update(prefs.experimentalVersionsConfirmed.get() + app.packageName)
                startPatchingInPatchMode(app)
            }
        }
    }

    /**
     * Moves the run on with [step] while the screen that asked for it stays up, for the next one
     * to take its place or the run to end. Further answers to it are ignored until then.
     */
    private fun moveOn(step: suspend () -> Unit) {
        if (stepJob?.isActive == true) return
        stepJob = scope.launch { step() }
    }

    /**
     * Starts patching in the mode the run is set up for. A rooted device asks for it first or
     * follows its patch mode, while anywhere else the build is a standard one.
     */
    private suspend fun startPatchingInPatchMode(selectedApp: SelectedApp, allowIncompatible: Boolean = false) {
        session = session?.copy(allowIncompatible = allowIncompatible)
        if (installerManager.promptsBeforePatching()) {
            asksInstallMode = true
            return
        }
        session = session?.copy(useMount = installerManager.mountsByDefault())
        startPatchingWithApp(selectedApp)
    }

    /**
     * Called when the user selects a patch mode before patching.
     * Starts patching with the patches that mode has.
     */
    fun chooseInstallMode(useMount: Boolean) = moveOn {
        val app = heldApp ?: return@moveOn
        session = session?.copy(useMount = useMount)
        startPatchingWithApp(app)
    }

    /**
     * Leaves the patch mode unanswered, see [asksInstallMode]. The run goes back to the screen that came
     * up on, and is given up where it had none yet.
     */
    fun dismissInstallMode() {
        // The step that answers it may still be planning the run, and turning the question down must
        // stop it from handing the run to the patcher
        stepJob?.cancel()
        asksInstallMode = false
        if (steps.isEmpty) endRun()
    }

    /** Starts patching the held [selectedApp], as [RunPlanner] decides it goes on. */
    private suspend fun startPatchingWithApp(selectedApp: SelectedApp, picked: PickedConfiguration? = null) {
        val run = session ?: return
        val plan = runPlanner.plan(
            RunRequest(
                app = selectedApp,
                useMount = run.useMount,
                allowIncompatible = run.allowIncompatible,
                bundleUid = chosenBundleUidFor(selectedApp),
                versionPicked = run.versionPicked,
                repatchPackageName = run.repatchPackageName,
                picked = picked
            )
        )
        when (plan) {
            RunPlan.NoPatches -> {
                messages.show(R.string.home_no_patches_available)
                endRun()
            }

            is RunPlan.Expert -> {
                patchChoice = PatchSelectionEditor(
                    scope = scope,
                    messages = messages,
                    setRepository = selectionSetRepository,
                    packageName = selectedApp.packageName,
                    appName = run.appName,
                    allBundles = plan.allBundles,
                    mutedSources = plan.mutedSources,
                    leadingBundleUid = plan.leadingBundleUid,
                    savedSelection = plan.patches,
                    savedOptions = plan.options,
                    isFirstRun = plan.isFirstRun,
                    changes = plan.changes,
                    allowIncompatible = run.allowIncompatible,
                    target = plan.target
                )
                advanceTo(Screen.PatchChoice())
            }

            is RunPlan.ChooseSource -> askForSource(selectedApp.packageName, plan.candidates)

            is RunPlan.Start -> proceedWithPatching(
                selectedApp,
                plan.patches,
                plan.options,
                selectedByHand = false,
                plan.allowIncompatible,
                plan.scope
            )
        }
    }

    /**
     * Hands the run to the patcher, which takes it from here.
     *
     * @param options As the user left them, fields cleared by hand included. The patcher drops those,
     *   while they are kept for the next run.
     * @param scope The sources the run was offered, see [PatcherInput.sourceScope].
     */
    private suspend fun proceedWithPatching(
        selectedApp: SelectedApp,
        patches: PatchSelection,
        options: Options,
        selectedByHand: Boolean,
        allowIncompatible: Boolean,
        scope: Set<Int>
    ) {
        // One source out of several can wait for a newer patcher, which the choice of patches tells
        patchBundleRepository.awaitSnapshot().enabledInfo.values
            .firstOrNull { it.missingPatcher != null && !patches[it.uid].isNullOrEmpty() }
            ?.let { return tellManagerOutdated(it) }

        val run = Screen.Patcher(
            PatcherInput(
                selectedApp = selectedApp,
                selectedPatches = patches,
                options = options,
                selectedByHand = selectedByHand,
                sourceScope = scope,
                // Handed over before the run is let go of below, since the patcher has no other
                // way to learn which install it was started for
                targetPackageName = session?.repatchPackageName,
                allowIncompatible = allowIncompatible,
                useMount = session?.useMount == true
            )
        )
        // The patcher deletes the file from here on
        heldApp = null
        // A run started from an app's information ends back on the app list, where its card tells how it
        // went. One over by now leaves its screen as well, since the new one patches in the same folder
        navigator.replace(run) { it in steps || it is Screen.InstalledAppInfo || it is Screen.Patcher }
        endRun()
    }

    /**
     * Reopens the selection a failed [run] was started from, so the patch that failed it can be
     * dropped without picking the APK again. A selection picked by hand comes back as the run
     * had it, saved or not.
     */
    fun reopenPatchSelection(run: PatcherInput) {
        // A failed run leaves its input in place, but storage cleanup may have taken it since
        if (!run.selectedApp.file.exists()) {
            messages.show(R.string.home_invalid_apk_io_error)
            return
        }
        cancel()
        hold(run.selectedApp)
        moveOn {
            session = sessionFor(run.selectedApp.packageName, run.targetPackageName)
                .copy(useMount = run.useMount, allowIncompatible = run.allowIncompatible)
            startPatchingWithApp(
                run.selectedApp,
                picked = run.takeIf { it.selectedByHand }?.let { PickedConfiguration(it.selectedPatches, it.options) }
            )
        }
    }

    /**
     * Called when the user confirms the patches picked by hand. Persists the final selection
     * and options, then navigates to the patcher.
     */
    override fun confirmPatches() = moveOn {
        val choice = patchChoice ?: return@moveOn
        val selectedApp = heldApp ?: return@moveOn
        val bundles = choice.bundles
        val scope = bundles.mapTo(mutableSetOf()) { it.uid }
        val finalPatches = choice.runSelection
        val finalOptions = choice.options
        val allowIncompatible = choice.allowIncompatible

        // A path that leads nowhere fails the run, and by then the selection is gone and the
        // option it belongs to is out of reach. So it is asked about while the selection is
        // still open and the value can be fixed or dropped on the spot
        val failures = withContext(Dispatchers.IO) {
            validateOptionPaths(finalOptions.restrictTo(finalPatches), bundles, selectedApp.packageName)
        }

        choice.reportUnreadablePaths(failures)
        if (failures.isNotEmpty()) return@moveOn

        // Saved before patching runs so a long selection survives a failed run, under the install
        // the run will save it to anyway. A copy yet to be built has none, and writing it to the
        // app instead would hand the app the copy's patches. Only the bundles offered are covered
        // by this selection, so bundles that were disabled or held back at patch time keep
        // whatever the user saved for them earlier. Simple mode starts the selection without
        // what is saved, and would replace it with the few patches picked there
        if (isExpertMode()) pendingConfigurationKey(
            originalPackageName = selectedApp.packageName,
            repatchedPackageName = session?.repatchPackageName,
            selectsRename = finalPatches.selectsRename(bundles::patchDeclaresPackageName)
        )?.let { configurationKey ->
            savedConfiguration.save(
                configurationKey = configurationKey,
                selection = finalPatches,
                options = finalOptions,
                sources = bundles.map { it.toRunSource(allowIncompatible) }
            )
        }

        proceedWithPatching(selectedApp, finalPatches, finalOptions, selectedByHand = true, allowIncompatible, scope)
    }

    /**
     * Resolve download redirect.
     */
    private fun resolveDownloadRedirect() {
        val current = session ?: return
        val packageName = current.packageName ?: return
        val version = current.requestedVersion
        val target = downloadTarget(current)

        // Marks the destination as unknown, which is what the screen waits on before it can
        // say anything about the download or let the user leave for it
        session = current.copy(downloadUrl = downloadUrlResolver.apiSearchUrl(packageName, version, target))

        downloadRedirectJob?.cancel()
        downloadRedirectJob = scope.launch {
            val resolved = withContext(Dispatchers.IO) {
                val patchSources = patchBundleRepository.patchSourceHeaders(packageName, downloadSourceUids(current))
                downloadUrlResolver.resolve(packageName, version, patchSources, target)
            }
            session = session?.copy(downloadUrl = resolved)
        }
    }

    /**
     * The source version the APK is looked for at, which names the build and form factor the
     * patches need: the one picked, or else the first source that lists the requested version.
     */
    private fun downloadTarget(current: PatchFlowSession): BundledAppTarget? {
        val version = current.requestedVersion ?: return null
        current.selectedVersion?.takeIf { it.target.version == version }?.let { return it }
        return current.compatibleVersions.firstOrNull {
            it.target.version == version && (current.bundleUid == null || it.bundleUid == current.bundleUid)
        }
    }

    /**
     * Sources the requested version is patched from: the one picked, or else every source that
     * lists the version. Empty when none lists it, which leaves it to every source of the app.
     */
    private fun downloadSourceUids(current: PatchFlowSession): List<Int> {
        current.bundleUid?.let { return listOf(it) }
        current.selectedVersion?.takeIf { current.versionPicked }?.let { return listOf(it.bundleUid) }
        return current.compatibleVersions
            .filter { it.target.version == current.requestedVersion }
            .map { it.bundleUid }
    }

    override val helperSignatureCheckAvailable: Boolean
        get() = session?.packageName?.let { helperSignatureCheckAvailable(appMetadata[it]) } == true

    /**
     * Build the request for an APK download helper, describing the original APK of the pending app.
     */
    override fun createApkDownloadHelperIntent(component: ComponentName): Intent? {
        val current = session ?: return null
        val packageName = current.packageName ?: return null
        val requestedVersion = current.requestedVersion

        return createApkDownloadHelperRequest(
            component = component,
            callerPackage = app.packageName,
            packageName = packageName,
            appName = current.appName,
            versionName = requestedVersion,
            compatible = current.compatibleVersions,
            metadata = appMetadata[packageName],
            stockInstallRequired = current.lacksMountTarget,
            webSearchUrl = downloadUrlResolver.apiSearchUrl(packageName, requestedVersion, downloadTarget(current)),
            fallbackWebUrl = downloadUrlResolver.webSearchUrl(packageName, requestedVersion)
        )
    }

    override fun onHelperApkReceived(uri: Uri) = useApk(uri)

    override fun openDownload() = openDownload(opensHelper = true)

    /**
     * Shows how to download an APK in place of one with a problem. No helper starts there on its
     * own, as it could keep bringing the same APK.
     */
    fun downloadAnother() = openDownload(opensHelper = false)

    private fun openDownload(opensHelper: Boolean) {
        steps.open(Screen.ApkDownload(opensHelper = opensHelper))
        resolveDownloadRedirect()
    }

    override fun leaveForDownload(handOff: (url: String) -> Boolean) {
        val current = session ?: return
        val urlToOpen = current.downloadUrl ?: return

        if (handOff(urlToOpen)) {
            current.packageName?.let(downloadedApk::expect)
            steps.open(Screen.ApkFile())
        } else {
            Log.w(LOG_TAG, "Failed to open URL")
            messages.show(R.string.sources_management_failed_to_open_url)
        }
    }

    /** Starts the flow for [appName], an app no source names, at picking its APK. */
    fun startForAnyApp(appName: String) = startAfresh {
        session = sessionForAnyApp(appName)
        advanceTo(Screen.ApkFile())
    }

    /** Lists the installed apps to patch one of, for a run of any app. */
    fun openInstalledApps() = steps.open(Screen.InstalledApps)

    /** Gives up the run being set up, the APK held for it and the screens it went through included. */
    private fun endRun() {
        downloadRedirectJob?.cancel()
        downloadedApk.clear()
        close()
        session = null
        asksInstallMode = false
        sourceQuestion = null
        patchChoice = null
        steps.closeAll()
    }

    /** Gives up the run wherever it is, for the user to start afresh. */
    fun cancel() {
        stepJob?.cancel()
        apkJob?.cancel()
        endRun()
    }

    /** Deletes the APK held for a run, as nothing is left to patch it. */
    fun close() {
        heldApp?.discard()
        heldApp = null
    }
}

/** Deletes the file of a picked APK that was copied for the run alone. */
private fun SelectedApp.discard() {
    if (temporary) file.delete()
}
