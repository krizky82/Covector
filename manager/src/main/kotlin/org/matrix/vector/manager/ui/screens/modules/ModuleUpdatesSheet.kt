package org.matrix.vector.manager.ui.screens.modules

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.foundation.clickable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.matrix.vector.manager.ui.theme.LocalizedOverlay
import android.text.format.Formatter
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.ArrowCircleUp
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import org.matrix.vector.ui.store.ReleaseAsset
import org.matrix.vector.ui.store.RepoVersion
import org.matrix.vector.ui.store.StoreEntry
import org.matrix.vector.manager.data.repository.ModuleUpdateQueue
import org.matrix.vector.ui.SheetHeading
import org.matrix.vector.ui.sheetRowColors
import org.matrix.vector.ui.store.StoreChannel
import org.matrix.vector.ui.store.releasesOn
import org.matrix.vector.manager.R
import androidx.compose.ui.platform.LocalContext



/**
 * The one line in the panel that says how many modules are behind, and how the run is going.
 *
 * A line under the header rather than a badge on a tab or a banner over the list. The panel's own
 * first sentence is already "3 of 11 active"; "4 can be updated" is the same kind of fact about the
 * same set, and it reads as the second half of that sentence rather than as an interruption.
 *
 * It is absent when there is nothing to update. A row that says "everything is current" is a row
 * that has to be read to learn nothing, on every visit, forever.
 *
 * During a run it stops being a button and becomes the report: which module, how far through. That
 * is why it is here and not inside the sheet — updating four modules takes longer than anyone will
 * hold a sheet open, so the progress has to live somewhere they will actually be.
 */
@Composable
internal fun UpdateLine(
    updates: Int,
    queue: ModuleUpdateQueue.State,
    onOpen: () -> Unit,
    onAcknowledge: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val running = queue.running
    val settled = !running && queue.total > 0
    if (!running && !settled && updates == 0) return

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.primary.copy(alpha = 0.09f))
                .clickable(onClick = if (settled) onAcknowledge else onOpen)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector =
                when {
                    settled && queue.failed.isNotEmpty() -> Icons.Rounded.ErrorOutline
                    settled -> Icons.Rounded.CheckCircle
                    else -> Icons.Rounded.ArrowCircleUp
                },
            contentDescription = null,
            tint = if (settled && queue.failed.isNotEmpty()) colors.error else colors.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text =
                when {
                    running ->
                        stringResource(
                            R.string.modules_updating,
                            queue.current?.title ?: "",
                            queue.finished + 1,
                            queue.total,
                        )
                    settled && queue.failed.isNotEmpty() ->
                        pluralStringResource(
                            R.plurals.modules_update_failed,
                            queue.failed.size,
                            queue.failed.size,
                        )
                    settled ->
                        pluralStringResource(
                            R.plurals.modules_updated,
                            queue.done.size,
                            queue.done.size,
                        )
                    else -> pluralStringResource(R.plurals.modules_updates, updates, updates)
                },
            style = MaterialTheme.typography.bodyMedium,
            color = if (settled && queue.failed.isNotEmpty()) colors.error else colors.primary,
        )
    }
}

/**
 * Which of the modules that are behind to bring forward.
 *
 * Checkboxes rather than a single "update everything" button, because these are other people's
 * APKs going onto someone's phone: the reader gets to see the list and say which. Everything that
 * can be installed in one step is ticked to begin with, since that is what someone opening this
 * usually means.
 *
 * Modules whose updates were silenced are listed too, below the rest and unticked. They are
 * genuinely out of date, and this is the one screen where saying so is useful rather than nagging
 * — it is also the only way to find what you muted six months ago without going through the store
 * one module at a time.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModuleUpdatesSheet(
    entries: Map<String, StoreEntry>,
    upgradable: Set<String>,
    mutedUpgradable: Set<String>,
    channel: StoreChannel,
    onStart: (List<ModuleUpdateQueue.Item>) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current

    // One APK is installable from here; several is a choice this sheet has no room to make, so
    // those keep their row, uncheckable, pointing at the store page that does.
    data class Row(
        val entry: StoreEntry,
        val release: RepoVersion?,
        val asset: ReleaseAsset?,
        val muted: Boolean,
    )

    val rows =
        remember(entries, upgradable, mutedUpgradable, channel) {
            (upgradable + mutedUpgradable).mapNotNull { name ->
                val entry = entries[name] ?: return@mapNotNull null
                val release = entry.module.releasesOn(channel).firstOrNull()
                val apks = release?.releaseAssets.orEmpty().filter { it.isApk }
                Row(entry, release?.version, apks.singleOrNull(), name in mutedUpgradable)
            }
                .sortedWith(compareBy({ it.muted }, { it.entry.module.title.lowercase() }))
        }

    var chosen by
        remember(rows) {
            mutableStateOf(
                rows.filter { !it.muted && it.asset != null }.map { it.entry.module.name }.toSet()
            )
        }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        LocalizedOverlay {
            Column(Modifier.padding(bottom = 24.dp)) {
                SheetHeading(
                    stringResource(R.string.modules_updates_title),
                    Icons.Rounded.ArrowCircleUp,
                )
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    rows.forEach { row ->
                        val name = row.entry.module.name
                        val selectable = row.asset != null
                        ListItem(
                            // Toggleable rather than clickable, for the same reason the checkbox
                            // takes no callback: the row *is* the tick. A plain clickable is
                            // announced as a button carrying the module's name, saying nothing
                            // about whether it is going to be updated.
                            modifier =
                                Modifier.toggleable(
                                    value = name in chosen,
                                    enabled = selectable,
                                    role = Role.Checkbox,
                                    onValueChange = { checked ->
                                        chosen = if (checked) chosen + name else chosen - name
                                    },
                                ),
                            supportingContent = {
                                Text(
                                    text =
                                        when {
                                            row.asset == null ->
                                                stringResource(R.string.action_update_choose)
                                            // "1.1.1 → 1.1.1" is not a thing to say to anyone.
                                            row.entry.sameVersion ->
                                                stringResource(
                                                    R.string.modules_update_reinstall,
                                                    row.entry.latest?.versionName.orEmpty(),
                                                    Formatter.formatShortFileSize(
                                                        context,
                                                        row.asset.size,
                                                    ),
                                                )
                                            else ->
                                                stringResource(
                                                    R.string.modules_update_versions,
                                                    row.entry.installed?.versionName.orEmpty(),
                                                    row.entry.latest?.versionName.orEmpty(),
                                                    Formatter.formatShortFileSize(
                                                        context,
                                                        row.asset.size,
                                                    ),
                                                )
                                        }
                                )
                            },
                            leadingContent = {
                                Checkbox(
                                    checked = name in chosen,
                                    onCheckedChange = null,
                                    enabled = selectable,
                                )
                            },
                            trailingContent =
                                if (!row.muted) null
                                else {
                                    {
                                        Text(
                                            text = stringResource(R.string.modules_update_ignored),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                },
                            colors = sheetRowColors,
                        ) { Text(row.entry.module.title) }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Button(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    enabled = chosen.isNotEmpty(),
                    onClick = {
                        onStart(
                            rows
                                .filter { it.entry.module.name in chosen && it.asset != null }
                                .map {
                                    ModuleUpdateQueue.Item(
                                        packageName = it.entry.module.name,
                                        title = it.entry.module.title,
                                        asset = it.asset!!,
                                        release = it.release,
                                    )
                                }
                        )
                        onDismiss()
                    },
                ) {
                    Text(stringResource(R.string.modules_update_selected, chosen.size))
                }
            }
        }
    }
}
