/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.morphe.manager.data.platform.Filesystem
import app.morphe.manager.data.room.AppDatabase
import app.morphe.manager.data.room.apps.original.OriginalApk
import app.morphe.manager.domain.apk.ApkSignatureCache
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.apk.SavedApkInfo
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.splitArchiveOf
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.util.AppCoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PACKAGE = "com.example.app"

/**
 * A split archive is no APK the platform reads, so its version is only known from its base module.
 * Recording it under any other version offers the user a build that is not the one kept. One version
 * also comes in a build for each architecture, none of which stands for another.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class OriginalApkVersionTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = AppCoroutineScope()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
    private val fs = Filesystem(app, scope)
    private val repository =
        OriginalApkRepository(db, fs, PreferencesManager(app), PM(app, ApkSignatureCache(db, scope)))
    private val dir = Files.createTempDirectory("morphe-original-version").toFile()

    @AfterTest
    fun cleanUp() {
        db.close()
        dir.deleteRecursively()
        fs.originalApksDir.deleteRecursively()
    }

    @Test
    fun `an archive is recorded under the version of its base module`() = runBlocking {
        val kept = assertNotNull(save(archive("1.0"), runVersion = "2.0"))

        assertEquals("1.0", repository.get(PACKAGE)?.version)
        assertEquals("${PACKAGE}_1.0_original.apk", kept.name)
    }

    @Test
    fun `an archive that names no version is recorded under the version of the run`() = runBlocking {
        save(archive(version = null), runVersion = "2.0")

        assertEquals("2.0", repository.get(PACKAGE)?.version)
    }

    @Test
    fun `a copy recorded under another version does not stand for that version`() = runBlocking {
        recordAs("2.0", archive("1.0"))
        val picked = archive("2.0")

        assertFalse(repository.hasOriginal(PACKAGE, "2.0", picked))
        val kept = assertNotNull(save(picked, runVersion = "2.0"))

        assertTrue(kept.readBytes().contentEquals(picked.readBytes()))
        assertEquals("2.0", repository.get(PACKAGE)?.version)
    }

    @Test
    fun `patching a copy recorded under another version leaves the one file`() = runBlocking {
        val copy = recordAs("2.0", archive("1.0"))

        assertNull(save(copy, runVersion = "2.0"))

        assertEquals("1.0", repository.get(PACKAGE)?.version)
        assertEquals(listOf(copy), fs.originalApksDir.listFiles()?.toList())
    }

    @Test
    fun `a copy recorded under another version is offered as the version it is`() = runBlocking {
        val copy = recordAs("2.0", archive("1.0"))

        assertEquals(SavedApkInfo(copy.absolutePath, "1.0", versionCode = 1), repository.saved(PACKAGE))
        assertEquals("1.0", repository.get(PACKAGE)?.version)
    }

    @Test
    fun `every record is corrected to the version of its file`() = runBlocking {
        recordAs("2.0", archive("1.0"))

        repository.correctVersions()

        assertEquals("1.0", repository.get(PACKAGE)?.version)
    }

    @Test
    fun `a file saved over the one that was read keeps its record`() = runBlocking {
        val copy = recordAs("2.0", archive("2.0"))

        db.originalApkDao().correctVersion(
            packageName = PACKAGE,
            filePath = copy.absolutePath,
            recorded = "2.0",
            fileSize = copy.length() + 1,
            version = "1.0"
        )

        assertEquals("2.0", repository.get(PACKAGE)?.version)
    }

    @Test
    fun `a copy is offered as the version it is even when its record cannot be corrected`() = runBlocking {
        val copy = recordAs("2.0", archive("1.0"))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER refuse BEFORE UPDATE ON original_apks BEGIN SELECT RAISE(ABORT, 'refused'); END"
        )

        repository.correctVersions()

        assertEquals(SavedApkInfo(copy.absolutePath, "1.0", versionCode = 1), repository.saved(PACKAGE))
        assertEquals("2.0", repository.get(PACKAGE)?.version)
    }

    @Test
    fun `a copy that cannot be read keeps its recorded version`() = runBlocking {
        val copy = recordAs("2.0", dir.resolve("broken.apkm").apply { writeText("no archive") })

        assertEquals(SavedApkInfo(copy.absolutePath, "2.0", versionCode = null), repository.saved(PACKAGE))
    }

    @Test
    fun `a copy for another architecture gives way to the one picked`() = runBlocking {
        // Whether the device runs both or only the one picked
        listOf(arrayOf("arm64-v8a", "armeabi-v7a"), arrayOf("arm64-v8a")).forEach { deviceAbis ->
            ShadowBuild.setSupportedAbis(deviceAbis)
            val copy = recordAs("1.0", archive("1.0", abi = "armeabi-v7a"))
            val picked = archive("1.0", abi = "arm64-v8a")

            assertNotNull(save(picked, runVersion = "1.0"))

            assertTrue(copy.readBytes().contentEquals(picked.readBytes()))
        }
    }

    @Test
    fun `a copy this device runs stays when one for another device is patched`() = runBlocking {
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
        recordAs("1.0", archive("1.0", abi = "arm64-v8a"))

        assertNull(save(archive("1.0", abi = "armeabi-v7a"), runVersion = "1.0"))
    }

    private suspend fun save(file: File, runVersion: String) = repository.saveIfNotKept(
        packageName = PACKAGE,
        sourceFile = file,
        fallbackVersion = runVersion,
        moveSource = false,
        forMount = true
    )

    /** Leaves [archive] behind as a save that took it for [version] did. */
    private suspend fun recordAs(version: String, archive: File): File {
        val copy = archive.copyTo(fs.originalApksDir.resolve("${PACKAGE}_${version}_original.apk"), overwrite = true)
        db.originalApkDao().upsert(OriginalApk(PACKAGE, version, copy.absolutePath, fileSize = copy.length()))
        return copy
    }

    private fun archive(version: String?, abi: String = "arm64-v8a"): File =
        dir.resolve("$version-$abi.apkm").apply { writeBytes(splitArchiveOf(PACKAGE, version, abi)) }
}
