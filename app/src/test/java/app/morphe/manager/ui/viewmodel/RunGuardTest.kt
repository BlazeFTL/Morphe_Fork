/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.os.Build
import app.morphe.manager.domain.bundles.FirstPatches
import app.morphe.manager.domain.bundles.UpdatedPatches
import app.morphe.manager.domain.bundles.bundleOf
import app.morphe.manager.domain.bundles.makeBundlesDeletable
import app.morphe.manager.domain.bundles.makeReplaceable
import app.morphe.manager.domain.manager.AutoUpdates
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.repository.PatchBundleRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.util.ReflectionHelpers
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val SOURCE = "https://source.example.com"

/** What stands against patching before a run or a queue is set up, on the real dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RunGuardTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    // The version the source of the test has out
    @Volatile
    private var published = "1.0.0"

    private val network = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url.toString()
        val body = when (url) {
            "$SOURCE/patches-bundle.json" ->
                """
                    {"download_url": "$SOURCE/$published.mpp", "version": "$published",
                     "created_at": "2026-01-01T00:00:00", "description": ""}
                """.toByteArray()
            "$SOURCE/1.0.0.mpp" -> bundleOf(FirstPatches::class, version = "1.0.0")
            "$SOURCE/2.0.0.mpp" -> bundleOf(UpdatedPatches::class, version = "2.0.0")
            else -> null
        }
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(if (body != null) 200 else 404)
            .message("")
            .body((body ?: ByteArray(0)).toResponseBody())
            .build()
    }.build()

    private val koin = appDependencies(app, module { single { network } })
    private val sources = koin.get<PatchBundleRepository>()
    private val guard = koin.get<RunGuard>()

    /** The versions of the sources each run started with. */
    private val started = mutableListOf<List<String?>>()

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20.seconds, block) }

    private fun CoroutineScope.passing(): Deferred<Boolean> = async(Dispatchers.Default) {
        guard.pass { started += sources.awaitSnapshot().enabledInfo.values.map { it.version } }
    }

    private suspend fun awaitQuestion(question: RunGuard.Question?) {
        while (guard.question != question) delay(10.milliseconds)
    }

    private fun setFreeSpace(blocks: Int) = ShadowStatFs.registerStats(app.filesDir, 1_000_000, blocks, blocks)

    /** Adds the source and has an update out for it that is left to the user. */
    private suspend fun leaveUpdateToUser() {
        val uid = sources.createRemotes(listOf("$SOURCE/patches-bundle.json")).single()
        sources.snapshot.first { uid in it?.enabledInfo.orEmpty() }
        sources.isUpdatingBundles.first { !it }
        published = "2.0.0"
        koin.get<PreferencesManager>().autoUpdates.update(AutoUpdates.CHECK_ONLY)
        sources.updateCheck()
        sources.pendingUpdates.first { uid in it }
        sources.sources.value.single { it.uid == uid }.makeReplaceable()
    }

    @BeforeTest
    fun setUp() = test {
        setFreeSpace(1_000_000)
        sources.reload()
        sources.awaitReady()
    }

    @AfterTest
    fun cleanUp() {
        koin.close()
        app.dataDir.makeBundlesDeletable()
    }

    @Test
    fun `a run nothing stands against starts unasked`() = test {
        assertTrue(passing().await())
        assertEquals(1, started.size)
        assertNull(guard.question)
    }

    @Test
    fun `a full disk is left to the user`() = test {
        setFreeSpace(1_000)
        val question = RunGuard.Question.LowDiskSpace(freeBytes = 1_000L * ShadowStatFs.BLOCK_SIZE)

        val turnedDown = passing()
        awaitQuestion(question)
        guard.stop()
        assertFalse(turnedDown.await())
        assertEquals(emptyList(), started)
        assertNull(guard.question)

        val goneOn = passing()
        awaitQuestion(question)
        guard.goOn()
        assertTrue(goneOn.await())
        assertEquals(1, started.size)
    }

    @Test
    fun `a run starts with the patches the user had updated first`() = test {
        leaveUpdateToUser()

        val asIs = passing()
        awaitQuestion(RunGuard.Question.OutdatedPatches)
        guard.goOn()
        assertTrue(asIs.await())

        val updated = passing()
        awaitQuestion(RunGuard.Question.OutdatedPatches)
        guard.updateFirst()
        assertTrue(updated.await())

        assertEquals(listOf(listOf("1.0.0"), listOf("2.0.0")), started.map { it.filterNotNull() })
    }

    @Test
    fun `a run given up takes its question back before the next one asks`() = test {
        setFreeSpace(1_000)
        val givenUp = passing()
        while (guard.question == null) delay(10.milliseconds)

        val next = passing()
        givenUp.cancelAndJoin()
        while (guard.question == null) delay(10.milliseconds)
        guard.goOn()

        assertTrue(next.await())
        assertEquals(1, started.size)
        assertNull(guard.question)
    }

    @Test
    fun `Android 11 is asked to let apps be installed first, which it ends the app for`() = test {
        val sdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.R)
        try {
            val refused = passing()
            awaitQuestion(RunGuard.Question.InstallPermission)
            guard.goOn()
            assertFalse(refused.await())

            val allowed = passing()
            awaitQuestion(RunGuard.Question.InstallPermission)
            shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
            guard.goOn()
            assertTrue(allowed.await())
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
    }
}
