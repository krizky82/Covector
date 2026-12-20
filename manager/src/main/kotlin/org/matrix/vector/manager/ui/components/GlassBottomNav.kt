package org.matrix.vector.manager.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrix.vector.manager.di.ServiceLocator
import org.matrix.vector.ui.navigation.NavPanels

/**
 * The dark/light the app is actually showing right now — the user's explicit choice in settings, or
 * the system's when they left it on "system". [GlassBottomNav] and [FloatingPanelNav]'s HyperOS
 * glass both need this (a light glass blur reads differently against a dark background), so it is
 * one function rather than the same `when` written out at each call site.
 */
@Composable
fun rememberEffectiveDark(): Boolean {
  val mode by ServiceLocator.settings.themeMode.collectAsStateWithLifecycle()
  val systemDark = isSystemInDarkTheme()
  return when (mode) {
    "dark" -> true
    "light" -> false
    else -> systemDark
  }
}

/** A floating, glass bottom tab bar. Uses real HyperLight SFG when available. */
@Composable
fun GlassBottomNav(
    panels: NavPanels,
    current: NavKey,
    onSelect: (NavKey) -> Unit,
    modifier: Modifier = Modifier,
    glass: ((Shape) -> Modifier)? = null,
    docked: Boolean = false,
) {
  val useDark = rememberEffectiveDark()
  val items: @Composable () -> Unit = {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
      panels.visible.forEach { destination ->
        val isSelected = destination.route == current
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier =
                Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = if (useDark) 0.38f else 0.22f)
                        else Color.Transparent
                    )
                    .clickable { onSelect(destination.route) }
                    .semantics { selected = isSelected }
                    .padding(horizontal = 14.dp, vertical = 4.dp),
        ) {
          Icon(
              if (isSelected) destination.selectedIcon else destination.icon,
              contentDescription = null,
              tint =
                  if (isSelected) MaterialTheme.colorScheme.onSurface
                  else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
          )
          Text(
              stringResource(destination.labelRes),
              style = MaterialTheme.typography.labelSmall,
              color =
                  if (isSelected) MaterialTheme.colorScheme.onSurface
                  else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
              fontWeight = if (isSelected) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
          )
        }
      }
    }
  }
  // Floating: an inset rounded pill. Docked: flush with the bottom edge at full width, extending
  // under the system navigation bar, with only the top corners rounded off.
  val shape =
      if (docked) RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
      else RoundedCornerShape(24.dp)
  val outer =
      if (docked) modifier.fillMaxWidth()
      else modifier.fillMaxWidth().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp)
  val inner =
      if (docked) Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)
      else Modifier.padding(horizontal = 6.dp, vertical = 6.dp)
  val rim = Color.White.copy(alpha = if (useDark) 0.14f else 0.42f)
  if (glass != null) {
    // Backdrop glass (HyperOS 4): the bar paints refracted, blurred app content itself.
    Box(outer.clip(shape).then(glass(shape)).border(1.dp, rim, shape).then(inner)) { items() }
  } else {
    Box(
        outer
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, rim, shape)
            .then(inner)
    ) {
      items()
    }
  }
}
