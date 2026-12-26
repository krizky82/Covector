package org.matrix.vector.manager.ui.screens.modules

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import org.matrix.vector.ui.SharedAlertDialog
import org.matrix.vector.ui.store.StoreChannel
import org.matrix.vector.manager.R
import org.matrix.vector.ui.R as UiR
import org.matrix.vector.manager.data.model.InstalledModule
import org.matrix.vector.manager.di.ServiceLocator
import org.matrix.vector.manager.ui.components.PackageActionSheet
import org.matrix.vector.ui.SnackbarTone
import org.matrix.vector.ui.SharedSnackbarHost
import org.matrix.vector.ui.show
import org.matrix.vector.manager.ui.components.PackageActionResult
import org.matrix.vector.ui.theme.Mono
import androidx.compose.material3.Surface
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback



class ModulesViewModelFactory : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        ModulesViewModel(
            ServiceLocator.daemon,
            ServiceLocator.modules,
            ServiceLocator.context.packageManager,
        )
            as T
}

/**
 * The module list.
 *
 * Its first job is to answer *what is running*, so enabled modules sort to the top, a disabled row
 * is dimmed and the module's own name carries the state in its colour — legible from the shape of
 * the list itself, not only from the position of a switch. The header says the same thing
 * numerically, and the filter turns it into a question that can be asked directly.
 *
 * Each row also carries the module's **reach**: which apps it is scoped to, as icons. That is the
 * fact behind most trips into the scope editor, so showing it here saves the trip.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModulesScreen(
    onModuleClick: (packageName: String, userId: Int) -> Unit,
    onOpenStore: (packageName: String) -> Unit,
    viewModel: ModulesViewModel = viewModel(factory = ModulesViewModelFactory()),
) {
    val tabs by viewModel.userModulesTabs.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val sort by viewModel.sort.collectAsStateWithLifecycle()
    val facts by viewModel.facts.collectAsStateWithLifecycle()
    val counts by viewModel.counts.collectAsStateWithLifecycle()
    val daemonAvailable by viewModel.daemonAvailable.collectAsStateWithLifecycle()
    val scanFailed by viewModel.scanFailed.collectAsStateWithLifecycle()

    val selection by viewModel.selection.collectAsStateWithLifecycle()
    val upgradable by viewModel.upgradable.collectAsStateWithLifecycle()
    val mutedUpgradable by viewModel.mutedUpgradable.collectAsStateWithLifecycle()
    val updateQueue by viewModel.updateQueue.collectAsStateWithLifecycle()
    val storeEntries by viewModel.storeEntries.collectAsStateWithLifecycle()
    val updateChannel by viewModel.updateChannel.collectAsStateWithLifecycle()
    var confirmUninstall by remember { mutableStateOf(false) }
    var showUpdates by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val snackbars = remember { SnackbarHostState() }
    val actionScope = rememberCoroutineScope()

    /**
     * One sentence for a batch: whatever actually happened.
     *
     * The three outcomes stay separate — what changed, what was already so, and what refused — so
     * that a run where nothing needed doing says so rather than claiming work it did not do.
     */
    fun batchResult(
        doneRes: Int,
        alreadyRes: Int,
        allAlreadyRes: Int,
        outcome: ModulesViewModel.BatchOutcome,
    ): Pair<String, SnackbarTone> {
        val (changed, already, failed) = outcome
        if (failed > 0) {
            return context.getString(
                R.string.modules_batch_partial,
                "$changed/${changed + failed}",
            ) to SnackbarTone.Failure
        }
        if (changed == 0 && already > 0) {
            return context.resources.getQuantityString(allAlreadyRes, already, already) to
                SnackbarTone.Neutral
        }
        val done = context.resources.getQuantityString(doneRes, changed, changed)
        if (already == 0) return done to SnackbarTone.Success
        val alreadySaid = context.resources.getQuantityString(alreadyRes, already, already)
        return "$done  ·  $alreadySaid" to SnackbarTone.Success
    }

    fun reportBatch(result: Pair<String, SnackbarTone>) {
        actionScope.launch { snackbars.show(result.first, result.second) }
    }

    // Long-press actions all speak through this one snackbar, and a two-stage action calls it more
    // than once — that it started, and how it ended.
    fun report(result: PackageActionResult) {
        val text =
            result.argument?.let { context.getString(result.messageRes, it) }
                ?: context.getString(result.messageRes)
        actionScope.launch { snackbars.show(text, result.tone) }
    }
    val scope = rememberCoroutineScope()
    val backedUp = stringResource(R.string.modules_backup_done)
    val backupFailed = stringResource(R.string.modules_backup_failed)
    val restored = stringResource(R.string.modules_restore_done)
    val restoreFailed = stringResource(R.string.modules_restore_failed)

    val backupLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) {
            uri ->
            if (uri != null) {
                viewModel.backupTo(uri) { count ->
                    scope.launch {
                        if (count != null) snackbars.show(String.format(backedUp, count), SnackbarTone.Success)
                        else snackbars.show(backupFailed, SnackbarTone.Failure)
                    }
                }
            }
        }

    val selectionBackupLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) {
            uri ->
            if (uri != null) {
                viewModel.backupSelectedTo(uri) { count ->
                    scope.launch {
                        if (count != null)
                            snackbars.show(String.format(backedUp, count), SnackbarTone.Success)
                        else snackbars.show(backupFailed, SnackbarTone.Failure)
                    }
                }
            }
        }

    val restoreLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                viewModel.restoreFrom(uri) { outcome ->
                    scope.launch {
                        if (outcome != null)
                            snackbars.show(
                                String.format(restored, outcome.restored, outcome.skipped),
                                SnackbarTone.Success,
                            )
                        else snackbars.show(restoreFailed, SnackbarTone.Failure)
                    }
                }
            }
        }

    Scaffold(snackbarHost = { SharedSnackbarHost(snackbars) }) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
            // Hoisted above the header: the count in it is the *visible* profile's, so the header
            // has to know which page is showing. Aggregating across profiles made "4 of 6 active"
            // describe a set the user was not looking at.
            val pagerState = rememberPagerState(pageCount = { tabs.size })
            val visible = tabs.getOrNull(pagerState.currentPage)
            // The sheet lives outside the pager, so it needs the current page's answer handed to
            // it rather than reading the whole device's.
            val present = visible?.modules?.map { it.packageName }?.toSet().orEmpty()
            val visibleUpgradable = upgradable intersect present
            val visibleMutedUpgradable = mutedUpgradable intersect present

            // Inside the Column so the per-profile sets are in scope; a modal sheet draws in its
            // own window, so where it sits in the tree costs nothing.
            if (showUpdates) {
                ModuleUpdatesSheet(
                    entries = storeEntries,
                    upgradable = visibleUpgradable,
                    mutedUpgradable = visibleMutedUpgradable,
                    channel = StoreChannel.of(updateChannel),
                    onStart = viewModel::startUpdates,
                    onDismiss = { showUpdates = false },
                )
            }

            // The selection bar takes the title and description rows and nothing else, so the
            // search field below stays exactly where the thumb left it and the list does not jump
            // the moment a module is picked up. Filling the whole header would leave one row of
            // controls floating in a band of colour half the height of the header.
            ModulesHeader(
                active = visible?.modules?.count { it.isEnabled } ?: counts.first,
                total = visible?.modules?.size ?: counts.second,
                onBackup = { backupLauncher.launch("vector-modules.bak") },
                onRestore = { restoreLauncher.launch(arrayOf("*/*")) },
                titleOverlay =
                    if (selection.isEmpty()) null
                    else {
                        {
                            SelectionBar(
                                count = selection.size,
                                onClose = viewModel::clearSelection,
                                onEnable = {
                                    viewModel.setSelectedEnabled(true) { outcome ->
                                        reportBatch(
                                            batchResult(
                                                R.plurals.modules_batch_enabled,
                                                R.plurals.modules_batch_already_on,
                                                R.plurals.modules_batch_all_already_on,
                                                outcome,
                                            )
                                        )
                                    }
                                },
                                onDisable = {
                                    viewModel.setSelectedEnabled(false) { outcome ->
                                        reportBatch(
                                            batchResult(
                                                R.plurals.modules_batch_disabled,
                                                R.plurals.modules_batch_already_off,
                                                R.plurals.modules_batch_all_already_off,
                                                outcome,
                                            )
                                        )
                                    }
                                },
                                onBackup = { selectionBackupLauncher.launch("vector-modules.bak") },
                                onUninstall = { confirmUninstall = true },
                            )
                        }
                    },
                search = { ModulesSearch(query, viewModel, filter, sort) },
            )

            // No blocking spinner: the pull-to-refresh indicator already reports the reload, and
            // a full-screen spinner on every route in made the list flash.
            if (isLoading && tabs.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                return@Column
            }

            if (tabs.isEmpty() || tabs.all { it.modules.isEmpty() }) {
                // Pullable like the list is, because this is the state that most needs a retry:
                // a scan the daemon could not answer says to pull, and there would otherwise be
                // nothing here to pull. It costs the other two states nothing.
                PullToRefreshBox(
                    isRefreshing = isLoading,
                    onRefresh = { viewModel.loadModules(refresh = true) },
                ) {
                    // In a lazy list holding one full-height item, not a plain Box: the pull is
                    // seen through nested scroll, and something that does not scroll dispatches
                    // nothing to see. Measured on the device -- over a Box the indicator never
                    // appeared, however far down the gesture went.
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        item {
                            // A filter empties the list exactly as a search does, so both count
                            // as narrowing. Otherwise picking "Inactive" on a device where
                            // everything is on would say "you have no modules installed" over a
                            // list the filter had just hidden.
                            EmptyState(
                                daemonAvailable = daemonAvailable,
                                scanFailed = scanFailed,
                                filtered = query.isNotBlank() || filter != ModuleFilter.All,
                                modifier = Modifier.fillParentMaxSize(),
                            )
                        }
                    }
                }
                return@Column
            }

            if (tabs.size > 1) {
                PrimaryTabRow(selectedTabIndex = pagerState.currentPage) {
                    tabs.forEachIndexed { index, tab ->
                        Tab(
                            selected = pagerState.currentPage == index,
                            onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                            text = { Text(tab.user.name, fontWeight = FontWeight.Medium) },
                        )
                    }
                }
            }

            HorizontalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { page ->
              // Pull to re-read the installed packages and the daemon's enabled set. A module
              // installed or removed outside the manager is the common case, and the broadcast
              // that catches it does not fire for every route in.
              PullToRefreshBox(
                isRefreshing = isLoading,
                // Past the shared cache, which only a package broadcast drops: a pull is the
                // gesture for the change no broadcast brought.
                onRefresh = { viewModel.loadModules(refresh = true) },
              ) {
                val modules = tabs[page].modules
                // Sections only make sense when the order is by state. Under any other sort the
                // groups would interleave, and a header that lies about what follows it is worse
                // than no header.
                val sectioned = sort == ModuleSort.EnabledFirst && query.isBlank()

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 6.dp, bottom = 112.dp),
                ) {
                    item(key = "updates") {
                        UpdateLine(
                            // Counted against the modules on *this* page. A profile has its own
                            // set of installed modules, and a count carried over from another one
                            // offers updates for packages that are not there — the sheet would
                            // then be empty, or worse, install into the wrong profile.
                            updates = modules.count { it.packageName in upgradable },
                            queue = updateQueue,
                            onOpen = { showUpdates = true },
                            onAcknowledge = viewModel::acknowledgeUpdates,
                        )
                    }
                    if (sectioned) {
                        val active = modules.filter { it.isEnabled }
                        val inactive = modules.filterNot { it.isEnabled }

                        if (active.isNotEmpty()) {
                            stickyHeader(key = "h:active") {
                                SectionHeader(stringResource(R.string.modules_section_active), active.size)
                            }
                            moduleRows(active, facts, selection, upgradable, onModuleClick, onOpenStore, viewModel::toggleSelected, ::report)
                        }
                        if (inactive.isNotEmpty()) {
                            stickyHeader(key = "h:inactive") {
                                SectionHeader(
                                    stringResource(R.string.modules_section_inactive),
                                    inactive.size,
                                )
                            }
                            moduleRows(inactive, facts, selection, upgradable, onModuleClick, onOpenStore, viewModel::toggleSelected, ::report)
                        }
                    } else {
                        moduleRows(modules, facts, selection, upgradable, onModuleClick, onOpenStore, viewModel::toggleSelected, ::report)
                    }
                }
              }
            }
        }
    }

    if (confirmUninstall) {
        SharedAlertDialog(
            onDismissRequest = { confirmUninstall = false },
            icon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.modules_uninstall_title)) },
            // Names the consequence rather than asking "are you sure". The backup on this screen
            // holds the enabled flag and the scope; the module's own stored settings go with it
            // and nothing here can bring them back.
            text = {
                Text(
                    pluralStringResource(
                        R.plurals.modules_uninstall_body,
                        selection.size,
                        selection.size,
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmUninstall = false
                        viewModel.uninstallSelected { outcome ->
                            reportBatch(
                                batchResult(
                                    R.plurals.modules_batch_uninstalled,
                                    // Nothing is ever "already uninstalled" here: the list only
                                    // holds what is installed, so these two are unreachable and
                                    // are the same string rather than an invented sentence.
                                    R.plurals.modules_batch_uninstalled,
                                    R.plurals.modules_batch_uninstalled,
                                    outcome,
                                )
                            )
                        }
                    }
                ) {
                    Text(
                        stringResource(R.string.action_uninstall),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) {
                    Text(stringResource(UiR.string.logs_cancel))
                }
            },
        )
    }
}

