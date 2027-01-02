/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.screen.shared

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.morphe.manager.R
import app.morphe.manager.ui.model.InstallState
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

private val HIDDEN_CONFIRMATION_GRACE = 2.seconds

/**
 * Whether this install waits on a system dialog that is no longer on screen. Some systems close
 * that dialog, or never show it, without telling Morphe, and the install would wait on it for good.
 * While the dialog is up it covers this screen, which is then not resumed.
 */
@Composable
fun InstallState.awaitsHiddenConfirmation(): Boolean =
    isConfirmationHidden((this as? InstallState.Installing)?.awaitingConfirmation == true)

/** [awaitsHiddenConfirmation] of any install that is [awaitingConfirmation]. */
@Composable
fun isConfirmationHidden(awaitingConfirmation: Boolean): Boolean {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isUncovered = awaitingConfirmation && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    // The dialog takes a moment to come up, and an uninstall the user agreed to says nothing until
    // it is done, so only a wait that lasts is taken for a lost dialog
    var lasts by remember(isUncovered) { mutableStateOf(false) }
    LaunchedEffect(isUncovered) {
        if (!isUncovered) return@LaunchedEffect
        delay(HIDDEN_CONFIRMATION_GRACE)
        lasts = true
    }
    return isUncovered && lasts
}

/** What a screen offers in place of its footer while [awaitsHiddenConfirmation] holds. */
@Composable
fun InstallConfirmationActions(onReopen: () -> Unit, onCancel: () -> Unit) {
    AppButtonRow(
        primaryText = stringResource(R.string.installer_reopen),
        onPrimaryClick = onReopen,
        secondaryText = stringResource(android.R.string.cancel),
        onSecondaryClick = onCancel,
        modifier = Modifier.fillMaxWidth()
    )
}
