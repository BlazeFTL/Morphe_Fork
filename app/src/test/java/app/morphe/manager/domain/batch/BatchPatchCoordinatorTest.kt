/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.batch

import android.app.Application
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.domain.bundles.FirstPatches
import app.morphe.manager.domain.bundles.PATCHED_APP
import app.morphe.manager.domain.bundles.PATCHED_APP_VERSION
import app.morphe.manager.domain.bundles.UpdatedPatches
import app.morphe.manager.domain.bundles.addSource
import app.morphe.manager.domain.bundles.bundleOf
import app.morphe.manager.domain.bundles.makeBundlesDeletable
import app.morphe.manager.domain.bundles.updateSource
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.ui.viewmodel.appDependencies
import app.morphe.manager.ui.viewmodel.makeReadyToPatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A queue from its first app to its run, on the real dependencies short of the patcher itself. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class BatchPatchCoordinatorTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(app)
    private val sources = koin.get<PatchBundleRepository>()
    private val coordinator by lazy { koin.get<BatchPatchCoordinator>() }
    private val target = BatchTarget(PATCHED_APP)
    private val dir = Files.createTempDirectory("morphe-batch").toFile()

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20.seconds, block) }

    private fun given(name: String, packageName: String = PATCHED_APP) = BatchApkSource.UserFile(
        file = dir.resolve("$name.apk").apply { writeBytes(apkOf(packageName, PATCHED_APP_VERSION, "arm64-v8a")) },
        version = PATCHED_APP_VERSION,
        versionCode = 1,
        packageName = packageName
    )

    /** The one app of the queue once it is as [expected] in [phase]. */
    private suspend fun awaitItem(
        phase: BatchPhase = BatchPhase.PREFLIGHT,
        expected: (BatchPatchItem) -> Boolean
    ): BatchPatchItem =
        coordinator.state.first { it?.phase == phase && expected(it.items.single()) }!!.items.single()

    @BeforeTest
    fun setUp() = test {
        makeReadyToPatch(app)
        sources.reload()
        sources.awaitReady()
    }

    @AfterTest
    fun cleanUp() {
        coordinator.cancel()
        koin.close()
        dir.deleteRecursively()
        app.dataDir.makeBundlesDeletable()
    }

    @Test
    fun `a queue that waits follows its sources`() = test {
        coordinator.enqueue(listOf(target))
        awaitItem { it.state == BatchItemState.NEEDS_APK }
        coordinator.attachApk(target.id, given("app"))
        awaitItem { it.state == BatchItemState.NO_PATCHES }

        val uid = sources.addSource(bundleOf(FirstPatches::class))
        assertEquals(
            mapOf(uid to setOf("Hide ads")),
            awaitItem { it.state == BatchItemState.READY }.selection
        )

        sources.updateSource(uid, bundleOf(UpdatedPatches::class, version = "2.0.0"), version = "2.0.0")
        assertEquals(
            mapOf(uid to setOf("Hide ads", "Colors")),
            awaitItem { it.bundles.singleOrNull()?.version == "2.0.0" }.selection
        )

        sources.disable(sources.sources.value.single { it.uid == uid })
        awaitItem { it.state == BatchItemState.NO_PATCHES }
    }

    @Test
    fun `an app left out stays out when its sources change`() = test {
        val uid = sources.addSource(bundleOf(FirstPatches::class))
        coordinator.enqueue(listOf(target))
        awaitItem { it.state == BatchItemState.NEEDS_APK }
        coordinator.toggleExcluded(target.id)

        sources.updateSource(uid, bundleOf(FirstPatches::class, patcherVersion = "99.0.0"), version = "1.0.0")
        val item = awaitItem { it.outdatedFor != null }
        assertEquals(BatchItemState.EXCLUDED, item.state)

        coordinator.toggleExcluded(target.id)
        assertEquals(BatchItemState.OUTDATED_MANAGER, awaitItem { it.state != BatchItemState.EXCLUDED }.state)
    }

    @Test
    fun `an APK the user gave is kept for as long as its app is patched from it`() = test {
        sources.addSource(bundleOf(FirstPatches::class))
        val [first, second, other] = listOf(given("first"), given("second"), given("other", "com.example.other"))
        coordinator.enqueue(listOf(target))
        awaitItem { it.state == BatchItemState.NEEDS_APK }

        assertNotNull(coordinator.attachApk(target.id, first)).join()
        assertEquals(first, awaitItem { it.state == BatchItemState.READY }.source)

        assertNotNull(coordinator.attachApk(target.id, second)).join()
        assertEquals(second, awaitItem { it.state == BatchItemState.READY }.source)
        assertFalse(first.file.exists())
        assertTrue(second.file.exists())

        // One fetched for the app takes no place of an APK that works, unless it does as well
        assertNotNull(coordinator.attachFetchedApk(target.id, other)).join()
        assertEquals(second, awaitItem { it.state == BatchItemState.READY }.source)
        assertFalse(other.file.exists())

        coordinator.clear()
        assertFalse(second.file.exists())
    }

    @Test
    fun `an APK of another app leaves nothing behind`() = test {
        val other = given("other", "com.example.other")
        coordinator.enqueue(listOf(target))
        awaitItem { it.state == BatchItemState.NEEDS_APK }

        assertNotNull(coordinator.attachApk(target.id, other)).join()

        assertEquals("com.example.other", awaitItem { it.message != null }.message)
        assertFalse(other.file.exists())
    }

    @Test
    fun `an app the run was stopped at is tried again from the APK the user gave it`() = test {
        sources.addSource(bundleOf(FirstPatches::class))
        val apk = given("app")
        coordinator.enqueue(listOf(target))
        awaitItem { it.state == BatchItemState.NEEDS_APK }
        coordinator.attachApk(target.id, apk)
        awaitItem { it.state == BatchItemState.READY }

        // Nothing runs the patcher in a test, so the app stays where its run starts
        coordinator.start()
        awaitItem(BatchPhase.RUNNING) { it.state == BatchItemState.RUNNING }
        coordinator.cancel()
        awaitItem(BatchPhase.FINISHED) { it.state == BatchItemState.CANCELLED }

        // Planned once the run is done with the app, and so with its APK
        coordinator.retryUnfinished()
        assertEquals(apk, awaitItem { it.state == BatchItemState.READY }.source)
        assertTrue(apk.file.exists())
    }

    @Test
    fun `an app whose APK is gone by its turn is not patched`() = test {
        sources.addSource(bundleOf(FirstPatches::class))
        val apk = given("app")
        coordinator.enqueue(listOf(target))
        awaitItem { it.state == BatchItemState.NEEDS_APK }
        coordinator.attachApk(target.id, apk)
        awaitItem { it.state == BatchItemState.READY }

        apk.file.delete()
        coordinator.start()

        awaitItem(BatchPhase.FINISHED) { it.state == BatchItemState.NEEDS_APK }
    }
}
