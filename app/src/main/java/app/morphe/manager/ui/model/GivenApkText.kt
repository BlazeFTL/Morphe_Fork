/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.model

import androidx.annotation.StringRes
import app.morphe.manager.R
import app.morphe.manager.domain.apk.GivenApk

/** What the user is told of a file no app is patched from. */
@get:StringRes
val GivenApk.Refused.message: Int
    get() = when (this) {
        GivenApk.Refused.UNREADABLE -> R.string.home_invalid_apk_unreadable
        GivenApk.Refused.NOT_AN_APK -> R.string.home_invalid_apk_not_an_apk
        GivenApk.Refused.ALREADY_PATCHED -> R.string.home_invalid_apk_already_patched
        GivenApk.Refused.IO_ERROR -> R.string.home_invalid_apk_io_error
    }
