/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.installer

import app.morphe.manager.ManagerApplication
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long Morphe waits in front for an install it handed to another app to show up. */
private val HANDED_OFF_INSTALL_TIMEOUT = 60.seconds

/** How long an install may still show up once the other app closed its screen and let go of the APK. */
private val LEFT_INSTALL_GRACE = 3.seconds
private val HANDED_OFF_INSTALL_POLL = 1.seconds

/** How the install screen of another app was left, see [IntentInstallActivity]. */
internal sealed interface InstallScreenAnswer {
    /** The installer said how the install ended. */
    data class Reported(val result: InstallResult) : InstallScreenAnswer

    /**
     * The screen was left with nothing said. That is how a declined install looks, but also one
     * an installer goes on with in the background without reporting it.
     */
    data object Dismissed : InstallScreenAnswer

    /** The user gave up on the installer from Morphe, while it went on without a screen. */
    data object Abandoned : InstallScreenAnswer
}

/**
 * Waits for an install handed to another app until it is [installed], or until the [answer] of its
 * screen says it will not be. Only the time Morphe spends in front counts toward a limit: while the
 * other installer is on screen it may still be copying a large APK or waiting for the user, and
 * neither means the install was abandoned. Nor does time count while the system is [installing].
 *
 * An installer may also close its screen and go on in the background, as with a notification to
 * confirm the install from. It is then [reading] the APK for as long as the install is open.
 *
 * @param onWaiting Told whether the installer waits for the user with none of its screens up.
 * @throws InstallCancelledException if the screen was closed and no install followed, or the user
 *   gave up on it.
 */
internal suspend fun awaitHandedOffInstall(
    installerLabel: String,
    answer: () -> InstallScreenAnswer?,
    installed: suspend () -> Boolean,
    installing: suspend () -> Boolean,
    reading: () -> Boolean,
    onWaiting: (Boolean) -> Unit,
    // Installers usually show a dialog over Morphe, which leaves it visible but paused
    inFront: () -> Boolean = { ManagerApplication.isInForeground },
    poll: suspend (Duration) -> Unit = { delay(it) }
): InstallResult {
    var waited = Duration.ZERO
    var waitedLeft = Duration.ZERO
    while (!installed()) {
        val current = answer()
        // A success is only believed once the package is there
        (current as? InstallScreenAnswer.Reported)?.result
            ?.takeIf { it != InstallResult.Success }
            ?.let { return it }
        if (current == InstallScreenAnswer.Abandoned) throw InstallCancelledException()
        if (waitedLeft >= LEFT_INSTALL_GRACE) throw InstallCancelledException()
        if (waited >= HANDED_OFF_INSTALL_TIMEOUT) return InstallResult.Unconfirmed(installerLabel)

        val isAtWork = installing()
        val isRead = reading()
        onWaiting(current != null && !isAtWork && isRead)
        poll(HANDED_OFF_INSTALL_POLL)
        if (!isAtWork && inFront()) {
            waited += HANDED_OFF_INSTALL_POLL
            waitedLeft = if (current == InstallScreenAnswer.Dismissed && !isRead) {
                waitedLeft + HANDED_OFF_INSTALL_POLL
            } else {
                Duration.ZERO
            }
        }
    }
    return InstallResult.Success
}
