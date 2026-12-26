package org.matrix.vector.manager.ui.screens.modules

import org.matrix.vector.ui.REACH_ICON_SIZE
import org.matrix.vector.ui.ModuleRow as SharedModuleRow
import org.matrix.vector.ui.ApiBadge as SharedApiBadge
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.SettingsBackupRestore
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.matrix.vector.manager.ui.theme.LocalizedOverlay
import org.matrix.vector.ipc.IManagerService
import org.matrix.vector.manager.R
import org.matrix.vector.manager.data.model.InstalledModule
import org.matrix.vector.ui.AppIcon
import org.matrix.vector.ui.PanelHeader
import org.matrix.vector.ui.SearchField
import androidx.compose.material3.Surface



/**
 * What the selection can be done to.
 *
 * Laid over the header rather than replacing it, and inset so it reads as a panel that has come
 * forward over the screen rather than a coloured slab bolted to the top of it. The count takes the
 * place the title held, the actions take the place the backup and restore icons held, so the eye
 * does not have to find anything twice.
 *
 * Uninstall is last and in the error colour, and asks before it does anything — it is the only
 * irreversible thing on this screen.
 */
@Composable
internal fun SelectionBar(
    count: Int,
    onClose: () -> Unit,
    onEnable: () -> Unit,
    onDisable: () -> Unit,
    onBackup: () -> Unit,
    onUninstall: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        tonalElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(start = 4.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.modules_selection_clear),
                )
            }
            Text(
                text = pluralStringResource(R.plurals.modules_selected, count, count),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 2.dp),
            )
            SelectionAction(Icons.Rounded.CheckCircle, R.string.modules_batch_enable, onEnable)
            SelectionAction(Icons.Rounded.Block, R.string.modules_batch_disable, onDisable)
            SelectionAction(Icons.Rounded.SaveAlt, R.string.modules_backup, onBackup)
            SelectionAction(
                Icons.Rounded.Delete,
                R.string.action_uninstall,
                onUninstall,
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
internal fun SelectionAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    descriptionRes: Int,
    onClick: () -> Unit,
    tint: Color? = null,
) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
        Icon(
            icon,
            contentDescription = stringResource(descriptionRes),
            tint = tint ?: LocalContentColor.current,
            modifier = Modifier.size(26.dp),
        )
    }
}

/** The module search field, as the header's third row. */
@Composable
internal fun ModulesSearch(
    query: String,
    viewModel: ModulesViewModel,
    filter: ModuleFilter,
    sort: ModuleSort,
) {
    SearchField(
        query = query,
        onQueryChange = viewModel::setQuery,
        placeholder = stringResource(R.string.modules_search_hint),
    ) {
        ModuleFilterButton(
            filter = filter,
            onFilterChange = viewModel::setFilter,
            sort = sort,
            onSortChange = viewModel::setSort,
        )
    }
}

/** The filter menu that lives in the search field's trailing slot. */
@Composable
internal fun ModuleFilterButton(
    filter: ModuleFilter,
    onFilterChange: (ModuleFilter) -> Unit,
    sort: ModuleSort,
    onSortChange: (ModuleSort) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val filtering = filter != ModuleFilter.All || sort != ModuleSort.EnabledFirst

    Box {
        IconButton(onClick = { menuOpen = true }) {
            BadgedBox(
                badge = {
                    // A filter that narrows the list must never be silent — an empty list with
                    // no visible cause reads as "nothing installed".
                    if (filtering) Badge(modifier = Modifier.size(6.dp))
                }
            ) {
                Icon(
                    Icons.Rounded.FilterList,
                    contentDescription = stringResource(R.string.modules_filter),
                    tint =
                        if (filtering) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
LocalizedOverlay {

            ModuleFilter.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(option.labelRes())) },
                    trailingIcon = {
                        if (option == filter) Icon(Icons.Rounded.Check, contentDescription = null)
                    },
                    onClick = {
                        onFilterChange(option)
                        menuOpen = false
                    },
                )
            }
            HorizontalDivider()
            ModuleSort.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(option.labelRes())) },
                    trailingIcon = {
                        if (option == sort) Icon(Icons.Rounded.Check, contentDescription = null)
                    },
                    onClick = {
                        onSortChange(option)
                        menuOpen = false
                    },
                )
            }
        }
}
    }
}

