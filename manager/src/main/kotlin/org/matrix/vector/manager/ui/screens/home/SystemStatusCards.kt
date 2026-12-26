package org.matrix.vector.manager.ui.screens.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AddToHomeScreen
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.matrix.vector.manager.R
import org.matrix.vector.manager.data.log.CrashReport
import org.matrix.vector.manager.ui.components.FrameworkState
import org.matrix.vector.ui.R as UiR
import org.matrix.vector.ui.theme.Mono



@Composable
internal fun HealthSummaryCard(
    status: FrameworkStatus,
    passed: Int,
    total: Int,
    errors: Int,
    ratio: Float,
    onCopy: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isDark = colors.background.luminance() < 0.5f
    val animatedRatio by animateFloatAsState(
        targetValue = ratio.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 600),
        label = "health ring",
    )
    val ringColor =
        when {
            status.state == FrameworkState.Inactive || status.state == FrameworkState.Mismatched ->
                if (isDark) Color(0xFFF87171) else Color(0xFFDC2626)
            errors > 0 || ratio < 1f ->
                if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
            else ->
                if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)
        }
    val trackColor = colors.onPrimaryContainer.copy(alpha = 0.16f)

    val stateText =
        when (status.state) {
            FrameworkState.Active -> stringResource(UiR.string.status_active)
            FrameworkState.Degraded -> stringResource(UiR.string.status_degraded)
            FrameworkState.Inactive -> stringResource(UiR.string.status_inactive)
            FrameworkState.Checking -> stringResource(UiR.string.status_checking)
            FrameworkState.Mismatched -> stringResource(UiR.string.status_mismatched)
        }
    val errorText =
        when (errors) {
            0 -> stringResource(UiR.string.status_errors_none)
            1 -> stringResource(UiR.string.status_error_one)
            else -> stringResource(UiR.string.status_errors_count, errors)
        }

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(colors.primaryContainer)
                .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Circular Health Ring Gauge
        Box(modifier = Modifier.size(84.dp), contentAlignment = Alignment.Center) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val stroke = 9.dp.toPx()
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawArc(
                    color = ringColor,
                    startAngle = -90f,
                    sweepAngle = 360f * animatedRatio,
                    useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "${(animatedRatio * 100).toInt()}%",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = colors.onPrimaryContainer,
                )
                Text(
                    text = "$passed/$total",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onPrimaryContainer.copy(alpha = 0.72f),
                )
            }
        }

        Spacer(Modifier.width(18.dp))

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stateText,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.onPrimaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(UiR.string.status_checks_passed, passed, total),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onPrimaryContainer.copy(alpha = 0.80f),
            )
            Spacer(Modifier.height(2.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Error Count Pill
                val errBg =
                    if (errors == 0) ringColor.copy(alpha = if (isDark) 0.22f else 0.16f)
                    else colors.errorContainer
                val errFg =
                    if (errors == 0) (if (isDark) Color(0xFF86EFAC) else Color(0xFF14532D))
                    else colors.onErrorContainer
                Row(
                    modifier =
                        Modifier.clip(RoundedCornerShape(999.dp))
                            .background(errBg)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (errors == 0) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = errFg,
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = errFg,
                    )
                }

                // Compact copy action pill
                Row(
                    modifier =
                        Modifier.clip(RoundedCornerShape(999.dp))
                            .background(colors.onPrimaryContainer.copy(alpha = 0.12f))
                            .clickable(onClick = onCopy)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = colors.onPrimaryContainer,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(UiR.string.action_copy_all),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onPrimaryContainer,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun FeatureCheckTile(check: FeatureCheck, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val isDark = colors.background.luminance() < 0.5f
    val accent =
        when (check.health) {
            Health.Good -> if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)
            Health.Warn -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
            Health.Bad -> if (isDark) Color(0xFFF87171) else Color(0xFFDC2626)
        }
    Column(
        modifier =
            modifier
                .clip(RoundedCornerShape(18.dp))
                .background(colors.surfaceContainer)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                modifier =
                    Modifier.size(30.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    check.icon,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = accent,
                )
            }
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(accent))
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = check.title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = check.value,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun GroupedInfoCard(
    title: String,
    icon: ImageVector,
    items: List<InfoItem>,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(colors.surfaceContainer)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = colors.primary,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
        items.forEachIndexed { idx, item ->
            if (idx > 0) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.35f))
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    text = item.value,
                    style = if (item.monospace) Mono else MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                )
                item.detail?.let { detail ->
                    Text(
                        text = detail,
                        style = Mono,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ModernIssueCard(issue: HealthIssue) {
    val colors = MaterialTheme.colorScheme
    val (titleRes, bodyRes) =
        when (issue) {
            HealthIssue.SepolicyNotLoaded ->
                R.string.issue_sepolicy_title to R.string.issue_sepolicy_summary
            HealthIssue.SystemServerNotInjected ->
                R.string.issue_system_server_title to R.string.issue_system_server_summary
            HealthIssue.Dex2oatWrapperBroken ->
                R.string.issue_dex2oat_title to R.string.issue_dex2oat_summary
        }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(colors.errorContainer)
                .padding(14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = colors.onErrorContainer,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(titleRes),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.onErrorContainer,
            )
            Text(
                stringResource(bodyRes),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onErrorContainer.copy(alpha = 0.85f),
            )
        }
    }
}

@Composable
internal fun CrashAlertCard(report: CrashReport, onOpenTrace: () -> Unit, onClear: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(colors.errorContainer)
                .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = colors.onErrorContainer,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.crash_recorded_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.onErrorContainer,
            )
        }
        report.root?.let { cause ->
            Text(
                "${cause.simpleType}${cause.message?.let { ": $it" }.orEmpty()}",
                style = Mono,
                color = colors.onErrorContainer.copy(alpha = 0.88f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row {
            TextButton(onClick = onOpenTrace) {
                Text(stringResource(R.string.crash_open_trace), color = colors.onErrorContainer)
            }
            TextButton(onClick = onClear) {
                Text(stringResource(R.string.crash_recorded_clear), color = colors.onErrorContainer)
            }
        }
    }
}

@Composable
internal fun AccessRoutesCard(
    presence: ManagerPresence,
    daemonAlive: Boolean,
    onCreateShortcut: () -> Unit,
    onEnableNotification: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(colors.surfaceContainer)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.launcher_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            stringResource(R.string.launcher_body),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        RouteRow(
            icon = Icons.AutoMirrored.Rounded.AddToHomeScreen,
            label = stringResource(R.string.launcher_shortcut),
            done = presence.shortcutPinned,
            action = stringResource(R.string.launcher_shortcut_create),
            enabled = presence.shortcutSupported,
            onClick = onCreateShortcut,
        )
        RouteRow(
            icon = Icons.Rounded.Notifications,
            label = stringResource(R.string.status_notification),
            done = presence.notificationEnabled,
            action = stringResource(R.string.launcher_turn_on),
            enabled = daemonAlive,
            onClick = onEnableNotification,
        )
        if (!presence.shortcutSupported && !presence.shortcutPinned) {
            Text(
                stringResource(R.string.launcher_shortcut_unsupported),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            stringResource(R.string.launcher_note, SECRET_CODE, rootManagerName(presence)),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
internal fun RouteRow(
    icon: ImageVector,
    label: String,
    done: Boolean,
    action: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (done) {
            Icon(
                Icons.Rounded.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = colors.primary,
            )
        } else {
            TextButton(onClick = onClick, enabled = enabled) {
                Text(action)
            }
        }
    }
}

@Composable
internal fun FrameworkToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onCheckedChange,
                )
                .alpha(if (enabled) 1f else 0.5f)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
