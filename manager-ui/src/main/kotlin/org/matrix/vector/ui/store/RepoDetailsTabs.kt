package org.matrix.vector.ui.store

import org.matrix.vector.ui.R as UiR
import org.matrix.vector.ui.ScrollingLabel
import org.matrix.vector.ui.sheetRowColors
import org.matrix.vector.ui.theme.Mono
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Today
import androidx.compose.material.icons.rounded.TrackChanges
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp



@Composable
internal fun ReadmeTab(
    module: OnlineModule,
    readmeOverride: String?,
    fetch: DetailFetch,
    onRetry: () -> Unit,
    onOpenUrl: (String) -> Unit,
    fetchSubresource: ((android.webkit.WebResourceRequest) -> android.webkit.WebResourceResponse?)?,
    contextForWebView: ((android.content.Context, Boolean) -> android.content.Context)?,
) {
    val readme = readmeOverride ?: module.readmeHTML
    when {
        !readme.isNullOrBlank() ->
            StoreHtmlPane(
                html = readme,
                modifier = Modifier.fillMaxSize(),
                onOpenUrl = onOpenUrl,
                fetchSubresource = fetchSubresource,
                contextForWebView = contextForWebView,
            )
        // A spinner while the request is in flight, rather than "no readme" — which would be a
        // statement about the module when it is really a statement about the network.
        fetch == DetailFetch.Loading ->
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        fetch == DetailFetch.Unavailable ->
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                RetryMessage(stringResource(UiR.string.store_detail_partial), onRetry)
            }
        else ->
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(UiR.string.store_readme_missing),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
    }
}

@Composable
internal fun ReleasesTab(
    state: RepoDetailsState,
    listState: LazyListState,
    /** Whether releases may be installed from here — false collapses each card to "Open release". */
    canInstall: Boolean,
    onOpenUrl: (String) -> Unit,
    onInstall: (Release) -> Unit,
) {
    if (state.releases.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(UiR.string.store_releases_none),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        return
    }

    // One expanded set of notes at a time, and the newest starts open: "what changed" is the
    // question this tab is opened to answer, while five releases with their notes open is a wall of
    // text with no structure and the list stops being skimmable.
    //
    // The default is keyed by *which* release is newest, not by the list object. The view model's
    // combine rebuilds that list on every emission — an installed-version refresh, a channel
    // change, the detail fetch landing — and keying on it would re-apply the default and reopen the
    // notes under a reader who had just closed them, for reasons that had nothing to do with them.
    val newest = state.releases.firstOrNull()?.key(0)
    var expanded by remember(newest) { mutableStateOf<String?>(newest) }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(bottom = 16.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        itemsIndexed(state.releases, key = { index, release -> release.key(index) }) { index, release
            ->
            val key = release.key(index)
            ReleaseCard(
                release = release,
                // Compared on the version code, which is what the platform compares. Two
                // releases can carry the same name and be different builds.
                installed =
                    release.version != null && state.installed?.versionCode == release.version?.versionCode,
                canInstall = canInstall,
                notesOpen = expanded == key,
                onToggleNotes = { expanded = if (expanded == key) null else key },
                onOpenUrl = onOpenUrl,
                onInstall = { onInstall(release) },
            )
            if (index < state.releases.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 20.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                )
            }
        }
    }
}

/**
 * One release.
 *
 * Not a card, despite the name. An outlined box around every entry turns a list of five releases
 * into five framed panels competing with each other and with the notes inside them; a rule between
 * plain rows reads as a list, which is what the rest of the app does.
 *
 * The two facts that decide anything — is this newer than what I have, and is it a prerelease — are
 * badges rather than grey words in a row of other grey words, and installing is a filled button
 * rather than one of two identical text buttons.
 */
