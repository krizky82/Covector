package org.matrix.vector.manager.ui.screens.home

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.matrix.vector.manager.R
import org.matrix.vector.manager.di.ServiceLocator
import org.matrix.vector.ipc.IManagerService
import org.matrix.vector.manager.ui.components.FrameworkState
import org.matrix.vector.manager.ui.components.HyperLightGlassLayer
import org.matrix.vector.ui.GlassSurface
import org.matrix.vector.ui.R as UiR
import org.matrix.vector.ui.credits.CreditsCard

/** Covector's Home: the state of both runtimes, not a project activity feed. */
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
  val hyperos4 = themeVariant == "hyperos4"
  var showAppearance by remember { mutableStateOf(false) }
  val snackbars = remember { androidx.compose.material3.SnackbarHostState() }

  val dark =
      when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
      }

  val xposedState =
      when (status.state) {
        FrameworkState.Active -> stringResource(UiR.string.status_active)
        FrameworkState.Degraded -> stringResource(UiR.string.status_degraded)
        FrameworkState.Inactive -> stringResource(UiR.string.status_inactive)
        FrameworkState.Checking -> stringResource(UiR.string.status_checking)
        FrameworkState.Mismatched -> stringResource(UiR.string.status_mismatched)
      }
  val xposedDetail =
      buildList {
            status.apiVersion?.let { add("API $it") }
            if (status.systemServerInjected) add(stringResource(UiR.string.status_system_server))
            if (status.sepolicyLoaded) add(stringResource(UiR.string.status_sepolicy))
            if (status.dex2oatWrapperState == IManagerService.DEX2OAT_OK) add(stringResource(UiR.string.status_dex2oat))
          }
          .joinToString(" · ")
          .ifEmpty { stringResource(UiR.string.status_inactive) }

  val hyosState =
      when (status.hyosState) {
        IManagerService.HYOS_READY -> stringResource(UiR.string.status_hyos_ready)
        IManagerService.HYOS_DEGRADED -> stringResource(UiR.string.status_hyos_degraded)
        IManagerService.HYOS_DISABLED -> stringResource(UiR.string.status_hyos_disabled)
        else -> stringResource(UiR.string.status_hyos_unavailable)
      }
  val hyosDetail =
      if (status.hyosScopedApps >= 0) {
        stringResource(UiR.string.status_hyos_scoped_apps, status.hyosScopedApps)
      } else {
        stringResource(UiR.string.status_hyos_scope_unknown)
      }

  Column(
      Modifier.fillMaxSize()
          .statusBarsPadding()
          .verticalScroll(rememberScrollState())
          .padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 112.dp),
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            stringResource(UiR.string.home_tagline),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Box(
          Modifier.size(52.dp)
              .clip(CircleShape)
              .background(MaterialTheme.colorScheme.surfaceContainerHigh)
              .clickable { showAppearance = true },
          contentAlignment = Alignment.Center,
      ) {
        Icon(Icons.Rounded.Settings, contentDescription = stringResource(UiR.string.home_open_settings))
      }
    }
    Spacer(Modifier.height(16.dp))
    val heroColor = MaterialTheme.colorScheme.primaryContainer
    val onHero = MaterialTheme.colorScheme.onPrimaryContainer
    GlassSurface(
        tint = heroColor,
        dark = dark,
        modifier = Modifier.fillMaxWidth(),
        glassLayer = { m -> HyperLightGlassLayer(enabled = hyperos4, dark = dark, modifier = m) },
    ) {
      Column(Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleMedium,
            color = onHero.copy(alpha = 0.8f),
        )
        Text(
            xposedState,
            style = MaterialTheme.typography.displayMedium,
            fontWeight = FontWeight.Bold,
            color = onHero,
        )
        Text(
            "$xposedDetail · $hyosState · $hyosDetail",
            style = MaterialTheme.typography.bodyLarge,
            color = onHero.copy(alpha = 0.85f),
        )
        Spacer(Modifier.height(20.dp))
        val chips =
            listOf(
                stringResource(UiR.string.home_chip_xposed) to (status.state == FrameworkState.Active),
                stringResource(UiR.string.home_chip_zygisk) to status.systemServerInjected,
                stringResource(UiR.string.home_chip_dex2oat) to
                    (status.dex2oatWrapperState == IManagerService.DEX2OAT_OK),
                stringResource(UiR.string.home_chip_hyperos) to
                    (status.hyosState == IManagerService.HYOS_READY),
            )
        chips.chunked(2).forEach { pair ->
          Row(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            pair.forEachIndexed { i, (label, ok) ->
              if (i > 0) Spacer(Modifier.width(8.dp))
              Row(
                  Modifier.weight(1f)
                      .clickable { onOpenStatus() }
                      .clip(RoundedCornerShape(50))
                      .background(onHero.copy(alpha = 0.16f))
                      .padding(horizontal = 16.dp, vertical = 14.dp),
                  verticalAlignment = Alignment.CenterVertically,
              ) {
                Box(
                    Modifier.size(10.dp)
                        .clip(CircleShape)
                        .background(if (ok) Color(0xFF9BF6B5) else Color(0xFFFFB4AB))
                )
                Spacer(Modifier.width(10.dp))
                Text(label, color = onHero, style = MaterialTheme.typography.titleMedium)
              }
            }
          }
        }
      }
    }
    Spacer(Modifier.height(16.dp))
    DeviceCard(
        rows =
            listOf(
                Triple(Icons.Rounded.Verified, stringResource(UiR.string.home_framework), status.versionLabel ?: "…"),
                Triple(Icons.Rounded.Memory, stringResource(UiR.string.home_kernel), System.getProperty("os.version") ?: "?"),
                Triple(
                    Icons.Rounded.PhoneAndroid,
                    stringResource(UiR.string.home_android),
                    "${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})",
                ),
            )
    )
    Spacer(Modifier.height(16.dp))

    Text(
        stringResource(UiR.string.home_system_status),
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
    )
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
      SystemStatusSection(onOpenCrash = onOpenCrash, snackbars = snackbars)
    }
    TextButton(onClick = onOpenLogs) { Text(stringResource(UiR.string.status_logs_open)) }

    if (presence.parasitic && !promptDismissed) {
      Spacer(Modifier.height(12.dp))
      Text(stringResource(R.string.launcher_prompt_title), style = MaterialTheme.typography.titleSmall)
      Text(
          stringResource(R.string.launcher_prompt_body),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      TextButton(onClick = { viewModel.dismissLauncherPrompt() }) {
        Text(stringResource(UiR.string.action_dismiss))
      }
    }

    Spacer(Modifier.height(16.dp))
    CreditsCard(dark = dark, hyperos4 = hyperos4)
  }

  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
    org.matrix.vector.ui.SharedSnackbarHost(snackbars)
  }
  if (showAppearance) HomeAppearanceSheet(onDismiss = { showAppearance = false })
}

/** Grouped device facts: an icon tile, a label and a value per row, like a settings list. */
@Composable
private fun DeviceCard(rows: List<Triple<ImageVector, String, String>>) {
  Column(
      Modifier.fillMaxWidth()
          .clip(RoundedCornerShape(28.dp))
          .background(MaterialTheme.colorScheme.surfaceContainer)
          .padding(horizontal = 20.dp, vertical = 16.dp)
  ) {
    Text(stringResource(UiR.string.home_device), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
    rows.forEach { (icon, label, value) ->
      Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(44.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
          Icon(icon, contentDescription = null)
        }
        Spacer(Modifier.width(16.dp))
        Column {
          Text(label, style = MaterialTheme.typography.titleMedium)
          Text(
              value,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
  }
}
