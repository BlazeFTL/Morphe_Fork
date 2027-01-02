/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import app.morphe.manager.data.room.AppDatabase
import app.morphe.manager.data.room.bundles.PatchBundleEntity
import app.morphe.manager.data.room.bundles.Source
import app.morphe.manager.domain.repository.LoadedSelectionSet
import app.morphe.manager.domain.repository.SelectionSnapshot
import app.morphe.manager.domain.selection.PatchChanges
import app.morphe.manager.domain.selection.PatchTarget
import app.morphe.manager.domain.selection.SelectionCopy
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.patcher.patch.CompatiblePackage
import app.morphe.manager.patcher.patch.PatchBundleInfo
import app.morphe.manager.patcher.patch.PatchInfo
import app.morphe.manager.util.Options
import app.morphe.manager.util.PatchSelection
import app.morphe.patcher.patch.ApkArchitecture
import app.morphe.patcher.patch.InstallerType
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val APP = "com.example.app"
private const val MAIN = 1
private const val EXTRA = 2

/** What is done to a selection as a whole, and the way back from it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PatchSelectionEditorTest {
    private val koin = appDependencies(RuntimeEnvironment.getApplication())
    private val messages = koin.get<UserMessages>()

    private fun patch(name: String, include: Boolean = false, universal: Boolean = false) = PatchInfo(
        name = name,
        description = null,
        include = include,
        compatiblePackages = if (universal) null else persistentListOf(CompatiblePackage(APP, null, null)),
        options = null
    )

    private fun source(uid: Int, patches: List<PatchInfo>): PatchBundleInfo.Scoped {
        val [universal, own] = patches.partition { it.isUniversal }
        return PatchBundleInfo.Scoped(
            name = "Source $uid",
            version = null,
            uid = uid,
            enabled = true,
            patches = patches,
            compatible = own,
            incompatible = emptyList(),
            universal = universal
        )
    }

    private val main = source(
        MAIN,
        listOf(
            patch("Ads", include = true),
            patch("Theme", include = true),
            patch("Icon"),
            patch("Clone", universal = true)
        )
    )
    private val extra = source(EXTRA, listOf(patch("Extra")))

    private fun editor(
        saved: PatchSelection = mapOf(MAIN to setOf("Ads")),
        savedOptions: Options = emptyMap(),
        muted: Set<Int> = emptySet(),
        isFirstRun: Boolean = false
    ) = PatchSelectionEditor(
        scope = CoroutineScope(Dispatchers.Main),
        messages = messages,
        setRepository = koin.get(),
        packageName = APP,
        appName = "App",
        allBundles = listOf(main, extra),
        mutedSources = muted,
        savedSelection = saved,
        savedOptions = savedOptions,
        isFirstRun = isFirstRun,
        changes = PatchChanges(),
        allowIncompatible = false,
        target = PatchTarget(InstallerType.STANDARD, ApkArchitecture.UNIVERSAL, ignoresRules = false)
    )

    private fun set(name: String, patches: PatchSelection, options: Options = emptyMap()) =
        LoadedSelectionSet(name, SelectionSnapshot(patches, options))

    /** The message up right now, once the one before it is gone. */
    private fun message(says: String) = messages.run {
        runMain(5.seconds) { playing.value?.text?.invoke(RuntimeEnvironment.getApplication()) == says }
        assertNotNull(playing.value, "No message up").also {
            assertEquals(says, it.text(RuntimeEnvironment.getApplication()))
        }
    }

    private fun undo(says: String) = messages.perform(message(says))

    @BeforeTest
    fun setUp() = messages.attach()

    @AfterTest
    fun tearDown() = koin.close()

    @Test
    fun `switching to a set is undone with the patches, the options and the set that was in use`() {
        val options = mapOf(MAIN to mapOf("Ads" to mapOf("level" to 1)))
        val editor = editor(savedOptions = options)
        editor.applySet(set("First", mapOf(MAIN to setOf("Ads", "Theme")), options))
        editor.applySet(set("Second", mapOf(EXTRA to setOf("Extra"))))
        assertEquals(mapOf(EXTRA to setOf("Extra")), editor.selection)
        assertEquals("Second", editor.nameForSet(emptyList()))

        undo("Switched to Second")

        assertEquals(mapOf(MAIN to setOf("Ads", "Theme")), editor.selection)
        assertEquals(options, editor.options)
        assertEquals("First", editor.nameForSet(emptyList()))
    }

    @Test
    fun `a newer change takes the offer to undo the one before down`() {
        val editor = editor()
        editor.enableAll(MAIN)
        val first = message("2 patches enabled")
        editor.disableAll(MAIN)
        message("3 patches disabled")

        messages.perform(first)
        assertEquals(emptySet(), editor.selection[MAIN].orEmpty())

        undo("3 patches disabled")
        assertEquals(setOf("Ads", "Theme", "Icon"), editor.selection[MAIN])
    }

    @Test
    fun `nothing is offered to be undone where nothing changed, or once the patches are left`() {
        val editor = editor()
        editor.restoreSaved()
        assertNull(message("Saved selection restored").action)

        editor.resetToDefault(MAIN)
        val offered = message("Recommended patches applied")
        assertNotNull(offered.action)
        editor.withdrawUndo()
        messages.perform(offered)
        assertEquals(setOf("Ads", "Theme"), editor.selection[MAIN])
    }

    @Test
    fun `universal patches are turned on in a step of their own`() {
        val editor = editor()
        editor.enableAll(MAIN)
        assertEquals(setOf("Ads", "Theme", "Icon"), editor.selection[MAIN])
        assertTrue(assertNotNull(editor.actionsFor(main, emptyList()).source).enablesUniversal)

        editor.enableAll(MAIN)
        assertEquals(setOf("Ads", "Theme", "Icon", "Clone"), editor.selection[MAIN])
        assertFalse(assertNotNull(editor.actionsFor(main, emptyList()).source).canEnable)
    }

    @Test
    fun `what the run would build the same is what is in effect`() {
        val recommended = mapOf(MAIN to setOf("Ads", "Theme"))
        // Options of a patch that is off take no part in the run
        val unused = mapOf(MAIN to mapOf("Icon" to mapOf("style" to "round")))
        val sets = listOf(set("Same", recommended, unused), set("Other", mapOf(MAIN to setOf("Icon"))))
        val editor = editor(saved = recommended)

        val opened = editor.actionsFor(main, sets)
        assertEquals(true, opened.isSaved)
        assertEquals(true, opened.source?.isRecommended)
        assertEquals(listOf(true, false), opened.sets.map { it.second })
        assertEquals("Same", editor.nameForSet(sets))

        editor.togglePatch(MAIN, "Icon")
        val edited = editor.actionsFor(main, sets)
        assertEquals(false, edited.isSaved)
        assertEquals(false, edited.source?.isRecommended)
        assertEquals(listOf(false, false), edited.sets.map { it.second })
    }

    @Test
    fun `there is no saved selection to go back to before anything was picked`() {
        val recommended = mapOf(MAIN to setOf("Ads", "Theme"))
        val firstRun = editor(saved = recommended, isFirstRun = true).actionsFor(main, emptyList())
        assertNull(firstRun.isSaved)
        assertEquals(true, firstRun.source?.isRecommended)

        assertNull(editor(saved = emptyMap()).actionsFor(main, emptyList()).isSaved)
    }

    @Test
    fun `a narrowed list keeps what is turned off in it and follows a change of the whole selection`() {
        val editor = editor(saved = mapOf(MAIN to setOf("Ads", "Theme")))
        editor.toggleSelectedOnly()
        editor.togglePatch(MAIN, "Ads")
        assertEquals(mapOf(MAIN to setOf("Ads", "Theme")), editor.selectedOnly)

        editor.applySet(set("Icon only", mapOf(MAIN to setOf("Icon"))))
        assertEquals(mapOf(MAIN to setOf("Icon")), editor.selectedOnly)

        // Nothing is left to narrow the list to
        editor.applySet(set("Nothing", emptyMap()))
        assertNull(editor.selectedOnly)
    }

    @Test
    fun `patches turned off at once keep their place in a narrowed list`() {
        val editor = editor(saved = mapOf(MAIN to setOf("Ads", "Theme")))
        editor.toggleSelectedOnly()
        editor.disableAll(MAIN)
        assertEquals(mapOf(MAIN to setOf("Ads", "Theme")), editor.selectedOnly)
        assertTrue(editor.actionsFor(main, emptyList()).isEmpty)
    }

    @Test
    fun `a source held back takes no part until it is revealed, with its patches in view`() {
        val editor = editor(saved = mapOf(MAIN to setOf("Ads"), EXTRA to setOf("Extra")), muted = setOf(EXTRA))
        val withoutIt = set("Main only", mapOf(MAIN to setOf("Ads")))
        assertEquals(listOf(true), editor.actionsFor(main, listOf(withoutIt)).sets.map { it.second })

        editor.toggleSelectedOnly()
        editor.revealHiddenSources()
        assertNull(editor.selectedOnly)
        assertEquals(listOf(false), editor.actionsFor(main, listOf(withoutIt)).sets.map { it.second })
    }

    @Test
    fun `a copy replaces the patches of its source alone`() {
        val editor = editor(saved = mapOf(MAIN to setOf("Ads"), EXTRA to setOf("Extra")))
        val options = mapOf("Theme" to mapOf("color" to "red"))
        editor.applyCopy(SelectionCopy(editor.copyTarget(main), setOf("Theme"), options))

        assertEquals(mapOf(MAIN to setOf("Theme"), EXTRA to setOf("Extra")), editor.selection)
        assertEquals(mapOf<Int, Any>(MAIN to options), editor.options)
        undo("Copied 1 patch from selected bundle")
        assertEquals(mapOf(MAIN to setOf("Ads"), EXTRA to setOf("Extra")), editor.selection)
        assertEquals(emptyMap(), editor.options)
    }

    @Test
    fun `a set is kept with what the run would take, and is the one in use from then on`() {
        runBlocking {
            koin.get<AppDatabase>().patchBundleDao()
                .upsert(PatchBundleEntity(uid = MAIN, name = "Main", source = Source.Local, sortOrder = 0))
        }
        val editor = editor(saved = mapOf(MAIN to setOf("Ads"), EXTRA to setOf("Extra")), muted = setOf(EXTRA))
        editor.saveSet("Kept")
        message("Saved as Kept")

        val kept = runBlocking { editor.sets.first() }
        assertEquals(listOf(set("Kept", mapOf(MAIN to setOf("Ads")))), kept)
        editor.togglePatch(MAIN, "Theme")
        assertEquals("Kept", editor.nameForSet(kept))
    }
}
