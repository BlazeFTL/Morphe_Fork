/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.model

import app.morphe.manager.R
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InstallFailureTextTest {
    @Test
    fun `the code is found within what the system and a root shell print`() {
        assertEquals(
            R.string.installer_error_storage,
            installFailureReason("INSTALL_FAILED_INSUFFICIENT_STORAGE: Failed to override installation location", false)
        )
        assertEquals(
            R.string.installer_error_architecture,
            installFailureReason(
                "Failed to install APK: Failure [INSTALL_FAILED_NO_MATCHING_ABIS: Failed to extract native libraries, res=-113]",
                false
            )
        )
    }

    @Test
    fun `a code goes before the words around it`() = assertEquals(
        R.string.installer_shizuku_error_downgrade,
        installFailureReason("INSTALL_FAILED_VERSION_DOWNGRADE: Permission denied to downgrade", true)
    )

    @Test
    fun `the words of Shizuku say nothing of another installer`() {
        assertEquals(R.string.installer_shizuku_error_permission, installFailureReason("Permission denied", true))
        assertNull(installFailureReason("Permission denied", false))
    }

    @Test
    fun `a stack trace is left out`() {
        val message = """
            Failed to install APK: Exception occurred while executing 'install-create':
            java.lang.SecurityException: User restriction prevents installing
            	at com.android.server.pm.PackageInstallerService.createSession(PackageInstallerService.java:668)
            	at android.os.Binder.execTransact(Binder.java:1365)
        """.trimIndent()

        assertEquals(message.lines().take(2).joinToString("\n"), message.withoutStackTrace())
        assertEquals(R.string.installer_error_restricted, installFailureReason(message, false))
    }

    @Test
    fun `what blocks an install differs by who installs`() {
        val message = "INSTALL_FAILED_USER_RESTRICTED: Install canceled by user"
        assertEquals(R.string.installer_shizuku_error_user_profile, installFailureReason(message, true))
        assertEquals(R.string.installer_error_restricted, installFailureReason(message, false))
    }
}
