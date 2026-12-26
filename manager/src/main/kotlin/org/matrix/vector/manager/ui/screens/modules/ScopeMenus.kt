package org.matrix.vector.manager.ui.screens.modules

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.RemoveDone
import androidx.compose.material.icons.rounded.SettingsBackupRestore
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.ui.graphics.vector.ImageVector
import org.matrix.vector.ui.ChoiceRow
import org.matrix.vector.ui.SheetAction
import org.matrix.vector.ui.SheetHeading
import org.matrix.vector.ui.ToggleRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.matrix.vector.manager.ui.theme.LocalizedOverlay
import org.matrix.vector.manager.R
import org.matrix.vector.ui.show



/**
 * Everything that changes the *selection*, in the search field's trailing slot.
 *
 * A sheet rather than a dropdown, as elsewhere in the app: these entries are sentences, not words.
 * "Sélectionner tout ce qui est affiché" does not fit the width a menu gives itself, so in French
 * every second row wraps and the menu reads as a paragraph. A sheet has the full width, and it can
 * carry the leading icons that tell an action from a setting.
 */
@Composable
internal fun ScopeSelectMenu(
    hasRecommended: Boolean,
    includeNewApps: Boolean,
    /**
     * Whether the device has more than one user — the only case where the switch needs to say
     * whose apps it means. On a single-user device that distinction is one the reader cannot act
     * on, so the shorter sentence stays, as the framework row above does.
     */
    multipleUsers: Boolean,
    onUseRecommended: () -> Unit,
    onSelectAll: () -> Unit,
    onSelectNone: () -> Unit,
    onIncludeNewApps: (Boolean) -> Unit,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(
            Icons.Rounded.Checklist,
            contentDescription = stringResource(R.string.scope_select),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (open) {
        ScopeSheet(
            stringResource(R.string.scope_select),
            Icons.Rounded.Checklist,
            { open = false },
        ) {
            if (hasRecommended) {
                SheetAction(
                    title = stringResource(R.string.scope_use_recommended),
                    icon = Icons.Rounded.AutoAwesome,
                    onClick = {
                        onUseRecommended()
                        open = false
                    },
                )
            }
            SheetAction(
                title = stringResource(R.string.scope_select_visible),
                icon = Icons.Rounded.DoneAll,
                onClick = {
                    onSelectAll()
                    open = false
                },
            )
            SheetAction(
                title = stringResource(R.string.scope_clear_visible),
                icon = Icons.Rounded.RemoveDone,
                onClick = {
                    onSelectNone()
                    open = false
                },
            )
            // The one entry in this sheet that changes the *future* of the scope rather than its
            // present, so its label says exactly that and not something narrower.
            ToggleRow(
                title = stringResource(R.string.scope_include_new_apps),
                subtitle =
                    stringResource(
                        if (multipleUsers) R.string.scope_include_new_apps_summary_user
                        else R.string.scope_include_new_apps_summary
                    ),
                icon = Icons.AutoMirrored.Rounded.PlaylistAdd,
                checked = includeNewApps,
                onCheckedChange = onIncludeNewApps,
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // This module's scope alone, separate from the whole-list backup on the module
            // screen — useful when moving one module's configuration between devices.
            SheetAction(
                title = stringResource(R.string.scope_backup),
                icon = Icons.Rounded.SaveAlt,
                onClick = {
                    onBackup()
                    open = false
                },
            )
            SheetAction(
                title = stringResource(R.string.scope_restore),
                icon = Icons.Rounded.SettingsBackupRestore,
                onClick = {
                    onRestore()
                    open = false
                },
            )
        }
    }
}

/**
 * What the list *contains*.
 *
 * All three were in the legacy manager and all three earn their place: system apps are usually
 * noise but occasionally the target, games are bulk, and other modules are installed apps that are
 * rarely what you are hooking.
 *
 * Chips rather than rows: these are short, all of one kind, and several are on at once — which a
 * column of ticks states less clearly than a row of filled chips.
 */
@Composable
internal fun ScopeFilterMenu(
    showSystem: Boolean,
    showGames: Boolean,
    showModules: Boolean,
    hasRecommended: Boolean,
    recommendedOnly: Boolean,
    onToggleRecommendedOnly: () -> Unit,
    locked: Boolean,
    onLockedClick: () -> Unit,
    onToggleSystem: () -> Unit,
    onToggleGames: () -> Unit,
    onToggleModules: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    // Anything other than the defaults must not be silent — and "other than the defaults" is the
    // point, because the defaults themselves hide system apps and other modules. Asking whether
    // anything is hidden would light the mark on a device nobody had touched, which says nothing.
    // It matters because these choices survive the visit: returning to a list filtered the way you
    // left it a week ago is exactly when you need telling.
    val filtering =
        !locked &&
            (showSystem != ScopeViewModel.DEFAULT_SHOW_SYSTEM ||
                showGames != ScopeViewModel.DEFAULT_SHOW_GAMES ||
                showModules != ScopeViewModel.DEFAULT_SHOW_MODULES ||
                recommendedOnly)

    // Under a static scope the list is already exactly the module's own fixed set, so there is
    // nothing to filter. The control stays present but visibly dead, and says why when pressed —
    // removing it entirely would just raise the same question silently.
    IconButton(onClick = { if (locked) onLockedClick() else open = true }) {
        BadgedBox(badge = { if (filtering) Badge(modifier = Modifier.size(6.dp)) }) {
            Icon(
                Icons.Rounded.FilterList,
                contentDescription = stringResource(R.string.modules_filter),
                tint =
                    when {
                        locked -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                        filtering -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
        }
    }
    if (open) {
        ScopeSheet(
            stringResource(R.string.modules_filter),
            Icons.Rounded.FilterList,
            { open = false },
        ) {
            if (hasRecommended) {
                // The static-scope view, on request. Offered only when the module has actually
                // asked for something — otherwise it would narrow the list to nothing.
                ChoiceRow {
                    FilterChip(
                        selected = recommendedOnly,
                        onClick = { onToggleRecommendedOnly() },
                        label = { Text(stringResource(R.string.scope_recommended_only)) },
                    )
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
            }
            // Off while the module's own request is what the list is answering. That question has
            // one answer — what it asked for, and what it has been given — and these three can
            // only subtract from it: Chrome is a system app, so a module asking for Chrome would
            // show an empty list to anyone who had not also turned system apps on. Greyed rather
            // than hidden, so the reader can see the settings are still there and why they are not
            // in play.
            ChoiceRow {
                FilterChip(
                    selected = showSystem,
                    enabled = !recommendedOnly,
                    onClick = { onToggleSystem() },
                    label = { Text(stringResource(R.string.scope_system_apps)) },
                )
                FilterChip(
                    selected = showGames,
                    enabled = !recommendedOnly,
                    onClick = { onToggleGames() },
                    label = { Text(stringResource(R.string.scope_games)) },
                )
                FilterChip(
                    selected = showModules,
                    enabled = !recommendedOnly,
                    onClick = { onToggleModules() },
                    label = { Text(stringResource(R.string.scope_modules)) },
                )
            }
        }
    }
}

/** What order it is in: every [ScopeSort], and a reverse toggle over whichever is chosen. */
@Composable
internal fun ScopeSortMenu(
    sort: ScopeSort,
    reversed: Boolean,
    onSort: (ScopeSort) -> Unit,
    onReverse: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(
            Icons.AutoMirrored.Rounded.Sort,
            contentDescription = stringResource(R.string.scope_sort),
            tint =
                if (sort != ScopeSort.Relevance || reversed) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (open) {
        ScopeSheet(
            stringResource(R.string.scope_sort),
            Icons.AutoMirrored.Rounded.Sort,
            { open = false },
        ) {
            ChoiceRow {
                ScopeSort.entries.forEach { option ->
                    FilterChip(
                        selected = option == sort,
                        onClick = { onSort(option) },
                        label = { Text(stringResource(option.labelRes())) },
                    )
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            ToggleRow(
                title = stringResource(R.string.scope_sort_reverse),
                icon = Icons.Rounded.SwapVert,
                checked = reversed,
                onCheckedChange = { onReverse() },
            )
        }
    }
}

/** The shell all three of this screen's sheets share, so they cannot drift apart. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScopeSheet(
    title: String,
    icon: ImageVector,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        LocalizedOverlay {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                SheetHeading(title, icon)
                content()
            }
        }
    }
}


/**
 * Why the list is empty, which the list itself can never say.
 *
 * Search and the two filter sheets sit directly above, and any of them can narrow this to nothing —
 * so an empty area under them reads as a screen that failed rather than as a question that was
 * asked and answered.
 */
@Composable
internal fun ScopeEmptyState() {
    Box(modifier = Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Rounded.Search,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.scope_no_match),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}
