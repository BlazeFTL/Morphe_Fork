/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.batch

import android.app.Application
import android.os.Build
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
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.OriginalApkRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.ui.viewmodel.appDependencies
import app.morphe.manager.util.androidVersionName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the queue asks about the APK of an app before it runs, on the resolver's real dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class BatchPlanResolverTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(app)
    private val sources = koin.get<PatchBundleRepository>()
    private val resolver = koin.get<BatchPlanResolver>()
    private val target = BatchTarget(PATCHED_APP)
    private val dir = Files.createTempDirectory("morphe-batch-plan").toFile()

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20.seconds, block) }

    private fun apk(abi: String, minSdk: Int = 21) =
        dir.resolve("$minSdk-$abi.apk")
            .apply { writeBytes(apkOf(PATCHED_APP, PATCHED_APP_VERSION, abi, minSdk = minSdk)) }

    private fun given(apk: File, packageName: String = PATCHED_APP) =
        BatchApkSource.UserFile(apk, version = PATCHED_APP_VERSION, versionCode = 1, packageName = packageName)

    @BeforeTest
    fun setUp() = test {
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
        sources.reload()
        sources.awaitReady()
    }

    @AfterTest
    fun cleanUp() {
        koin.close()
        dir.deleteRecursively()
        app.dataDir.makeBundlesDeletable()
    }

    @Test
    fun `an APK for another device is held back until it is accepted`() = test {
        val item = resolver.resolve(target, attached = given(apk("armeabi-v7a")))

        assertEquals(BatchItemState.FOREIGN_ABI, item.state)
        assertEquals("armeabi-v7a", item.message)

        val accepted = resolver.accept(item)

        // Nothing is left to ask about the APK, and there are no sources with patches
        assertEquals(BatchItemState.NO_PATCHES, accepted.state)
        assertEquals(item.source, accepted.source)
        assertEquals(setOf(BatchItemState.FOREIGN_ABI), accepted.accepted)
        assertEquals(accepted.state, resolver.refresh(accepted).state)
    }

    @Test
    fun `an APK for a newer Android is held back until it is accepted`() = test {
        val item = resolver.resolve(target, attached = given(apk("arm64-v8a", minSdk = Build.VERSION.SDK_INT + 1)))

        assertEquals(BatchItemState.NEWER_ANDROID, item.state)
        assertEquals((Build.VERSION.SDK_INT + 1).androidVersionName(), item.message)
        assertEquals(BatchItemState.NO_PATCHES, resolver.accept(item).state)
    }

    @Test
    fun `an app is planned again once its APK is gone`() = test {
        val apk = apk("arm64-v8a")
        val item = resolver.resolve(target, attached = given(apk))
        assertTrue(resolver.isCurrent(item))

        apk.delete()

        assertFalse(resolver.isCurrent(item))
        assertEquals(BatchItemState.NEEDS_APK, resolver.refresh(item).state)
    }

    @Test
    fun `a saved original for another device is held back as well`() = test {
        koin.get<OriginalApkRepository>().saveOriginalApk(PATCHED_APP, PATCHED_APP_VERSION, apk("armeabi-v7a"))

        val item = resolver.resolve(target)

        assertEquals(BatchItemState.FOREIGN_ABI, item.state)
        assertIs<BatchApkSource.SavedOriginal>(item.source)
    }

    @Test
    fun `another APK is asked about afresh, unlike the version`() = test {
        val item = resolver.resolve(target, attached = given(apk("armeabi-v7a")))
            .copy(accepted = setOf(BatchItemState.FOREIGN_ABI, BatchItemState.VERSION_MISMATCH))

        val another = resolver.reattach(item, given(apk("x86_64")))

        assertEquals(BatchItemState.FOREIGN_ABI, another.state)
        assertEquals("x86_64", another.message)
        assertEquals(setOf(BatchItemState.VERSION_MISMATCH), another.accepted)
    }

    @Test
    fun `an APK of another app is turned down`() = test {
        val item = resolver.resolve(target, attached = given(apk("arm64-v8a"), packageName = "com.example.other"))

        assertEquals(BatchItemState.NEEDS_APK, item.state)
        assertEquals("com.example.other", item.message)
        assertNull(item.source)
    }

    @Test
    fun `an app is patched with what its sources have for it`() = test {
        val uid = sources.addSource(bundleOf(FirstPatches::class))

        val item = resolver.resolve(target, attached = given(apk("arm64-v8a")))

        assertEquals(BatchItemState.READY, item.state)
        assertEquals(mapOf(uid to setOf("Hide ads")), item.selection)
    }

    @Test
    fun `an app whose only source needs a newer Morphe waits for it ahead of its APK`() = test {
        val uid = sources.addSource(bundleOf(FirstPatches::class, patcherVersion = "99.0.0"))

        val item = resolver.resolve(target)
        assertEquals(BatchItemState.OUTDATED_MANAGER, item.state)
        assertEquals("99.0.0", item.outdatedFor?.missingPatcher)
        assertEquals(uid, item.outdatedFor?.uid)

        // Another source gives the app something to be patched with already
        sources.addSource(bundleOf(UpdatedPatches::class))
        assertEquals(BatchItemState.NEEDS_APK, resolver.refresh(item).state)
    }

    @Test
    fun `an app is planned again once its source has other patches`() = test {
        koin.get<PreferencesManager>().useExpertMode.update(true)
        val uid = sources.addSource(bundleOf(FirstPatches::class))
        val picked = resolver.resolve(target, attached = given(apk("arm64-v8a"))).copy(
            selection = mapOf(uid to setOf("Hide ads", "Theme")),
            selectionEdited = true
        )
        assertTrue(resolver.isCurrent(picked))

        sources.updateSource(uid, bundleOf(UpdatedPatches::class, version = "2.0.0"), version = "2.0.0")

        assertFalse(resolver.isCurrent(picked))
        val planned = resolver.refresh(picked)
        // The patch that was renamed is gone, and nothing is picked in its place
        assertEquals(mapOf(uid to setOf("Hide ads")), planned.selection)
        assertEquals("2.0.0", planned.bundles.single().version)
        assertTrue(resolver.isCurrent(planned))
    }

    @Test
    fun `a picked patch with a required option left empty is told about`() = test {
        val uid = sources.addSource(bundleOf(FirstPatches::class))
        val item = resolver.resolve(target, attached = given(apk("arm64-v8a")))
        assertEquals(emptyList(), item.patchesToFillIn)

        val picked = item.copy(selection = mapOf(uid to setOf("Theme")), selectionEdited = true)
        assertEquals(listOf("Theme"), resolver.refresh(picked).patchesToFillIn)

        val filledIn = picked.copy(options = mapOf(uid to mapOf("Theme" to mapOf("color" to "red"))))
        assertEquals(emptyList(), resolver.refresh(filledIn).patchesToFillIn)
    }
}