@Composable
internal fun ModulesHeader(
    active: Int,
    total: Int,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
    modifier: Modifier = Modifier,
    titleOverlay: (@Composable () -> Unit)? = null,
    search: @Composable () -> Unit,
) {
    PanelHeader(
        title = stringResource(R.string.nav_modules),
        modifier = modifier,
        titleOverlay = titleOverlay,
        actions = {
            // Both shown rather than hidden behind an overflow. There are exactly two, they are
            // opposites, and a menu holding two items costs a tap to say what a glance could.
            //
            // Deliberately *not* a mirrored pair: at 24dp two mirror images of the same shape read
            // as one shape, and telling them apart means stopping to work out which way the arrow
            // points. Two different pictures instead — a tray to save into, and the platform's own
            // restore glyph — each naming the outcome rather than the mechanism. Nothing here
            // uploads anywhere either; the file goes wherever the document picker is pointed.
            IconButton(onClick = onRestore) {
                Icon(
                    Icons.Rounded.SettingsBackupRestore,
                    contentDescription = stringResource(R.string.modules_restore),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onBackup) {
                Icon(
                    Icons.Rounded.SaveAlt,
                    contentDescription = stringResource(R.string.modules_backup),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        description = {
            if (total > 0) {
                Text(
                    text = stringResource(R.string.modules_active_of, active, total),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        search = search,
    )
}

/**
 * A module, as a row.
 *
 * No card and no tinted background. Three states have to be distinguishable at a glance — running,
 * off, and asking for an API the framework does not provide — and painting the whole row for each
 * would turn the list into stacked blocks of colour fighting the icons and the text. **The
 * module's own name carries the state instead**: the accent colour when it is running, muted when
 * it is off, the error colour when the framework is too old for it.
 *
 * The icon is left exactly as the module ships it. Wrapping it in a coloured well would make every
 * module look like it belonged to Covector rather than to its author.
 *
 * Two columns for the three questions the row answers: what it is (icon, and the API it needs),
 * and what it does (name and description). How it is configured — the version and the reach — is
 * laid over the second column rather than given a third, as the Box below explains.
 */
@Composable
internal fun ModuleRow(
    module: InstalledModule,
    facts: ModuleFacts?,
    hasUpdate: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onIconClick: () -> Unit,
    onLongClick: () -> Unit,
    onOpenStore: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val incompatible = facts?.incompatible == true

    val nameColor by
        animateColorAsState(
            when {
                incompatible -> colors.error
                module.isEnabled -> colors.primary
                else -> colors.onSurfaceVariant
            },
            label = "moduleNameColor",
        )

    val brokenSince = facts?.apiBrokenSince
    val loadFailure = facts?.loadFailure
    // A state the module is in stands in for the description: a load failure first (a module that
    // cannot load is doing nothing, and unsaid that looks like a switch that turned itself off),
    // then an incompatibility, then the quieter caution that the API moved underneath it.
    val note: (@Composable () -> Unit)? =
        if (loadFailure != null) {
            {
                Text(
                    text =
                        stringResource(
                            when (loadFailure) {
                                IManagerService.MODULE_LOAD_UNSUPPORTED_API ->
                                    R.string.modules_load_unsupported_api
                                IManagerService.MODULE_LOAD_NO_APK -> R.string.modules_load_no_apk
                                IManagerService.MODULE_LOAD_UNUSABLE -> R.string.modules_load_unusable
                                else -> R.string.modules_load_unusable
                            }
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }
        } else if (incompatible) {
            {
                Text(
                    text =
                        stringResource(
                            if (module.isLegacy) R.string.modules_incompatible_legacy
                            else R.string.modules_incompatible,
                            module.minVersion,
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }
        } else if (brokenSince != null) {
            {
                Text(
                    text = stringResource(R.string.modules_api_behind, module.apiVersion, brokenSince),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.tertiary,
                )
            }
        } else null

    // Who this module touches, handed to the row as data — the row itself draws it bottom-right. The
    // framework is a scope target with no launcher icon, so it rides in as the leading mark rather
    // than becoming part of a number; an empty, framework-less scope passes nothing and the row
    // reserves no band.
    val scopePreview = facts?.scopePreview.orEmpty()
    SharedModuleRow(
        icon = {
            AppIcon(
                applicationInfo = module.applicationInfo,
                contentDescription = null,
                size = ICON_SIZE,
            )
        },
        name = module.appName,
        versionName = module.versionName,
        description = module.description,
        apiBadge = { ApiBadge(module = module, incompatible = incompatible) },
        nameColor = nameColor,
        hasUpdate = hasUpdate,
        onVersionClick = if (hasUpdate) onOpenStore else null,
        dimmed = !module.isEnabled && !incompatible,
        selected = selected,
        onIconClick = onIconClick,
        onIconLongClick = onLongClick,
        onClick = onClick,
        onLongClick = onLongClick,
        note = note,
        reachLeading =
            if (facts?.scopeFramework == true) {
                {
                    Icon(
                        Icons.Rounded.Android,
                        contentDescription = stringResource(R.string.modules_scope_framework),
                        tint = colors.primary,
                        modifier = Modifier.size(REACH_ICON_SIZE),
                    )
                }
            } else null,
        reachIcons =
            scopePreview.map { info ->
                { AppIcon(applicationInfo = info, contentDescription = null, size = REACH_ICON_SIZE) }
            },
        reachCount = (facts?.scopeCount ?: 0).coerceAtLeast(0),
    )
}

/**
 * The size the module's icon is drawn at, matching the shared row's own icon slot.
 *
 * Comfortably a touch target — it is the selection handle — while leaving the width a larger icon
 * would take to the column that holds the name and the description, where the reading happens.
 */
internal val ICON_SIZE = 48.dp

/**
 * `API 101` / `Xposed 93`, with the scale small and quiet and the number carrying the colour.
 *
 * The scale name is context that rarely changes; the number is the fact being checked. A module
 * that declares no API at all shows `API ?` rather than a sentence — it is the same shape as every
 * other badge, so the missing value reads as missing rather than as a different kind of thing.
 */
@Composable
internal fun ApiBadge(module: InstalledModule, incompatible: Boolean) {
    val undeclared = !module.declaresApiVersion
    // Map the module's declared API onto the shared badge: an undeclared value shows "?" and takes
    // the error treatment, the same as an incompatible one.
    SharedApiBadge(
        label =
            stringResource(
                if (module.isLegacy) R.string.modules_api_scale_legacy
                else R.string.modules_api_scale_modern
            ),
        value = if (undeclared) "?" else module.apiVersion.toString(),
        incompatible = incompatible || undeclared,
    )
}

@Composable
internal fun EmptyState(
    daemonAvailable: Boolean,
    scanFailed: Boolean,
    filtered: Boolean,
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    Box(modifier = modifier.padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Rounded.Extension,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text =
                    stringResource(
                        when {
                            !daemonAvailable -> R.string.modules_no_daemon
                            // Before the filter: "no modules match" would invite the reader to
                            // widen it and find nothing.
                            scanFailed -> R.string.modules_scan_failed
                            filtered -> R.string.modules_no_match
                            else -> R.string.modules_empty
                        }
                    ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

internal fun ModuleFilter.labelRes(): Int =
    when (this) {
        ModuleFilter.All -> R.string.modules_filter_all
        ModuleFilter.Active -> R.string.modules_filter_active
        ModuleFilter.Inactive -> R.string.modules_filter_inactive
    }

internal fun ModuleSort.labelRes(): Int =
    when (this) {
        ModuleSort.EnabledFirst -> R.string.modules_sort_enabled
        ModuleSort.Name -> R.string.modules_sort_name
        ModuleSort.RecentlyUpdated -> R.string.modules_sort_recent
        ModuleSort.WidestScope -> R.string.modules_sort_scope
    }
