/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.morphe.manager.R
import app.morphe.manager.domain.repository.LoadedSelectionSet
import app.morphe.manager.domain.repository.SelectionSetRepository
import app.morphe.manager.domain.repository.SelectionSnapshot
import app.morphe.manager.domain.repository.withoutMutedSources
import app.morphe.manager.domain.selection.CopyTarget
import app.morphe.manager.domain.selection.PatchChanges
import app.morphe.manager.domain.selection.PatchSelectionUtils
import app.morphe.manager.domain.selection.PatchSelectionUtils.hasMissingRequiredOptions
import app.morphe.manager.domain.selection.PatchSelectionUtils.listedWith
import app.morphe.manager.domain.selection.PatchSelectionUtils.mergeBundleOptions
import app.morphe.manager.domain.selection.PatchSelectionUtils.patchesMissingOptions
import app.morphe.manager.domain.selection.PatchSelectionUtils.patchesToDisable
import app.morphe.manager.domain.selection.PatchSelectionUtils.patchesToEnable
import app.morphe.manager.domain.selection.PatchSelectionUtils.resetOptionsForPatch
import app.morphe.manager.domain.selection.PatchSelectionUtils.restrictTo
import app.morphe.manager.domain.selection.PatchSelectionUtils.spansMultipleBundles
import app.morphe.manager.domain.selection.PatchSelectionUtils.togglePatch
import app.morphe.manager.domain.selection.PatchSelectionUtils.updateOption
import app.morphe.manager.domain.selection.PatchSelectionUtils.withBundle
import app.morphe.manager.domain.selection.PatchTarget
import app.morphe.manager.domain.selection.SelectionCopy
import app.morphe.manager.notification.MessageAction
import app.morphe.manager.notification.MessageHandle
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.patcher.patch.PatchBundleInfo
import app.morphe.manager.patcher.patch.PatchBundleInfo.Extensions.patchesByName
import app.morphe.manager.patcher.patch.PatchInfo
import app.morphe.manager.patcher.patch.PatchLockState
import app.morphe.manager.patcher.patch.PathValidationResult
import app.morphe.manager.patcher.patch.blocksToggle
import app.morphe.manager.patcher.patch.withoutFailingPaths
import app.morphe.manager.util.Options
import app.morphe.manager.util.PatchSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * What can be done to the patches of [bundle] at once.
 *
 * @param isRecommended Whether it selects just what it recommends.
 * @param enablesUniversal Whether universal patches are all that is left to turn on.
 */
@Immutable
data class SourceActions(
    val bundle: PatchBundleInfo.Scoped,
    val isRecommended: Boolean,
    val canEnable: Boolean,
    val enablesUniversal: Boolean,
    val canDisable: Boolean
)

/**
 * What can be done to a selection as a whole and which of it is in effect, see
 * [PatchSelectionEditor.actionsFor].
 *
 * @param isEmpty Whether no patch is selected, which leaves nothing to narrow the list to or to keep.
 * @param isNarrowed Whether the list shows the selected patches alone.
 * @param source What can be done to the source that is open, null while none is.
 * @param isSaved Whether the saved selection is in effect, null where there is none to go back to.
 * @param sets The sets of the app, each with whether it is in effect.
 */
@Immutable
data class SelectionActions(
    val isEmpty: Boolean,
    val isNarrowed: Boolean,
    val source: SourceActions?,
    val isSaved: Boolean?,
    val sets: List<Pair<LoadedSelectionSet, Boolean>>
)

