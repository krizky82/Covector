package org.matrix.vector.manager.ui.screens.modules

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.border
import org.matrix.vector.ui.contextClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.matrix.vector.manager.R
import org.matrix.vector.manager.data.model.AppInfo
import org.matrix.vector.ui.AppIcon
import org.matrix.vector.ui.HyperOSPill
import org.matrix.vector.manager.ui.components.PackageActionResult
import org.matrix.vector.manager.ui.components.PackageActionSheet
import org.matrix.vector.ui.theme.Mono



/**
 * How a row came to be in the scope, which decides the ring around its icon.
 *
 * Different mechanisms can put an app in a module's scope and they behave differently when the
 * world changes — two are the module naming a target, one is only ever what you ticked, and one is
 * the framework's own doing. Rendered as an identical checkbox, a row the module asked for looks
 * exactly like a row someone went and found for themselves.
 *
 * There is deliberately no "auto-included" origin. The include-new-apps setting reacts to packages
 * installed *from now on*, and nothing records how an app already in the scope got there, so any
 * such label would be a guess. It is explained in the sheet, where it is a property of the module
 * rather than a claim about a row.
 */
internal enum class ScopeOrigin {
    /**
     * The module asked for it and fixed the list it came from: no app it did not name reaches this
     * screen. Which of the ones it did name are in the scope is still the user's — the daemon
     * refuses only targets beyond the declared set, and takes any subset of it.
     */
    Locked,
    /** The module asked for it, and it is the user's choice. */
    Requested,
    /** Nothing asked for it; it is in the scope because someone ticked it. */
    Chosen,
    /**
     * The framework put it there, and no row in the scope table records it.
     *
     * A legacy module's own app: the daemon derives that target every time it rebuilds its
     * configuration, so the tick is neither the user's nor the module's to give.
     */
    Derived,
}

@Composable
internal fun ScopeOrigin.color(): Color =
    when (this) {
        // Locked and Requested are the same claim by the module — it named this app — and the tick
        // beside either is the reader's to give or to take back, so they share the colour that
        // invites a tap. It matters most under a static scope, where the list is the declared set
        // and so every row of it is Locked: an outline meaning "not yours to change" would be
        // saying that about every row of a list the reader is expected to work through. What is
        // fixed there is which apps may be listed at all, which is a property of the list and not
        // of any row in it — the caption says so, and the dead filter button and its snackbar say
        // it in full.
        ScopeOrigin.Locked,
        ScopeOrigin.Requested -> MaterialTheme.colorScheme.primary
        ScopeOrigin.Chosen -> Color.Transparent
        // The one ring that does mean "not yours": a derived row is the only row on this screen
        // that refuses a tap, because nothing here writes it and nothing here can take it away. The
        // disabled-ish outline says so before the caption below it does.
        ScopeOrigin.Derived -> MaterialTheme.colorScheme.outline
    }

internal fun ScopeOrigin.labelRes(): Int =
    when (this) {
        ScopeOrigin.Locked -> R.string.scope_origin_locked
        ScopeOrigin.Requested -> R.string.scope_recommended
        ScopeOrigin.Chosen -> R.string.scope_origin_chosen
        ScopeOrigin.Derived -> R.string.scope_origin_derived
    }

@Composable
internal fun AppRow(
    app: AppInfo,
    enabled: Boolean,
    origin: ScopeOrigin,
    /**
     * A sentence under the package name, for a row whose behaviour a label cannot carry.
     *
     * One slot rather than one flag per case: the two rows that have something to explain — the
     * framework, and a legacy module's own app — are never the same row, and a boolean apiece
     * would grow with every one that follows.
     */
    note: Int?,
    onToggle: (Boolean) -> Unit,
    onAction: (PackageActionResult) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val ring = origin.color()

    ListItem(
        modifier =
            Modifier.contextClickable(
                    onClick = { if (enabled) onToggle(!app.isSelectedInScope) },
                    onLongClick = {
                        // The long press is where re-optimize lives, and re-optimize is the fix
                        // for a hook that silently never fires because ART inlined its target.
                        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                        menuOpen = true
                    },
                )
                .semantics { role = Role.Checkbox },
        leadingContent = {
            // The ring is drawn outside the icon rather than tinting it: an app icon is the user's
            // own landmark for finding a row and recolouring it would destroy that.
            AppIcon(
                applicationInfo = app.applicationInfo,
                contentDescription = null,
                size = 36.dp,
                modifier =
                    Modifier.border(width = 2.dp, color = ring, shape = CircleShape).padding(4.dp),
            )
        },
        supportingContent = {
            Column {
                Text(
                    ScopeViewModel.displayPackageName(app.packageName),
                    style = Mono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (app.isHyperOSHooked) HyperOSPill()
                if (origin != ScopeOrigin.Chosen) {
                    Text(
                        text = stringResource(origin.labelRes()),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ring,
                    )
                }
                // Why this row does not behave like the rest: the framework is one process shared
                // by every user, and a legacy module's own app is in the scope without anyone
                // having put it there. Both are things a checkbox cannot say.
                if (note != null) {
                    Text(
                        text = stringResource(note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        trailingContent = { Checkbox(checked = app.isSelectedInScope, onCheckedChange = null) },
        colors =
            ListItemDefaults.colors(
                containerColor = Color.Transparent
            ),
    ) { Text(app.appName) }
    if (menuOpen) {
        PackageActionSheet(
            packageName = app.packageName,
            userId = app.userId,
            appName = app.appName,
            applicationInfo = app.applicationInfo,
            isModule = false,
            onDismiss = { menuOpen = false },
            onResult = onAction,
        )
    }
}

/** States how much applying will change — so many to add, so many to remove — before it does it. */
@Composable
internal fun ApplyBar(
    added: Int,
    removed: Int,
    applying: Boolean,
    onDiscard: () -> Unit,
    onApply: () -> Unit,
) {
    Surface(tonalElevation = 3.dp, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            // The bar is the last child of the window, and this screen is a detail screen: the
            // navigation container is hidden here, so nothing above has reserved the system bars
            // and Scaffold hands its bottom slot the whole window. Without this the buttons sit
            // under three-button navigation, where what is left of them is a few pixels tall.
            //
            // Inside the Surface rather than on it, so the tonal fill still runs to the bottom
            // edge and the bar reads as one surface rather than as a strip floating above the
            // system's own. Insets already consumed count for nothing here, so the same call is
            // correct in the arrangements where a container below has taken them.
            modifier =
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.scope_pending, added, removed),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    text = stringResource(R.string.scope_apply_effect),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onDiscard, enabled = !applying) {
                Text(stringResource(R.string.scope_discard))
            }
            Button(onClick = onApply, enabled = !applying) {
                Text(stringResource(R.string.scope_apply))
            }
        }
    }
}

internal fun ScopeSort.labelRes(): Int =
    when (this) {
        ScopeSort.Relevance -> R.string.scope_sort_relevance
        ScopeSort.Name -> R.string.scope_sort_name
        ScopeSort.PackageName -> R.string.scope_sort_package
        ScopeSort.InstallTime -> R.string.scope_sort_installed
        ScopeSort.UpdateTime -> R.string.scope_sort_updated
    }
