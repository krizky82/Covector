package org.matrix.vector.ui.store

import org.matrix.vector.ui.R as UiR
import org.matrix.vector.ui.ToggleRow
import org.matrix.vector.ui.ScrollingLabel
import org.matrix.vector.ui.SheetHeading
import org.matrix.vector.ui.theme.Mono
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.MoreVert
import android.text.format.Formatter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch



/**
 * One module, in full — shared between apps.
 *
 * The page is seeded from the catalogue entry the list already holds, so it paints immediately and
 * — because that entry carries the newest release and its APK — can be installed from before the
 * detail request has finished, or at all. A failed fetch costs the README and the older releases,
 * never the page.
 *
 * The install capability is injected as [host] and may be null. With no host the page collapses to
 * browse-and-open: no install bar, no asset picker, no confirm dialog, and the releases offer only a
 * link out. [onOpenUrl] is the caller's — how a URL is opened (in-app browser, system, …) is the
 * app's decision, not this screen's. [fetchSubresource] and [contextForWebView] are handed to the
 * README's [StoreHtmlPane]; both may be null.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RepoDetailsScreen(
    packageName: String,
    onNavigateBack: () -> Unit,
    onOpenUrl: (String) -> Unit,
    dataSource: StoreDataSource,
    settings: StoreSettings,
    host: StoreInstallHost? = null,
    fetchSubresource: ((android.webkit.WebResourceRequest) -> android.webkit.WebResourceResponse?)? = null,
    contextForWebView: ((android.content.Context, Boolean) -> android.content.Context)? = null,
) {
    // Installs survive back-navigation, so the scope that carries them cannot be viewModelScope. The
    // host runs the transfer on its own scope anyway; this is the same guarantee should it ever hand
    // the work back to the view model.
    val backgroundScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main) }
    val viewModel: RepoDetailsViewModel =
        viewModel(
            key = packageName,
            factory =
                viewModelFactory {
                    initializer {
                        RepoDetailsViewModel(packageName, dataSource, settings, host, backgroundScope)
                    }
                },
        )
    val state by viewModel.state.collectAsState()
    val installedScope by viewModel.installedScope.collectAsState()
    val installedIsLegacy by viewModel.installedIsLegacy.collectAsState()
    val install by viewModel.installState.collectAsState()

    var choosing by remember { mutableStateOf<Release?>(null) }
    var optionsOpen by remember { mutableStateOf(false) }
    // The release travels with the asset: what is installed is recorded against the release it came
    // from, and picking an older release from the list must not silence the newest one.
    var confirming by remember { mutableStateOf<Pair<Release, ReleaseAsset>?>(null) }

    val targetLang = LocalConfiguration.current.locales[0].language.ifBlank { "en" }
    val translateScope = rememberCoroutineScope()
    var translatedTitle by remember(packageName, targetLang) { mutableStateOf<String?>(null) }
    var translatedSummary by remember(packageName, targetLang) { mutableStateOf<String?>(null) }
    var translatedReadme by remember(packageName, targetLang, state.module?.readmeHTML) { mutableStateOf<String?>(null) }
    var showTranslated by remember(packageName, targetLang) { mutableStateOf(false) }
    var translating by remember(packageName, targetLang) { mutableStateOf(false) }
    var translateFailed by remember(packageName, targetLang) { mutableStateOf(false) }

    // If the user toggled Translate before readmeHTML finished loading, translate it on arrival.
    val currentReadme = state.module?.readmeHTML
    LaunchedEffect(showTranslated, currentReadme) {
        if (showTranslated && translatedReadme == null && !currentReadme.isNullOrBlank()) {
            translating = true
            StoreTranslator.translateHtml(currentReadme, targetLang)
                .onSuccess { translatedReadme = it }
                .onFailure { translateFailed = true }
            translating = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text =
                                if (showTranslated) translatedTitle ?: state.module?.title ?: packageName
                                else state.module?.title ?: packageName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = packageName,
                            style = Mono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(UiR.string.back),
                        )
                    }
                },
                actions = {
                    state.module?.let { module ->
                        IconButton(
                            enabled = !translating,
                            onClick = {
                                if (showTranslated) {
                                    showTranslated = false
                                } else if (translatedTitle != null ||
                                    translatedReadme != null ||
                                    translatedSummary != null
                                ) {
                                    showTranslated = true
                                } else {
                                    translating = true
                                    translateFailed = false
                                    translateScope.launch {
                                        val (tOk, sOk, rOk) = coroutineScope {
                                            val titleDef = async {
                                                StoreTranslator.translate(module.title, targetLang).getOrNull()
                                            }
                                            val summaryDef = async {
                                                module.summary
                                                    ?.takeIf { it.isNotBlank() }
                                                    ?.let { StoreTranslator.translate(it, targetLang).getOrNull() }
                                            }
                                            val readmeDef = async {
                                                module.readmeHTML
                                                    ?.takeIf { it.isNotBlank() }
                                                    ?.let { StoreTranslator.translateHtml(it, targetLang).getOrNull() }
                                            }
                                            Triple(titleDef.await(), summaryDef.await(), readmeDef.await())
                                        }
                                        if (tOk != null || sOk != null || rOk != null) {
                                            translatedTitle = tOk
                                            translatedSummary = sOk
                                            translatedReadme = rOk
                                            showTranslated = true
                                        } else {
                                            translateFailed = true
                                        }
                                        translating = false
                                    }
                                }
                            },
                        ) {
                            if (translating) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    Icons.Rounded.Translate,
                                    contentDescription =
                                        stringResource(
                                            if (showTranslated) UiR.string.store_show_original
                                            else UiR.string.store_translate
                                        ),
                                    tint =
                                        when {
                                            translateFailed -> MaterialTheme.colorScheme.error
                                            showTranslated -> MaterialTheme.colorScheme.primary
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                )
                            }
                        }
                        IconButton(onClick = { onOpenUrl(module.repoUrl) }) {
                            Icon(
                                Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = stringResource(UiR.string.store_open_module),
                            )
                        }
                    }
                    IconButton(onClick = { optionsOpen = true }) {
                        Icon(
                            Icons.Rounded.MoreVert,
                            contentDescription = stringResource(UiR.string.store_options),
                        )
                    }
                },
            )
        },
        bottomBar = {
            // The install bar is the one piece of install UI on a resting page, so it is the gate:
            // no host, no bar.
            if (host != null) {
                InstallBar(
                    state = state,
                    install = install,
                    onInstall = { release ->
                        val assets = release.apks
                        // One file is the overwhelmingly common case, and asking which of one is
                        // noise. More than one and the choice is the user's — some modules ship a
                        // variant per architecture.
                        if (assets.size == 1) confirming = release to assets.first()
                        else choosing = release
                    },
                    onAcknowledge = viewModel::acknowledgeInstall,
                )
            }
        },
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
            val module = state.module
            if (module == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (state.fetch == DetailFetch.Loading) CircularProgressIndicator()
                    else
                        RetryMessage(
                            message = stringResource(UiR.string.store_unreachable),
                            onRetry = viewModel::fetchDetails,
                        )
                }
                return@Column
            }

            val tabs =
                listOf(
                    UiR.string.store_tab_readme,
                    UiR.string.store_tab_releases,
                    UiR.string.store_tab_information,
                )
            val pagerState = rememberPagerState(pageCount = { tabs.size })
            val scope = rememberCoroutineScope()
            // Hoisted so the pager can ask whether the reader is in the middle of a scroll. Kept
            // here rather than inside each tab also means a tab returned to is where it was left.
            val releasesScroll = rememberLazyListState()
            val informationScroll = rememberLazyListState()

            /**
             * Whether the page in front of the reader is moving under their finger.
             *
             * A vertical scroll and a horizontal page turn are siblings in Compose's gesture
             * arbitration, not parent and child, so a drag that is mostly-but-not-entirely vertical
             * — which is every real drag on a phone held in one hand — is split between them: the
             * list scrolls *and* the pager slides partway to the next tab. On a screen whose three
             * tabs are all long documents, that happens constantly while simply reading.
             *
             * So while a list is scrolling the pager stops accepting drags at all, and the gesture
             * cannot be taken away mid-read. It becomes available again the moment the list
             * settles, which is also the moment someone who wants the next tab would ask for it.
             *
             * The README tab is absent on purpose: it is a WebView, which claims its own vertical
             * drags — see `claimVerticalDrags` — so there is no Compose scroll state to read here.
             */
            val reading by remember {
                derivedStateOf {
                    when (pagerState.currentPage) {
                        1 -> releasesScroll.isScrollInProgress
                        2 -> informationScroll.isScrollInProgress
                        else -> false
                    }
                }
            }

            PrimaryTabRow(selectedTabIndex = pagerState.currentPage) {
                tabs.forEachIndexed { index, label ->
                    Tab(
                        selected = pagerState.currentPage == index,
                        onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                        text = { Text(stringResource(label)) },
                    )
                }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = !reading,
                // And when a page turn *is* offered, it has to be meant. Asking for most of the
                // width makes an accidental sideways component fall back to where it started, the
                // way a navigation gesture does.
                flingBehavior =
                    PagerDefaults.flingBehavior(
                        state = pagerState,
                        snapPositionalThreshold = COMMIT_FRACTION,
                    ),
            ) { page ->
                when (page) {
                    0 ->
                        ReadmeTab(
                            module = module,
                            readmeOverride = if (showTranslated) translatedReadme else null,
                            fetch = state.fetch,
                            onRetry = viewModel::fetchDetails,
                            onOpenUrl = onOpenUrl,
                            fetchSubresource = fetchSubresource,
                            contextForWebView = contextForWebView,
                        )
                    1 ->
                        ReleasesTab(
                            state = state,
                            listState = releasesScroll,
                            canInstall = host != null,
                            onOpenUrl = onOpenUrl,
                            onInstall = { release ->
                                val assets = release.apks
                                if (assets.size == 1) confirming = release to assets.first()
                                else choosing = release
                            },
                        )
                    else ->
                        InformationTab(
                            module = module,
                            summaryOverride = if (showTranslated) translatedSummary else null,
                            listState = informationScroll,
                            installedScope = installedScope,
                            installedIsLegacy = installedIsLegacy,
                            onOpenUrl = onOpenUrl,
                        )
                }
            }
        }
    }

    if (optionsOpen) {
        val muted by viewModel.updatesMuted.collectAsState()
        val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
        ModalBottomSheet(onDismissRequest = { optionsOpen = false }, sheetState = sheetState) {
            Column(Modifier.padding(bottom = 24.dp)) {
                SheetHeading(stringResource(UiR.string.store_options), Icons.Rounded.Tune)
                ToggleRow(
                    title = stringResource(UiR.string.store_mute_updates),
                    icon = Icons.Rounded.NotificationsOff,
                    checked = muted,
                    onCheckedChange = viewModel::setUpdatesMuted,
                    subtitle = stringResource(UiR.string.store_mute_updates_summary),
                )
            }
        }
    }

    choosing?.let { release ->
        AssetSheet(
            release = release,
            onDismiss = { choosing = null },
            onPick = { asset ->
                choosing = null
                confirming = release to asset
            },
        )
    }

    // Guarded on the host: the confirm dialog is install UI, and its silent-mode hint is the host's
    // to report. Without one, nothing ever sets `confirming` anyway.
    host?.let { installHost ->
        confirming?.let { (release, asset) ->
            ConfirmInstall(
                module = state.module,
                packageName = packageName,
                asset = asset,
                silent = installHost.silentInstall,
                onDismiss = { confirming = null },
                onConfirm = {
                    confirming = null
                    viewModel.install(asset, release.version)
                },
            )
        }
    }
}

