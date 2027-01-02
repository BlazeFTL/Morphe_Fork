/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.data.room.apps.installed.SelectionPayload
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.domain.apk.signingInfoOf
import app.morphe.manager.domain.repository.InstalledAppRepository
import app.morphe.manager.domain.repository.PatchBundleRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.koin.core.parameter.parametersOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private const val PACKAGE = "app.saved"
private const val SIGNER = "Morphe"

/** What the home screen makes of its records once the device tells otherwise, on its real dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class HomeAppsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val records = koin.get<InstalledAppRepository>()
    private var recordedType: InstallType? = null

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        koin.close()
    }

    /** Puts [apk] on the device, signed as the saved build is. */
    private fun install(apk: File) {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = PACKAGE
                versionName = "1.0.0"
                longVersionCode = 1
                signingInfo = signingInfoOf(SIGNER.toByteArray())
                applicationInfo = ApplicationInfo().also {
                    it.packageName = PACKAGE
                    it.sourceDir = apk.path
                }
            }
        )
    }

    private fun openHome() {
        koin.get<HomeApps> { parametersOf(scope) }
        runBlocking { koin.get<PatchBundleRepository>().reload() }
        scope.launch { records.getAll().collect { apps -> recordedType = apps.single().installType } }
    }

    @Test
    fun `a saved build installed through another app counts as installed`() {
        val apk = context.cacheDir.resolve("patched.apk").apply { writeBytes(apkOf(PACKAGE, "1.0.0", signer = SIGNER)) }
        val copy = runBlocking {
            records.recordPatchedBuild(
                apk = apk,
                currentPackageName = PACKAGE,
                originalPackageName = PACKAGE,
                isClone = false,
                version = "1.0.0",
                installType = InstallType.SAVED,
                patchedWith = SelectionPayload(emptyList())
            )
        }
        install(checkNotNull(copy))

        openHome()
        runMain(10.seconds) { recordedType == InstallType.CUSTOM }

        assertEquals(InstallType.CUSTOM, recordedType)
    }
}
