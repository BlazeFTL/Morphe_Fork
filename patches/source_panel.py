import re

from core import (
    _replace_in_fun, add_last_arg, find_calls, find_funs, indent_of, landscape_only_action, line_end,
    line_start, mask, match_close, one, reindent,
)


sources_add_landscape = landscape_only_action(r"\bonClick\s*=\s*state::openAddSource\b")


FULLSCREEN_PANEL = r'''package @@PKG@@

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private val FullScreenBackSlide = 96.dp

/**
 * A [DockedPanel] that takes the whole screen: it slides up over the page, header and bars
 * included, with its content clear of the system bars and the keyboard. Meant for a form that is
 * the only thing on screen while it is up, such as the one sources are added from.
 *
 * @param onBack Closes the panel on back, which it follows down as the gesture goes.
 */
@Composable
fun FullScreenPanel(
    visible: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val backProgress = remember { Animatable(0f) }
    // A gesture that closed the panel leaves it drawn down, which the next opening must not inherit
    LaunchedEffect(visible) {
        if (visible) backProgress.snapTo(0f)
    }
    BackGestureHandler(
        enabled = visible,
        onDrag = { backProgress.snapTo(it) },
        onCancel = { backProgress.animateTo(0f) },
        onBack = onBack
    )

    AnimatedVisibility(
        visible = visible,
        enter = Animations.springSlideUpEnter,
        exit = Animations.springSlideDownExit,
        modifier = modifier
    ) {
        val background = MaterialTheme.colorScheme.background
        // Solid, so the list under it neither shows through nor takes a touch
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = FastOutSlowInEasing.transform(backProgress.value) * FullScreenBackSlide.toPx()
                },
            color = background,
            contentColor = contentColorFor(background)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(bottom = Defaults.SpaceMedium)
            ) {
                content()
            }
        }
    }
}

/** Large title set above the form of a [FullScreenPanel], centered and standing with it rather than up in a header. */
@Composable
fun FullScreenPanelTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = Defaults.SpaceSmall)
    )
}
'''


def sources_search_first(src):
    m = mask(src)
    calls = [lp for lp in find_calls(m, "PageHeader")
             if re.search(r"\bsearch\s*=\s*search\b", m[lp:match_close(m, lp)])]
    if len(calls) != 1:
        return None
    return add_last_arg(src, m, calls[0], "searchFirst = true", r"\bsearchFirst\s*=")


def _wrap_form_block(src):
    """Wraps the scrolling body and the Add button of AddSourcePanel in one block centered in the
    room under the header, so the form sits together instead of spread from top to bottom."""
    m = mask(src)
    f = one(find_funs(m, "AddSourcePanel"))
    if not f or f.bo is None:
        return None
    hits = list(re.finditer(r"^[ \t]*val\s+scrollState\s*=\s*rememberScrollState\(\)[ \t]*$", m[f.bo:f.bc], re.M))
    if len(hits) != 1:
        return None
    a = f.bo + hits[0].start()
    ind = indent_of(src, a)
    start = line_start(src, a)
    # The comment above the scroll state belongs with it
    while start > 0:
        ps = line_start(src, start - 1)
        if src[ps:start].strip().startswith("//"):
            start = ps
        else:
            break
    ends = []
    for lp in find_calls(m, "Box", a, f.bc):
        rp = match_close(m, lp)
        if rp < 0 or not re.search(r"Modifier\.padding\(\s*horizontal\s*=\s*Defaults\.SpaceLarge\s*\)", m[lp:rp]):
            continue
        t = re.match(r"\s*\{", m[rp + 1:])
        if not t:
            continue
        bo = rp + t.end()
        bc = match_close(m, bo)
        if bc > 0 and "ButtonRow(" in m[bo:bc]:
            ends.append(bc)
    if len(ends) != 1:
        return None
    end = line_end(src, ends[0])
    if src[ends[0] + 1:end].strip():
        return None
    block = src[start:end]
    wrapped = (ind + "Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {\n"
               + ind + "    Column(modifier = Modifier.fillMaxWidth()) {\n"
               + reindent(block, "        ") + "\n"
               + ind + "    }\n"
               + ind + "}")
    return src[:start] + wrapped + src[end:]


