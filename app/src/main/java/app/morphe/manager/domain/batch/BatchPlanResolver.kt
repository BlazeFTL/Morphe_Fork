/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.batch

import android.util.Log
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.data.room.apps.installed.InstalledApp
import app.morphe.manager.data.room.apps.installed.reinstallsByMount
import app.morphe.manager.data.room.apps.installed.trackingKey
import app.morphe.manager.domain.apk.ApkArchitectureResolver
import app.morphe.manager.domain.apk.ApkFormFactorResolver
import app.morphe.manager.domain.apk.ApkProblem
import app.morphe.manager.domain.apk.AppDataResolver
import app.morphe.manager.domain.apk.AppDataSource
import app.morphe.manager.domain.apk.LocalApkSources
import app.morphe.manager.domain.apk.RunApks
import app.morphe.manager.domain.apk.apkFileProblems
import app.morphe.manager.domain.bundles.AppPatchUpdateChecker
import app.morphe.manager.domain.bundles.AppVersionCatalog
import app.morphe.manager.domain.bundles.BundledAppTarget
import app.morphe.manager.domain.installer.InstallerManager
import app.morphe.manager.domain.installer.RootInstaller
import app.morphe.manager.domain.manager.HomeAppButtonPreferences
import app.morphe.manager.domain.manager.PatchOptionsPreferencesManager
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.InstalledAppRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.repository.PatchSelectionRepository
import app.morphe.manager.domain.selection.PatchSelectionUtils.patchesMissingOptions
import app.morphe.manager.domain.selection.PatchSelectionUtils.selectedForOtherVersions
import app.morphe.manager.domain.selection.PatchSelectionUtils.validatePatchSelection
import app.morphe.manager.domain.selection.PatchTarget
import app.morphe.manager.domain.selection.PickedConfiguration
import app.morphe.manager.domain.selection.RunSource
import app.morphe.manager.domain.selection.SavedPatchConfiguration
import app.morphe.manager.domain.selection.toRunSource
import app.morphe.manager.patcher.patch.PatchBundleInfo
import app.morphe.manager.patcher.patch.PatchBundleInfo.Extensions.contributingAt
import app.morphe.manager.patcher.patch.PatchBundleInfo.Extensions.patchesByName
import app.morphe.manager.patcher.patch.VersionSupport
import app.morphe.manager.patcher.patch.installerTypeFor
import app.morphe.manager.patcher.patch.validateOptionPaths
import app.morphe.manager.patcher.patch.withoutFailingPaths
import app.morphe.manager.util.Options
import app.morphe.manager.util.PatchSelection
import app.morphe.manager.util.UNSPECIFIED_VERSION
import app.morphe.manager.util.androidVersionName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "Morphe BatchPlanResolver"

/**
 * The installs on the device a run for [targetId] rebuilds. A build that was only saved says nothing
 * about the device, so it is none of them.
 */
internal fun List<InstalledApp>.replacedBy(targetId: String) =
    filter { it.trackingKey == targetId && it.installType != InstallType.SAVED }

/** Architecture of the APK an item is patched from, see [ApkArchitectureResolver]. */
internal suspend fun BatchApkSource.apkArchitecture() = when (this) {
    is BatchApkSource.SavedOriginal -> ApkArchitectureResolver.resolve(file)
    is BatchApkSource.UserFile -> ApkArchitectureResolver.resolve(file)
    is BatchApkSource.Installed ->
        ApkArchitectureResolver.resolve((listOf(apkPath) + splitPaths).map(::File))
}

/** Build of its app an item is patched from, see [ApkFormFactorResolver]. */
internal suspend fun BatchApkSource.formFactor() = when (this) {
    is BatchApkSource.SavedOriginal -> ApkFormFactorResolver.resolve(file)
    is BatchApkSource.UserFile -> ApkFormFactorResolver.resolve(file)
    is BatchApkSource.Installed -> ApkFormFactorResolver.resolve(File(apkPath))
}

