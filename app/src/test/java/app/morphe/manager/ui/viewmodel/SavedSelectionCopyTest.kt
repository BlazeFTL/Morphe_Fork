/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import app.morphe.manager.data.room.AppDatabase
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.data.room.apps.installed.InstalledApp
import app.morphe.manager.data.room.bundles.PatchBundleEntity
import app.morphe.manager.data.room.bundles.Source
import app.morphe.manager.domain.repository.PatchOptionsRepository
import app.morphe.manager.domain.repository.PatchSelectionRepository
import app.morphe.manager.domain.selection.CopyTarget
import app.morphe.manager.domain.selection.SelectionCopy
import app.morphe.manager.notification.UserMessages
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

private const val APP = "com.example.app"
private const val CLONE = "com.example.clone"
private const val SOURCE = 1

/** A copy made from the settings, which writes over the saved selection at once. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SavedSelectionCopyTest {
    private val koin = appDependencies(RuntimeEnvironment.getApplication())
    private val selections = koin.get<PatchSelectionRepository>()
    private val options = koin.get<PatchOptionsRepository>()
    private val messages = koin.get<UserMessages>()

    private fun saved() = runBlocking {
        selections.exportForPackageAndBundle(APP, SOURCE).toSet() to options.exportOptionsForBundle(APP, SOURCE)
    }

    @BeforeTest
    fun setUp() = runBlocking {
        // Robolectric names none, and the settings ask what ABI the app runs as
        RuntimeEnvironment.getApplication().applicationInfo.nativeLibraryDir = "lib/arm64"
        koin.get<AppDatabase>().patchBundleDao()
            .upsert(PatchBundleEntity(uid = SOURCE, name = "Source", source = Source.Local, sortOrder = 0))
    }

    @AfterTest
    fun tearDown() = koin.close()

    @Test
    fun `undoing a copy brings back the patches and the options it replaced`() {
        runBlocking {
            selections.importForPackageAndBundle(APP, SOURCE, listOf("Ads", "Theme"))
            options.saveOptions(APP, mapOf(SOURCE to mapOf("Theme" to mapOf("color" to "red"))))
        }
        val former = saved()
        messages.attach()

        koin.get<SettingsViewModel>().copySelection(
            SelectionCopy(
                into = CopyTarget(packageName = APP, appName = "App", bundleUid = SOURCE, sourceName = "Source"),
                patches = setOf("Icon"),
                options = mapOf("Icon" to mapOf("style" to "round"))
            )
        )
        runMain(5.seconds) { messages.playing.value != null }
        val [patches, copiedOptions] = saved()
        assertEquals(setOf("Icon"), patches)
        assertEquals(setOf("Icon"), copiedOptions.keys)

        messages.perform(assertNotNull(messages.playing.value))
        runMain(5.seconds) { saved() == former }
        assertEquals(former, saved())
    }

    @Test
    fun `a copy into a clone goes by the patches of the app it is made of`() = runBlocking {
        koin.get<AppDatabase>().installedAppDao().upsertApp(
            InstalledApp(
                currentPackageName = CLONE,
                originalPackageName = APP,
                version = "1.0",
                installType = InstallType.DEFAULT,
                isClone = true
            )
        )
        listOf(APP, CLONE).forEach { selections.importForPackageAndBundle(it, SOURCE, listOf("Ads")) }

        val targets = koin.get<SettingsViewModel>().selectionApps().first().map { it.copyTarget(SOURCE, "Source") }

        // Each keeps the selection under a name of its own
        assertEquals(setOf(APP to APP, CLONE to APP), targets.map { it.configurationKey to it.packageName }.toSet())
    }
}
