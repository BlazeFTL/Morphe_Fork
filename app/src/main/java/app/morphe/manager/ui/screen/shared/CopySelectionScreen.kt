/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.screen.shared

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.morphe.manager.R
import app.morphe.manager.domain.selection.CopySelectionCandidate
import app.morphe.manager.domain.selection.CopyTarget
import app.morphe.manager.domain.selection.SelectionCopy
import app.morphe.manager.ui.viewmodel.CopySelectionViewModel
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.rounded.*
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * Page of the selections of other apps and sources that the one in [target] can be copied from, with
 * how much of each it would take.
 *
 * @param onCopy Given what the one picked brings along.
 */
@Composable
fun CopySelectionScreen(
    target: CopyTarget,
    onCopy: (SelectionCopy) -> Unit,
    onBack: () -> Unit,
    viewModel: CopySelectionViewModel = koinViewModel { parametersOf(target) }
) {
    val candidates by viewModel.candidates.collectAsStateWithLifecycle()
    // Nothing to narrow down with a single entry
    val isSearchable = candidates.orEmpty().size >= 2
    val search = rememberSearchFieldState(searchable = isSearchable)
    val shown = remember(candidates, search.query) { candidates.orEmpty().filter { it.matches(search.query) } }

    PageScaffold(
        header = {
            PageHeader(
                title = target.appName,
                subtitle = stringResource(R.string.selection_panel_copy_into, target.sourceName),
                onBack = onBack,
                search = search,
                searchLabel = stringResource(R.string.search),
                searchEnabled = isSearchable
            )
        },
        accentColor = rememberAppColor(target.packageName)
    ) {
        // Selections left out of the list for having nothing in common would read as lost
        val scope = stringResource(R.string.copy_selection_description)
        PageBody(loading = candidates == null) {
            if (candidates.isNullOrEmpty()) {
                PageCenter {
                    EmptyState(
                        message = stringResource(R.string.copy_selection_empty),
                        icon = MaterialSymbols.Rounded.Content_copy,
                        subtitle = scope
                    )
                }
                return@PageBody
            }
            PageLazyList(
                query = search.query,
                verticalArrangement = Arrangement.spacedBy(CompactCardSpacing),
                empty = if (shown.isEmpty()) { { NoSearchResults() } } else null
            ) {
                items(shown, key = { "${it.packageName}:${it.bundleUid}:${it.setUid}" }) { candidate ->
                    CandidateCard(
                        candidate = candidate,
                        onClick = { viewModel.pick(candidate, onCopy) },
                        modifier = Modifier.animatedListItem(this)
                    )
                }
                if (shown.isNotEmpty()) item(key = "footer") { Footnote(scope) }
            }
        }
    }
}

/** One selection to copy: the app it is made for, its set and source, and how much of it can be taken over. */
@Composable
private fun CandidateCard(candidate: CopySelectionCandidate, onClick: () -> Unit, modifier: Modifier = Modifier) {
    CompactListCard(onClick = onClick, modifier = modifier) {
        AppIcon(
            packageName = candidate.packageName,
            contentDescription = null,
            modifier = Modifier.size(CompactCardIconSize)
        )
        CardHeadingText(
            name = candidate.packageDisplayName,
            description = listOfNotNull(candidate.setName, candidate.bundleName).joinToString(" · "),
            modifier = Modifier.weight(1f)
        )
        Text(
            text = stringResource(
                R.string.copy_selection_available_format,
                candidate.applicableCount.toString(),
                candidate.sourceCount.toString()
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
            // Breaks into lines at a large font rather than taking the room of the name
            modifier = Modifier.widthIn(max = 120.dp)
        )
    }
}