def add_panel_full(src):
    m = mask(src)
    f = one(find_funs(m, "AddSourcePanel"))
    if not f or f.bo is None:
        return None
    body = m[f.bo:f.bc]
    if "FullScreenPanelTitle" in body:
        return src
    steps = []
    # Full screen rather than a sheet docked under the list
    if re.search(r"\bDockedPanel\(", body):
        steps.append((r"\bDockedPanel\(", "FullScreenPanel("))
    if re.search(r"\bColumn\(\s*modifier\s*=\s*Modifier\.padding\(bottom\s*=\s*Defaults\.SpaceSmall\)\s*\)", body):
        steps.append((r"\bColumn\(\s*modifier\s*=\s*Modifier\.padding\(bottom\s*=\s*Defaults\.SpaceSmall\)\s*\)",
                      "Column(modifier = Modifier.fillMaxSize())"))
    # An earlier run centered the scrolling body by itself, which left a gap under the header
    if re.search(r"\.weight\(1f\)", body):
        steps.append((r"\.weight\(1f\)", ".weight(1f, fill = false)"))
    if re.search(r"Alignment\.CenterVertically\)", body):
        steps.append((r"Arrangement\.spacedBy\(Defaults\.SpaceMedium,\s*Alignment\.CenterVertically\)",
                      "Arrangement.spacedBy(Defaults.SpaceMedium)"))
    steps += [
        # The title moves into the form, leaving only the icons up top
        (r"\btitle\s*=\s*\{\s*PanelTitle\(\s*text\s*=\s*stringResource\(R\.string\.sources_dialog_add_source\)\s*\)\s*\}",
         "title = {}"),
        (r"^([ \t]*)PendingSources\(",
         "\\1FullScreenPanelTitle(text = stringResource(R.string.sources_dialog_add_source))\n\\1PendingSources("),
    ]
    out = _replace_in_fun(src, "AddSourcePanel", steps)
    if out is None:
        return None
    return _wrap_form_block(out)


LIST_OPTIONS_MENU = r'''package @@PKG@@

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/**
 * The header buttons of a list that sorts and filters, in place of the panel [ListOptionsPanel]
 * docks over the list: a button for each of [sections], opening the options of that section in a
 * dropdown under it, the one in effect checked, in alphabetical order. Picking an option applies
 * it and closes the menu. A section past the first is the filter, which marks its button while it
 * narrows the list, as an order is kept for good and would never stop showing.
 */
@Composable
fun ListOptionsMenuButtons(
    sections: List<ListOptionSection<*>>,
    modifier: Modifier = Modifier
) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(Defaults.SpaceSmall)) {
        sections.forEachIndexed { index, section ->
            ListOptionsMenuButton(section = section, marked = index > 0 && section.isChanged)
        }
    }
}

@Composable
private fun <T> ListOptionsMenuButton(
    section: ListOptionSection<T>,
    marked: Boolean
) {
    var expanded by remember { mutableStateOf(false) }
    // Keeps showing the option the menu opened on until it is gone, as the sort menus do
    val shownCurrent = rememberWhileVisible(expanded, section.current)
    Box {
        TitleAction(
            icon = section.icon,
            contentDescription = stringResource(section.titleRes),
            onClick = { expanded = true },
            style = TitleActionStyle.Toggle,
            active = expanded,
            marked = marked
        )
        AppDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            section.options.sortedBy { it.title.lowercase() }.forEach { option ->
                AppDropdownMenuItem(
                    text = option.title,
                    onClick = {
                        section.onSelect(option.value)
                        expanded = false
                    },
                    selected = option.value == shownCurrent
                )
            }
        }
    }
}
'''


def sources_sort_menu(src):
    """Header sort button opens a dropdown (sort and filter) instead of the docked options panel."""
    m = mask(src)
    f = one(find_funs(m, "SourcesPageContent"))
    if not f or f.bo is None:
        return None
    if "ListOptionsMenuButton" in m[f.bo:f.bc]:
        return src
    calls = find_calls(m, "ListOptionsButton", f.bo, f.bc)
    if len(calls) != 1:
        return None
    lp = calls[0]
    rp = match_close(m, lp)
    body = m[lp:rp]
    if not re.search(r"\bsortRes\s*=\s*sourceSortMode\.labelRes", body):
        return None
    start = lp - len("ListOptionsButton")
    new = "ListOptionsMenuButtons(sections = listOptions)"
    return src[:start] + new + src[rp + 1:]


def sources_drop_options_panel(src):
    m = mask(src)
    f = one(find_funs(m, "SourcesPageContent"))
    if not f or f.bo is None:
        return None
    calls = find_calls(m, "ListOptionsPanel", f.bo, f.bc)
    if not calls:
        return src
    if len(calls) != 1:
        return None
    lp = calls[0]
    rp = match_close(m, lp)
    start = lp - len("ListOptionsPanel")
    ls = line_start(src, start)
    if src[ls:start].strip():
        return None
    le = line_end(src, rp)
    if src[rp + 1:le].strip():
        return None
    return src[:ls] + src[le + 1:]


def sources_sort_dropdown(src):
    out = sources_sort_menu(src)
    if out is None:
        return None
    return sources_drop_options_panel(out)