/** Emits one row per module, plus its divider. */
internal fun androidx.compose.foundation.lazy.LazyListScope.moduleRows(
    modules: List<InstalledModule>,
    facts: Map<ModuleKey, ModuleFacts>,
    selection: Set<ModuleKey>,
    upgradable: Set<String>,
    onModuleClick: (String, Int) -> Unit,
    onOpenStore: (String) -> Unit,
    onSelect: (InstalledModule) -> Unit,
    onAction: (PackageActionResult) -> Unit,
) {
    items(modules, key = { "${it.packageName}:${it.userId}" }) { module ->
        ModuleListItem(
            module = module,
            facts = facts[ModuleKey(module.packageName, module.userId)],
            hasUpdate = module.packageName in upgradable,
            selected = ModuleKey(module.packageName, module.userId) in selection,
            selectionActive = selection.isNotEmpty(),
            onClick = { onModuleClick(module.packageName, module.userId) },
            onOpenStore = { onOpenStore(module.packageName) },
            onSelect = { onSelect(module) },
            onAction = onAction,
        )
    }
}

/**
 * A module row, with the sheet its long press opens.
 *
 * There is deliberately no swipe-to-toggle: a horizontal drag on a row inside a vertically
 * scrolling list competes with the scroll for every gesture that is not perfectly straight.
 *
 * **The icon is the selection handle.** Tapping it picks the module up; from there the same tap on
 * any other icon adds to the set and the bar at the top acts on all of them at once, which is what
 * makes enabling, removing or backing up eight modules one act rather than eight.
 */
