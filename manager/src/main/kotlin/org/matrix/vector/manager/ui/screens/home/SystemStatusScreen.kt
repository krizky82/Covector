package org.matrix.vector.manager.ui.screens.home

import android.content.Context
import android.content.res.Configuration
import android.os.Build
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AddToHomeScreen
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale
import kotlinx.coroutines.launch
import org.matrix.vector.ipc.IManagerService
import org.matrix.vector.manager.BuildConfig
import org.matrix.vector.manager.R
import org.matrix.vector.manager.data.log.CrashRecorder
import org.matrix.vector.manager.data.log.CrashReport
import org.matrix.vector.manager.data.model.XposedApi
import org.matrix.vector.manager.data.model.buildStamp
import org.matrix.vector.manager.ui.components.FrameworkState
import org.matrix.vector.ui.R as UiR
import org.matrix.vector.ui.SharedSnackbarHost
import org.matrix.vector.ui.SnackbarTone
import org.matrix.vector.ui.copyToClipboard
import org.matrix.vector.ui.show
import org.matrix.vector.ui.theme.Mono

/** Dial code spelling "COVECTOR" on the phone keypad. */
private const val SECRET_CODE = "*#*#26832867#*#*"

private enum class Health {
    Good,
    Warn,
    Bad,
}

private data class FeatureCheck(
    val icon: ImageVector,
    val title: String,
    val value: String,
    val health: Health,
)

