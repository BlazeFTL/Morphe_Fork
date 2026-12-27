import re
import textwrap

from core import (
    _replace_in_fun, add_last_arg, add_last_param, find_calls, find_funs, indent_of, insert_after_line,
    insert_before_line, landscape_only_action, line_start, mask, match_close, one, reindent,
)


def pill_param(src):
    m = mask(src)
    f = one(find_funs(m, "FloatingPillBar"))
    if not f:
        return None
    return add_last_param(src, m, f, "trailing: (@Composable () -> Unit)? = null,", r"\btrailing\s*:")


def pill_invoke(src):
    m = mask(src)
    f = one(find_funs(m, "FloatingPillBar"))
    if not f or f.bo is None:
        return None
    if re.search(r"\btrailing\?\.invoke\(\)", m[f.bo:f.bc]):
        return src
    rows = []
    for lp in find_calls(m, "Row", f.bo, f.bc):
        rp = match_close(m, lp)
        if rp < 0 or not re.search(r"\bhorizontalArrangement\s*=", m[lp:rp]):
            continue
        t = re.match(r"\s*\{", m[rp + 1:])
        if not t:
            continue
        bo = rp + t.end()
        bc = match_close(m, bo)
        if bc > 0:
            rows.append(bc)
    if len(rows) != 1:
        return None
    bc = rows[0]
    s = line_start(src, bc)
    if src[s:bc].strip():
        return None
    ind = indent_of(src, s) + "    "
    return src[:s] + ind + "trailing?.invoke()\n" + src[s:]


def nav_param(src):
    m = mask(src)
    f = one(find_funs(m, "MainPagerScaffold"))
    if not f:
        return None
    if re.search(r"\btrailingAction\s*:", m[f.lp:f.rp]):
        return src
    text = "trailingAction: (@Composable () -> Unit)? = null,"
    r = insert_after_line(
        src, m, r"^[ \t]*overlay\s*:\s*@Composable\s+BoxScope\.\(\)\s*->\s*Unit\s*=\s*\{\}\s*,[ \t]*$", text)
    if r is not None:
        return r
    return insert_before_line(src, m, r"^[ \t]*page\s*:\s*@Composable\b[^\n]*$", text)


def nav_pass(src):
    m = mask(src)
    calls = find_calls(m, "FloatingPillBar")
    if len(calls) != 1:
        return None
    return add_last_arg(src, m, calls[0], "trailing = trailingAction", r"\btrailing\s*=")


def home_extract(src):
    m = mask(src)
    if re.search(r"\bval\s+pickApkFromFile\b", m):
        return src
    hits = list(re.finditer(r"\bonOtherAppsClick\s*=\s*\{", m))
    calls = list(re.finditer(r"(?<![\w.])MainPagerScaffold\s*\(", m))
    if len(hits) != 1 or len(calls) != 1:
        return None
    bo = hits[0].end() - 1
    bc = match_close(m, bo)
    if bc < 0 or "return@onOtherAppsClick" in src[bo:bc]:
        return None
    body = textwrap.dedent(src[bo + 1:bc]).strip("\n")
    src = src[:bo] + "pickApkFromFile" + src[bc + 1:]
    s = line_start(src, calls[0].start())
    ind = indent_of(src, s)
    defn = "val pickApkFromFile: () -> Unit = {\n" + reindent(body, "    ") + "\n}"
    return src[:s] + reindent(defn, ind) + "\n\n" + src[s:]


def home_trailing(src):
    m = mask(src)
    calls = find_calls(m, "MainPagerScaffold")
    if len(calls) != 1:
        return None
    text = ("trailingAction = { FloatingTrailingAction(pagerState = pagerState, onSelectApk = pickApkFromFile, "
            "onAddSource = sourcesPageState::openAddSource, onboardingState = onboardingState) }")
    # An earlier run left the plain select-APK button, which only reads the same on every page
    old = re.search(r"\btrailingAction\s*=\s*\{\s*FloatingApkButton\(\s*onClick\s*=\s*pickApkFromFile\s*\)\s*\}", m)
    if old:
        return src[:old.start()] + text + src[old.end():]
    return add_last_arg(src, m, calls[0], text, r"\btrailingAction\s*=")


