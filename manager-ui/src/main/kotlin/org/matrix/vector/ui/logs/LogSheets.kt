package org.matrix.vector.ui.logs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.matrix.vector.ui.LocalDialogLocalizer
import org.matrix.vector.ui.ToggleRow
import org.matrix.vector.ui.R
import org.matrix.vector.ui.sheetRowColors
import org.matrix.vector.ui.theme.Mono



/**
 * Everything about the log that is a setting rather than a filter.
 *
 * A half sheet, matching the filter sheet next to it, because these are the same kind of thing:
 * something you open, change, and dismiss. Rows the host cannot back are simply absent.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogSettingsSheet(
    viewModel: LogsViewModel,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onReset: () -> Unit,
) {
    val enabled by viewModel.verboseEnabled.collectAsStateWithLifecycle()
    val enforced by viewModel.verboseEnforced.collectAsStateWithLifecycle()
    val inlineTraces by viewModel.tracesInline.collectAsStateWithLifecycle()
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    val resetKind = viewModel.resetKind

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        LocalDialogLocalizer.current {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                Text(
                    stringResource(R.string.logs_settings),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
                )

                if (viewModel.canConfigureVerbose) {
                    ListItem(
                        // Never disabled. A host that overrides the setting is a reason to *say so*,
                        // not a reason to take the control away.
                        modifier = Modifier.clickable { viewModel.setVerbose(!enabled) },
                        supportingContent = {
                            Column {
                                Text(
                                    stringResource(R.string.logs_verbose_summary),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (enforced) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        stringResource(R.string.logs_verbose_enforced),
                                        color = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                            }
                        },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.Visibility,
                                contentDescription = null,
                                // The point of this row is a warning, so it is coloured like one.
                                tint = MaterialTheme.colorScheme.tertiary,
                            )
                        },
                        trailingContent = {
                            Switch(checked = enabled, onCheckedChange = { viewModel.setVerbose(it) })
                        },
                        colors = sheetRowColors,
                    ) { Text(stringResource(R.string.logs_verbose_switch)) }
                }

                ToggleRow(
                    title = stringResource(R.string.logs_traces_inline),
                    icon = Icons.AutoMirrored.Rounded.Notes,
                    checked = inlineTraces,
                    onCheckedChange = { viewModel.setTracesInline(it) },
                    subtitle = stringResource(R.string.logs_traces_inline_summary),
                )

                if (viewModel.canSaveArchive || resetKind != null) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                }

                if (viewModel.canSaveArchive) {
                    ListItem(
                        modifier = Modifier.clickable(onClick = onSave),
                        supportingContent = { Text(stringResource(R.string.logs_save_summary)) },
                        leadingContent = { Icon(Icons.Rounded.Save, contentDescription = null) },
                        colors = sheetRowColors,
                    ) { Text(stringResource(R.string.logs_save)) }
                }

                if (resetKind != null) {
                    val copy = resetCopy(resetKind)
                    ListItem(
                        modifier = Modifier.clickable(onClick = onReset),
                        supportingContent = { Text(stringResource(copy.summary)) },
                        leadingContent = {
                            Icon(
                                copy.icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                            )
                        },
                        colors = sheetRowColors,
                    ) { Text(stringResource(copy.label)) }
                }
            }
        }
    }
}

/** Levels and tags the file actually contains, with their counts. Never a hardcoded list. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogFilterSheet(
    state: LogPaneState,
    onDismiss: () -> Unit,
    onToggleLevel: (LogLevel) -> Unit,
    onToggleWriter: (Int) -> Unit,
    writerLabel: (Int) -> String,
    onToggleTag: (String) -> Unit,
    onClear: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        LocalDialogLocalizer.current {
            Column(
                Modifier.verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.logs_filter_levels),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    TextButton(onClick = onClear) {
                        Text(stringResource(R.string.logs_filter_clear))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LogLevel.selectable.forEach { level ->
                        val count = state.facets?.levels?.get(level) ?: 0
                        FilterChip(
                            selected = level in state.query.levels,
                            onClick = { onToggleLevel(level) },
                            // A chosen level stays clickable even at zero: the other facets can
                            // count it out, and a chip that cannot be pressed cannot be unset.
                            enabled = state.facets == null || count > 0 || level in state.query.levels,
                            label = { Text(level.char.toString(), style = Mono) },
                        )
                    }
                }

                // Whoever wrote the line, where the host can say. Chips like the levels rather than
                // a single choice like the tags: reading two applications against each other is the
                // ordinary case, and each one is switched off the way it was switched on.
                // Counted under the other categories, so this lists what the rest of the filter
                // leaves available -- with one exception: a chosen chip stays whatever its count,
                // since a filter the reader set has to remain visible to be unset.
                val writers =
                    state.facets?.writers.orEmpty().filter {
                        it.count > 0 || it.uid in state.query.uids
                    }
                if (writers.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    Text(
                        stringResource(R.string.logs_filter_writers),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        writers.forEach { writer ->
                            FilterChip(
                                selected = writer.uid in state.query.uids,
                                onClick = { onToggleWriter(writer.uid) },
                                label = {
                                    // The count is the half that must survive a long name, so the
                                    // name is what gives way: a chip is one line tall and a wrapped
                                    // label would push the number out of it.
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            writerLabel(writer.uid),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(writer.count.toString(), style = Mono)
                                    }
                                },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                Text(
                    stringResource(R.string.logs_filter_tags),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(8.dp))
                val facets = state.facets
                if (facets == null) {
                    Text(
                        stringResource(R.string.logs_filter_scanning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val tags = facets.tags.filter { it.second > 0 || it.first in state.query.tags }
                    if (tags.isEmpty()) {
                        // The rest of the filter can leave no tag at all, and a fixed-height list
                        // would answer that with 280dp of nothing.
                        Text(
                            stringResource(R.string.logs_filter_none),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    LazyColumn(modifier = Modifier.height(if (tags.isEmpty()) 0.dp else 280.dp)) {
                        items(tags, key = { it.first }) { (tag, count) ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilterChip(
                                    selected = tag in state.query.tags,
                                    onClick = { onToggleTag(tag) },
                                    label = { Text(tag, style = Mono) },
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    count.toString(),
                                    style = Mono,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The copy and icon for a reset row/dialog, chosen by which reset the host offers. */
internal class ResetCopy(
    val label: Int,
    val summary: Int,
    val title: Int,
    val body: Int,
    val confirm: Int,
    val done: Int,
    val unreachable: Int,
    val icon: ImageVector,
)

internal fun resetCopy(kind: LogResetKind): ResetCopy =
    when (kind) {
        LogResetKind.ROTATE ->
            ResetCopy(
                label = R.string.logs_rotate,
                summary = R.string.logs_rotate_summary,
                title = R.string.logs_rotate_title,
                body = R.string.logs_rotate_body,
                confirm = R.string.logs_rotate_confirm,
                done = R.string.logs_rotate_done,
                unreachable = R.string.logs_rotate_unreachable,
                icon = Icons.Rounded.RestartAlt,
            )
        LogResetKind.CLEAR ->
            ResetCopy(
                label = R.string.logs_clear,
                summary = R.string.logs_clear_summary,
                title = R.string.logs_clear_title,
                body = R.string.logs_clear_body,
                confirm = R.string.logs_clear_confirm,
                done = R.string.logs_clear_done,
                unreachable = R.string.logs_clear_unreachable,
                icon = Icons.Rounded.DeleteSweep,
            )
    }
