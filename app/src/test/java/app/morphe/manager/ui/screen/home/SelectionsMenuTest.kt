/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.screen.home

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.morphe.manager.data.room.AppDatabase
import app.morphe.manager.data.room.bundles.PatchBundleEntity
import app.morphe.manager.data.room.bundles.Source
import app.morphe.manager.domain.repository.SelectionSetRepository
import app.morphe.manager.domain.selection.CopyTarget
import app.morphe.manager.domain.selection.PatchChanges
import app.morphe.manager.domain.selection.PatchTarget
import app.morphe.manager.patcher.patch.CompatiblePackage
import app.morphe.manager.patcher.patch.PatchBundleInfo
import app.morphe.manager.patcher.patch.PatchInfo
import app.morphe.manager.ui.viewmodel.PatchSelectionEditor
import app.morphe.manager.ui.viewmodel.appDependencies
import app.morphe.manager.util.PatchSelection
import app.morphe.patcher.patch.ApkArchitecture
import app.morphe.patcher.patch.InstallerType
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

private const val APP = "com.example.app"
private const val MAIN = 1

/** The menu of what is done to a selection as a whole. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h760dp")
class SelectionsMenuTest {
    @get:Rule
    val rule = createComposeRule()

    private val koin = appDependencies(RuntimeEnvironment.getApplication())
    private var copiedInto by mutableStateOf<CopyTarget?>(null)
    private var unfolded by mutableStateOf<Int?>(null)

    private fun patch(name: String, universal: Boolean = false) = PatchInfo(
        name = name,
        description = null,
        include = true,
        compatiblePackages = if (universal) null else persistentListOf(CompatiblePackage(APP, null, null)),
        options = null
    )

    private val own = listOf(patch("Ads"), patch("Theme"))
    private val universal = listOf(patch("Clone", universal = true))
    private val source = PatchBundleInfo.Scoped(
        name = "Main source",
        version = null,
        uid = MAIN,
        enabled = true,
        patches = own + universal,
        compatible = own,
        incompatible = emptyList(),
        universal = universal
    )

    private fun editor(saved: PatchSelection) = PatchSelectionEditor(
        scope = CoroutineScope(Dispatchers.Main),
        messages = koin.get(),
        setRepository = koin.get(),
        packageName = APP,
        appName = "App",
        allBundles = listOf(source),
        savedSelection = saved,
        savedOptions = emptyMap(),
        isFirstRun = false,
        changes = PatchChanges(),
        allowIncompatible = false,
        target = PatchTarget(InstallerType.STANDARD, ApkArchitecture.UNIVERSAL, ignoresRules = false)
    )

    private val button get() = rule.onNodeWithContentDescription("Selections")

    private fun entry(text: String) = rule.onNodeWithText(text)

    private fun open(
        saved: PatchSelection = mapOf(MAIN to setOf("Ads")),
        namesSources: Boolean = false
    ): PatchSelectionEditor {
        val editor = editor(saved)
        rule.setContent {
            MaterialTheme {
                SelectionsAction(
                    editor = editor,
                    openSource = source,
                    namesSources = namesSources,
                    onCopy = { copiedInto = it },
                    onUniversalEnabled = { unfolded = it }
                )
            }
        }
        button.performClick()
        return editor
    }

    @AfterTest
    fun tearDown() = koin.close()

    @Test
    fun `an app with one source gets a menu that names none`() {
        open()
        entry("Recommended patches").assertIsNotSelected()
        entry("Saved selection").assertIsSelected()
        entry("Main source").assertDoesNotExist()
        entry("All sources").assertDoesNotExist()
    }

    @Test
    fun `an app with several sources is told which of them an entry acts on`() {
        open(namesSources = true)
        entry("Main source").assertExists()
        entry("All sources").assertExists()

        entry("Copy another selection").performClick()
        assertEquals("Main source", copiedInto?.sourceName)
        entry("All sources").assertDoesNotExist()
    }

    @Test
    fun `nothing kept and nothing selected leaves nothing to go back to, to narrow down to or to keep`() {
        open(saved = emptyMap())
        entry("Saved selection").assertDoesNotExist()
        entry("Selected patches only").assertIsNotEnabled()
        entry("Disable all").assertIsNotEnabled()
        entry("Save as set").assertIsNotEnabled()
        entry("Enable all").assertIsEnabled()
    }

    @Test
    fun `the universal patches are asked about before they are all turned on`() {
        val editor = open()
        entry("Enable all").performClick()
        rule.runOnIdle { assertEquals(setOf("Ads", "Theme"), editor.selection[MAIN]) }

        button.performClick()
        entry("Enable universal patches").performClick()
        rule.runOnIdle { assertEquals(setOf("Ads", "Theme"), editor.selection[MAIN]) }

        entry("Enable").performClick()
        rule.runOnIdle { assertEquals(setOf("Ads", "Theme", "Clone"), editor.selection[MAIN]) }
        assertEquals(MAIN, unfolded)
    }

    @Test
    fun `the button says whether the list is narrowed`() {
        open()
        button.assert(hasStateDescription("Showing all patches"))
        entry("Selected patches only").performClick()
        button.assert(hasStateDescription("Showing selected patches only"))
    }

    @Test
    fun `a set is switched to unless the sources have none of its patches`() {
        runBlocking {
            koin.get<AppDatabase>().patchBundleDao()
                .upsert(PatchBundleEntity(uid = MAIN, name = "Main", source = Source.Local, sortOrder = 0))
            val sets = koin.get<SelectionSetRepository>()
            sets.save(APP, "Both", mapOf(MAIN to setOf("Ads", "Theme")), emptyMap())
            sets.save(APP, "Gone", mapOf(MAIN to setOf("Dropped")), emptyMap())
        }
        val editor = open()
        rule.waitUntil(timeoutMillis = 5_000) { rule.onAllNodesWithText("Both").fetchSemanticsNodes().isNotEmpty() }
        entry("Gone").assertIsNotEnabled()
        entry("Both").performClick()
        rule.runOnIdle { assertEquals(setOf("Ads", "Theme"), editor.selection[MAIN]) }

        button.performClick()
        entry("Both").assertIsSelected()
        entry("Save as set").performClick()
        // Offered under the name of the set in use, which it would replace
        entry("Replace set").assertIsEnabled()
    }
}
