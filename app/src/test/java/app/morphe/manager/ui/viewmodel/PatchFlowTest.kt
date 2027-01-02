/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.SavedStateHandle
import app.morphe.manager.R
import app.morphe.manager.data.platform.Filesystem
import app.morphe.manager.domain.apk.ApkProblem
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.domain.bundles.FirstPatches
import app.morphe.manager.domain.bundles.PATCHED_APP
import app.morphe.manager.domain.bundles.PATCHED_APP_VERSION
import app.morphe.manager.domain.bundles.UpdatedPatches
import app.morphe.manager.domain.bundles.addSource
import app.morphe.manager.domain.bundles.bundleOf
import app.morphe.manager.domain.bundles.makeBundlesDeletable
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.OriginalApkRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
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

private const val OTHER_ARCHITECTURE = "armeabi-v7a"

/** What a run of one app asks on its way to the patcher, on its real dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class PatchFlowTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(app)
    private val sources = koin.get<PatchBundleRepository>()
    private val dir = Files.createTempDirectory("morphe-patch-flow").toFile()

    private val navigator = Navigator(SavedStateHandle())
    private val flow by lazy { koin.get<HomeViewModel> { parametersOf(navigator) }.patchFlow }
    private val messages by lazy { koin.get<UserMessages>().apply { attach() } }

    private val foreign =
        ApkProblem.ForeignAbi(apkAbis = listOf(OTHER_ARCHITECTURE), deviceAbis = listOf("arm64-v8a"))
    private val newerAndroid = Build.VERSION.SDK_INT.let { ApkProblem.NewerAndroid(minSdk = it + 1, deviceSdk = it) }

    private val copies get() = koin.get<Filesystem>().uiTempDir.listFiles().orEmpty().filter { it.isFile }

    private fun apk(abi: String = "arm64-v8a", version: String = PATCHED_APP_VERSION, minSdk: Int = 21) =
        dir.resolve("app.apk").apply { writeBytes(apkOf(PATCHED_APP, version, abi, minSdk = minSdk)) }

    private fun give(file: File) = flow.useApk(Uri.fromFile(file))

    private fun addSource(bundle: ByteArray) = runBlocking { sources.addSource(bundle) }

    // Neither a source nor the file names the app
    private fun problem(problem: ApkProblem, appName: String = PATCHED_APP) =
        Screen.RunProblem(PATCHED_APP, appName, problem)

    private fun assertComesTo(screen: Screen) {
        runMain(10.seconds) { navigator.screens.last() == screen }
        assertEquals(screen, navigator.screens.last())
    }

    private fun assertTells(text: String) {
        runMain(10.seconds) { messages.playing.value != null }
        assertEquals(text, messages.playing.value?.text?.invoke(app))
    }

    private fun awaitRun(): Screen.Patcher {
        runMain(10.seconds) { navigator.screens.last() is Screen.Patcher }
        return assertIs<Screen.Patcher>(navigator.screens.last())
    }

    @BeforeTest
    fun setUp() {
        makeReadyToPatch(app)
        messages
        runBlocking {
            sources.reload()
            sources.awaitReady()
        }
    }

    @AfterTest
    fun cleanUp() {
        copies.forEach(File::delete)
        koin.close()
        dir.deleteRecursively()
        app.dataDir.makeBundlesDeletable()
    }

    @Test
    fun `an app goes to the patcher with what its source has for it`() {
        val uid = addSource(bundleOf(FirstPatches::class))

        flow.start(PATCHED_APP)
        assertComesTo(Screen.ApkSource())
        give(apk())

        val input = awaitRun().input
        assertEquals(mapOf(uid to setOf("Hide ads")), input.selectedPatches)
        // The patcher has the one copy made of the file
        assertEquals(copies.single(), input.selectedApp.file)
        assertTrue(input.selectedApp.temporary)
        assertNull(flow.session)
    }

    @Test
    fun `everything that keeps an APK from this device is asked about once`() {
        give(apk(OTHER_ARCHITECTURE, minSdk = newerAndroid.minSdk))
        assertComesTo(problem(foreign))

        flow.proceedDespite(foreign)
        assertComesTo(problem(newerAndroid))

        flow.proceedDespite(newerAndroid)
        // Nothing is left to ask about the APK, and there are no sources with patches
        assertTells(app.getString(R.string.home_no_patches_available))
        assertComesTo(Screen.Home)
        assertEquals(emptyList(), copies)
    }

    @Test
    fun `a saved original for another device is asked about as well`() {
        runBlocking {
            koin.get<OriginalApkRepository>()
                .saveOriginalApk(PATCHED_APP, PATCHED_APP_VERSION, apk(OTHER_ARCHITECTURE))
        }

        flow.start(PATCHED_APP)
        assertComesTo(Screen.ApkSource())

        flow.useSavedApk()
        assertComesTo(problem(foreign))
    }

    @Test
    fun `a file that is no APK leaves the run where it was`() {
        addSource(bundleOf(FirstPatches::class))
        flow.start(PATCHED_APP)
        assertComesTo(Screen.ApkSource())

        give(dir.resolve("notes.apk").apply { writeText("text") })

        assertTells(app.getString(R.string.home_invalid_apk_not_an_apk))
        assertComesTo(Screen.ApkSource())
        assertEquals(emptyList(), copies)
    }

    @Test
    fun `the copy of an APK goes with the run given up`() {
        addSource(bundleOf(FirstPatches::class))
        give(apk(version = "3.0"))
        runMain(10.seconds) { navigator.screens.last() is Screen.RunProblem }
        assertEquals(1, copies.size)

        flow.cancel()

        assertEquals(emptyList(), copies)
        assertComesTo(Screen.Home)
    }

    @Test
    fun `a source that needs a newer Morphe is told about before an APK is looked for`() {
        val uid = addSource(bundleOf(FirstPatches::class, patcherVersion = "99.0.0"))

        flow.start(PATCHED_APP)

        runMain(10.seconds) { navigator.screens.last() is Screen.ManagerOutdated }
        val screen = assertIs<Screen.ManagerOutdated>(navigator.screens.last())
        assertEquals(uid, screen.uid)
        assertEquals("99.0.0", screen.patcherVersion)
        assertNull(flow.session)
    }

    @Test
    fun `patches picked from a source that needs a newer Morphe keep the run at the choice of them`() {
        runBlocking { koin.get<PreferencesManager>().useExpertMode.update(true) }
        val usable = addSource(bundleOf(FirstPatches::class))
        val newer = addSource(bundleOf(UpdatedPatches::class, patcherVersion = "99.0.0"))

        flow.start(PATCHED_APP)
        assertComesTo(Screen.ApkSource())
        give(apk())
        assertComesTo(Screen.PatchChoice())

        flow.confirmPatches()
        runMain(10.seconds) { navigator.screens.last() is Screen.ManagerOutdated }
        assertEquals(newer, assertIs<Screen.ManagerOutdated>(navigator.screens.last()).uid)

        // Without them the app is patched from the other source
        navigator.back()
        val choice = assertNotNull(flow.patchChoice)
        choice.runSelection.getValue(newer).forEach { choice.togglePatch(newer, it) }
        flow.confirmPatches()
        assertEquals(setOf(usable), awaitRun().input.selectedPatches.keys)
    }

    @Test
    fun `a full disk is asked about ahead of any run, and turning it down ends it`() {
        ShadowStatFs.registerStats(app.filesDir, 1_000_000, 1_000, 1_000)

        flow.startForAnyApp("Any app")
        runMain(10.seconds) { flow.guard.question != null }
        assertIs<RunGuard.Question.LowDiskSpace>(flow.guard.question)
        assertNull(flow.session)

        flow.guard.stop()
        runMain(10.seconds) { flow.guard.question == null }
        assertNull(flow.session)
        assertComesTo(Screen.Home)

        flow.startForAnyApp("Any app")
        runMain(10.seconds) { flow.guard.question != null }
        flow.guard.goOn()
        assertComesTo(Screen.ApkFile())
        assertNull(flow.guard.question)
    }
}
