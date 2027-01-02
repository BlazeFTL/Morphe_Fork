/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import androidx.annotation.PluralsRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import app.morphe.manager.R
import app.morphe.manager.notification.UserMessages
import app.morphe.manager.ui.model.InstallState
import app.morphe.manager.util.batchActionSummary
import kotlinx.coroutines.isActive

/**
 * Sequential installs through the [installer] it belongs to. Goes on past the apps that fail or that
 * the user backs out of, and reports a summary once it is through.
 *
 * Kept by the view model rather than the screen, so a queue goes on to its end whatever the user
 * opens over it meanwhile.
 */
class InstallQueue internal constructor(
    private val installer: InstallViewModel,
    private val app: Application,
    private val messages: UserMessages
) {
    /** The app installing now, null while the queue is idle. */
    var active by mutableStateOf<InstallRun?>(null)
        private set

    /** How many apps the queue goes through, to say which of how many is [active]. */
    var total by mutableIntStateOf(0)
        private set

    /** Position of [active] among them, counted from one. */
    var position by mutableIntStateOf(0)
        private set

    /**
     * Whether the page is held back for the queue. It is for the whole of it, so it does not dip between
     * apps. Only what the installer asks goes before it.
     */
    val isBusy: Boolean get() = active != null && !installer.asksUser

    /**
     * Installs the apps of [requests] one after another.
     *
     * @param completedPluralRes How the summary counts what the queue got through.
     * @param onDrained Called with the number of apps installed or mounted once the queue runs out.
     */
    fun start(
        requests: List<InstallRequest>,
        @PluralsRes completedPluralRes: Int,
        onDrained: (installed: Int) -> Unit = {}
    ) {
        if (requests.isEmpty()) return
        installer.start(R.string.installing_ellipsis) {
            val done = installAll(requests.map(installer::runOf)).filterValues { it is InstallState.Installed }.keys
            active = null
            // Counted apart from the installs, so the summary does not call a mount one
            val mounted = done.count { it.mounts }
            app.batchActionSummary(completedPluralRes, done.size - mounted, requests.size - done.size, mounted)
                ?.let { messages.show(it) }
            onDrained(done.size)
            InstallState.Ready
        }
    }

    /** How each of [runs] ended. A conflict is asked about once the rest is through, so it holds none of them up. */
    private suspend fun installAll(runs: List<InstallRun>): Map<InstallRun, InstallState> {
        val states = inTurn(runs) { run ->
            if (run.request.file.exists()) {
                installer.attempt(run)
            } else {
                // The saved APK went away meanwhile, which its card shows like any other failure
                InstallState.Ready.also { run.request.onFailed(null) }
            }
        }
        val conflicts = states.filterValues { it is InstallState.Conflict }
        return states + inTurn(conflicts.keys) { installer.settle(it, conflicts.getValue(it)) }
    }

    private suspend fun inTurn(
        runs: Collection<InstallRun>,
        step: suspend (InstallRun) -> InstallState
    ): Map<InstallRun, InstallState> = buildMap {
        total = runs.size
        runs.forEachIndexed { index, run ->
            // The screen is gone for good, and the apps after it are not installed behind the user's back
            if (!installer.viewModelScope.isActive) return@buildMap
            position = index + 1
            active = run
            val state = step(run)
            // Named, as the summary that follows only counts what was skipped
            if (state is InstallState.Error) messages.show("${run.request.app.name}: ${state.message}")
            put(run, state)
        }
    }
}
