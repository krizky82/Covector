package org.matrix.vector.manager.ui.screens.home

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.matrix.vector.ipc.IManagerService
import org.matrix.vector.manager.R
import org.matrix.vector.manager.data.log.CrashRecorder
import org.matrix.vector.manager.di.ServiceLocator
import org.matrix.vector.manager.ui.components.FrameworkState
import org.matrix.vector.manager.ui.components.HyperLightGlassLayer
import org.matrix.vector.ui.GlassSurface
import org.matrix.vector.ui.R as UiR
import org.matrix.vector.ui.credits.CreditsCard

private val StatusOkColor = Color(0xFF4ADE80)
private val StatusWarnColor = Color(0xFFFBBF24)
private val StatusErrorColor = Color(0xFFF87171)

/** Covector's Home: a focused, proportional overview of both runtimes and device basics. */
@Composable
fun HomeScreen(
    onOpenStatus: () -> Unit,
    onOpenCrash: () -> Unit,
    onOpenLogs: () -> Unit,
    viewModel: HomeViewModel = viewModel(factory = HomeViewModel.Factory),
) {
  val status by viewModel.status.collectAsState()
  val presence by viewModel.presence.collectAsState()
  val promptDismissed by viewModel.launcherPromptDismissed.collectAsState()
  val themeMode by ServiceLocator.settings.themeMode.collectAsState()
  val themeVariant by ServiceLocator.settings.themeVariant.collectAsState()
  val heroBgStyle by ServiceLocator.settings.heroBgStyle.collectAsState()
  val hyperos4 = themeVariant == "hyperos4"
  var showAppearance by remember { mutableStateOf(false) }
  val context = LocalContext.current
  val newestCrash = remember(context) { CrashRecorder.newest(context) }

  val dark =
      when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
      }
  val okDotColor = if (dark) StatusOkColor else Color(0xFF16A34A)
  val warnDotColor = if (dark) StatusWarnColor else Color(0xFFD97706)
  val errDotColor = if (dark) StatusErrorColor else Color(0xFFDC2626)

  val xposedState =
      when (status.state) {
        FrameworkState.Active -> stringResource(UiR.string.status_active)
        FrameworkState.Degraded -> stringResource(UiR.string.status_degraded)
        FrameworkState.Inactive -> stringResource(UiR.string.status_inactive)
        FrameworkState.Checking -> stringResource(UiR.string.status_checking)
        FrameworkState.Mismatched -> stringResource(UiR.string.status_mismatched)
      }
  val heroDotColor =
      when (status.state) {
        FrameworkState.Active -> okDotColor
        FrameworkState.Degraded -> warnDotColor
        FrameworkState.Checking -> MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.55f)
        FrameworkState.Inactive,
        FrameworkState.Mismatched -> errDotColor
      }

  val heroSubtitle =
      buildList {
            status.versionLabel?.let { add(it) }
            status.apiVersion?.let { add("API $it") }
          }
          .joinToString(" · ")
          .ifEmpty { stringResource(UiR.string.status_inactive) }

  val hyperOsRuntimePresent = hyperOsRuntimePresent()
  val effectiveHyosState =
      if (status.hyosState == IManagerService.HYOS_READY && !hyperOsRuntimePresent) {
        IManagerService.HYOS_DISABLED
      } else {
        status.hyosState
      }
  val hyosState =
      when (effectiveHyosState) {
        IManagerService.HYOS_READY ->
            if (status.hyosScopedApps >= 0) {
              stringResource(UiR.string.status_hyos_scoped_apps, status.hyosScopedApps)
            } else {
              stringResource(UiR.string.status_hyos_ready)
            }
        IManagerService.HYOS_DEGRADED -> stringResource(UiR.string.status_hyos_degraded)
        IManagerService.HYOS_DISABLED -> stringResource(UiR.string.status_hyos_disabled)
        else -> stringResource(UiR.string.status_hyos_unavailable)
      }

  val runtimeTiles =
      listOf(
          RuntimeTile(
              label = stringResource(UiR.string.home_chip_xposed),
              value = status.apiVersion?.let { "API $it" } ?: xposedState,
              ok = status.state == FrameworkState.Active,
          ),
          RuntimeTile(
              label = stringResource(UiR.string.home_chip_zygisk),
              value =
                  if (status.systemServerInjected) stringResource(R.string.info_injected)
                  else stringResource(UiR.string.status_inactive),
              ok = status.systemServerInjected,
          ),
          RuntimeTile(
              label = stringResource(UiR.string.home_chip_dex2oat),
              value =
                  if (status.dex2oatWrapperState == IManagerService.DEX2OAT_OK) {
                    stringResource(R.string.info_supported)
                  } else {
                    stringResource(UiR.string.status_degraded)
                  },
              ok = status.dex2oatWrapperState == IManagerService.DEX2OAT_OK,
          ),
          RuntimeTile(
              label = stringResource(UiR.string.home_chip_hyperos),
              value = hyosState,
              ok = effectiveHyosState == IManagerService.HYOS_READY && hyperOsRuntimePresent,
          ),
      )

  Column(
      Modifier.fillMaxSize()
          .statusBarsPadding()
          .verticalScroll(rememberScrollState())
          .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 112.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    // Compact Header
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(Modifier.weight(1f)) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            stringResource(UiR.string.home_tagline),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
      }
      Spacer(Modifier.width(12.dp))
      Box(
          Modifier.size(40.dp)
              .clip(CircleShape)
              .background(MaterialTheme.colorScheme.surfaceContainerHigh)
              .clickable { showAppearance = true },
          contentAlignment = Alignment.Center,
      ) {
        Icon(
            Icons.Rounded.Tune,
            contentDescription = stringResource(UiR.string.home_open_settings),
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurface,
        )
      }
    }

    // Hero Runtime Card (uses user-selected hero background style)
    val colors = MaterialTheme.colorScheme
    val (heroColor, onHero, heroBrush, heroAlpha) =
        when (heroBgStyle) {
          "tonal" -> Quad(colors.surfaceContainerHigh, colors.onSurface, null, 0.95f)
          "gradient" ->
              Quad(
                  colors.primaryContainer,
                  colors.onPrimaryContainer,
                  Brush.linearGradient(
                      listOf(
                          colors.primaryContainer.copy(alpha = if (dark) 0.88f else 0.95f),
                          colors.secondaryContainer.copy(alpha = if (dark) 0.78f else 0.90f),
                      )
                  ),
                  null,
              )
          "glass" ->
              Quad(
                  colors.primaryContainer,
                  colors.onPrimaryContainer,
                  null,
                  if (dark) 0.42f else 0.62f,
              )
          else -> Quad(colors.primaryContainer, colors.onPrimaryContainer, null, if (dark) 0.78f else 0.92f)
        }
    GlassSurface(
        tint = heroColor,
        dark = dark,
        brush = heroBrush,
        fillAlpha = heroAlpha,
        modifier = Modifier.fillMaxWidth(),
        glassLayer = { m -> HyperLightGlassLayer(enabled = hyperos4 || heroBgStyle == "glass", dark = dark, modifier = m) },
    ) {
      Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { onOpenStatus() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
          Box(Modifier.size(10.dp).clip(CircleShape).background(heroDotColor))
          Spacer(Modifier.width(10.dp))
          Column(Modifier.weight(1f)) {
            Text(
                xposedState,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = onHero,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                heroSubtitle,
                style = MaterialTheme.typography.bodySmall,
                color = onHero.copy(alpha = 0.78f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
          }
          Icon(
              Icons.Rounded.ChevronRight,
              contentDescription = stringResource(UiR.string.home_system_status),
              tint = onHero.copy(alpha = 0.75f),
              modifier = Modifier.size(20.dp),
          )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          runtimeTiles.chunked(2).forEach { pair ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              pair.forEach { tile ->
                RuntimeTileCard(
                    tile = tile,
                    onHero = onHero,
                    okColor = okDotColor,
                    errColor = errDotColor,
                    tileBg =
                        if (dark) onHero.copy(alpha = 0.14f)
                        else MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                    onClick = onOpenStatus,
                    modifier = Modifier.weight(1f),
                )
              }
            }
          }
        }
      }
    }

    // Conditional health / crash alert banner
    if (status.issues.isNotEmpty()) {
      AlertBanner(
          icon = Icons.Rounded.WarningAmber,
          title = stringResource(UiR.string.status_degraded),
          subtitle = "${status.issues.size} ${stringResource(UiR.string.home_system_status).lowercase()}",
          containerColor = MaterialTheme.colorScheme.errorContainer,
          contentColor = MaterialTheme.colorScheme.onErrorContainer,
          onClick = onOpenStatus,
      )
    }
    if (newestCrash != null) {
      AlertBanner(
          icon = Icons.Rounded.BugReport,
          title = stringResource(R.string.crash_recorded_title),
          subtitle = newestCrash.root?.simpleType ?: stringResource(R.string.crash_recorded_summary),
          containerColor = MaterialTheme.colorScheme.errorContainer,
          contentColor = MaterialTheme.colorScheme.onErrorContainer,
          onClick = onOpenCrash,
      )
    }

    // Device Info + Quick Actions (replaces duplicated DeviceCard + inline SystemStatusSection)
    DeviceAndActionsCard(
        rows =
            listOf(
                Triple(
                    Icons.Rounded.Smartphone,
                    stringResource(UiR.string.home_device),
                    "${viewModel.device.device} (${viewModel.device.abi})",
                ),
                Triple(
                    Icons.Rounded.PhoneAndroid,
                    stringResource(UiR.string.home_android),
                    "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                ),
                Triple(
                    Icons.Rounded.Memory,
                    stringResource(UiR.string.home_kernel),
                    System.getProperty("os.version") ?: "?",
                ),
            ),
        onOpenStatus = onOpenStatus,
        onOpenLogs = onOpenLogs,
    )

    // Styled Launcher Prompt (only when parasitic and not dismissed)
    if (presence.parasitic && !promptDismissed) {
      Column(
          Modifier.fillMaxWidth()
              .clip(RoundedCornerShape(22.dp))
              .background(MaterialTheme.colorScheme.surfaceContainerHigh)
              .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
      ) {
        Text(
            stringResource(R.string.launcher_prompt_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.launcher_prompt_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          TextButton(onClick = { viewModel.dismissLauncherPrompt() }) {
            Text(stringResource(UiR.string.action_dismiss))
          }
        }
      }
    }

    CreditsCard(dark = dark, hyperos4 = hyperos4)
  }

  if (showAppearance) HomeAppearanceSheet(onDismiss = { showAppearance = false })
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

private data class RuntimeTile(
    val label: String,
    val value: String,
    val ok: Boolean,
)

@Composable
private fun RuntimeTileCard(
    tile: RuntimeTile,
    onHero: Color,
    okColor: Color,
    errColor: Color,
    tileBg: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
  Column(
      modifier
          .clip(RoundedCornerShape(16.dp))
          .background(tileBg)
          .clickable(onClick = onClick)
          .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Box(
          Modifier.size(7.dp)
              .clip(CircleShape)
              .background(if (tile.ok) okColor else errColor)
      )
      Spacer(Modifier.width(7.dp))
      Text(
          tile.label,
          style = MaterialTheme.typography.labelLarge,
          fontWeight = FontWeight.Medium,
          color = onHero,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
    }
    Text(
        tile.value,
        style = MaterialTheme.typography.bodySmall,
        color = onHero.copy(alpha = 0.78f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun AlertBanner(
    icon: ImageVector,
    title: String,
    subtitle: String,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
) {
  Row(
      Modifier.fillMaxWidth()
          .clip(RoundedCornerShape(18.dp))
          .background(containerColor)
          .clickable(onClick = onClick)
          .padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(20.dp))
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      Text(
          title,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          color = contentColor,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
      Text(
          subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = contentColor.copy(alpha = 0.82f),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
    }
    Icon(
        Icons.Rounded.ChevronRight,
        contentDescription = null,
        tint = contentColor.copy(alpha = 0.75f),
        modifier = Modifier.size(18.dp),
    )
  }
}

@Composable
private fun DeviceAndActionsCard(
    rows: List<Triple<ImageVector, String, String>>,
    onOpenStatus: () -> Unit,
    onOpenLogs: () -> Unit,
) {
  Column(
      Modifier.fillMaxWidth()
          .clip(RoundedCornerShape(22.dp))
          .background(MaterialTheme.colorScheme.surfaceContainer)
          .padding(horizontal = 16.dp, vertical = 14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Text(
        stringResource(UiR.string.home_device),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    rows.forEach { (icon, label, value) ->
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
          Icon(
              icon,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
          Text(
              label,
              style = MaterialTheme.typography.labelLarge,
              fontWeight = FontWeight.Medium,
          )
          Text(
              value,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
    HorizontalDivider(
        Modifier.padding(top = 2.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
    )
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      QuickActionPill(
          icon = Icons.Rounded.Tune,
          label = stringResource(UiR.string.home_system_status),
          onClick = onOpenStatus,
          modifier = Modifier.weight(1f),
      )
      QuickActionPill(
          icon = Icons.Rounded.Description,
          label = stringResource(UiR.string.status_logs_open),
          onClick = onOpenLogs,
          modifier = Modifier.weight(1f),
      )
    }
  }
}

@Composable
private fun QuickActionPill(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
  Row(
      modifier
          .clip(RoundedCornerShape(14.dp))
          .background(MaterialTheme.colorScheme.surfaceContainerHigh)
          .clickable(onClick = onClick)
          .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.Center,
  ) {
    Icon(
        icon,
        contentDescription = null,
        modifier = Modifier.size(16.dp),
        tint = MaterialTheme.colorScheme.primary,
    )
    Spacer(Modifier.width(8.dp))
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
  }
}


private fun hyperOsRuntimePresent(): Boolean =
    java.io.File("/system_ext/bin/hyos_spawner").exists() ||
        java.io.File("/system/bin/hyos_spawner").exists()