/**
 * The patches and options of one app picked by hand, with every edit made on them. Opened anew for
 * each run and each queued app, and held in memory until the run or the queue takes it, so an edit
 * given up changes nothing.
 *
 * @param scope Scope a set is kept in.
 * @param packageName The app the patches are for.
 * @param configurationKey Key the selection is saved under, which a copy leaves out. A clone keeps
 *   one apart from its app's.
 * @param allBundles Every source the app has patches in, so one it is kept from can be offered back
 *   without opening the editor again.
 * @param mutedSources Those the app is kept from, held back until revealed.
 * @param leadingBundleUid The source chosen for the APK, whose tab leads.
 * @param savedSelection The selection the editor opens with, which restoring it goes back to.
 * @param savedOptions Its options, as switching to a set replaces those too.
 * @param isFirstRun Whether nothing was picked for the app before, so the editor opens with what the
 *   sources recommend and there is no selection to go back to.
 * @param changes What the sources changed since the selection was last saved.
 * @param allowIncompatible Whether the run reaches patches that declare other app versions, so bulk
 *   actions offer the same set the selection was built from.
 * @param target What the patches are picked against, whose rules every edit is settled by.
 */
@Stable
class PatchSelectionEditor(
    private val scope: CoroutineScope,
    private val messages: UserMessages,
    private val setRepository: SelectionSetRepository,
    val packageName: String,
    val appName: String,
    private val configurationKey: String = packageName,
    private val allBundles: List<PatchBundleInfo.Scoped>,
    mutedSources: Set<Int> = emptySet(),
    private val leadingBundleUid: Int? = null,
    private val savedSelection: PatchSelection,
    private val savedOptions: Options,
    private val isFirstRun: Boolean,
    val changes: PatchChanges,
    val allowIncompatible: Boolean,
    private val target: PatchTarget
) {
    /** The sources shown, those the app is kept from left out until revealed. */
    var bundles by mutableStateOf(allBundles.withoutMutedSources(mutedSources) { it.uid })
        private set

    /**
     * How many sources are held back, which is what the button offering them counts. Read off the two
     * lists rather than off the stored set, because muting every source of an app hides none of them.
     */
    val hiddenSources get() = allBundles.size - bundles.size

    /**
     * The patches picked and their options.
     *
     * @param setName The set they were last switched to or kept as, however they were edited since.
     */
    private data class Choice(val selection: PatchSelection, val options: Options, val setName: String? = null)

    private var choice by mutableStateOf(Choice(savedSelection, savedOptions))

    /** The patches picked, by source, as the install target's rules last settled them. */
    val selection: PatchSelection get() = choice.selection

    val options: Options get() = choice.options

    /**
     * The patches the list is narrowed to, null while it shows them all. Those selected as it was
     * narrowed rather than by now, so one turned off keeps its place instead of vanishing mid-edit.
     */
    var selectedOnly by mutableStateOf<PatchSelection?>(null)
        private set

    /**
     * Option paths of the selection that cannot be read, asked about over it rather than left for the
     * run to fail on. Empty while there is nothing to answer.
     */
    var unreadablePaths by mutableStateOf<List<PathValidationResult>>(emptyList())
        private set

    // The message on the last change to the selection as a whole, which offers to undo it
    private var lastReport: MessageHandle? = null

    private val patchesByName = allBundles.patchesByName()

    /** The sets kept for the app, with what they hold of the patches it is offered. */
    val sets: Flow<List<LoadedSelectionSet>> = setRepository.setsOf(packageName, patchesByName)

    /**
     * All patches per bundle with their enabled state, in the order the page lists them, see
     * [listedWith]. The final per-section ordering (new patches first) is
     * applied in the UI layer.
     */
    val allPatchesInfo: List<Pair<PatchBundleInfo.Scoped, List<Pair<PatchInfo, Boolean>>>>
        get() = bundles.listedWith(selection, openedWith = savedSelection, leadingBundleUid = leadingBundleUid)

    /**
     * The selection as the run would use it: what the page shows, minus what it holds back.
     *
     * A hidden source keeps its patches in the selection so that offering it back returns the
     * selection made from it rather than an empty tab. Everything that speaks for the run - the
     * counter, the multiple-sources warning, the patches handed to the patcher - reads this
     * instead, or it would answer for a source the run never reaches.
     */
    val runSelection: PatchSelection get() = selection.shown()

    /** This selection without the sources held back. */
    private fun PatchSelection.shown(): PatchSelection {
        if (hiddenSources == 0) return this
        val shown = bundles.mapTo(mutableSetOf()) { it.uid }
        return filterKeys { it in shown }
    }

    /** Total number of currently selected patches across all bundles. */
    val totalSelectedCount: Int get() = runSelection.values.sumOf { it.size }

    /** The patches of [runSelection] with a required option left empty. */
    val patchesMissingOptions: PatchSelection get() = bundles.patchesMissingOptions(runSelection, options)

    /** True when patches from more than one bundle are selected (triggers warning on proceed). */
    val hasMultipleBundles: Boolean get() = runSelection.spansMultipleBundles()

    /**
     * Lock state of [patch] for the install target the selection is for.
     *
     * A REQUIRED patch only locks while the selection draws on one bundle, see
     * [PatchSelectionUtils.applyAvailability].
     */
    fun lockState(patch: PatchInfo): PatchLockState = target.lockState(patch, singleBundle = !hasMultipleBundles)

    /** This choice as the install target's rules settle it for the sources shown. */
    private fun Choice.settled() = copy(selection = target.applyTo(selection, bundles))

    /** This choice with [patches] as what [bundleUid] has selected. */
    private fun Choice.withPatches(bundleUid: Int, patches: Set<String>) =
        copy(selection = selection.withBundle(bundleUid, patches))

    /** Takes [next] in place of the whole choice. A narrowed list goes on with what that selects. */
    private fun take(next: Choice) {
        // A set or a copy can come from a run that targeted another installer
        choice = next.settled()
        if (selectedOnly != null) selectedOnly = selection.takeIf { totalSelectedCount > 0 }
    }

    /** Takes [next] as [take] does, and has [report] tell of it with a way back where it changed anything. */
    private fun switchTo(next: Choice, report: (undo: MessageAction?) -> MessageHandle) {
        val former = choice
        take(next)
        val changed = selection != former.selection || options != former.options
        // Undoing the change before this one would take both back
        withdrawUndo()
        lastReport = report(if (changed) MessageAction(R.string.undo) { take(former) } else null)
    }

    /** Takes back the offer to undo the last change, which makes no sense away from the patches. */
    fun withdrawUndo() {
        lastReport?.dismiss()
        lastReport = null
    }

    /** Narrows the list to the patches selected now, or shows them all again. */
    fun toggleSelectedOnly() {
        selectedOnly = if (selectedOnly == null) selection else null
    }

    /** Toggles a patch, from a bundle that may have nothing selected yet. */
    fun togglePatch(bundleUid: Int, patchName: String) {
        // Locked patches are toggled only through availability rules; no-op here
        val patch = patchesOf(bundleUid)[patchName]
        val selected = patchName in selection[bundleUid].orEmpty()
        if (patch != null && lockState(patch).blocksToggle(selected)) return

        choice = choice.copy(selection = selection.togglePatch(bundleUid, patchName)).settled()
    }

    /** What can be done to the selection as a whole while [openSource] is open, given the [sets]. */
    fun actionsFor(openSource: PatchBundleInfo.Scoped?, sets: List<LoadedSelectionSet>): SelectionActions {
        val current = choice.forRun()
        return SelectionActions(
            isEmpty = totalSelectedCount == 0,
            isNarrowed = selectedOnly != null,
            source = openSource?.let { source ->
                val toEnable = toEnable(source.uid)
                SourceActions(
                    bundle = source,
                    isRecommended = choice.withPatches(source.uid, recommended(source.uid)).forRun() == current,
                    canEnable = toEnable.isNotEmpty(),
                    enablesUniversal = toEnable.firstOrNull()?.isUniversal == true,
                    canDisable = toDisable(source.uid).isNotEmpty()
                )
            },
            isSaved = if (hasSavedSelection) Choice(savedSelection, savedOptions).forRun() == current else null,
            sets = sets.map { it to (it.asChoice().forRun() == current) }
        )
    }

    /** What a run would take of this choice: the patches of the sources shown, with the options of these alone. */
    private fun Choice.forRun(): SelectionSnapshot {
        val patches = settled().selection.shown().filterValues { it.isNotEmpty() }
        return SelectionSnapshot(patches, options.restrictTo(patches))
    }

    private fun LoadedSelectionSet.asChoice() = Choice(snapshot.patches, snapshot.options, setName = name)

    private fun toEnable(bundleUid: Int): List<PatchInfo> =
        patchesOf(bundleUid).values.patchesToEnable(selection[bundleUid].orEmpty(), ::lockState)

    private fun toDisable(bundleUid: Int): List<PatchInfo> =
        patchesOf(bundleUid).values.patchesToDisable(selection[bundleUid].orEmpty(), ::lockState)

    /**
     * Turns on the patches [bundleUid] has for the app or, once those are all on, its universal
     * ones, see [PatchSelectionUtils.patchesToEnable].
     */
    fun enableAll(bundleUid: Int) {
        val enabled = toEnable(bundleUid).mapTo(mutableSetOf()) { it.name }
        switchTo(choice.withPatches(bundleUid, selection[bundleUid].orEmpty() + enabled)) { undo ->
            messages.showCount(R.plurals.expert_mode_patches_enabled, enabled.size, undo)
        }
    }

    /** Turns off every patch of [bundleUid] but the locked on ones. */
    fun disableAll(bundleUid: Int) = disable(bundleUid, toDisable(bundleUid))

    /** Turns [patches] of [bundleUid] off. */
    fun disable(bundleUid: Int, patches: List<PatchInfo>) {
        val disabled = patches.mapTo(mutableSetOf()) { it.name }
        val narrowedTo = selectedOnly
        switchTo(choice.withPatches(bundleUid, selection[bundleUid].orEmpty() - disabled)) { undo ->
            messages.showCount(R.plurals.expert_mode_patches_disabled, disabled.size, undo)
        }
        // They keep their place in a narrowed list, as one turned off by hand does
        selectedOnly = narrowedTo
    }

    /**
     * What [bundleUid] selects on its own for the install target.
     *
     * Read from the bundle rather than the page's list, which also carries the patches declaring
     * other app versions so they can be enabled by hand: those belong to the defaults only where
     * the run itself reaches them.
     */
    private fun recommended(bundleUid: Int): Set<String> =
        bundles.firstOrNull { it.uid == bundleUid }?.let { target.defaultsOf(it, allowIncompatible) }.orEmpty()

    /** Switches [bundleUid] to what it selects on its own for the install target. */
    fun resetToDefault(bundleUid: Int) = switchTo(choice.withPatches(bundleUid, recommended(bundleUid))) { undo ->
        messages.show(R.string.expert_mode_reset_to_default_done, action = undo)
    }

    /** The patch the options of [patchName] in [bundleUid] are set for, or null when the source holds none. */
    fun patch(bundleUid: Int, patchName: String): PatchInfo? = patchesOf(bundleUid)[patchName]

    fun updateOption(bundleUid: Int, patchName: String, optionKey: String, value: Any?) {
        choice = choice.copy(options = options.updateOption(bundleUid, patchName, optionKey, value))
    }

    fun resetOptions(bundleUid: Int, patchName: String) {
        choice = choice.copy(options = options.resetOptionsForPatch(bundleUid, patchName))
    }

    /** Tells the user leaving the options of a picked patch where a required one is still unfilled. */
    fun remindOfRequiredOptions(bundleUid: Int, patchName: String) {
        val patch = patch(bundleUid, patchName) ?: return
        if (patchName !in selection[bundleUid].orEmpty()) return
        if (patch.hasMissingRequiredOptions(options[bundleUid]?.get(patchName))) {
            messages.show(R.string.patch_option_required_missing, patch.displayName)
        }
    }

    /** Whether there is a selection to restore, the one the editor opened with. */
    private val hasSavedSelection get() = !isFirstRun && savedSelection.values.any { it.isNotEmpty() }

    /** Puts back the selection the editor opened with, every source at once. */
    fun restoreSaved() = switchTo(Choice(savedSelection, savedOptions)) { undo ->
        messages.show(R.string.expert_mode_restore_saved_done, action = undo)
    }

    /**
     * Brings the sources this app is kept from back into the open page, for this run only.
     *
     * Nothing is written: the app stays kept from them, and the next run hides them again. Which
     * sources an app is patched from is a standing decision made where the apps are, and a look at
     * what was left out is not the place to overturn it by accident. The patches revealed here do
     * take part in this run, since the page counts them and the user can edit them.
     */
    fun revealHiddenSources() {
        bundles = allBundles
        // Their tabs are what was asked for, and a narrowed list would leave out the unused ones
        selectedOnly = null
    }

    /** What [bundle] gives the app, for another selection to be copied into. */
    fun copyTarget(bundle: PatchBundleInfo.Scoped) = CopyTarget(
        packageName = packageName,
        appName = appName,
        bundleUid = bundle.uid,
        sourceName = bundle.name,
        formFactor = bundle.formFactor,
        configurationKey = configurationKey
    )

    /** Switches a source to what [copy] brings into it. Changes reach the database only when the user proceeds. */
    fun applyCopy(copy: SelectionCopy) {
        val bundleUid = copy.into.bundleUid
        val next = choice.withPatches(bundleUid, copy.patches)
            .copy(options = options.mergeBundleOptions(bundleUid, copy.options))
        switchTo(next) { undo ->
            messages.showCount(R.plurals.expert_mode_copy_from_bundle_done, copy.patches.size, undo)
        }
    }

    /**
     * Switches every source to what [set] holds, a source it leaves out left unused. Covers every
     * source the app has patches in, the hidden ones included.
     */
    fun applySet(set: LoadedSelectionSet) = switchTo(set.asChoice()) { undo ->
        messages.show(R.string.selection_set_applied, set.name, action = undo)
    }

    /**
     * The name a set is offered to be kept under: that of the set last switched to or kept, or of the
     * one among [sets] the editor opened with. Empty where the selection comes from none.
     */
    fun nameForSet(sets: List<LoadedSelectionSet>): String {
        choice.setName?.let { return it }
        val saved = Choice(savedSelection, savedOptions).forRun()
        return sets.find { it.asChoice().forRun() == saved }?.name.orEmpty()
    }

    /**
     * Keeps what the run would patch with as a set named [name], so a source held back is left out
     * of it.
     */
    fun saveSet(name: String) {
        scope.launch {
            setRepository.save(packageName, name, runSelection, options)
            choice = choice.copy(setName = name)
            messages.show(R.string.selection_set_saved, name)
        }
    }

    /** Raises [failures] over the selection, for the user to fix or drop before the run goes on. */
    fun reportUnreadablePaths(failures: List<PathValidationResult>) {
        unreadablePaths = failures
    }

    /** Leaves the values alone and puts the user back in the selection to deal with them. */
    fun dismissUnreadablePaths() {
        unreadablePaths = emptyList()
    }

    /**
     * Drops the options behind the unreadable paths, so the run uses the defaults the patches
     * declare and the selection is saved without them as well.
     */
    fun dropUnreadablePaths() {
        choice = choice.copy(options = options.withoutFailingPaths(unreadablePaths))
        unreadablePaths = emptyList()
    }

    /** The patches [bundleUid] has for the app, by name. */
    private fun patchesOf(bundleUid: Int): Map<String, PatchInfo> = patchesByName[bundleUid].orEmpty()
}
