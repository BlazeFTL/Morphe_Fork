/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import app.morphe.manager.R
import app.morphe.manager.data.platform.Filesystem
import app.morphe.manager.domain.apk.ApkExportData
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.domain.batch.BatchApkSource
import app.morphe.manager.domain.batch.BatchInstallPolicy
import app.morphe.manager.domain.batch.BatchItemState
import app.morphe.manager.domain.batch.BatchPatchItem
import app.morphe.manager.domain.batch.BatchPhase
import app.morphe.manager.domain.batch.BatchRunState
import app.morphe.manager.domain.batch.BatchRunStore
import app.morphe.manager.domain.batch.BatchTarget
import app.morphe.manager.domain.bundles.FirstPatches
import app.morphe.manager.domain.bundles.PATCHED_APP
import app.morphe.manager.domain.bundles.PATCHED_APP_VERSION
import app.morphe.manager.domain.bundles.addSource
import app.morphe.manager.domain.bundles.bundleOf
import app.morphe.manager.domain.bundles.makeBundlesDeletable
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.selection.PatchedBuild
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.ui.model.navigation.Screen
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.koin.core.parameter.parametersOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The queue as its screen drives it, on the real dependencies short of the patcher itself. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class BatchPatcherViewModelTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(app)
    private val sources = koin.get<PatchBundleRepository>()
    private val messages = koin.get<UserMessages>()
    private val dir = Files.createTempDirectory("morphe-queue").toFile()

    private val queue = Screen.BatchPatcher(listOf(BatchTarget(PATCHED_APP)))
    private val navigator = Navigator(SavedStateHandle()).apply { open(queue) }
    private val viewModel by lazy {
        koin.get<BatchPatcherViewModel> { parametersOf(navigator, queue, SavedStateHandle()) }
    }

    private val state get() = viewModel.state.value
    private val item get() = assertNotNull(state).items.single()

    private fun file(name: String, content: ByteArray) = dir.resolve(name).apply { writeBytes(content) }

    private fun awaitItem(expected: BatchItemState) {
        runMain(10.seconds) { state?.run { phase == BatchPhase.PREFLIGHT && items.single().state == expected } == true }
        assertEquals(expected, item.state)
    }

    private fun assertComesTo(screen: Screen) {
        runMain(10.seconds) { navigator.screens.last() == screen }
        assertEquals(screen, navigator.screens.last())
    }

    /** Waits for the message [text], past the ones ahead of it. */
    private fun assertTells(@StringRes text: Int) {
        val expected = app.getString(text)
        runMain(10.seconds) {
            val message = messages.playing.value ?: return@runMain false
            (message.text(app) == expected).also { if (!it) messages.dismiss(message) }
        }
        assertEquals(expected, messages.playing.value?.text?.invoke(app))
    }

    private fun fillDisk() = ShadowStatFs.registerStats(app.filesDir, 1_000_000, 1_000, 1_000)

    private fun patched(
        source: BatchApkSource,
        useMount: Boolean = false,
        packageName: String = PATCHED_APP
    ) = BatchRunState(
        items = listOf(
            BatchPatchItem(
                target = BatchTarget(packageName),
                appName = "Example",
                source = source,
                selection = mapOf(0 to setOf("Hide ads")),
                bundles = emptyList(),
                state = BatchItemState.SUCCEEDED,
                useMount = useMount,
                patchedBuild = PatchedBuild(
                    file = dir.resolve("patched.apk"),
                    exportData = ApkExportData("Example", packageName, PATCHED_APP_VERSION),
                    kept = true
                )
            )
        ),
        phase = BatchPhase.FINISHED,
        policy = BatchInstallPolicy.SAVE_ONLY
    )

    @BeforeTest
    fun setUp() {
        makeReadyToPatch(app)
        messages.attach()
        runBlocking {
            sources.reload()
            sources.awaitReady()
        }
    }

    @AfterTest
    fun cleanUp() {
        viewModel.clear()
        koin.close()
        dir.deleteRecursively()
        app.dataDir.makeBundlesDeletable()
    }

    @Test
    fun `a queue turned down at a full disk is not planned`() {
        fillDisk()
        viewModel
        runMain(10.seconds) { viewModel.guard.question != null }
        assertIs<RunGuard.Question.LowDiskSpace>(viewModel.guard.question)

        viewModel.guard.stop()

        assertComesTo(Screen.Home)
        assertNull(state)
    }

    @Test
    fun `a run that is over makes way for another queue only once the user goes on with it`() {
        val over = patched(BatchApkSource.SavedOriginal(File("saved.apk"), "1.0", 1), packageName = "com.example.other")
        BatchRunStore(koin.get<Filesystem>().batchRunFile, koin.get()).write(over)
        fillDisk()
        viewModel
        runMain(10.seconds) { viewModel.guard.question != null }
        assertEquals(over.targets, state?.targets)

        viewModel.guard.goOn()

        awaitItem(BatchItemState.NEEDS_APK)
        assertEquals(queue.targets, state?.targets)
    }

    @Test
    fun `a file that is no APK leaves a queued app with the one it had`() {
        runBlocking { sources.addSource(bundleOf(FirstPatches::class)) }
        viewModel
        awaitItem(BatchItemState.NEEDS_APK)

        viewModel.beginApkChoice(item)
        assertComesTo(Screen.ApkSource(queue))
        viewModel.useApk(Uri.fromFile(file("app.apk", apkOf(PATCHED_APP, PATCHED_APP_VERSION, "arm64-v8a"))))
        awaitItem(BatchItemState.READY)
        assertComesTo(queue)
        val given = assertIs<BatchApkSource.UserFile>(item.source)

        viewModel.beginApkChoice(item)
        assertComesTo(Screen.ApkSource(queue))
        viewModel.useApk(Uri.fromFile(file("notes.apk", "text".toByteArray())))

        assertTells(R.string.home_invalid_apk_not_an_apk)
        assertEquals(given, item.source)
        assertTrue(given.file.exists())
        // Another file can be picked right away
        assertComesTo(Screen.ApkSource(queue))
    }

    @Test
    fun `a helper waits for the user once it brought a wrong APK`() {
        runBlocking { sources.addSource(bundleOf(FirstPatches::class)) }
        viewModel
        awaitItem(BatchItemState.NEEDS_APK)

        fun openDownload() {
            viewModel.beginApkChoice(item)
            assertComesTo(Screen.ApkSource(queue))
            viewModel.openDownload()
        }

        openDownload()
        assertComesTo(Screen.ApkDownload(queue, opensHelper = true))
        viewModel.useApk(Uri.fromFile(file("other.apk", apkOf("com.example.other", "1.0.0"))))
        runMain(10.seconds) { item.message != null && navigator.screens.last() == queue }

        openDownload()
        assertComesTo(Screen.ApkDownload(queue, opensHelper = false))
        viewModel.useApk(Uri.fromFile(file("app.apk", apkOf(PATCHED_APP, PATCHED_APP_VERSION, "armeabi-v7a"))))
        awaitItem(BatchItemState.FOREIGN_ABI)
        assertComesTo(queue)

        openDownload()
        assertComesTo(Screen.ApkDownload(queue, opensHelper = false))
    }

    @Test
    fun `a mount alone is handed the APK the user gave, to restore the stock app from`() {
        fun stockApk(source: BatchApkSource, useMount: Boolean) =
            viewModel.installRequests(patched(source, useMount)).values.single().stockApk

        val given = BatchApkSource.UserFile(File("given.apk"), "1.0", 1)
        assertEquals(given.file, stockApk(given, useMount = true))
        assertNull(stockApk(given, useMount = false))
        assertNull(stockApk(BatchApkSource.SavedOriginal(File("saved.apk"), "1.0", 1), useMount = true))
    }
}