/**
 * The primary action, on every tab.
 *
 * It lives in a bar rather than on the Releases tab because installing is what the page is *for*,
 * and burying it one swipe away behind a tab makes the reader hunt for it after they have decided.
 */
@Composable
internal fun InstallBar(
    state: RepoDetailsState,
    install: InstallStep,
    onInstall: (Release) -> Unit,
    onAcknowledge: () -> Unit,
) {
    val context = LocalContext.current
    val newest = state.releases.firstOrNull { it.apks.isNotEmpty() } ?: return

    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            when (install) {
                is InstallStep.Downloading -> {
                    val done = Formatter.formatShortFileSize(context, install.bytes)
                    val total = Formatter.formatShortFileSize(context, install.total)
                    Text(
                        text = stringResource(UiR.string.store_downloading, done, total),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Spacer(Modifier.height(8.dp))
                    if (install.total > 0) {
                        LinearProgressIndicator(
                            progress = { install.bytes.toFloat() / install.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                is InstallStep.Installing,
                is InstallStep.Confirming -> {
                    Text(
                        text =
                            stringResource(
                                if (install is InstallStep.Confirming) UiR.string.store_confirming
                                else UiR.string.store_installing
                            ),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                is InstallStep.Failed -> {
                    // Named, not swallowed: an install that fails silently leaves the user with a
                    // button that appears to do nothing.
                    Text(
                        text =
                            install.reason?.let {
                                stringResource(
                                    UiR.string.store_install_failed_reason,
                                    install.packageName,
                                    it,
                                )
                            } ?: stringResource(UiR.string.store_install_failed, install.packageName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(4.dp))
                    // The same body as the resting button below, because this is the same press:
                    // clearing the failure on its own would only put the Install button back and
                    // leave the reader to press it again, which is a retry that retries nothing.
                    TextButton(
                        onClick = {
                            onAcknowledge()
                            onInstall(newest)
                        }
                    ) {
                        Text(stringResource(UiR.string.retry))
                    }
                }
                else -> {
                    Button(
                        onClick = {
                            onAcknowledge()
                            onInstall(newest)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        // One line, whatever the version name is: a button that grows a second row
                        // to fit a build identifier moves the bar under the reader's thumb.
                        ScrollingLabel(
                            text =
                                when {
                                    state.upgradable ->
                                        stringResource(
                                            if (state.sameVersion) UiR.string.store_badge_reinstall
                                            else UiR.string.store_badge_update,
                                            state.latest?.versionName.orEmpty(),
                                        )
                                    state.installed != null ->
                                        stringResource(UiR.string.store_reinstall)
                                    else -> stringResource(UiR.string.store_install)
                                },
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            }
        }
    }
}

/**
 * How much of the width a drag must cover for the tab to change.
 *
 * Above `PagerDefaults`' half. The problem is not that the wrong tab arrives, it is that one
 * arrives at all while someone is reading, so the bar for "yes, they meant this" is set where an
 * accidental sideways component cannot reach it.
 */
internal const val COMMIT_FRACTION = 0.65f

/** The active locale, for date formatting. Read from the configuration the composition runs under. */

