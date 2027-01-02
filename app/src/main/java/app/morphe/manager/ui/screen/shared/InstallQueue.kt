/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.screen.shared

import androidx.annotation.PluralsRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.morphe.manager.R
import app.morphe.manager.ui.model.InstallState
import app.morphe.manager.ui.viewmodel.InstallQueue
import app.morphe.manager.ui.viewmodel.InstallRequest
import app.morphe.manager.ui.viewmodel.InstallViewModel
import app.morphe.manager.ui.viewmodel.labelRes

/**
 * Shows the [InstallQueue] of [installViewModel] while it runs, and returns what starts it.
 *
 * Callers are responsible for placing [app.morphe.manager.ui.screen.settings.system.InstallerFlowDialogs]
 * somewhere in their tree so what the installer asks can appear.
 *
 * @param completedPluralRes How the summary counts what the queue got through.
 * @param onDrained invoked with the number of apps installed or mounted once the queue runs out.
 * @return a callback that installs the apps of the requests one after another.
 */
@Composable
fun rememberInstallQueue(
    installViewModel: InstallViewModel,
    @PluralsRes completedPluralRes: Int,
    onDrained: (installed: Int) -> Unit = {}
): (requests: List<InstallRequest>) -> Unit {
    val queue = installViewModel.installQueue
    val installing = installViewModel.installState as? InstallState.Installing
    if (queue.isBusy) {
        val active = queue.active
        // A mount names the step it is on, as the patcher's install button does
        val caption = installing?.stage?.labelRes
            ?: if (active?.mounts == true) R.string.mounting_ellipsis else R.string.installing_ellipsis
        BusyOverlay(
            caption = stringResource(caption),
            subtitle = active?.request?.app?.name,
            counter = if (queue.total > 1) {
                stringResource(R.string.progress_count, queue.position.toString(), queue.total.toString())
            } else null
        ) {
            AnimatedVisibility(
                visible = installViewModel.installState.awaitsHiddenConfirmation(),
                enter = Animations.fadeIn,
                exit = Animations.fadeOut
            ) {
                InstallConfirmationActions(
                    onReopen = installViewModel::reopenInstaller,
                    onCancel = installViewModel::cancelAwaitingInstall
                )
            }
        }
    }

    return { requests -> queue.start(requests, completedPluralRes, onDrained) }
}
