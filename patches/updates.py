import re

from core import (
    find_calls, find_funs, indent_of, insert_before_line, line_end, line_start, mask, match_close, one,
    reindent,
)


PARALLEL_LOAD = r'''package @@PKG@@

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

@OptIn(ExperimentalCoroutinesApi::class)
private val bundleReadDispatcher = Dispatchers.IO.limitedParallelism(
    Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
)

/** [transform] for every entry at once on a few threads, instead of one entry after another. */
internal suspend fun <K, V, R : Any> Map<K, V>.parallelMapNotNull(
    transform: (Map.Entry<K, V>) -> R?
): List<R> = coroutineScope {
    entries.map { entry -> async(bundleReadDispatcher) { transform(entry) } }.awaitAll().filterNotNull()
}
'''


def bundle_metadata_parallel(src):
    if "parallelMapNotNull" in src:
        return src
    fail_rx = re.compile(r"\bval\s+failures\s*=\s*mutableListOf<Pair<Int,\s*Throwable>>\(\)")
    map_rx = re.compile(r"(\bval\s+metadata\s*=\s*map\.)mapNotNull(\s*\{\s*[\[(]\s*bundle,\s*src\s*[\])]\s*->)")
    if len(fail_rx.findall(src)) != 1 or len(map_rx.findall(src)) != 1:
        return None
    out = fail_rx.sub("val failures = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, Throwable>>())", src)
    return map_rx.sub(r"\1parallelMapNotNull\2", out)


def interval_default_edit(src):
    h = re.search(r'(enumPreference\(\s*"update_check_interval"\s*,\s*\w+\.)(\w+)(\s*\))', src)
    if not h:
        return None
    if h.group(2) == "HOURLY":
        return src
    return src[:h.start(2)] + "HOURLY" + src[h.end(2):]


def app_gate(src):
    m = mask(src)
    if "PatchUpdateThrottle" in m:
        return src
    f = one(find_funs(m, "onFirstScreenCreated"))
    if not f or f.bo is None:
        return None
    hits = list(re.finditer(r"^[ \t]*patchBundleRepository\.updateCheck\(\)[ \t]*$", m[f.bo:f.bc], re.M))
    if len(hits) != 1:
        return None
    a, b = f.bo + hits[0].start(), f.bo + hits[0].end()
    ind = indent_of(src, a)
    new = (ind + "if (PatchUpdateThrottle.isDue(applicationContext, prefs)) {\n"
           + ind + "    patchBundleRepository.updateCheck()\n"
           + ind + "}")
    return src[:a] + new + src[b:]


def updates_row(src):
    m = mask(src)
    if "PatchUpdateIntervalSetting(" in m:
        return src
    text = "PatchUpdateIntervalSetting(prefs = prefs)"
    for lp in find_calls(m, "SettingsSwitchItem"):
        rp = match_close(m, lp)
        if rp > 0 and re.search(r"\bsettings_advanced_updates_allow_metered\b", m[lp:rp]):
            e = line_end(src, rp)
            ind = indent_of(src, line_start(src, lp))
            return src[:e] + "\n\n" + reindent(text, ind) + src[e:]
    return insert_before_line(src, m, r"^[ \t]*if\s*\(\s*useExpertMode\s*\)\s*\{[ \t]*$", text + "\n")


PATCH_UPDATE_THROTTLE = r'''package @@PKG@@

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Limits the automatic patch update check at launch to once per chosen number of hours. */
object PatchUpdateThrottle {
    /** Stock behavior: the check runs at every launch. */
    const val ON_LAUNCH = 0
    const val DEFAULT_HOURS = 3
    val OPTIONS_HOURS = listOf(ON_LAUNCH, 3, 6, 12, 24)

    /**
     * True when a check should run now. Stamps the time when it returns true, so the next launch
     * inside the interval skips the check. Offline launches skip without stamping.
     * [ON_LAUNCH] always returns true and leaves the rest to the stock check.
     */
    suspend fun isDue(context: Context, prefs: PreferencesManager): Boolean {
        val hours = prefs.patchUpdateIntervalHours.get().takeIf { it in OPTIONS_HOURS } ?: DEFAULT_HOURS
        if (hours == ON_LAUNCH) return true
        if (!isOnline(context)) return false
        val last = prefs.lastPatchUpdateCheck.get()
        val now = System.currentTimeMillis()
        // A stamp in the future means the clock moved back, so the check is due
        if (last in 1..now && now - last < hours * 3_600_000L) return false
        prefs.lastPatchUpdateCheck.update(now)
        return true
    }

    private fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching true
        val network = cm.activeNetwork ?: return@runCatching false
        cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)
}
'''


PATCH_UPDATE_INTERVAL_SETTING = r'''package @@PKG@@

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
@@ICON_IMPORTS@@
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import @@NS@@.R
import @@PREFS_PKG@@.PatchUpdateThrottle
import @@PREFS_PKG@@.PreferencesManager
import @@SHARED_PKG@@.*
import kotlinx.coroutines.launch

@Composable
private fun intervalLabel(hours: Int): String =
    if (hours == PatchUpdateThrottle.ON_LAUNCH) stringResource(R.string.settings_patch_update_interval_on_launch)
    else stringResource(R.string.settings_patch_update_interval_value, hours)

/** Row that opens a dialog picking how often the launch-time patch update check may run. */
@Composable
internal fun PatchUpdateIntervalSetting(prefs: PreferencesManager) {
    val hours by prefs.patchUpdateIntervalHours.getAsState()
    val scope = rememberCoroutineScope()
    var showDialog by remember { mutableStateOf(false) }

    SettingsItem(
        onClick = { showDialog = true },
        icon = @@ICON_SCHEDULE@@,
        title = stringResource(R.string.settings_patch_update_interval),
        subtitle = intervalLabel(hours)
    )

    DialogHost(visible = showDialog) {
        AppDialog(
            onDismissRequest = { showDialog = false },
            title = stringResource(R.string.settings_patch_update_interval),
            description = stringResource(R.string.settings_patch_update_interval_description),
            dismissOnClickOutside = true
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(Defaults.SpaceSmall)) {
                PatchUpdateThrottle.OPTIONS_HOURS.forEach { option ->
                    RadioSelectionCard(
                        selected = option == hours,
                        onSelect = {
                            showDialog = false
                            scope.launch { prefs.patchUpdateIntervalHours.update(option) }
                        },
                        title = intervalLabel(option),
                        description = if (option == PatchUpdateThrottle.ON_LAUNCH) {
                            stringResource(R.string.settings_patch_update_interval_on_launch_description)
                        } else null
                    )
                }
            }
        }
    }
}
'''
