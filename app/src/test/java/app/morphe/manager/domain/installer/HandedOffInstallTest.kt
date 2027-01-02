/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.installer

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val LABEL = "Other installer"

/** An install handed to another app, one poll of the wait standing for a second. */
class HandedOffInstallTest {
    private var seconds = 0

    // The seconds Morphe told the user it waits for the installer
    private val toldWaiting = mutableListOf<Int>()

    private fun await(
        answer: () -> InstallScreenAnswer? = { null },
        installed: () -> Boolean = { false },
        installing: () -> Boolean = { false },
        reading: () -> Boolean = { false },
        inFront: () -> Boolean = { true }
    ) = runBlocking {
        awaitHandedOffInstall(
            installerLabel = LABEL,
            answer = answer,
            installed = { installed() },
            installing = { installing() },
            reading = reading,
            onWaiting = { if (it) toldWaiting += seconds },
            inFront = inFront,
            poll = { check(++seconds < 1000) { "Still waiting" } }
        )
    }

    @Test
    fun `a closed screen no install follows is a canceled install within seconds`() {
        assertFailsWith<InstallCancelledException> { await(answer = { InstallScreenAnswer.Dismissed }) }
        assertTrue(seconds <= 5, "Took $seconds s")
    }

    @Test
    fun `an install going on after its screen closed is waited for`() {
        val result = await(
            answer = { InstallScreenAnswer.Dismissed },
            installed = { seconds >= 90 },
            installing = { seconds in 1..89 }
        )
        assertEquals(InstallResult.Success, result)
    }

    @Test
    fun `an installer that goes on in the background is waited for with a way out`() {
        // The installer asks with a notification, which the user answers after half a minute
        val result = await(
            answer = { InstallScreenAnswer.Dismissed },
            installed = { seconds >= 35 },
            installing = { seconds in 30..34 },
            reading = { seconds < 35 }
        )
        assertEquals(InstallResult.Success, result)
        assertEquals((0..29).toList(), toldWaiting)
    }

    @Test
    fun `an installer that lets go of the APK after its screen closed is a canceled install`() {
        assertFailsWith<InstallCancelledException> {
            await(answer = { InstallScreenAnswer.Dismissed }, reading = { seconds < 20 })
        }
        assertEquals(20 + 3, seconds)
    }

    @Test
    fun `an installer nobody answers in the background ends unconfirmed`() {
        val result = await(answer = { InstallScreenAnswer.Dismissed }, reading = { true })
        assertEquals(InstallResult.Unconfirmed(LABEL), result)
        assertEquals(60, seconds)
    }

    @Test
    fun `giving up on an installer in the background cancels the install at once`() {
        assertFailsWith<InstallCancelledException> {
            await(
                answer = { if (seconds < 10) InstallScreenAnswer.Dismissed else InstallScreenAnswer.Abandoned },
                reading = { true }
            )
        }
        assertEquals(10, seconds)
    }

    @Test
    fun `a failure the installer reports ends the wait at once`() {
        val failure = InstallResult.Failure("INSTALL_FAILED (-4)")
        assertEquals(failure, await(answer = { InstallScreenAnswer.Reported(failure) }))
        assertEquals(0, seconds)
    }

    @Test
    fun `a reported success counts once the package is there`() {
        val result = await(
            answer = { InstallScreenAnswer.Reported(InstallResult.Success) },
            installed = { seconds >= 10 }
        )
        assertEquals(InstallResult.Success, result)
        assertEquals(10, seconds)
    }

    @Test
    fun `a success the package never backs up ends unconfirmed`() {
        val success = InstallScreenAnswer.Reported(InstallResult.Success)
        assertEquals(InstallResult.Unconfirmed(LABEL), await(answer = { success }))
        assertEquals(60, seconds)
    }

    @Test
    fun `time with the installer on screen does not count`() {
        assertEquals(InstallResult.Success, await(installed = { seconds >= 300 }, inFront = { false }))
    }
}
