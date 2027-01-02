/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.screen.settings.system

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.morphe.manager.R
import app.morphe.manager.ui.model.navigation.Screen
import app.morphe.manager.ui.screen.shared.AskOnScreen
import app.morphe.manager.ui.screen.shared.ConfirmDialog
import app.morphe.manager.ui.screen.shared.rememberAppColor
import app.morphe.manager.ui.viewmodel.InstallViewModel

/**
 * What an install through [installViewModel] asks the user: the installer to use, how to go on where
 * it is unavailable, what to do about an app in the way, and whether a mount may downgrade the app.
 * Called once for each installer: on the screen that has it to itself ([app.morphe.manager.ui.screen.HomeScreen],
 * [app.morphe.manager.ui.screen.PatcherScreen], [SavedApksScreen], etc.), or over all of them for the
 * one the pages of the apps share.
 */
@Composable
fun InstallerFlowDialogs(
    installViewModel: InstallViewModel
) {
    AskOnScreen(
        subject = installViewModel.installerUnavailable.subject,
        screen = { request, unavailable ->
            Screen.InstallerUnavailable(request, unavailable.installer, unavailable.reason)
        },
        onAnswer = installViewModel.installerUnavailable::answer
    )

    AskOnScreen(
        subject = installViewModel.installerChoice.subject,
        screen = { request, subject -> Screen.InstallerChoice(request, subject.packageName, subject.installs) },
        onAnswer = installViewModel.installerChoice::answer
    )

    AskOnScreen(
        subject = installViewModel.conflict.subject,
        screen = { request, asked -> Screen.InstallConflict(request, asked.app, asked.conflict, asked.isExpected) },
        onAnswer = installViewModel.conflict::answer
    )

    installViewModel.mountDowngrade.subject?.let { downgrade ->
        ConfirmDialog(
            title = stringResource(R.string.mount_downgrade_title),
            message = stringResource(
                R.string.mount_downgrade_message,
                downgrade.label,
                downgrade.installedVersion,
                downgrade.stockVersion
            ),
            primaryText = stringResource(R.string.continue_),
            onConfirm = { installViewModel.mountDowngrade.answer(true) },
            onDismiss = { installViewModel.mountDowngrade.answer(null) },
            accentColor = rememberAppColor(downgrade.packageName),
            notice = stringResource(R.string.mount_downgrade_notice)
        )
    }
}
