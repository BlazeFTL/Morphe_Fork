/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.batch

import app.morphe.manager.util.PatchSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatchPatchItemTest {
    private fun bundle(uid: Int, vararg otherVersions: String) = BatchBundleRef(
        uid = uid,
        name = "Source",
        version = null,
        patchNames = otherVersions.toSet() + "Current",
        renamingPatchNames = emptySet(),
        otherVersionPatchNames = otherVersions.toSet()
    )

    private fun item(selection: PatchSelection) = BatchPatchItem(
        target = BatchTarget(packageName = "com.example.app"),
        appName = "Example",
        source = null,
        selection = selection,
        options = emptyMap(),
        bundles = listOf(bundle(1, "Old", "Old too"), bundle(2, "Older")),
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
    fun `an APK to be accepted stays in question while its app is left out`() {
        val questioned = item(emptyMap()).copy(state = BatchItemState.FOREIGN_ABI)

        assertTrue(questioned.isApkInQuestion)
        assertTrue(questioned.excluded().isApkInQuestion)
        assertFalse(item(emptyMap()).excluded().isApkInQuestion)
    }
}
