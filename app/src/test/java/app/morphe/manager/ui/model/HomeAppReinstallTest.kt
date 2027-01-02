/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.model

import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.domain.manager.HomeSwipeAction
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeAppReinstallTest {
    private val onDevice = patchedAppItem().copy(savedApkFile = File("saved.apk"))
    private val swipes = HomeSwipes(HomeSwipeAction.REINSTALL, HomeSwipeAction.NONE)

    @Test
    fun `an app on the device is reinstalled from the selection but not by a swipe`() {
        assertTrue(onDevice.canReinstall)
        assertFalse(swipes.isAvailable(HomeSwipeAction.REINSTALL, onDevice))

        val uninstalled = onDevice.copy(isInstalledOnDevice = false)
        assertTrue(uninstalled.canReinstall)
        assertTrue(swipes.isAvailable(HomeSwipeAction.REINSTALL, uninstalled))
    }

    @Test
    fun `a mounted app and one with no saved build are left out`() {
        val mounted = onDevice.copy(installedApp = onDevice.installedApp?.copy(installType = InstallType.MOUNT))
        assertFalse(mounted.canReinstall)
        assertFalse(onDevice.copy(savedApkFile = null).canReinstall)
    }
}
