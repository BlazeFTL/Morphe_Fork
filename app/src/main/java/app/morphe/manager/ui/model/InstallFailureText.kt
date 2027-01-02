/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.model

import android.content.res.Resources
import androidx.annotation.StringRes
import app.morphe.manager.R

/** What the system names in the [message] it turned an install down with, null for a reason not known here. */
@StringRes
internal fun installFailureReason(message: String, throughShizuku: Boolean): Int? {
    fun says(vararg parts: String) = parts.any { message.contains(it, ignoreCase = true) }

    return when {
        says("INSUFFICIENT_STORAGE", "not enough space") -> R.string.installer_error_storage
        says("OLDER_SDK") -> R.string.installer_error_newer_android
        says("DEPRECATED_SDK") -> R.string.installer_error_outdated_target
        says("NO_MATCHING_ABIS", "CPU_ABI_INCOMPATIBLE") -> R.string.installer_error_architecture
        says("MISSING_SHARED_LIBRARY") -> R.string.installer_error_missing_library
        says("VERIFICATION_FAILURE", "VERIFICATION_TIMEOUT") -> R.string.installer_error_verification
        says("DOWNGRADE") -> R.string.installer_shizuku_error_downgrade
        says("INVALID_APK", "PARSE_FAILED", "PARSE_ERROR", "failed to parse") ->
            R.string.installer_shizuku_error_invalid_apk
        says("USER_RESTRICTED", "FAILED_USER", "User restriction") ->
            if (throughShizuku) R.string.installer_shizuku_error_user_profile else R.string.installer_error_restricted
        says("UPDATE_INCOMPATIBLE", "signature") -> R.string.installer_shizuku_error_signature
        // Said by Shizuku itself, in words an install through anything else may use for another reason
        !throughShizuku -> null
        says("permission", "denied") -> R.string.installer_shizuku_error_permission
        says("timed out", "timeout") -> R.string.installer_shizuku_error_timeout
        says("profile") -> R.string.installer_shizuku_error_user_profile
        else -> null
    }
}

/** The message without the stack trace a root shell prints along, which would fill the screen. */
internal fun String.withoutStackTrace() = lineSequence().takeWhile { !STACK_FRAME.containsMatchIn(it) }.joinToString("\n").trim()

private val STACK_FRAME = Regex("^\\s+at \\S+\\(")

/** Tells that an install failed with [message], in words where the reason is known. */
fun Resources.installFailureText(message: String?, throughShizuku: Boolean = false): String {
    val raw = message?.withoutStackTrace()?.takeIf { it.isNotBlank() }
    val reason = raw?.let { installFailureReason(it, throughShizuku) }
    return if (reason != null) {
        getString(
            if (throughShizuku) R.string.installer_shizuku_install_fail_with_details else R.string.install_app_fail_with_details,
            getString(reason),
            raw
        )
    } else {
        getString(
            if (throughShizuku) R.string.installer_shizuku_install_fail else R.string.install_app_fail,
            raw ?: getString(R.string.patcher_unknown_error)
        )
    }
}
