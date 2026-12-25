package org.matrix.vector.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Tinted glass surface with crisp contrast in both light and dark themes.
 * When [glassLayer] supplies a real HyperLight backdrop, it sits underneath a translucent
 * surface tint (or [brush]) so foreground text always keeps reliable Material contrast.
 */
@Composable
fun GlassSurface(
    tint: Color = Color.Transparent,
    dark: Boolean,
    modifier: Modifier = Modifier,
    brush: Brush? = null,
    fillAlpha: Float? = null,
    glassLayer: @Composable (Modifier) -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
  val shape = RoundedCornerShape(24.dp)
  val rim = Color.White.copy(alpha = if (dark) 0.12f else 0.55f)
  Box(modifier.clip(shape).border(1.dp, rim, shape)) {
    glassLayer(Modifier.matchParentSize())
    when {
      brush != null -> Box(Modifier.matchParentSize().background(brush))
      tint != Color.Transparent -> {
        val alpha = fillAlpha ?: if (dark) 0.72f else 0.90f
        Box(Modifier.matchParentSize().background(tint.copy(alpha = alpha)))
      }
    }
    Box(Modifier.padding(16.dp), content = content)
  }
}
