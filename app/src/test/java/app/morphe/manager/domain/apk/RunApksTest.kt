/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.apk

import android.app.Application
import android.net.Uri
import app.morphe.manager.data.platform.Filesystem
import app.morphe.manager.domain.repository.OriginalApkRepository
import app.morphe.manager.ui.viewmodel.appDependencies
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

private const val PACKAGE = "com.example.app"

/** Where the APK of a run comes from, on the real dependencies, and what is left of the copies made of it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class RunApksTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(app)
    private val apks = koin.get<RunApks>()
    private val dir = Files.createTempDirectory("morphe-run-apks").toFile()

    private val copies get() = koin.get<Filesystem>().uiTempDir.listFiles().orEmpty().filter { it.isFile }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20.seconds, block) }

    private fun file(name: String, content: ByteArray) = dir.resolve(name).apply { writeBytes(content) }

    @AfterTest
    fun cleanUp() {
        copies.forEach(File::delete)
        koin.close()
        dir.deleteRecursively()
    }

    @Test
    fun `a file given to patch is read as the app in it, from a copy of its own`() = test {
        val apk = file("app.apk", apkOf(PACKAGE, "1.0", "arm64-v8a"))

        val given = assertIs<GivenApk.Usable>(apks.read(Uri.fromFile(apk)))

        assertEquals(SelectedApp(PACKAGE, "1.0", 1, copies.single(), temporary = true), given.app)
        assertEquals(apk.length(), given.app.file.length())
    }

    @Test
    fun `a split archive is read through its base module, which does not stay`() = test {
        val archive = file("app.apkm", splitArchiveOf(PACKAGE, "1.0", "arm64-v8a"))

        val given = assertIs<GivenApk.Usable>(apks.read(Uri.fromFile(archive)))

        assertEquals(PACKAGE, given.app.packageName)
        assertEquals(listOf(given.app.file), copies)
    }

    @Test
    fun `nothing stays of a file no app is patched from`() = test {
        assertEquals(GivenApk.Refused.NOT_AN_APK, apks.read(Uri.fromFile(file("notes.apk", "text".toByteArray()))))
        assertEquals(GivenApk.Refused.UNREADABLE, apks.read(Uri.fromFile(file("empty.apk", ByteArray(0)))))
        assertEquals(GivenApk.Refused.IO_ERROR, apks.read(Uri.fromFile(dir.resolve("gone.apk"))))
        assertEquals(emptyList(), copies)
    }

    @Test
    fun `nothing stays of a file whose run was given up while it was copied`() = test {
        val uri = Uri.parse("content://files/app.apk")
        val copying = CompletableDeferred<Unit>()
        val goOn = CountDownLatch(1)
        shadowOf(app.contentResolver).registerInputStream(uri, object : InputStream() {
            override fun read(): Int {
                copying.complete(Unit)
                goOn.await()
                return -1
            }
        })

        val reading = launch(Dispatchers.Default) { apks.read(uri) }
        copying.await()
        reading.cancel()
        goOn.countDown()
        reading.join()

        assertEquals(emptyList(), copies)
    }

    @Test
    fun `an installed app is copied whole, and not at all once it is gone`() = test {
        val base = file("base.apk", apkOf(PACKAGE, "1.0"))
        val split = file("split.apk", apkOf(PACKAGE, "1.0"))
        val installed = InstalledApkInfo("1.0", 1, base.path, listOf(split.path))

        val copy = apks.copyInstalled(PACKAGE, installed)
        assertEquals(copies.single(), copy.file)
        assertEquals(true, copy.fromInstalledDevice)
        copy.file.delete()

        split.delete()
        assertNotNull(runCatching { apks.copyInstalled(PACKAGE, installed) }.exceptionOrNull())
        assertEquals(emptyList(), copies)
    }

    @Test
    fun `a saved original is used where it is, unless it is gone`() = test {
        val original = assertNotNull(
            koin.get<OriginalApkRepository>().saveOriginalApk(PACKAGE, "1.0", file("app.apk", apkOf(PACKAGE, "1.0")))
        )
        val saved = SavedApkInfo(original.path, "1.0", 1)

        assertEquals(SelectedApp(PACKAGE, "1.0", 1, original, temporary = false), apks.useSaved(PACKAGE, saved))

        original.delete()
        assertNull(apks.useSaved(PACKAGE, saved))
    }
}
