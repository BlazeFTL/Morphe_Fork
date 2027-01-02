/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import app.morphe.manager.R
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.notification.OngoingContent
import app.morphe.manager.service.ForegroundHost
import app.morphe.manager.service.ForegroundWork
import app.morphe.manager.ui.model.ConflictAnswer
import app.morphe.manager.ui.model.InstallState
import app.morphe.manager.ui.model.PatchedApp
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * What an install asks on the way, one by one and in a queue, on its real dependencies. A session in
 * the test ends at once without saying how, so an app counts as installed where the device already
 * has it from the very APK.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class InstallFlowTest {
    private val context = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(context)
    private val installer by lazy { koin.get<InstallViewModel>() }

    private val installed = mutableListOf<String>()
    private val failed = mutableMapOf<String, String?>()
    private var drained: Int? = null

    @BeforeTest
    fun setUp() {
        // Robolectric connects a service without its name, which the real host needs
        koin.declare(ForegroundWork(object : ForegroundHost {
            override fun show(content: OngoingContent) = Unit
            override fun release() = Unit
        }))
    }

    @AfterTest
    fun cleanUp() = koin.close()

    private fun apkFile(packageName: String) = context.cacheDir.resolve("$packageName.apk")
        .apply { if (!exists()) writeBytes(apkOf(packageName, "1.0.0")) }

    /** Puts [packageName] on the device from the APK to install, or as a newer build that is in its way. */
    private fun putOnDevice(packageName: String, isNewer: Boolean = false) {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                versionName = if (isNewer) "2.0.0" else "1.0.0"
                longVersionCode = if (isNewer) 2 else 1
                applicationInfo = ApplicationInfo().also {
                    it.packageName = packageName
                    it.flags = ApplicationInfo.FLAG_INSTALLED
                    it.sourceDir = if (isNewer) "" else apkFile(packageName).path
                }
            }
        )
    }

    private fun request(packageName: String, showsConflicts: Boolean = false) = InstallRequest(
        app = PatchedApp(packageName, packageName, packageName.substringAfterLast('.')),
        file = apkFile(packageName),
        showsConflicts = showsConflicts,
        onPersistApp = { _, _ -> true },
        onInstalled = { installed += it },
        onFailed = { failed[packageName] = it }
    )

    private fun startQueue(vararg packageNames: String) =
        installer.installQueue.start(packageNames.map { request(it) }, R.plurals.batch_install_summary) { drained = it }

    /** Ends the uninstall of [packageName] the installer waits on with [status]. */
    private fun answerUninstall(packageName: String, status: Int) {
        val packageInstaller = shadowOf(context.packageManager.packageInstaller)
        runMain(10.seconds) { packageInstaller.getLastUninstalledStatusReceiver(packageName) != null }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            shadowOf(context.packageManager).removePackage(packageName)
            putOnDevice(packageName)
        }
        packageInstaller.getLastUninstalledStatusReceiver(packageName)
            .sendIntent(context, 0, Intent().putExtra(PackageInstaller.EXTRA_STATUS, status), null, null)
    }

    @Test
    fun `a queue asks about an app in the way once the rest is installed`() {
        putOnDevice("app.first", isNewer = true)
        putOnDevice("app.second")

        startQueue("app.first", "app.second")
        runMain(10.seconds) { installer.conflict.subject != null }

        assertEquals(listOf("app.second"), installed)
        assertEquals("first", installer.conflict.subject?.app?.name)
        // The page asking is not covered by the queue
        assertFalse(installer.installQueue.isBusy)

        installer.conflict.answer(ConflictAnswer.UNINSTALL)
        answerUninstall("app.first", PackageInstaller.STATUS_SUCCESS)
        runMain(10.seconds) { drained != null }

        assertEquals(listOf("app.second", "app.first"), installed)
        assertEquals(2, drained)
        assertNull(installer.installQueue.active)
    }

    @Test
    fun `a queue goes on past an app the user leaves in the way`() {
        putOnDevice("app.first", isNewer = true)
        putOnDevice("app.second", isNewer = true)
        putOnDevice("app.third")

        startQueue("app.first", "app.second", "app.third")
        runMain(10.seconds) { installer.conflict.subject != null }
        installer.conflict.answer(null)
        runMain(10.seconds) { installer.conflict.subject?.app?.name == "second" }
        installer.conflict.answer(ConflictAnswer.UNINSTALL)
        answerUninstall("app.second", PackageInstaller.STATUS_FAILURE_ABORTED)
        runMain(10.seconds) { drained != null }

        assertEquals(1, drained)
        assertEquals(listOf("app.third"), installed)
        assertEquals(setOf("app.first", "app.second"), failed.keys)
        assertNotNull(failed["app.first"])
    }

    @Test
    fun `a conflict the screen shows stays until it makes way`() {
        putOnDevice("app.first", isNewer = true)

        installer.install(request("app.first", showsConflicts = true))
        runMain(10.seconds) { installer.installState is InstallState.Conflict }
        assertNull(installer.conflict.subject)

        installer.settleConflict(ConflictAnswer.UNINSTALL)
        assertIs<InstallState.Installing>(installer.installState)
        answerUninstall("app.first", PackageInstaller.STATUS_FAILURE_ABORTED)
        runMain(10.seconds) { installer.installState is InstallState.Conflict }

        installer.settleConflict(ConflictAnswer.UNINSTALL)
        answerUninstall("app.first", PackageInstaller.STATUS_SUCCESS)
        runMain(10.seconds) { installer.installState is InstallState.Installed }

        assertEquals(InstallState.Installed("app.first"), installer.installState)
        assertEquals(listOf("app.first"), installed)
    }
}
