/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.batch

import android.app.Application
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.domain.repository.OriginalApkRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.ui.viewmodel.appDependencies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

private const val PACKAGE = "com.example.app"

/** What the queue asks about the APK of an app before it runs, on the resolver's real dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BatchPlanResolverTest {
    private val koin = appDependencies(RuntimeEnvironment.getApplication())
    private val resolver = koin.get<BatchPlanResolver>()
    private val target = BatchTarget(PACKAGE)
    private val dir = Files.createTempDirectory("morphe-batch-plan").toFile()

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20.seconds, block) }

    private fun apk(abi: String, packageName: String = PACKAGE) =
        dir.resolve("$packageName-$abi.apk").apply { writeBytes(apkOf(packageName, "1.0", abi)) }

    @BeforeTest
    fun setUp() = test {
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
        koin.get<PatchBundleRepository>().run {
            reload()
            awaitReady()
        }
    }

    @AfterTest
    fun cleanUp() {
        koin.close()
        dir.deleteRecursively()
    }

    @Test
    fun `an APK for another device is held back until it is accepted`() = test {
        val item = resolver.resolve(target, attachedFile = apk("armeabi-v7a"))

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
    fun `a saved original for another device is held back as well`() = test {
        koin.get<OriginalApkRepository>().saveOriginalApk(PACKAGE, "1.0", apk("armeabi-v7a"))

        val item = resolver.resolve(target)

        assertEquals(BatchItemState.FOREIGN_ABI, item.state)
        assertIs<BatchApkSource.SavedOriginal>(item.source)
    }

    @Test
    fun `another APK is asked about afresh, unlike the version`() = test {
        val item = resolver.resolve(target, attachedFile = apk("armeabi-v7a"))
            .copy(accepted = setOf(BatchItemState.FOREIGN_ABI, BatchItemState.VERSION_MISMATCH))

        val another = resolver.reattach(item, apk("x86_64"))

        assertEquals(BatchItemState.FOREIGN_ABI, another.state)
        assertEquals("x86_64", another.message)
        assertEquals(setOf(BatchItemState.VERSION_MISMATCH), another.accepted)
    }

    @Test
    fun `an APK of another app is turned down`() = test {
        val item = resolver.resolve(target, attachedFile = apk("arm64-v8a", packageName = "com.example.other"))

        assertEquals(BatchItemState.NEEDS_APK, item.state)
        assertEquals("com.example.other", item.message)
        assertNull(item.source)
    }
}
