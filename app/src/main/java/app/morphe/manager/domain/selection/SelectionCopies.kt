/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.selection

import androidx.compose.runtime.Immutable
import app.morphe.manager.domain.apk.AppDataResolver
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.repository.PatchBundleRepository.SourcesSnapshot
import app.morphe.manager.domain.repository.PatchOptionsRepository
import app.morphe.manager.domain.repository.PatchSelectionRepository
import app.morphe.manager.domain.repository.SelectionSetRepository
import app.morphe.manager.domain.repository.SelectionSetSummary
import app.morphe.manager.patcher.patch.PatchInfo
import app.morphe.manager.util.SourceUrl
import app.morphe.patcher.patch.FormFactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * What an app takes from the source [bundleUid], for another selection to be copied into.
 *
 * @param formFactor The build of the app the patches are for, where the source tells builds apart.
 * @param configurationKey Key the selection is saved under, which keeps it from being offered to
 *   itself. A clone has one apart from its app's.
 */
@Immutable
data class CopyTarget(
    val packageName: String,
    val appName: String,
    val bundleUid: Int,
    val sourceName: String,
    val formFactor: FormFactor? = null,
    val configurationKey: String = packageName
)

/**
 * What an app takes from one source that can be copied from: its saved selection, or set [setUid]
 * when one is given.
 *
 * @param applicableCount How many of its [sourceCount] patches the target has as well.
 */
@Immutable
data class CopySelectionCandidate(
    val bundleUid: Int,
    val bundleName: String,
    val packageName: String,
    val packageDisplayName: String,
    val sourceCount: Int,
    val applicableCount: Int,
    val setUid: Int? = null,
    val setName: String? = null
) {
    fun matches(query: String): Boolean = listOfNotNull(packageDisplayName, packageName, setName, bundleName)
        .any { it.contains(query, ignoreCase = true) }
}

/** What a copy brings [into] a selection, held to the patches that one has. */
@Immutable
data class SelectionCopy(
    val into: CopyTarget,
    val patches: Set<String>,
    val options: Map<String, Map<String, Any?>>
)

/** Finds and reads the selections of other apps and sources that one can be copied from. */
class SelectionCopies(
    private val selectionRepository: PatchSelectionRepository,
    private val setRepository: SelectionSetRepository,
    private val optionsRepository: PatchOptionsRepository,
    private val patchBundleRepository: PatchBundleRepository,
    private val appDataResolver: AppDataResolver
) {
    /**
     * What [target] can be copied from: the saved selections besides its own, and the sets of other
     * apps, one for every source a set uses. Only those sharing a patch with it, as any other would
     * copy nothing.
     *
     * The most useful come first: those from the same source, whatever it was added as, then those of
     * the same app, then by how many patches they share.
     */
    suspend fun candidatesFor(target: CopyTarget): List<CopySelectionCandidate> = withContext(Dispatchers.IO) {
        val selections = selectionRepository.getSelectionsSummaryFlow().first()
        val sets = setRepository.summaries.first().filter { it.packageName != target.packageName }
        if (selections.isEmpty() && sets.isEmpty()) return@withContext emptyList()

        val snapshot = patchBundleRepository.awaitSnapshot()
        val targetPatches = snapshot.patchesFor(target)
        val sources = snapshot.sources.associateBy { it.uid }
        val appNames = mutableMapOf<String, String>()

        suspend fun candidate(
            packageName: String,
            bundleUid: Int,
            patches: Collection<String>,
            set: SelectionSetSummary? = null
        ): CopySelectionCandidate? {
            val source = sources[bundleUid] ?: return null
            val applicable = patches.count { it in targetPatches }
            if (applicable == 0) return null

            return CopySelectionCandidate(
                bundleUid = bundleUid,
                bundleName = source.displayTitle,
                packageName = packageName,
                packageDisplayName = appNames.getOrPut(packageName) {
                    appDataResolver.resolveAppData(packageName).displayName
                },
                sourceCount = patches.size,
                applicableCount = applicable,
                setUid = set?.uid,
                setName = set?.name
            )
        }

        val saved = selections.flatMap { [packageName, patchCounts] ->
            patchCounts.keys
                .filterNot { it == target.bundleUid && packageName == target.configurationKey }
                .mapNotNull { bundleUid ->
                    val patches = selectionRepository.exportForPackageAndBundle(packageName, bundleUid)
                    candidate(packageName, bundleUid, patches)
                }
        }
        val kept = sets.flatMap { set ->
            setRepository.patchNames(set.uid).mapNotNull { [bundleUid, patches] ->
                candidate(set.packageName, bundleUid, patches, set)
            }
        }

        val targetEndpoint = endpointKey(target.bundleUid)
        val sameSource = sources.keys.filter { targetEndpoint != null && endpointKey(it) == targetEndpoint }.toSet()
        (saved + kept).sortedWith(
            compareByDescending<CopySelectionCandidate> { it.bundleUid in sameSource }
                .thenByDescending { it.packageName == target.packageName }
                .thenByDescending { it.applicableCount }
                .thenBy { it.bundleName.lowercase(Locale.getDefault()) }
        )
    }

    /** What [candidate] brings into [target], or null where that is not a single patch. */
    suspend fun read(
        candidate: CopySelectionCandidate,
        target: CopyTarget
    ): SelectionCopy? = withContext(Dispatchers.IO) {
        val targetPatches = patchBundleRepository.awaitSnapshot().patchesFor(target)
        val copy = if (candidate.setUid != null) {
            val set = setRepository.load(candidate.setUid, mapOf(candidate.bundleUid to targetPatches))
            SelectionCopy(
                into = target,
                patches = set.patches[candidate.bundleUid].orEmpty(),
                options = set.options[candidate.bundleUid].orEmpty()
            )
        } else {
            SelectionCopy(
                into = target,
                patches = selectionRepository
                    .exportForPackageAndBundle(candidate.packageName, candidate.bundleUid)
                    .filterTo(mutableSetOf()) { it in targetPatches },
                // Read as live values rather than through the raw export, which hands back JSON
                // encoded strings
                options = optionsRepository.getOptionsForBundle(
                    packageName = candidate.packageName,
                    bundleUid = candidate.bundleUid,
                    bundlePatchInfo = targetPatches
                ).filterValues { it.isNotEmpty() }
            )
        }
        copy.takeIf { it.patches.isNotEmpty() }
    }

    private fun SourcesSnapshot.patchesFor(target: CopyTarget): Map<String, PatchInfo> =
        patchesFor(target.packageName, target.bundleUid, target.formFactor)

    /**
     * Identity of a remote source, the same for one added under several uids. Null for a local
     * source.
     */
    private fun endpointKey(bundleUid: Int): String? {
        val endpoint = patchBundleRepository.getEndpointForUid(bundleUid) ?: return null
        return runCatching { SourceUrl.normalizeBundleUrl(endpoint) }
            .getOrElse { endpoint.lowercase(Locale.US) }
    }
}