def home_flags(src):
    m = mask(src)
    if re.search(r"showOtherAppsButton\s*=\s*isLandscape\(\)", m):
        return src
    # Upstream waits for the apps to load and a third-party source before offering the button
    hits = list(re.finditer(r"\bshowOtherAppsButton\s*=\s*showOtherAppsButton\b(?!\s*&&)", m))
    if len(hits) != 1:
        return None
    h = hits[0]
    return src[:h.start()] + "showOtherAppsButton = isLandscape()" + src[h.end():]


# The toolbar's select-APK button and the Sources header's add (+) stay in landscape, where the
# bottom pill (and the button beside it) is replaced by a sidebar
header_flags = landscape_only_action(r"\bonClick\s*=\s*onPatchFileClick\b")


# ---------------------------------------------------------------- workspace

FLOATING_APK_BUTTON = r'''package @@PKG@@

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
@@ICON_IMPORTS@@
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import @@NS@@.R
import @@SHARED_PKG@@.*
import @@TOUR_PKG@@.OnboardingState
import @@TOUR_PKG@@.TourTarget
import @@TOUR_PKG@@.tourTarget

/**
 * The action beside the bottom pill: add a source on the sources page, select an APK on any
 * other. A single button whose icon and label cross-fade as the page turns.
 */
@Composable
internal fun FloatingTrailingAction(
    pagerState: PagerState,
    onSelectApk: () -> Unit,
    onAddSource: () -> Unit,
    onboardingState: OnboardingState?
) {
    val onSources = MainPage.entries[pagerState.currentPage] == MainPage.SOURCES
    FloatingApkButton(
        onClick = if (onSources) onAddSource else onSelectApk,
        label = stringResource(if (onSources) R.string.floating_add_source else R.string.floating_select_apk),
        icon = if (onSources) @@ICON_ADD@@ else @@ICON_FILE_OPEN@@,
        modifier = if (onSources) Modifier.tourTarget(TourTarget.ADD_SOURCE, onboardingState) else Modifier
    )
}

/**
 * Button beside the bottom pill that opens the select-APK flow. Built as one slot of that pill,
 * with its height, rounding, icon size and label, so the two read as one control. Always shown:
 * it does not wait for the apps to load.
 */
@Composable
internal fun FloatingApkButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = stringResource(R.string.floating_select_apk),
    icon: ImageVector = @@ICON_FILE_OPEN@@
) {
    val interactionSource = remember { MutableInteractionSource() }
    val shape = rememberPressShape(interactionSource, CircleShape)
    val tint = MaterialTheme.colorScheme.primary

    Row(verticalAlignment = Alignment.CenterVertically) {
        Spacer(modifier = Modifier.width(Defaults.SpaceSmall))
        Surface(
            modifier = modifier
                .height(FloatingApkButtonHeight)
                .widthIn(min = FloatingApkButtonHeight, max = FloatingApkButtonMaxWidth)
                .glassFill(GlassButtonDefaults.containerColor(), CircleShape),
            shape = CircleShape,
            color = Color.Transparent,
            border = CardBorder.of(GlassButtonDefaults.borderColor())
        ) {
            Column(
                modifier = Modifier
                    .padding(FloatingApkButtonInset)
                    .height(FloatingApkButtonHeight - FloatingApkButtonInset * 2)
                    .pressScale(interactionSource, label = "floating_apk_press_scale")
                    .clip(shape)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = ripple(),
                        role = Role.Button,
                        onClick = rememberHapticClick(onClick)
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Crossfade(targetState = icon to label, label = "floating_action_content") { (currentIcon, currentLabel) ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = currentIcon,
                            contentDescription = null,
                            tint = tint,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = currentLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = tint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp)
                        )
                    }
                }
            }
        }
    }
}

private val FloatingApkButtonHeight = 64.dp
private val FloatingApkButtonInset = 6.dp
private val FloatingApkButtonMaxWidth = 128.dp
'''


