/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.batch

import app.morphe.manager.domain.selection.RunSource
import app.morphe.manager.util.PatchSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatchPatchItemTest {
    private fun source(uid: Int, missingPatcher: String? = null) = RunSource(
        uid = uid,
        name = "Source",
        version = null,
        patchNames = setOf("Current", "Old", "Old too", "Older"),
        renamingPatchNames = emptySet(),
        missingPatcher = missingPatcher
    )

    private fun item(selection: PatchSelection) = BatchPatchItem(
        target = BatchTarget(packageName = "com.example.app"),
        appName = "Example",
        source = null,
        selection = selection,
        options = emptyMap(),
        bundles = listOf(source(1), source(2)),
        otherVersionPatches = mapOf(1 to setOf("Old", "Old too"), 2 to setOf("Older")),
        state = BatchItemState.READY
    )

    @Test
    fun `patches for other versions count only while they are selected from their source`() {
        val item = item(mapOf(1 to setOf("Current", "Old", "Older"), 2 to setOf("Older")))

        assertEquals(2, item.otherVersionPatchCount)
        assertEquals(mapOf(1 to setOf("Current", "Older")), item.selectionForVersion())
        assertEquals(0, item.copy(selection = mapOf(1 to setOf("Current"))).otherVersionPatchCount)
    }

    @Test
    fun `an option to fill in is told of only for the patches still selected`() {
        val item = item(mapOf(1 to setOf("Current", "Old"), 2 to setOf("Current")))
            .copy(patchesMissingOptions = mapOf(1 to setOf("Old", "Old too"), 2 to setOf("Older")))

        assertEquals(listOf("Old"), item.patchesToFillIn)
        assertEquals(emptyList(), item.copy(selection = item.selectionForVersion()).patchesToFillIn)
    }

    @Test
    fun `an app waits for an update of Morphe while it takes patches from a source that needs one`() {
        val item = item(mapOf(1 to setOf("Current")))
            .copy(bundles = listOf(source(1), source(2, missingPatcher = "2.0")))
        fun taking(vararg uids: Int) = item.copy(selection = uids.associateWith { setOf("Current") })

        assertEquals(BatchItemState.READY, taking(1).stateForSelection(BatchItemState.READY))
        assertEquals(BatchItemState.OUTDATED_MANAGER, taking(1, 2).stateForSelection(BatchItemState.READY))
        assertEquals(BatchItemState.READY, taking(1).stateForSelection(BatchItemState.OUTDATED_MANAGER))
        assertEquals(BatchItemState.NO_SELECTION, taking().stateForSelection(BatchItemState.OUTDATED_MANAGER))
    }

    @Test
    fun `an APK to be accepted stays in question while its app is left out`() {
        val questioned = item(emptyMap()).copy(state = BatchItemState.FOREIGN_ABI)

        assertTrue(questioned.isApkInQuestion)
        assertTrue(questioned.excluded().isApkInQuestion)
        assertFalse(item(emptyMap()).excluded().isApkInQuestion)
    }
}
