/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.os.Bundle
import android.os.ParcelUuid
import androidx.lifecycle.SavedStateHandle
import app.morphe.manager.domain.apk.ApkExportData
import app.morphe.manager.domain.apk.SelectedApp
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.domain.repository.PatchBundleRepository.Companion.DEFAULT_SOURCE_UID
import app.morphe.manager.domain.selection.PatchedBuild
import app.morphe.manager.domain.selection.RecordedRun
import app.morphe.manager.domain.selection.RunSource
import app.morphe.manager.ui.model.PatcherFailure
import app.morphe.manager.ui.model.navigation.PatcherInput
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.runner.RunWith
import org.koin.core.parameter.parametersOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

private const val PACKAGE = "com.example.app"
private const val BUILT_PACKAGE = "com.example.copy"

/** The patcher opened again on a run that finished before its process was ended, on its real dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class PatcherRestoreTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(app)
    private val dir = Files.createTempDirectory("morphe-patcher-restore").toFile()

    private val input = PatcherInput(
        selectedApp = SelectedApp(PACKAGE, "1.0", file = dir.resolve("input.apk"), temporary = false),
        selectedPatches = mapOf(DEFAULT_SOURCE_UID to setOf("Patch", "Gone")),
        options = emptyMap(),
        selectedByHand = false,
        sourceScope = setOf(DEFAULT_SOURCE_UID)
    )

    // Neither the source nor its version is the one the process starting over has
    private val run = RecordedRun(
        packageName = PACKAGE,
        appName = PACKAGE,
        version = "1.0",
        selection = mapOf(DEFAULT_SOURCE_UID to setOf("Patch")),
        selectedByHand = false,
        sources = listOf(
            RunSource(DEFAULT_SOURCE_UID, "Source", "2.0", patchNames = setOf("Patch"), renamingPatchNames = emptySet())
        ),
        useMount = false
    )

    private val build = PatchedBuild(
        file = dir.resolve("built.apk").apply { writeBytes(apkOf(BUILT_PACKAGE, "1.0")) },
        exportData = ApkExportData("Copy", BUILT_PACKAGE, "1.0", run.patchSources, isClone = true),
        kept = true
    )

    /** The patcher of a run that came out well, with what the process before this one left as [stored]. */
    private fun restored(vararg stored: Pair<String, String>): PatcherViewModel {
        val savedState = SavedStateHandle(
            mapOf(
                "patcher_worker_id" to ParcelUuid(UUID.randomUUID()),
                "patch_progress" to Bundle().apply {
                    putBoolean("succeeded", true)
                    putBoolean("success_screen", true)
                    stored.forEach { [key, value] -> putString(key, value) }
                }
            )
        )
        return koin.get { parametersOf(input, koin.get<InstallViewModel>(), savedState) }
    }

    private fun sourcesNamedBy(patcher: PatcherViewModel) =
        runBlocking { patcher.failurePage(PatcherFailure.INSTALL) }.info.bundles

    @BeforeTest
    fun setUp() = makeReadyToPatch(app)

    @AfterTest
    fun cleanUp() {
        koin.close()
        dir.deleteRecursively()
    }

    @Test
    fun `a result opened again is the run as it was`() {
        val patcher = restored("run" to Json.encodeToString(run), "build" to Json.encodeToString(build))

        assertEquals(true, patcher.patcherSucceeded.value)
        assertEquals(1, patcher.patchCount)
        assertEquals(run.patchSources, sourcesNamedBy(patcher))
        assertEquals(build.file, patcher.builtFile)
        assertEquals(build.exportFileName, patcher.exportFileName)

        // The name and icon a patch gave the app come from the APK again
        runMain(10.seconds) { patcher.build?.packageInfo != null }
        assertEquals(BUILT_PACKAGE, patcher.build?.packageInfo?.packageName)
    }

    @Test
    fun `a result the app cannot read anymore is still opened`() {
        val patcher = restored("run" to "{}", "build" to "{}")

        assertEquals(true, patcher.patcherSucceeded.value)
        assertNull(patcher.build)
        assertEquals(2, patcher.patchCount)
    }
}
