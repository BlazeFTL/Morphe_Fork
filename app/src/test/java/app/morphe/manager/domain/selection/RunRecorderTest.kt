/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.selection

import android.app.Application
import app.morphe.manager.data.platform.Filesystem
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.domain.apk.SelectedApp
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.InstalledAppRepository
import app.morphe.manager.domain.repository.OriginalApkRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.manager.domain.repository.PatchBundleRepository.Companion.DEFAULT_SOURCE_UID
import app.morphe.manager.domain.repository.PatchSelectionRepository
import app.morphe.manager.ui.viewmodel.appDependencies
import kotlinx.coroutines.CoroutineScope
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val PACKAGE = "com.example.app"
private const val COPY = "com.example.copy"

/** What a finished run leaves behind, from the single flow and the queue alike, on the real dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class RunRecorderTest {
    private val koin = appDependencies(RuntimeEnvironment.getApplication())
    private val fs = koin.get<Filesystem>()
    private val recorder = koin.get<RunRecorder>()
    private val installedApps = koin.get<InstalledAppRepository>()
    private val originals = koin.get<OriginalApkRepository>()
    private val selections = koin.get<PatchSelectionRepository>()
    private val dir = Files.createTempDirectory("morphe-recorder").toFile()

    private val run = RecordedRun(
        packageName = PACKAGE,
        appName = "Example",
        version = "1.0",
        selection = mapOf(DEFAULT_SOURCE_UID to setOf("Theme", "Rename")),
        selectedByHand = true,
        sources = listOf(
            RunSource(
                DEFAULT_SOURCE_UID, "Source", "2.0",
                patchNames = setOf("Theme", "Rename", "Ads"), renamingPatchNames = setOf("Rename")
            )
        ),
        useMount = false
    )

    private val input = SelectedApp(
        PACKAGE, "1.0", 1, file = dir.resolve("input.apk").apply { writeBytes(apkOf(PACKAGE, "1.0")) }, temporary = true
    )

    private fun output(packageName: String = PACKAGE, version: String = "1.0") =
        dir.resolve("output.apk").apply { writeBytes(apkOf(packageName, version)) }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20.seconds, block) }

    @BeforeTest
    fun setUp() = test {
        koin.get<PatchBundleRepository>().run {
            reload()
            awaitReady()
        }
        koin.get<PreferencesManager>().useExpertMode.update(true)
    }

    @AfterTest
    fun cleanUp() {
        koin.close()
        dir.deleteRecursively()
        fs.patchedAppsDir.deleteRecursively()
        fs.originalApksDir.deleteRecursively()
    }

    @Test
    fun `a build is kept under what its APK says`() = test {
        val output = output(COPY, version = "1.1")

        val build = assertNotNull(recorder.record(run, input, output, originalKept = false))

        assertTrue(build.kept)
        assertTrue(build.file.exists())
        // Moved rather than copied, as nothing else is done with it
        assertFalse(output.exists())
        assertEquals("1.1", build.exportData.appVersion)
        assertTrue(build.exportData.isClone)

        val record = assertNotNull(installedApps.get(COPY))
        assertEquals(PACKAGE, record.originalPackageName)
        assertEquals("1.1", record.version)
        assertEquals(InstallType.SAVED, record.installType)
        assertEquals(run.payload, record.selectionPayload)
    }

    @Test
    fun `an install of a build is recorded with the sources it was built from`() = test {
        val build = assertNotNull(recorder.record(run, input, output(), originalKept = false))

        recorder.recordInstall(run, build, PACKAGE, InstallType.DEFAULT)

        val record = assertNotNull(installedApps.get(PACKAGE))
        assertEquals(InstallType.DEFAULT, record.installType)
        assertEquals("2.0", record.selectionPayload?.bundles?.single()?.bundleVersion)
        assertTrue(build.file.exists())
    }

    @Test
    fun `the patches picked are saved for the install they were built as`() = test {
        recorder.record(run, input, output(COPY), originalKept = false)

        assertEquals(run.selection, selections.getAllSelectionsForPackage(COPY))
        assertEquals(emptyMap(), selections.getAllSelectionsForPackage(PACKAGE))
    }

    @Test
    fun `patches nobody picked leave what is saved as it is`() = test {
        recorder.record(run.copy(selectedByHand = false), input, output(), originalKept = false)

        assertEquals(emptyMap(), selections.getAllSelectionsForPackage(PACKAGE))
    }

    @Test
    fun `the original is kept unless the worker did so already`() = test {
        recorder.record(run, input, output(), originalKept = true)
        assertNull(originals.get(PACKAGE))
        assertTrue(input.file.exists())

        recorder.record(run, input, output(), originalKept = false)
        assertEquals("1.0", originals.get(PACKAGE)?.version)
        assertFalse(input.file.exists())
    }

    @Test
    fun `a build that cannot be kept stays where the run left it`() = test {
        fs.patchedAppsDir.deleteRecursively()
        fs.patchedAppsDir.writeText("")
        val output = output()

        val build = assertNotNull(recorder.record(run, input, output, originalKept = false))

        assertFalse(build.kept)
        assertEquals(output, build.file)
        assertTrue(output.exists())
        assertNull(installedApps.get(PACKAGE))
        // What else the run leaves is kept all the same
        assertEquals("1.0", originals.get(PACKAGE)?.version)
        assertEquals(run.selection, selections.getAllSelectionsForPackage(PACKAGE))
    }

    @Test
    fun `a run that left no APK has no build`() = test {
        assertNull(recorder.record(run, input, dir.resolve("output.apk"), originalKept = false))
        assertNull(installedApps.get(PACKAGE))
    }
}