@Composable
internal fun ModuleListItem(
    module: InstalledModule,
    facts: ModuleFacts?,
    hasUpdate: Boolean,
    selected: Boolean,
    selectionActive: Boolean,
    onClick: () -> Unit,
    onOpenStore: () -> Unit,
    onSelect: () -> Unit,
    onAction: (PackageActionResult) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current

    ModuleRow(
        module = module,
        facts = facts,
        hasUpdate = hasUpdate,
        selected = selected,
        onOpenStore = onOpenStore,
        // Once anything is selected the whole row joins the selection, because that is what every
        // other list on the platform does and aiming at a 48dp icon to add the ninth module would
        // be its own small ordeal.
        onClick = if (selectionActive) onSelect else onClick,
        onIconClick = {
            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
            onSelect()
        },
        onLongClick = {
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            menuOpen = true
        },
    )

    if (menuOpen) {
        PackageActionSheet(
            packageName = module.packageName,
            userId = module.userId,
            appName = module.appName,
            applicationInfo = module.applicationInfo,
            isModule = true,
            onDismiss = { menuOpen = false },
            onResult = onAction,
            onOpenStore = { onOpenStore() },
        )
    }
}

/** A pinned label saying which half of the list you are in, and how big it is. */
@Composable
internal fun SectionHeader(title: String, count: Int) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = count.toString(),
                style = Mono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
