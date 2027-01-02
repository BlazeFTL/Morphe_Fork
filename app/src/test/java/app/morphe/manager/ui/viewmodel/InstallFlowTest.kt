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
import android.os.Handler
import android.os.Looper
import app.morphe.manager.R
import app.morphe.manager.domain.apk.ShadowApkReader
import app.morphe.manager.domain.apk.apkOf
import app.morphe.manager.domain.apk.signingInfoOf
import app.morphe.manager.domain.installer.InstallerManager
import app.morphe.manager.domain.manager.AfterPatching
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.notification.OngoingContent
import app.morphe.manager.service.ForegroundHost
import app.morphe.manager.service.ForegroundWork
import app.morphe.manager.ui.model.ConflictAnswer
import app.morphe.manager.ui.model.InstallState
import app.morphe.manager.ui.model.PatchedApp
import app.morphe.manager.ui.model.UnavailableInstallerAnswer
import kotlinx.coroutines.runBlocking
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
 * the test ends at once without saying how, so an app counts as installed where the device has it
 * from the very APK, updated since the session opened.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class InstallFlowTest {
    private val context = RuntimeEnvironment.getApplication()
    private val koin = appDependencies(context)
    private val installer by lazy { koin.get<InstallViewModel>() }

    private val installed = mutableListOf<String>()
    private val updatedBySession = mutableSetOf<String>()
    private var updates = 0L
    private val failed = mutableMapOf<String, String?>()
    private var drained: Int? = null

    @BeforeTest
    fun setUp() {
        // Robolectric connects a service without its name, which the real host needs
        koin.declare(ForegroundWork(object : ForegroundHost {
            override fun show(content: OngoingContent) = Unit
            override fun release() = Unit
        }))
        context.packageManager.packageInstaller.registerSessionCallback(object : PackageInstaller.SessionCallback() {
            override fun onCreated(sessionId: Int) = updatedBySession.forEach { putOnDevice(it) }
            override fun onBadgingChanged(sessionId: Int) = Unit
            override fun onActiveChanged(sessionId: Int, active: Boolean) = Unit
            override fun onProgressChanged(sessionId: Int, progress: Float) = Unit
            override fun onFinished(sessionId: Int, success: Boolean) = Unit
        }, Handler(Looper.getMainLooper()))
    }

    @AfterTest
    fun cleanUp() = koin.close()

    private fun apkFile(packageName: String) = context.cacheDir.resolve("$packageName.apk")
        .apply { if (!exists()) writeBytes(apkOf(packageName, "1.0.0", signer = "Morphe")) }

    /**
     * Puts [packageName] on the device from the APK to install, or as what is in its way: a newer
     * build, or one of another [signer].
     */
    private fun putOnDevice(packageName: String, isNewer: Boolean = false, signer: String = "Morphe") {
        val isInTheWay = isNewer || signer != "Morphe"
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                versionName = if (isNewer) "2.0.0" else "1.0.0"
                longVersionCode = if (isNewer) 2 else 1
                lastUpdateTime = ++updates
                signingInfo = signingInfoOf(signer.toByteArray())
                applicationInfo = ApplicationInfo().also {
                    it.packageName = packageName
                    it.flags = ApplicationInfo.FLAG_INSTALLED
                    it.sourceDir = if (isInTheWay) "" else apkFile(packageName).path
                }
            }
        )
    }

    /** Puts [packageName] on the device from the APK to install, for a session to update. */
    private fun putOnDeviceForSession(packageName: String) {
        putOnDevice(packageName)
        updatedBySession += packageName
    }

    private fun request(
        packageName: String,
        showsOutcome: Boolean = false,
        patchedFromInstalled: Boolean = false
    ) = InstallRequest(
        app = PatchedApp(packageName, packageName, packageName.substringAfterLast('.')),
        file = apkFile(packageName),
        patchedFromInstalled = patchedFromInstalled,
        showsOutcome = showsOutcome,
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
            putOnDeviceForSession(packageName)
        }
        packageInstaller.getLastUninstalledStatusReceiver(packageName)
            .sendIntent(context, 0, Intent().putExtra(PackageInstaller.EXTRA_STATUS, status), null, null)
    }

    @Test
    fun `a queue asks about an app in the way once the rest is installed`() {
        putOnDevice("app.first", isNewer = true)
        putOnDeviceForSession("app.second")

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
        putOnDeviceForSession("app.third")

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
    fun `a queue asks for its installer once`() {
        runBlocking { koin.get<PreferencesManager>().afterPatching.update(AfterPatching.ASK_INSTALLER) }
        putOnDeviceForSession("app.first")
        putOnDeviceForSession("app.second")

        startQueue("app.first", "app.second")
        runMain(10.seconds) { installer.installerChoice.subject != null }
        assertEquals(2, installer.installerChoice.subject?.installs)
        installer.installerChoice.answer(InstallerManager.Token.Internal)
        runMain(10.seconds) { drained != null }

        assertEquals(listOf("app.first", "app.second"), installed)
    }

    @Test
    fun `backing out of the installer leaves the whole queue`() {
        runBlocking { koin.get<PreferencesManager>().afterPatching.update(AfterPatching.ASK_INSTALLER) }
        putOnDeviceForSession("app.first")
        putOnDeviceForSession("app.second")

        startQueue("app.first", "app.second")
        runMain(10.seconds) { installer.installerChoice.subject != null }
        installer.installerChoice.answer(null)
        runMain(10.seconds) { drained != null }

        assertEquals(0, drained)
        assertEquals(emptyList(), installed)
    }

    @Test
    fun `a conflict the screen shows stays until it makes way`() {
        putOnDevice("app.first", isNewer = true)

        installer.install(request("app.first", showsOutcome = true))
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

    @Test
    fun `a reinstall turned down is not taken for one that went through`() {
        putOnDevice("app.first")

        installer.install(request("app.first", showsOutcome = true))
        assertIs<InstallState.Installing>(installer.installState)
        runMain(10.seconds) { installer.installState !is InstallState.Installing }

        assertIs<InstallState.Error>(installer.installState)
        assertEquals(emptyList(), installed)
    }

    @Test
    fun `an installer that is gone is asked about before the app in the way`() {
        runBlocking { koin.get<PreferencesManager>().installerPrimary.update("app.gone/.Installer") }
        putOnDevice("app.first", isNewer = true)

        installer.install(request("app.first"))
        runMain(10.seconds) { installer.installerUnavailable.subject != null }
        assertNull(installer.conflict.subject)

        installer.installerUnavailable.answer(UnavailableInstallerAnswer.CHOOSE_ANOTHER)
        runMain(10.seconds) { installer.installerChoice.subject != null }
        installer.installerChoice.answer(InstallerManager.Token.Internal)
        runMain(10.seconds) { installer.conflict.subject != null }

        installer.conflict.answer(null)
    }

    @Test
    fun `the key of the app patched from is asked about instead of shown`() {
        putOnDevice("app.first", signer = "Publisher")

        installer.install(request("app.first", showsOutcome = true, patchedFromInstalled = true))
        runMain(10.seconds) { installer.conflict.subject != null }

        // Nothing failed yet, so the screen has no conflict to show
        assertEquals(InstallState.Ready, installer.installState)
        assertEquals(true, installer.conflict.subject?.isExpected)

        installer.conflict.answer(ConflictAnswer.UNINSTALL)
        answerUninstall("app.first", PackageInstaller.STATUS_SUCCESS)
        runMain(10.seconds) { installer.installState is InstallState.Installed }

        assertEquals(listOf("app.first"), installed)
    }
}
