package org.matrix.vector.ui.logs

import android.content.Context
import android.widget.Toast
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.VerticalAlignBottom
import androidx.compose.material.icons.rounded.VerticalAlignTop
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import org.matrix.vector.ui.PanelHeader
import org.matrix.vector.ui.SharedAlertDialog
import org.matrix.vector.ui.R
import org.matrix.vector.ui.copyToClipboard



/**
 * The diagnose surface: two log streams, read from the end.
 *
 * Everything expensive about this screen lives behind the [LogSource] reader — line offsets are
 * indexed and at most a couple of thousand rows are materialised at a time, so a log of any size
 * opens at the same speed and the pane never holds the file. What is left here is the part that
 * decides whether the screen is any good: a parsed line has a level, a tag and a time, so it can be
 * coloured, filtered and searched instead of dumped, and a tag chip turns "why is this log 4,700
 * lines of one tag" into one tap.
 *
 * Only the stream on screen is opened and indexed; the other one is not touched until it is asked
 * for. Capabilities the host lacks — configuring verbose logging, exporting, one kind of reset —
 * remove their own controls rather than offer a button that fails.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsScreen(
    source: LogSource,
    onOpenTrace: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel: LogsViewModel =
        viewModel(
            factory =
                remember(source) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T =
                            LogsViewModel(source) as T
                    }
                }
        )

    // One pane, one search field, and the source is a control inside it. Two tabs would mean two
    // search boxes, two filter states and two scroll positions for what is one question — "what
    // does the log say" — whose answer often has to be looked for in both streams.
    var currentTab by rememberSaveable { mutableStateOf(LogTab.MODULES) }
    // Read from the source rather than snapshotted in the view model: a host can gain or lose its
    // verbose stream while the screen is open (a backend granted, a service lost), and the control
    // has to follow. Losing it mid-read also has to move the reader back, or the pane would stay on
    // a stream the host no longer serves.
    val hasVerboseStream = source.hasVerboseStream
    LaunchedEffect(hasVerboseStream) {
        if (!hasVerboseStream && currentTab == LogTab.VERBOSE) currentTab = LogTab.MODULES
    }
    val currentState by viewModel.state(currentTab).collectAsStateWithLifecycle()
    val wordWrap by viewModel.wordWrap.collectAsStateWithLifecycle()
    val saveState by viewModel.saveState.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val snackbars = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var menuOpen by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }

    val saveLauncher =
        rememberLauncherForActivityResult(
            remember(viewModel.archiveMimeType) {
                ActivityResultContracts.CreateDocument(viewModel.archiveMimeType)
            }
        ) { uri: Uri? ->
            if (uri != null) viewModel.saveTo(uri, verbose = currentTab == LogTab.VERBOSE)
        }
    fun launchSave() {
        saveLauncher.launch(viewModel.archiveName())
    }

    val savingLabel = stringResource(R.string.logs_saving)
    val savedLabel = stringResource(R.string.logs_saved)
    val shareLabel = stringResource(R.string.logs_share)
    LaunchedEffect(saveState) {
        when (val s = saveState) {
            is LogSaveState.Saving ->
                snackbars.showSnackbar(savingLabel, duration = SnackbarDuration.Indefinite)
            is LogSaveState.Saved -> {
                snackbars.currentSnackbarData?.dismiss()
                val result = snackbars.showSnackbar(savedLabel, actionLabel = shareLabel)
                if (result == SnackbarResult.ActionPerformed) shareFile(context, s.uri, viewModel.archiveMimeType)
                viewModel.consumeSaveState()
            }
            is LogSaveState.Failed -> {
                snackbars.currentSnackbarData?.dismiss()
                // Whatever words came back are shown rather than a generic "failed": the two ways
                // this arrives — the document could not be opened, or the transaction did not
                // complete — read very differently to someone trying to file a report.
                snackbars.showSnackbar(
                    if (s.message.isNullOrBlank()) context.getString(R.string.logs_save_failed)
                    else context.getString(R.string.logs_save_failed_reason, s.message)
                )
                viewModel.consumeSaveState()
            }
            LogSaveState.Idle -> Unit
        }
    }

    LaunchedEffect(currentTab) { viewModel.open(currentTab) }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbars) },
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
            // The same header the other two list panels use, so the search field below it sits at
            // the same height on all three.
            PanelHeader(
                title = stringResource(R.string.logs_title),
                modifier =
                    Modifier.partSwipe(currentState) { viewModel.selectPart(currentTab, it) },
                description = {
                    WindowCounter(currentState) { viewModel.selectPart(currentTab, it) }
                },
                search = {
                    LogSearch(
                        tab = currentTab,
                        state = currentState,
                        viewModel = viewModel,
                        onSelectTab = { currentTab = it },
                        showSourceToggle = hasVerboseStream,
                    )
                },
                actions = {
                    // Selected, not shouted: a quiet neutral container says pressed-in without
                    // making a reading preference look like the most important control here.
                    FilledIconToggleButton(
                        checked = wordWrap,
                        onCheckedChange = { viewModel.setWordWrap(it) },
                        colors =
                            IconButtonDefaults.filledIconToggleButtonColors(
                                containerColor = Color.Transparent,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                checkedContainerColor =
                                    MaterialTheme.colorScheme.surfaceContainerHighest,
                                checkedContentColor = MaterialTheme.colorScheme.onSurface,
                            ),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.WrapText,
                            contentDescription = stringResource(R.string.logs_word_wrap),
                        )
                    }
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(
                            Icons.Rounded.Tune,
                            contentDescription = stringResource(R.string.logs_settings),
                        )
                    }
                },
            )
            LogPane(
                tab = currentTab,
                viewModel = viewModel,
                wordWrap = wordWrap,
                onOpenTrace = onOpenTrace,
            )
        }
    }

    if (menuOpen) {
        LogSettingsSheet(
            viewModel = viewModel,
            onDismiss = { menuOpen = false },
            onSave = {
                menuOpen = false
                launchSave()
            },
            onReset = {
                menuOpen = false
                confirmReset = true
            },
        )
    }

    val resetKind = viewModel.resetKind
    if (confirmReset && resetKind != null) {
        val copy = resetCopy(resetKind)
        val done = stringResource(copy.done)
        val failed = stringResource(copy.unreachable)
        SharedAlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(copy.title)) },
            text = { Text(stringResource(copy.body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmReset = false
                        viewModel.reset(currentTab) { ok ->
                            scope.launch { snackbars.showSnackbar(if (ok) done else failed) }
                        }
                    }
                ) {
                    Text(stringResource(copy.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text(stringResource(R.string.logs_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogPane(
    tab: LogTab,
    viewModel: LogsViewModel,
    wordWrap: Boolean,
    onOpenTrace: (String) -> Unit,
) {
    val inlineTraces by viewModel.tracesInline.collectAsStateWithLifecycle()
    val state by viewModel.state(tab).collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val pan = rememberLogPan()
    val context = LocalContext.current

    // The jump buttons float over the list, so the list has to end above them. Measured rather than
    // hardcoded: a constant stops clearing what it was meant to clear the moment the buttons, the
    // density or the font scale change. Both buttons are always present so the height is stable
    // once measured; a container that grew and shrank would move the log under the reader's eye.
    var jumpInset by remember { mutableIntStateOf(0) }
    // Shown whenever the log does not fit, rather than only past a window's worth of lines. A
    // freshly rotated module log is a few hundred lines — far under the window — and still far too
    // long to thumb to the end of, which is where the line everyone opened this screen for lives.
    val showJump by remember {
        derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
    }

    // The pan extent is a running maximum over the rows measured so far, so it is reset only when
    // the whole reading changes — not while paging, which would snap the offset back mid-scroll.
    LaunchedEffect(wordWrap, state.query) { pan.reset() }

    // Keyed on the inset as well as on the command, because the first layout measures the buttons
    // *after* the open-at-the-tail scroll has run. Without the second pass the newest line — the
    // one line everybody opens this screen to read — sits underneath them.
    LaunchedEffect(state.scroll?.token, jumpInset) {
        val command = state.scroll ?: return@LaunchedEffect
        if (state.rows.isNotEmpty()) {
            listState.scrollToItem(command.position.coerceIn(0, state.rows.lastIndex))
        }
    }

    // Extending the window is driven by where the viewport actually is rather than by a scroll
    // callback, so a fling that overshoots several hundred rows still triggers exactly one step.
    LaunchedEffect(listState, tab) {
        snapshotFlow {
                Triple(
                    listState.firstVisibleItemIndex,
                    listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0,
                    listState.layoutInfo.totalItemsCount,
                )
            }
            .collect { (first, last, total) ->
                if (total > 0) viewModel.onVisibleRows(tab, first, last, total)
            }
    }

    // Live tail: while the reader is following the newest line of the live part, poll for new lines
    // on a timer so the log grows on screen without a manual pull — a continuously collected log is
    // only useful if the screen actually keeps up with it. Quiet (no refresh spinner) through
    // viewModel.tail, and it pauses the instant they scroll up to read history (atNewest goes false)
    // or step back to an older rotated part, so it never yanks the view out from under them.
    LaunchedEffect(tab) {
        while (true) {
            kotlinx.coroutines.delay(LIVE_TAIL_INTERVAL_MS)
            val s = viewModel.state(tab).value
            if (
                s.status is LogStatus.Ready &&
                    s.atNewest &&
                    s.partIndex >= s.parts.lastIndex
            ) {
                viewModel.tail(tab)
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        // The active tag is stated once, here, instead of on every line — see the tag column in
        // LogRows, which disappears while this is showing.
        ActiveFilterRow(
            state = state,
            onClearTag = { viewModel.toggleTag(tab, it) },
            onClearLevel = { viewModel.toggleLevel(tab, it) },
            onClearWriter = { viewModel.toggleWriter(tab, it) },
            writerLabel = { state.writerNames[it] ?: it.toString() },
        )

        if (state.droppedLeading > 0) {
            Text(
                stringResource(R.string.logs_dropped, state.droppedLeading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
        }

        val scanning = state.status as? LogStatus.Scanning
        if (scanning != null) {
            LinearProgressIndicator(
                progress = { scanning.progress },
                modifier = Modifier.fillMaxWidth().height(3.dp),
            )
        }

        Box(Modifier.fillMaxSize()) {
            when (val status = state.status) {
                is LogStatus.DaemonUnavailable ->
                    LogEmptyState(
                        Icons.Rounded.CloudOff,
                        stringResource(R.string.logs_state_daemon_title),
                        stringResource(R.string.logs_state_daemon_body),
                    )
                is LogStatus.NoLogFile ->
                    LogEmptyState(
                        Icons.AutoMirrored.Rounded.Article,
                        stringResource(R.string.logs_state_nofile_title),
                        stringResource(R.string.logs_state_nofile_body),
                    )
                is LogStatus.Empty ->
                    LogEmptyState(
                        Icons.AutoMirrored.Rounded.Article,
                        stringResource(R.string.logs_state_empty_title),
                        stringResource(R.string.logs_state_empty_body),
                    )
                is LogStatus.NoMatches ->
                    LogEmptyState(
                        Icons.Rounded.SearchOff,
                        stringResource(R.string.logs_state_nomatches_title),
                        stringResource(R.string.logs_state_nomatches_body),
                    )
                is LogStatus.ReadFailed ->
                    LogEmptyState(
                        Icons.Rounded.WarningAmber,
                        stringResource(R.string.logs_state_failed_title),
                        stringResource(R.string.logs_state_failed_body, status.message ?: ""),
                    )
                is LogStatus.Loading ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                else ->
                    LogList(
                        tab = tab,
                        viewModel = viewModel,
                        state = state,
                        listState = listState,
                        pan = pan,
                        wordWrap = wordWrap,
                        showJump = showJump,
                        jumpInset = jumpInset,
                        onJumpInset = { jumpInset = it },
                        onCopy = { copyToClipboard(context, it) },
                        inlineTraces = inlineTraces,
                        onOpenTrace = onOpenTrace,
                    )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogList(
    tab: LogTab,
    viewModel: LogsViewModel,
    state: LogPaneState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    pan: LogPan,
    wordWrap: Boolean,
    showJump: Boolean,
    jumpInset: Int,
    onJumpInset: (Int) -> Unit,
    onCopy: (String) -> Unit,
    inlineTraces: Boolean,
    onOpenTrace: (String) -> Unit,
) {
    // The horizontal gesture goes on the container, not on the list and not on the rows: the list
    // then owns vertical extent exclusively and each row's sideways extent depends only on its own
    // intrinsic width, so nothing is recomputed as the reader scrolls.
    val gesture = panGesture(pan)
    val density = LocalDensity.current

    Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = { viewModel.refresh(tab) },
            modifier = if (wordWrap) Modifier else gesture,
        ) {
            // Text here is selectable the way text anywhere else on the platform is: long press
            // and drag. The rows must therefore leave the long press alone — see LogRows, where
            // copying a whole line is the double tap.
            SelectionContainer {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding =
                        PaddingValues(
                            top = 8.dp,
                            bottom = 8.dp + with(density) { if (showJump) jumpInset.toDp() else 0.dp },
                        ),
                ) {
                    // Keyed by absolute line number. That is what lets the window be extended
                    // upwards without the viewport lurching: the list re-resolves its first visible
                    // item by key after rows are inserted above it.
                    items(state.rows, key = { it.key }) { row ->
                        LogRowItem(
                            row = row,
                            wordWrap = wordWrap,
                            // Redundant only when every row on screen carries the same tag.
                            showTag = state.query.tags.size != 1,
                            pan = pan,
                            query = state.query.text,
                            inlineTraces = inlineTraces,
                            onTagClick = { viewModel.toggleTag(tab, it) },
                            onCopy = onCopy,
                            onOpenTrace = onOpenTrace,
                        )
                    }
                }
            }
        }

        // On a thirty-thousand-line log the newest line is unreachable by thumb, and it is the one
        // line everybody opens this screen to read. Both buttons stay put even at an end of the
        // file: hiding one would change the container's height, which is the list's bottom inset,
        // and so shift the log under the reader as a side effect of scrolling.
        if (showJump) {
            Row(
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .onSizeChanged { onJumpInset(it.height) }
                        .padding(start = 12.dp, end = 16.dp, top = 12.dp, bottom = 84.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SmallFloatingActionButton(onClick = { viewModel.jumpToOldest(tab) }) {
                    Icon(
                        Icons.Rounded.VerticalAlignTop,
                        contentDescription = stringResource(R.string.logs_jump_oldest),
                    )
                }
                SmallFloatingActionButton(onClick = { viewModel.jumpToNewest(tab) }) {
                    Icon(
                        Icons.Rounded.VerticalAlignBottom,
                        contentDescription = stringResource(R.string.logs_jump_newest),
                    )
                }
            }
        }
    }
}

/** How often the live tail polls for new lines while the reader is following the end. */
internal const val LIVE_TAIL_INTERVAL_MS = 2_000L

internal fun shareFile(context: Context, uri: Uri, mimeType: String) {
    val intent =
        Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    val shown =
        runCatching {
                context.startActivity(
                    Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            .isSuccess
    if (!shown) Toast.makeText(context, R.string.logs_share_failed, Toast.LENGTH_SHORT).show()
}
