/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.work.Configuration
import androidx.work.WorkManager
import app.morphe.manager.R
import app.morphe.manager.domain.apk.ApkProblem
import app.morphe.manager.domain.apk.apkOf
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
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowStatFs
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private const val PACKAGE = "com.example.app"

/** What a run of one app asks about the APK it is given, on its real dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PatchFlowTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(app)
    private val dir = Files.createTempDirectory("morphe-patch-flow").toFile()

    private val navigator = Navigator(SavedStateHandle())
    private val flow by lazy { koin.get<HomeViewModel> { parametersOf(navigator) }.patchFlow }

    private val foreign = Screen.RunProblem(
        packageName = PACKAGE,
        // Neither a source nor the file names the app
        appName = PACKAGE,
        problem = ApkProblem.ForeignAbi(apkAbis = listOf("armeabi-v7a"), deviceAbis = listOf("arm64-v8a"))
    )

    private fun apk() = dir.resolve("app.apk").apply { writeBytes(apkOf(PACKAGE, "1.0", "armeabi-v7a")) }

    private fun assertComesTo(screen: Screen) {
        runMain(10.seconds) { navigator.screens.last() == screen }
        assertEquals(screen, navigator.screens.last())
    }

    @BeforeTest
    fun setUp() {
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
        // Names the architecture the patcher runs on, which the test environment leaves out
        app.applicationInfo.nativeLibraryDir = "/data/app/lib/arm64"
        // A full disk is asked about first
        ShadowStatFs.registerStats(app.filesDir, 1_000_000, 1_000_000, 1_000_000)
        // One for the whole process, which outlives each of the tests
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
        runBlocking {
            koin.get<PatchBundleRepository>().run {
                reload()
                awaitReady()
            }
        }
    }

    @AfterTest
    fun cleanUp() {
        koin.close()
        dir.deleteRecursively()
    }

    @Test
    fun `an APK for another device is asked about once`() {
        val messages = koin.get<UserMessages>().apply { attach() }

        flow.useApk(Uri.fromFile(apk()))
        assertComesTo(foreign)

        flow.proceedDespite(foreign.problem)
        runMain(10.seconds) { messages.playing.value != null }

        // Nothing is left to ask about the APK, and there are no sources with patches
        assertEquals(app.getString(R.string.home_no_patches_available), messages.playing.value?.text?.invoke(app))
        assertComesTo(Screen.Home)
    }

    @Test
    fun `a saved original for another device is asked about as well`() {
        runBlocking { koin.get<OriginalApkRepository>().saveOriginalApk(PACKAGE, "1.0", apk()) }

        flow.start(PACKAGE)
        assertComesTo(Screen.ApkSource())

        flow.useSavedApk()
        assertComesTo(foreign)
    }
}