def hbar_param(src):
    m = mask(src)
    f = one(find_funs(m, "HeaderBar"))
    if not f:
        return None
    return add_last_param(src, m, f, "searchFirst: Boolean = false,", r"\bsearchFirst\s*:")


def hbar_layout(src):
    m = mask(src)
    f = one(find_funs(m, "HeaderBar"))
    if not f or f.bo is None:
        return None
    if re.search(r"\bval\s+lead\b", m[f.bo:f.bc]):
        return src
    steps = [
        (r"^([ \t]*)val\s+shift\s*=\s*-\(p\s*\*\s*\(width\s*-\s*toggleWidth\)\)\.roundToInt\(\)[ \t]*$",
         "\\1// Toggle ahead of the actions: they stand at its end and leave the other way as the field opens\n"
         "\\1val tail = if (searchFirst && actionsP != null && toggleP != null) actionsP.width + controlGap else 0\n"
         "\\1val lead = ((1f - p) * tail).roundToInt()\n"
         "\\1val shift = -(p * (width - toggleWidth - tail)).roundToInt()"),
        (r"^([ \t]*)actionsP\?\.placeRelativeWithLayer\(\s*width\s*-\s*controlsWidth\s*\+\s*shift\s*,"
         r"\s*centered\(actionsP\.height\)\s*\)\s*\{\s*alpha\s*=\s*fade\s*\}[ \t]*$",
         "\\1actionsP?.let { a ->\n"
         "\\1    val x = if (tail > 0) width - a.width + (p * tail).roundToInt() else width - controlsWidth + shift\n"
         "\\1    a.placeRelativeWithLayer(x, centered(a.height)) { alpha = fade }\n"
         "\\1}"),
        (r"^([ \t]*)fieldP\?\.placeRelative\(\s*0\s*,\s*centered\(fieldP\.height\)\s*\)[ \t]*$",
         "\\1fieldP?.placeRelative(-lead, centered(fieldP.height))"),
        (r"^([ \t]*)toggleP\?\.placeRelative\(\s*width\s*-\s*toggleWidth\s*,\s*centered\(toggleP\.height\)\s*\)[ \t]*$",
         "\\1toggleP?.placeRelative(width - toggleWidth - lead, centered(toggleP.height))"),
    ]
    return _replace_in_fun(src, "HeaderBar", steps)


def phead_param(src):
    m = mask(src)
    f = one(find_funs(m, "PageHeader"))
    if not f:
        return None
    return add_last_param(src, m, f, "searchFirst: Boolean = false,", r"\bsearchFirst\s*:")


def phead_pass(src):
    m = mask(src)
    f = one(find_funs(m, "PageHeader"))
    if not f or f.bo is None:
        return None
    calls = find_calls(m, "HeaderBar", f.bo, f.bc)
    if len(calls) != 1:
        return None
    return add_last_arg(src, m, calls[0], "searchFirst = searchFirst", r"\bsearchFirst\s*=")


def host_quiet_universal(src):
    if "checkUniversalPatchDefaults" in src:
        return src
    m = mask(src)
    f = one(find_funs(m, "printer"))
    if not f or f.eq is None:
        return None
    lp = m.find("(", f.eq)
    if lp < 0:
        return None
    rp = match_close(m, lp)
    if rp < 0:
        return None
    old = src[f.start:rp + 1]
    if "LineOutputStream" not in old or not re.search(r'\[STDIO\]:\s*\$line', old):
        return None
    block = textwrap.dedent("""\
        fun printer(): PrintStream {
            // The loader's notice that universal patches lack default false is a header, the message and
            // the bundles and patches indented under it. They are loaded with default false either way
            var skipping = false
            return PrintStream(
                LineOutputStream { line ->
                    val notice = "checkUniversalPatchDefaults" in line ||
                            line.startsWith("WARNING: Universal patches must be declared with default false")
                    skipping = notice || (skipping && line.isNotEmpty() && line[0].isWhitespace())
                    if (!skipping) logger.warn("[STDIO]: $line")
                },
                true,
                Charsets.UTF_8.name()
            )
        }""")
    ind = indent_of(src, f.start)
    new = reindent(block, ind)[len(ind):]
    return src[:f.start] + new + src[rp + 1:]