@Composable
internal fun ReleaseCard(
    release: Release,
    installed: Boolean,
    canInstall: Boolean,
    notesOpen: Boolean,
    onToggleNotes: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onInstall: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val locale = currentLocale()
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = release.name ?: release.tagName.orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // On the prerelease channel this list is stable and beta merged, ordered by version
            // code, so an entry has to say which of the two it is. Unmarked, the only difference
            // would be a tag string nobody reads as a channel.
            if (release.isPrerelease == true) {
                ReleaseBadge(
                    text = stringResource(UiR.string.store_badge_prerelease),
                    container = colors.tertiaryContainer,
                    content = colors.onTertiaryContainer,
                )
            }
            if (installed) {
                Spacer(Modifier.width(6.dp))
                ReleaseBadge(
                    text = stringResource(UiR.string.store_badge_installed),
                    container = colors.secondaryContainer,
                    content = colors.onSecondaryContainer,
                )
            }
        }

        Spacer(Modifier.height(3.dp))
        // The version line doubles as the notes' disclosure. A release's tag, its date and its
        // notes are one object, so the line that names it is where you press to see more of it,
        // the way every expandable row on the platform behaves — rather than spending a second row
        // on "Show the release notes". The chevron turns rather than swapping glyphs, which says
        // the same thing without a word to read.
        val hasNotes = !release.descriptionHTML.isNullOrBlank()
        val chevron by animateFloatAsState(if (notesOpen) 180f else 0f, label = "notesChevron")
        val disclose =
            stringResource(
                if (notesOpen) UiR.string.store_release_notes_hide else UiR.string.store_release_notes
            )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier.fillMaxWidth()
                    .then(
                        if (!hasNotes) Modifier
                        else
                            Modifier.clip(RoundedCornerShape(6.dp))
                                .clickable(onClick = onToggleNotes)
                    )
                    .padding(vertical = 4.dp),
        ) {
            // The tag and the date share what is left after the chevron, and the date is served
            // first: it is a fixed handful of characters, while a tag is whatever the publisher
            // wrote and is regularly longer than the screen. Measured the other way round the tag
            // would push the date into a column one character wide.
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                // The tag, not the name: it carries the version code, which is what
                // actually decides whether the platform will accept this over what is
                // installed.
                release.tagName?.let {
                    ScrollingLabel(
                        text = it,
                        style = Mono,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                release.publishedAt.asRepositoryDate(locale)?.let {
                    if (release.tagName != null) {
                        Text(
                            text = "  ·  ",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.outlineVariant,
                        )
                    }
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            if (hasNotes) {
                Icon(
                    Icons.Rounded.ExpandMore,
                    contentDescription = disclose,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(20.dp).rotate(chevron),
                )
            }
        }

        if (hasNotes) {
            if (notesOpen) {
                Spacer(Modifier.height(8.dp))
                // Plain text at its natural height. The list is the only thing that scrolls on
                // this screen, and it stays that way.
                val notes =
                    remember(release.descriptionHTML, colors.primary) {
                        releaseNotes(
                            html = release.descriptionHTML.orEmpty(),
                            linkColor = colors.primary,
                            codeColor = colors.tertiary,
                        )
                    }
                Text(
                    text = notes,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                )
            }
        }

        Spacer(Modifier.height(6.dp))
        Row(
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            release.url?.let { url ->
                TextButton(onClick = { onOpenUrl(url) }) {
                    Text(stringResource(UiR.string.store_open_release))
                }
                Spacer(Modifier.width(8.dp))
            }
            if (canInstall && release.apks.isNotEmpty()) {
                FilledTonalButton(onClick = onInstall) {
                    Icon(
                        Icons.Rounded.Download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(UiR.string.store_install))
                }
            }
        }
    }
}

/** A fact worth noticing, as a pill rather than another grey word in a row of grey words. */
@Composable
internal fun ReleaseBadge(text: String, container: Color, content: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = content,
        modifier =
            Modifier.clip(RoundedCornerShape(8.dp))
                .background(container)
                .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
internal fun InformationTab(
    module: OnlineModule,
    summaryOverride: String?,
    listState: LazyListState,
    /** What the copy on this device declares, when the catalogue declares nothing. */
    installedScope: List<String>,
    /** Whether that copy is a legacy module, which decides how to read the catalogue's scope. */
    installedIsLegacy: Boolean,
    onOpenUrl: (String) -> Unit,
) {
    // Hoisted: the rows below are emitted from a LazyListScope, which is not a composable.
    val locale = currentLocale()
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        if (!module.summary.isNullOrBlank()) {
            item {
                InfoRow(
                    icon = Icons.Rounded.Code,
                    label = stringResource(UiR.string.store_info_summary),
                    value = summaryOverride ?: module.summary.orEmpty(),
                )
            }
        }
        item {
            // The single most useful fact before installing anything: which apps this reaches
            // into. The catalogue first, because it describes the published module. Failing that,
            // what the installed copy declares in its own APK — accurate for the build actually on
            // this device, and labelled as such so the two are not confused.
            //
            // The catalogue's list is written in the module's own vocabulary, and a legacy
            // module's is the reverse of everything else here: its "android" is the system server
            // and its "system" is the ordinary android package. The installed list beside it has
            // already been through that swap on its way out of the APK, so without this the same
            // module can name the same target two different ways in two adjacent lines.
            val published =
                module.scope
                    ?.takeIf { it.isNotEmpty() }
                    ?.let {
                        if (installedIsLegacy) swapLegacyFrameworkNames(it) else it
                    }
            InfoRow(
                icon = Icons.Rounded.TrackChanges,
                label =
                    if (published == null && installedScope.isNotEmpty())
                        stringResource(UiR.string.store_info_scope_installed)
                    else stringResource(UiR.string.store_info_scope),
                value =
                    published?.joinToString("\n")
                        ?: installedScope.takeIf { it.isNotEmpty() }?.joinToString("\n")
                        ?: stringResource(UiR.string.store_info_scope_undeclared),
            )
        }
        module.homepageUrl?.takeIf { it.isNotBlank() }?.let { url ->
            item {
                InfoRow(
                    icon = Icons.Rounded.Language,
                    label = stringResource(UiR.string.store_info_homepage),
                    value = url,
                    onClick = { onOpenUrl(url) },
                )
            }
        }
        module.sourceUrl?.takeIf { it.isNotBlank() }?.let { url ->
            item {
                InfoRow(
                    icon = Icons.Rounded.Code,
                    label = stringResource(UiR.string.store_info_source),
                    value = url,
                    onClick = { onOpenUrl(url) },
                )
            }
        }
        module.collaborators?.takeIf { it.isNotEmpty() }?.let { people ->
            item {
                InfoRow(
                    icon = Icons.Rounded.Group,
                    label = stringResource(UiR.string.store_info_collaborators),
                    value =
                        (people.mapNotNull { it.name ?: it.login } +
                                module.additionalAuthors.orEmpty().mapNotNull { it.name })
                            .joinToString(", "),
                )
            }
        }
        module.stargazerCount?.takeIf { it > 0 }?.let { stars ->
            item {
                InfoRow(
                    icon = Icons.Rounded.Star,
                    label = stringResource(UiR.string.store_info_stars),
                    value = stars.toString(),
                )
            }
        }
        module.latestReleaseTime.asRepositoryDate(locale)?.let { date ->
            item {
                InfoRow(
                    icon = Icons.Rounded.Today,
                    label = stringResource(UiR.string.store_info_updated),
                    value = date,
                )
            }
        }
        module.createdAt.asRepositoryDate(locale)?.let { date ->
            item {
                InfoRow(
                    icon = Icons.Rounded.Today,
                    label = stringResource(UiR.string.store_info_created),
                    value = date,
                )
            }
        }
    }
}

@Composable
internal fun InfoRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String,
    onClick: (() -> Unit)? = null,
) {
    ListItem(
        modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier,
        supportingContent = { Text(value) },
        leadingContent = { Icon(icon, contentDescription = null) },
    ) { Text(label) }
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
}

/** Shown only when a release ships more than one APK — an architecture split, usually. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssetSheet(release: Release, onDismiss: () -> Unit, onPick: (ReleaseAsset) -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Text(
            text = stringResource(UiR.string.store_choose_asset),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        release.apks.forEach { asset ->
            ListItem(
                modifier = Modifier.clickable { onPick(asset) },
                supportingContent = {
                    val size = Formatter.formatShortFileSize(context, asset.size)
                    val downloads =
                        asset.downloadCount?.let {
                            context.resources.getQuantityString(
                                UiR.plurals.store_asset_downloads,
                                it,
                                it,
                            )
                        }
                    Text(listOfNotNull(size, downloads).joinToString("  ·  "))
                },
                colors = sheetRowColors,
            ) { Text(asset.name.orEmpty()) }
        }
        Spacer(Modifier.navigationBarsPadding().height(16.dp))
    }
}

@Composable
internal fun RetryMessage(message: String, onRetry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(32.dp),
    ) {
        Text(
            text = message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onRetry) { Text(stringResource(UiR.string.retry)) }
    }
}
