/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.installer

import android.app.Application
import android.os.Looper
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Whether the APK an installer was handed is still open there, which tells that it goes on without a screen. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class InstallerFileProviderTest {
    private val context = RuntimeEnvironment.getApplication()
    private val apk = context.cacheDir.resolve("patched.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    @Test
    fun `an APK counts as read until the last reader closes it`() {
        Robolectric.setupContentProvider(InstallerFileProvider::class.java, InstallerFileProvider.authority(context))
        val uri = InstallerFileProvider.getUriForFile(context, apk)
        assertFalse(InstallerFileProvider.isBeingRead(uri))

        val first = checkNotNull(context.contentResolver.openFileDescriptor(uri, "r"))
        val second = checkNotNull(context.contentResolver.openFileDescriptor(uri, "r"))
        first.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(InstallerFileProvider.isBeingRead(uri))

        second.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(InstallerFileProvider.isBeingRead(uri))
    }

    @Test
    fun `a new build replaces the copy handed out before`() {
        InstallerFileProvider.getUriForFile(context, apk)
        apk.writeBytes(byteArrayOf(4, 5))

        InstallerFileProvider.getUriForFile(context, apk)

        val shared = context.cacheDir.resolve("${InstallerFileProvider.SHARE_DIR}/patched.apk")
        assertContentEquals(byteArrayOf(4, 5), shared.readBytes())
        assertContentEquals(arrayOf("patched.apk"), shared.parentFile?.list())
    }
}