/**
 * Turns a list of package names into a runnable batch plan.
 *
 * Every decision the interactive flow would ask the user about is resolved here into an item
 * state instead. A missing APK or one of another app becomes [BatchItemState.NEEDS_APK], and an
 * unsupported version [BatchItemState.VERSION_MISMATCH]. Anything else wrong with the APK becomes
 * one of the states [BatchItemState.questionsApk] names. The queue itself then runs without prompts.
 */
class BatchPlanResolver(
    private val patchBundleRepository: PatchBundleRepository,
    private val installedAppRepository: InstalledAppRepository,
    private val patchSelectionRepository: PatchSelectionRepository,
    private val savedConfiguration: SavedPatchConfiguration,
    private val patchOptionsPrefs: PatchOptionsPreferencesManager,
    private val prefs: PreferencesManager,
    private val appDataResolver: AppDataResolver,
    private val versionCatalog: AppVersionCatalog,
    private val homeAppButtonPrefs: HomeAppButtonPreferences,
    private val localApkSources: LocalApkSources,
    private val installerManager: InstallerManager,
    private val rootInstaller: RootInstaller,
    private val runApks: RunApks,
    private val appPatchUpdates: AppPatchUpdateChecker
) {
    /** Resolves every package in parallel and returns the items in the requested order. */
    suspend fun resolve(targets: List<BatchTarget>): List<BatchPatchItem> = coroutineScope {
        // Read once for the whole plan rather than once per app. A plan asked for on a cold start
        // waits for the sources here, or every app would come out with no patches
        val compatible = versionCatalog.loadedCompatibleVersions()
        targets
            .map { target ->
                async {
                    resolve(target, compatibleVersions = compatible[target.packageName].orEmpty())
                }
            }
            .awaitAll()
    }

    /**
     * Resolves a single target. [attached] overrides source discovery and is used when
     * the user attaches an APK from the preflight screen.
     *
     * @param useMount The install target the selection is resolved against, so patches that declare
     *   themselves unavailable for it are dropped just like the single-app flow does. Null picks
     *   the one the app is installed with, see [mountsByDefault].
     * @param compatibleVersions Versions the sources cover for the app, passed in when the whole
     *   plan already read them; looked up here otherwise.
     * @param accepted The states the user chose to patch the app despite, so the same file is not
     *   questioned twice.
     * @param chosenBundleUid The one source simple mode was told to patch the app from.
     * @param picked What the user picked for the app in the queue, in place of anything saved.
     */
    suspend fun resolve(
        target: BatchTarget,
        useMount: Boolean? = null,
        attached: BatchApkSource.UserFile? = null,
        compatibleVersions: List<BundledAppTarget>? = null,
        accepted: Set<BatchItemState> = emptySet(),
        preferInstalled: Boolean = false,
        chosenBundleUid: Int? = null,
        picked: PickedConfiguration? = null
    ): BatchPatchItem = withContext(Dispatchers.IO) {
        val packageName = target.packageName
        val appName = resolveAppName(target)
        val mount = useMount ?: mountsByDefault(target)

        val source = try {
            attached?.takeIf { it.file.exists() } ?: findSource(packageName, preferInstalled)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve APK source for $packageName", e)
            null
        }

        /** Blocks the item before anything is resolved for it, without a [source] where it has to be replaced. */
        fun unresolved(
            state: BatchItemState,
            source: BatchApkSource? = null,
            message: String? = null,
            brokenSignature: Boolean = false,
            bundles: List<RunSource> = emptyList()
        ) = BatchPatchItem(
            target = target,
            appName = appName,
            source = source,
            selection = emptyMap(),
            options = emptyMap(),
            bundles = bundles,
            state = state,
            useMount = mount,
            message = message,
            brokenSignature = brokenSignature
        )

        // Ahead of the APK, as none gives the app anything to be patched with until then
        patchBundleRepository.sourceForNewerManager(packageName, chosenBundleUid)?.let { bundle ->
            return@withContext unresolved(
                BatchItemState.OUTDATED_MANAGER, source, bundles = listOf(bundle.toRunSource(allowIncompatible = true))
            )
        }

        if (source == null) return@withContext unresolved(BatchItemState.NEEDS_APK)

        // The file is kept where it can be accepted, or the user would have to download the very
        // same APK again to get there
        fun blockedBy(problem: ApkProblem.OfFile) = when (problem) {
            is ApkProblem.WrongPackage ->
                unresolved(BatchItemState.NEEDS_APK, message = problem.actualPackage)

            is ApkProblem.ForeignAbi ->
                unresolved(BatchItemState.FOREIGN_ABI, source, message = problem.apkAbis.joinToString())

            is ApkProblem.NewerAndroid ->
                unresolved(BatchItemState.NEWER_ANDROID, source, message = problem.minSdk.androidVersionName())

            is ApkProblem.SplitArchive -> unresolved(BatchItemState.SPLIT_ARCHIVE, source)

            is ApkProblem.InvalidSignature ->
                unresolved(BatchItemState.UNVERIFIED_SIGNATURE, source, brokenSignature = problem.isBroken)
        }

        fileProblems(packageName, source)
            .map { blockedBy(it) }
            .firstOrNull { it.state !in accepted }
            ?.let { return@withContext it }

        buildItem(
            target = target,
            appName = appName,
            source = source,
            useMount = mount,
            compatibleVersions = compatibleVersions
                ?: versionCatalog.loadedCompatibleVersions()[packageName].orEmpty(),
            allowIncompatible = BatchItemState.VERSION_MISMATCH in accepted,
            chosenBundleUid = chosenBundleUid,
            picked = picked
        )
    }

    /** What is wrong with the file of [source]. An installed app is taken as it is, since it runs here already. */
    private suspend fun fileProblems(packageName: String, source: BatchApkSource): Flow<ApkProblem.OfFile> {
        val given = source as? BatchApkSource.UserFile
        val file = when (source) {
            is BatchApkSource.Installed -> return emptyFlow()
            is BatchApkSource.SavedOriginal -> source.file
            is BatchApkSource.UserFile -> source.file
        }
        return apkFileProblems(
            file = file,
            packageName = given?.packageName,
            expectedPackage = packageName,
            metadata = patchBundleRepository.awaitSnapshot().appMetadata[packageName],
            isSaved = source is BatchApkSource.SavedOriginal,
            certificates = { given?.certificates ?: runApks.certificates(file) }
        )
    }

    /**
     * Installs whose patches have moved on since they were last built, as [AppPatchUpdateChecker]
     * judges it, so the list holds the apps the home screen marks and none the user turned down.
     *
     * Every install is answered for separately, so an app kept in several cloned copies has each
     * of them rebuilt rather than only whichever copy the app's package name resolves to.
     *
     * Shared by the launcher shortcut and requests from other apps, both of which need the same
     * answer to the question "what is worth re-patching right now".
     *
     * @param packageNames The installed package names to look at, null for every install.
     */
    suspend fun findOutdatedTargets(
        packageNames: Collection<String>? = null
    ): List<BatchTarget> = withContext(Dispatchers.IO) {
        // Scoped to the sources planning will actually use. A disabled or blocked source moving
        // on is not a reason to re-patch, and the plan would only report No patches anyway
        val enabledUids = patchBundleRepository.awaitSnapshot().enabledInfo.keys
        if (enabledUids.isEmpty()) return@withContext emptyList()

        val installedApps = installedAppRepository.getAll().first()
            .filter { packageNames == null || it.currentPackageName in packageNames }
        val updates = appPatchUpdates.offered(installedApps)
        installedApps
            .filter { installed ->
                updates[installed.currentPackageName].orEmpty().any { it.bundleUid in enabledUids }
            }
            .map { it.batchTarget() }
    }

    /**
     * Targets for package names another app asked to patch. The caller sees the patched name
     * installed, so a tracked install is traced back to its app and anything else is taken as is.
     */
    suspend fun targetsFor(packageNames: List<String>): List<BatchTarget> = withContext(Dispatchers.IO) {
        packageNames
            .map { name -> installedAppRepository.get(name)?.batchTarget() ?: BatchTarget(name) }
            .distinctBy { it.id }
    }

    /**
     * Rebuilds an existing item against a newly attached APK. A forced item stays runnable after
     * swapping its APK, so the user does not have to confirm the same version warning twice, and
     * keeps the patches that came with it. The new file itself is checked afresh.
     */
    suspend fun reattach(item: BatchPatchItem, apk: BatchApkSource.UserFile): BatchPatchItem =
        reresolve(item, attached = apk, accepted = item.acceptedForAnyApk())

    /**
     * Re-resolves an app against the APK the user picked among those on the device. Only the
     * order of preference changes: the file itself is still discovered the usual way.
     */
    suspend fun useSource(item: BatchPatchItem, preferInstalled: Boolean): BatchPatchItem =
        reresolve(item, attached = null, preferInstalled = preferInstalled, accepted = item.acceptedForAnyApk())

    /** What the user accepted apart from the APK itself, which holds for any other APK of the app. */
    private fun BatchPatchItem.acceptedForAnyApk() = accepted.filterNotTo(mutableSetOf()) { it.questionsApk }

    /**
     * Re-resolves an app the user chose to patch despite the state it is in. Its file is reused
     * rather than asked for again, so accepting costs a tap instead of a second download.
     */
    suspend fun accept(item: BatchPatchItem): BatchPatchItem =
        reresolve(item, accepted = item.accepted + item.state)

    /**
     * Re-resolves an app against sources that changed under it, keeping every choice the user
     * made on it: the attached file or the installed app, the accepted warnings, the source it is
     * patched from, the install target, and the patches picked in the queue that are still there.
     */
    suspend fun refresh(item: BatchPatchItem): BatchPatchItem = reresolve(
        item,
        picked = if (item.selectionEdited) PickedConfiguration(item.selection, item.options) else null
    )

    /**
     * Whether [item] would still be patched as it was planned: the sources it takes patches from are
     * the ones it was planned with, and its APK is where it was.
     */
    suspend fun isCurrent(item: BatchPatchItem): Boolean = withContext(Dispatchers.IO) {
        val sources = patchBundleRepository.awaitSnapshot().enabledInfo
        val sourcesStand = item.bundles.filter { it.uid in item.selection.keys }.all { planned ->
            val source = sources[planned.uid]
            source != null && source.version == planned.version && source.missingPatcher == planned.missingPatcher
        }
        sourcesStand && when (val source = item.source) {
            is BatchApkSource.Installed -> File(source.apkPath).exists()
            is BatchApkSource.SavedOriginal -> source.file.exists()
            is BatchApkSource.UserFile -> source.file.exists()
            null -> false
        }
    }

    /** Resolves [item] again, carrying over the choices the caller does not override. */
    private suspend fun reresolve(
        item: BatchPatchItem,
        attached: BatchApkSource.UserFile? = item.source as? BatchApkSource.UserFile,
        preferInstalled: Boolean = item.source is BatchApkSource.Installed,
        accepted: Set<BatchItemState> = item.accepted,
        picked: PickedConfiguration? = null
    ): BatchPatchItem = resolve(
        target = item.target,
        useMount = item.useMount,
        attached = attached,
        accepted = accepted,
        preferInstalled = preferInstalled,
        chosenBundleUid = item.chosenBundleUid,
        picked = picked
    ).copy(
        accepted = accepted,
        chosenBundleUid = item.chosenBundleUid
    )

    private suspend fun buildItem(
        target: BatchTarget,
        appName: String,
        source: BatchApkSource,
        useMount: Boolean,
        compatibleVersions: List<BundledAppTarget>,
        allowIncompatible: Boolean,
        chosenBundleUid: Int?,
        picked: PickedConfiguration?
    ): BatchPatchItem {
        val packageName = target.packageName
        // A chosen source is the only one the app is patched from, and the version warnings
        // are its own
        val bundles = patchBundleRepository.resolvingBundleInfo(
            packageName, source.version, source.versionCode, { source.formFactor() }, chosenBundleUid
        )

        // Asked of the bundles the APK is being resolved against rather than of the version
        // catalog, so the badge cannot disagree with the warning the single-app flow shows
        val support = VersionSupport(bundles)

        // An unsupported version goes ahead only where the preflight screen forced it for the app
        val versionMismatch = support.isMismatch && !allowIncompatible

        /**
         * Nothing to run with. Which of the reasons it is matters: an app whose patches simply
         * declare other versions, or are all left unselected, still has a way forward, and
         * calling that "no patches" would hide both the reason and the buttons that fix it.
         */
        fun blocked(
            sources: List<RunSource> = emptyList(),
            nothingSelected: Boolean = false
        ) = BatchPatchItem(
            target = target,
            appName = appName,
            source = source,
            selection = emptyMap(),
            options = emptyMap(),
            // Nothing is selected only where the defaults leave nothing, which is set up by hand
            selectedByHand = nothingSelected,
            bundles = sources,
            experimentalVersion = support.isExperimental,
            state = when {
                versionMismatch -> BatchItemState.VERSION_MISMATCH
                nothingSelected -> BatchItemState.NO_SELECTION
                else -> BatchItemState.NO_PATCHES
            },
            useMount = useMount
        )

        if (!support.hasPatches) return blocked()

        val configurationKey = configurationKeyFor(target)

        // Every source that has something to contribute is used, as expert mode merges them.
        // Simple mode asks for one instead, which a queue cannot stop to do, and picking one for
        // the user would silently drop patches they rely on
        val contributing = bundles
            .filter { it.patchSequence(allowIncompatible).any() }
            .contributingAt(
                prefs.bundleExperimentalVersionsEnabled.get(),
                pickedUids = if (prefs.useExpertMode.get()) {
                    savedConfiguration.pickedSources(configurationKey, bundles)
                } else {
                    emptySet()
                }
            )
        if (contributing.isEmpty()) return blocked()

        val patchTarget = PatchTarget(
            installerType = installerTypeFor(useMount),
            apkArchitecture = source.apkArchitecture(),
            ignoresRules = false
        )
        val runSources = contributing.map { it.toRunSource(allowIncompatible) }

        val selection = resolveSelection(configurationKey, contributing, allowIncompatible, patchTarget, picked)

        if (selection.patches.values.sumOf { it.size } == 0) return blocked(runSources, nothingSelected = true)

        val savedOptions = picked?.options
            ?: resolveOptions(target, configurationKey, contributing, selection.selectedByHand)

        // A queue must not stop to ask about one app, so a path that leads nowhere is dropped
        // here and reported on the preflight screen instead of failing inside the patcher
        val unreadablePaths = validateOptionPaths(savedOptions, contributing, packageName)
        val options = savedOptions.withoutFailingPaths(unreadablePaths)

        return BatchPatchItem(
            target = target,
            appName = appName,
            source = source,
            selection = selection.patches,
            options = options,
            selectedByHand = selection.selectedByHand,
            selectionEdited = picked != null,
            bundles = runSources,
            otherVersionPatches = contributing.associate { bundle ->
                bundle.uid to bundle.selectedForOtherVersions(bundle.patchesForOtherVersions()) {
                    patchTarget.lockState(it, singleBundle = true)
                }.mapTo(mutableSetOf()) { it.name }
            },
            experimentalVersion = support.isExperimental,
            versionTargets = compatibleVersions.takeUnless { versionMismatch || source.version == UNSPECIFIED_VERSION }
                .orEmpty(),
            apkBuild = contributing.firstNotNullOfOrNull { it.formFactor },
            ignoredVersion = homeAppButtonPrefs.ignoredVersions.value[packageName],
            patchesMissingOptions = contributing.patchesMissingOptions(selection.patches, options),
            unreadableOptionPaths = unreadablePaths,
            state = if (versionMismatch) BatchItemState.VERSION_MISMATCH else BatchItemState.READY,
            useMount = useMount
        ).let { it.copy(state = it.stateForSelection(it.state)) }
    }

    /**
     * Whether [target] is patched for a root mount when the user picked nothing else. An install
     * already on the device keeps the way it was made, so a mounted app is mounted again and a
     * renamed GmsCore build stays one. Only an app with no tracked install follows the root mount
     * default, as a single-app run on a rooted device does.
     */
    private suspend fun mountsByDefault(target: BatchTarget): Boolean {
        if (!rootInstaller.isDeviceRooted()) return false
        val defaultMounts = installerManager.mountsByDefault()
        val installs = installedAppRepository.getAll().first().replacedBy(target.id)
        if (installs.isEmpty()) return defaultMounts
        return installs.any { it.reinstallsByMount(defaultMounts) }
    }

    /**
     * What an app is patched with, see [resolveSelection].
     *
     * @param selectedByHand See [BatchPatchItem.selectedByHand], which also decides where the
     *   options come from, see [resolveOptions].
     */
    private data class ResolvedSelection(val patches: PatchSelection, val selectedByHand: Boolean)

    /**
     * Mirrors the single-app selection rules across every contributing bundle. Simple mode
     * patches with the bundle defaults alone, while expert mode starts from what is saved. What the
     * user [picked] in the queue stands over both, short of the patches the bundles no longer have.
     * Whichever selection is reached, the patches' own availability for the install target has the
     * final say.
     */
    private suspend fun resolveSelection(
        configurationKey: String,
        bundles: List<PatchBundleInfo.Scoped>,
        allowIncompatible: Boolean,
        target: PatchTarget,
        picked: PickedConfiguration?
    ): ResolvedSelection {
        val isExpertMode = prefs.useExpertMode.get()
        val patches = when {
            picked != null -> validatePatchSelection(picked.patches, bundles.patchesByName())
            isExpertMode ->
                savedConfiguration.selection(configurationKey, bundles, target, allowIncompatible).patches
            else -> target.defaultsOf(bundles, allowIncompatible)
        }
        return ResolvedSelection(target.applyTo(patches, bundles), selectedByHand = isExpertMode || picked != null)
    }

    /**
     * A selection set up by hand keeps its options per bundle in the database, the bundle
     * defaults take the ones simple mode sets on its per-app preference screen.
     *
     * Only the database is keyed per install: the preference screen belongs to the app, so every
     * copy of it is built with what the user set there.
     */
    private suspend fun resolveOptions(
        target: BatchTarget,
        configurationKey: String,
        bundles: List<PatchBundleInfo.Scoped>,
        selectedByHand: Boolean
    ): Options {
        if (!selectedByHand) {
            return runCatching { patchOptionsPrefs.exportPatchOptions(target.packageName) }
                .getOrDefault(emptyMap())
        }

        return savedConfiguration.options(configurationKey, bundles)
    }

    /**
     * Where a target's saved patches and options live: its own package once it is an install of
     * its own, falling back to the app for a clone that predates configurations of their own.
     */
    private suspend fun configurationKeyFor(target: BatchTarget): String =
        patchSelectionRepository.configurationKeyFor(target.packageName, target.repatchedPackageName)

    /**
     * Same resolution the home screen uses. Patching renames packages, so an app that is only
     * saved can be named from its APK alone, which is what the resolver falls back through.
     */
    private suspend fun resolveAppName(target: BatchTarget): String =
        appDataResolver.resolveAppData(
            packageName = target.id,
            preferredSource = AppDataSource.ORIGINAL_APK
        ).displayName

    /**
     * Source priority for unattended runs: the saved original first because it is known to be
     * unpatched and already on disk, then the installed APK when it still looks like the
     * stock app.
     */
    private suspend fun findSource(packageName: String, preferInstalled: Boolean): BatchApkSource? {
        if (preferInstalled) {
            installedSource(packageName)?.let { return it }
        }
        savedOriginalSource(packageName)?.let { return it }
        return installedSource(packageName)
    }

    private suspend fun savedOriginalSource(packageName: String): BatchApkSource.SavedOriginal? =
        localApkSources.saved(packageName)?.let { saved ->
            BatchApkSource.SavedOriginal(
                file = File(saved.filePath),
                version = saved.version,
                versionCode = saved.versionCode
            )
        }

    /**
     * Returns the installed APK only when it can be trusted to be the unpatched app, because
     * patching an already patched APK silently produces a broken build.
     */
    private suspend fun installedSource(packageName: String): BatchApkSource.Installed? {
        val apk = localApkSources.installed(packageName).apk ?: return null
        return BatchApkSource.Installed(
            apkPath = apk.apkPath,
            splitPaths = apk.splitPaths,
            version = apk.version,
            versionCode = apk.versionCode
        )
    }
}
