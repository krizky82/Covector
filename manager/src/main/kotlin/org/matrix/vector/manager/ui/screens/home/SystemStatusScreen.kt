package org.matrix.vector.manager.ui.screens.home

import android.content.res.Configuration
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale
import kotlinx.coroutines.launch
import org.matrix.vector.manager.BuildConfig
import org.matrix.vector.manager.R
import org.matrix.vector.manager.data.log.CrashRecorder
import org.matrix.vector.manager.data.model.XposedApi
import org.matrix.vector.ui.R as UiR
import org.matrix.vector.ui.SharedSnackbarHost
import org.matrix.vector.ui.SnackbarTone
import org.matrix.vector.ui.copyToClipboard
import org.matrix.vector.ui.show



/** Dial code spelling "COVECTOR" on the phone keypad. */
internal const val SECRET_CODE = "*#*#26832867#*#*"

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
