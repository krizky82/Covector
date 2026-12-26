package org.matrix.vector.ui.logs

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.InputChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.viewmodel.compose.viewModel
import org.matrix.vector.ui.SearchField
import org.matrix.vector.ui.R
import org.matrix.vector.ui.theme.Mono



/** The log search field, as the header's third row: query, source and filters together. */
@Composable
internal fun LogSearch(
    tab: LogTab,
    state: LogPaneState,
    viewModel: LogsViewModel,
    onSelectTab: (LogTab) -> Unit,
    showSourceToggle: Boolean,
) {
    var filterOpen by remember { mutableStateOf(false) }
    SearchField(
        query = state.query.text,
        onQueryChange = { viewModel.setQuery(tab, it) },
        placeholder = stringResource(R.string.logs_search_hint),
        trailing = {
            if (showSourceToggle) LogSourceToggle(tab = tab, onSelect = onSelectTab)
            IconButton(
                onClick = {
                    filterOpen = true
                    viewModel.loadFacets(tab)
                }
            ) {
                Icon(
                    Icons.Rounded.FilterList,
                    contentDescription = stringResource(R.string.logs_filter),
                    tint =
                        if (
                            state.query.levels.isNotEmpty() ||
                                state.query.uids.isNotEmpty() ||
                                state.query.tags.isNotEmpty()
                        )
                            MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
    if (filterOpen) {
        LogFilterSheet(
            state = state,
            onDismiss = { filterOpen = false },
            onToggleLevel = { viewModel.toggleLevel(tab, it) },
            onToggleWriter = { viewModel.toggleWriter(tab, it) },
            writerLabel = { state.writerNames[it] ?: it.toString() },
            onToggleTag = { viewModel.toggleTag(tab, it) },
            onClear = { viewModel.clearFilter(tab) },
        )
    }
}

/**
 * Which log is being read, as one button.
 *
 * The verbose log is not a different subject, it is the same one with the framework's own lines
 * left in — module logs plus everything underneath them. So this is a detail control, not a choice
 * between two places: unfold for more, fold for less, in one icon rather than a two-segment control
 * spending half the search field on a decision that does not need making.
 */
@Composable
internal fun LogSourceToggle(tab: LogTab, onSelect: (LogTab) -> Unit) {
    val verbose = tab == LogTab.VERBOSE
    IconButton(onClick = { onSelect(if (verbose) LogTab.MODULES else LogTab.VERBOSE) }) {
        Icon(
            if (verbose) Icons.Rounded.UnfoldLess else Icons.Rounded.UnfoldMore,
            contentDescription =
                stringResource(
                    if (verbose) R.string.logs_source_less else R.string.logs_source_more
                ),
            tint =
                if (verbose) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * What the log is currently narrowed to, as chips that undo themselves.
 *
 * A filter that is only visible inside the sheet that set it is a filter people forget they applied
 * and then read a log that is quietly missing most of its lines. Stating the tag here is also what
 * lets every row stop repeating it.
 */
@Composable
internal fun ActiveFilterRow(
    state: LogPaneState,
    onClearTag: (String) -> Unit,
    onClearLevel: (LogLevel) -> Unit,
    onClearWriter: (Int) -> Unit,
    writerLabel: (Int) -> String,
) {
    if (state.query.tags.isEmpty() && state.query.levels.isEmpty() && state.query.uids.isEmpty()) return

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        state.query.tags.sorted().forEach { tag ->
            InputChip(
                selected = true,
                onClick = { onClearTag(tag) },
                label = { Text(tag, style = Mono, maxLines = 1) },
                avatar = {
                    Icon(
                        Icons.AutoMirrored.Rounded.Label,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                trailingIcon = {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.logs_filter_clear_tag),
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
        // Its own avatar, not the tag's: these chips sit side by side and say different things, so
        // wearing the same mark would leave the row reading as a list of tags, one of which is an
        // application.
        state.query.uids.sorted().forEach { uid ->
            val label = writerLabel(uid)
            InputChip(
                selected = true,
                onClick = { onClearWriter(uid) },
                label = { Text(label, maxLines = 1) },
                avatar = {
                    Icon(
                        Icons.Rounded.Apps,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                trailingIcon = {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.logs_filter_clear_writer),
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
        state.query.levels.sortedBy { it.ordinal }.forEach { level ->
            InputChip(
                selected = true,
                onClick = { onClearLevel(level) },
                label = { Text(level.name, style = MaterialTheme.typography.labelMedium) },
                trailingIcon = {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
    }
}

/**
 * Drag the title block sideways to move between rotated parts.
 *
 * The chevrons beside the counter are the discoverable way to do it; this is the fast one, and it
 * goes on the header rather than on the log because nothing else in the header wants a horizontal
 * drag. Dragging leftwards moves to the newer part, the way a carousel does.
 */
@Composable
internal fun Modifier.partSwipe(state: LogPaneState, onSelectPart: (Int) -> Unit): Modifier {
    if (state.parts.size < 2) return this
    val threshold = with(LocalDensity.current) { 72.dp.toPx() }
    var travelled by remember(state.partIndex) { mutableFloatStateOf(0f) }
    // Dragging leftwards moves forward the way a carousel does — which in a right-to-left language
    // means dragging *rightwards*. The sign, not the thresholds, is what has to flip.
    val forward = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f

    val scroll = rememberScrollableState { delta ->
        travelled += delta * forward
        when {
            travelled <= -threshold && state.partIndex < state.parts.lastIndex -> {
                onSelectPart(state.partIndex + 1)
                travelled = 0f
            }
            travelled >= threshold && state.partIndex > 0 -> {
                onSelectPart(state.partIndex - 1)
                travelled = 0f
            }
        }
        delta
    }
    return this.scrollable(scroll, Orientation.Horizontal)
}

/**
 * Which lines are on screen, and which rotated part they come from.
 *
 * This line is the only place that says where you are in the file, so it is also where you move
 * between files. The chevrons carry that: they say how many parts there are and which one is up.
 *
 * The range follows the **viewport**, not the loaded window. "Which lines am I looking at" is what
 * a line counter is read to answer; the window's bounds answer a question about paging.
 */
@Composable
internal fun WindowCounter(state: LogPaneState, onSelectPart: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val text =
        when {
            state.status is LogStatus.Ready || state.status is LogStatus.Scanning ->
                if (state.filtered)
                    pluralStringResource(
                        R.plurals.logs_matches,
                        state.visibleLines,
                        state.visibleLines,
                    )
                else
                    stringResource(
                        R.string.logs_window,
                        state.visibleFirst.coerceAtLeast(1),
                        state.visibleLast.coerceAtLeast(state.visibleFirst),
                        state.totalLines,
                    )
            state.status is LogStatus.Loading -> stringResource(R.string.logs_loading)
            else -> null
        }

    val parts = state.parts.size
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (parts > 1) {
            // Older is to the left, the way earlier is to the left of later everywhere else.
            PartStep(
                icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                descriptionRes = R.string.logs_part_older,
                enabled = state.partIndex > 0,
                onClick = { onSelectPart(state.partIndex - 1) },
            )
        }
        if (text != null) {
            Text(
                text =
                    if (parts > 1)
                        "$text  ·  " + stringResource(R.string.logs_part, state.partIndex + 1, parts)
                    else text,
                style = Mono,
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }
        if (parts > 1) {
            PartStep(
                icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                descriptionRes = R.string.logs_part_newer,
                enabled = state.partIndex < parts - 1,
                onClick = { onSelectPart(state.partIndex + 1) },
            )
        }
    }
}

/** One step between parts. Dimmed rather than removed at an end, so the row never reflows. */
@Composable
internal fun PartStep(
    icon: ImageVector,
    descriptionRes: Int,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(28.dp)) {
        Icon(
            icon,
            contentDescription = stringResource(descriptionRes),
            modifier = Modifier.size(20.dp),
            tint =
                if (enabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
        )
    }
}

/**
 * The nothing-to-show states — unreachable source, no log file, empty file, no matches, read
 * failure — each with its own icon and sentence.
 *
 * Rendered here rather than as a line pushed into the log list, so that "the source is down" cannot
 * arrive looking like a line the source wrote.
 */
@Composable
internal fun LogEmptyState(icon: ImageVector, title: String, body: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