private data class InfoItem(
    val label: String,
    val value: String,
    val detail: String? = null,
    val monospace: Boolean = true,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemStatusScreen(
    onNavigateBack: () -> Unit,
    onOpenCrash: () -> Unit,
    viewModel: HomeViewModel = viewModel(factory = HomeViewModel.Factory),
) {
    val snackbars = remember { SnackbarHostState() }
    val status by viewModel.status.collectAsStateWithLifecycle()
    val device = viewModel.device
    val context = LocalContext.current
    val statusNotification by viewModel.statusNotification.collectAsStateWithLifecycle()
    val hiddenIcon by viewModel.hiddenIcon.collectAsStateWithLifecycle()
    val presence by viewModel.presence.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val copied = stringResource(UiR.string.copied)
    val shortcutRefused = stringResource(R.string.launcher_shortcut_refused)
    var crash by remember { mutableStateOf(CrashRecorder.newest(context)) }

    LaunchedEffect(Unit) { viewModel.refreshPresence() }

    val englishSections =
        remember(status, device) {
            val english =
                context.createConfigurationContext(
                    Configuration(context.resources.configuration).apply {
                        setLocale(Locale.ENGLISH)
                    }
                )
            buildReportSections(status, device, english)
        }

    val copyReport = {
        copyToClipboard(
            context,
            englishSections.joinToString("\n\n") { (heading, items) ->
                heading +
                    items.joinToString("") {
                        "\n  ${it.label}: ${it.value}${it.detail.orEmpty()}"
                    }
            },
            BuildConfig.MANAGER_PACKAGE_NAME,
        )
        scope.launch { snackbars.show(copied, SnackbarTone.Success) }
        Unit
    }

    val checks = buildFeatureChecks(status, device, context)
    val passedCount = checks.count { it.health == Health.Good }
    val totalErrors = maxOf(status.issues.size, checks.count { it.health == Health.Bad }) +
        (if (crash != null) 1 else 0)
    val healthRatio = if (checks.isEmpty()) 0f else passedCount.toFloat() / checks.size.toFloat()
    val daemonAlive = status.daemonUsable

    Scaffold(
        snackbarHost = { SharedSnackbarHost(snackbars) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.system_status)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
                actions = {
                    IconButton(onClick = copyReport) {
                        Icon(
                            Icons.Rounded.ContentCopy,
                            contentDescription = stringResource(UiR.string.action_copy_all),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier.padding(innerPadding)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Health Check Graphic Hero Card
            HealthSummaryCard(
                status = status,
                passed = passedCount,
                total = checks.size,
                errors = totalErrors,
                ratio = healthRatio,
                onCopy = copyReport,
            )

            // 2. Crash & Issue Alerts (only when present)
            crash?.let { report ->
                CrashAlertCard(
                    report = report,
                    onOpenTrace = onOpenCrash,
                    onClear = {
                        CrashRecorder.clear(context)
                        crash = null
                    },
                )
            }
            if (status.issues.isNotEmpty()) {
                status.issues.forEach { issue -> ModernIssueCard(issue) }
            }

            // 3. Features & Runtimes Visual Grid
            Text(
                stringResource(UiR.string.status_features_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                checks.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        pair.forEach { check ->
                            FeatureCheckTile(check = check, modifier = Modifier.weight(1f))
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }

            // 4. Build Information Card
            GroupedInfoCard(
                title = stringResource(R.string.info_section_build),
                icon = Icons.Rounded.Build,
                items =
                    listOf(
                        buildRow(
                            stringResource(R.string.info_framework_version),
                            status.versionLabel ?: "—",
                            status.commit,
                        ),
                        buildRow(
                            stringResource(R.string.info_manager_version),
                            "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                            BuildConfig.VERSION_HASH,
                        ),
                        InfoItem(
                            stringResource(
                                if (status.apiVersion?.let { XposedApi.isLibxposed(it) } == true)
                                    R.string.info_api_version_libxposed
                                else R.string.info_api_version
                            ),
                            status.apiVersion?.toString() ?: "—",
                        ),
                        InfoItem(stringResource(R.string.info_manager_package), context.packageName),
                    ),
            )

            // 5. Device Information Card
            GroupedInfoCard(
                title = stringResource(R.string.info_section_device),
                icon = Icons.Rounded.PhoneAndroid,
                items =
                    listOf(
                        InfoItem(
                            stringResource(R.string.info_android),
                            "${device.androidRelease} (API ${device.sdkInt})",
                        ),
                        InfoItem(stringResource(R.string.info_device), device.device, monospace = false),
                        InfoItem(stringResource(R.string.info_abi), device.abi),
                        InfoItem(
                            stringResource(UiR.string.home_kernel),
                            System.getProperty("os.version") ?: "?",
                        ),
                    ),
            )

            // 6. Framework Controls Card
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(vertical = 8.dp),
            ) {
                FrameworkToggle(
                    title = stringResource(R.string.status_notification),
                    subtitle = stringResource(R.string.status_notification_summary),
                    checked = statusNotification,
                    enabled = daemonAlive,
                    onCheckedChange = viewModel::setStatusNotification,
                )
                HorizontalDivider(
                    Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                )
                FrameworkToggle(
                    title = stringResource(R.string.force_launcher_icons),
                    subtitle = stringResource(R.string.force_launcher_icons_summary),
                    checked = hiddenIcon,
                    enabled = daemonAlive,
                    onCheckedChange = viewModel::setForcedLauncherIcons,
                )
            }

            // 7. Opening Routes Card (parasitic only; "Install as an app" removed)
            if (presence.parasitic) {
                AccessRoutesCard(
                    presence = presence,
                    daemonAlive = daemonAlive,
                    onCreateShortcut = {
                        if (!viewModel.requestShortcut()) {
                            scope.launch {
                                snackbars.show(shortcutRefused, SnackbarTone.Failure)
                            }
                        }
                    },
                    onEnableNotification = { viewModel.setStatusNotification(true) },
                )
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun HealthSummaryCard(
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
private fun FeatureCheckTile(check: FeatureCheck, modifier: Modifier = Modifier) {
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
private fun GroupedInfoCard(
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
private fun ModernIssueCard(issue: HealthIssue) {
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
private fun CrashAlertCard(report: CrashReport, onOpenTrace: () -> Unit, onClear: () -> Unit) {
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
private fun AccessRoutesCard(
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
private fun RouteRow(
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
private fun FrameworkToggle(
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

private fun rootManagerName(presence: ManagerPresence): String =
    when (presence.rootImplementation) {
        IManagerService.ROOT_MAGISK -> "Magisk"
        IManagerService.ROOT_KERNELSU -> "KernelSU"
        IManagerService.ROOT_APATCH -> "APatch"
        else -> "Magisk / KernelSU"
    }

private fun buildFeatureChecks(
    status: FrameworkStatus,
    device: DeviceInfo,
    context: Context,
): List<FeatureCheck> {
    fun str(id: Int) = context.getString(id)
    val hyosHealth =
        when (status.hyosState) {
            IManagerService.HYOS_READY -> Health.Good
            IManagerService.HYOS_DEGRADED -> Health.Warn
            IManagerService.HYOS_DISABLED -> Health.Warn
            else -> Health.Bad
        }
    val hyosLabel =
        when (status.hyosState) {
            IManagerService.HYOS_READY -> str(UiR.string.status_hyos_ready)
            IManagerService.HYOS_DEGRADED -> str(UiR.string.status_hyos_degraded)
            IManagerService.HYOS_DISABLED -> str(UiR.string.status_hyos_disabled)
            else -> str(UiR.string.status_hyos_unavailable)
        }
    val scopedText =
        if (status.hyosScopedApps >= 0) {
            context.getString(UiR.string.status_hyos_scoped_apps, status.hyosScopedApps)
        } else {
            str(UiR.string.status_hyos_scope_unknown)
        }

    return buildList {
        add(
            FeatureCheck(
                icon = Icons.Rounded.Extension,
                title = str(UiR.string.home_chip_xposed),
                value = status.apiVersion?.let { "API $it" } ?: str(UiR.string.status_inactive),
                health = if (status.state == FrameworkState.Active) Health.Good else Health.Bad,
            )
        )
        add(
            FeatureCheck(
                icon = Icons.Rounded.VerifiedUser,
                title = str(UiR.string.home_chip_zygisk),
                value =
                    if (status.systemServerInjected) str(R.string.info_injected)
                    else str(R.string.info_not_injected),
                health = if (status.systemServerInjected) Health.Good else Health.Bad,
            )
        )
        add(
            FeatureCheck(
                icon = Icons.Rounded.Security,
                title = str(R.string.info_selinux),
                value =
                    if (status.sepolicyLoaded) str(R.string.info_loaded)
                    else str(R.string.info_not_loaded),
                health = if (status.sepolicyLoaded) Health.Good else Health.Bad,
            )
        )
        if (device.sdkInt >= Build.VERSION_CODES.Q) {
            add(
                FeatureCheck(
                    icon = Icons.Rounded.Speed,
                    title = str(UiR.string.home_chip_dex2oat),
                    value = dex2oatLabel(context, status.dex2oatWrapperState),
                    health =
                        if (status.dex2oatWrapperState == IManagerService.DEX2OAT_OK) Health.Good
                        else Health.Bad,
                )
            )
        }
        add(
            FeatureCheck(
                icon = Icons.Rounded.Memory,
                title = str(UiR.string.home_chip_hyperos),
                value = hyosLabel,
                health = hyosHealth,
            )
        )
        add(
            FeatureCheck(
                icon = Icons.Rounded.Apps,
                title = "HyperOS scope",
                value = scopedText,
                health = if (status.hyosScopedApps >= 0) Health.Good else Health.Warn,
            )
        )
    }
}

private fun buildRow(label: String, number: String, reported: String?): InfoItem {
    val stamp = reported?.let { buildStamp(it) }
    val detail = stamp?.commit?.let { c -> if (stamp.modified) "$c (modified)" else c }
    return InfoItem(label = label, value = number, detail = detail)
}

private fun buildReportSections(
    status: FrameworkStatus,
    device: DeviceInfo,
    context: Context,
): List<Pair<String, List<InfoItem>>> {
    fun str(id: Int) = context.getString(id)
    val checks = buildFeatureChecks(status, device, context)
    return listOf(
        str(R.string.info_section_build) to
            listOf(
                buildRow(str(R.string.info_framework_version), status.versionLabel ?: "—", status.commit),
                buildRow(
                    str(R.string.info_manager_version),
                    "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    BuildConfig.VERSION_HASH,
                ),
                InfoItem(str(R.string.info_manager_package), context.packageName),
            ),
        str(R.string.info_section_health) to
            checks.map { InfoItem(it.title, it.value, monospace = false) },
        str(R.string.info_section_device) to
            listOf(
                InfoItem(str(R.string.info_android), "${device.androidRelease} (API ${device.sdkInt})"),
                InfoItem(str(R.string.info_device), device.device, monospace = false),
                InfoItem(str(R.string.info_abi), device.abi),
                InfoItem(str(UiR.string.home_kernel), System.getProperty("os.version") ?: "?"),
            ),
    )
}

private fun dex2oatLabel(context: Context, state: Int): String =
    context.getString(
        when (state) {
            IManagerService.DEX2OAT_OK -> R.string.info_supported
            IManagerService.DEX2OAT_CRASHED -> R.string.info_dex2oat_crashed
            IManagerService.DEX2OAT_MOUNT_FAILED -> R.string.info_dex2oat_mount_failed
            IManagerService.DEX2OAT_SELINUX_PERMISSIVE -> R.string.info_dex2oat_selinux_permissive
            IManagerService.DEX2OAT_SEPOLICY_INCORRECT -> R.string.info_dex2oat_sepolicy_incorrect
            else -> R.string.info_unsupported
        }
    )
