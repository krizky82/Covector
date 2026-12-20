package org.matrix.vector.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Glass surface with no opaque backing of its own. The host may supply [glassLayer] to apply a real
 * HyperLight backdrop; otherwise a hairline border is the only thing drawn.
 */
@Composable
fun GlassSurface(
    tint: Color = Color.Transparent,
    dark: Boolean,
    modifier: Modifier = Modifier,
    glassLayer: @Composable (Modifier) -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
  Box(modifier.clip(RoundedCornerShape(if (dark) 28.dp else 20.dp))) {
    if (tint != Color.Transparent) {
      Box(Modifier.matchParentSize().background(tint.copy(alpha = 0.12f)))
    }
    glassLayer(Modifier.matchParentSize())
    Box(Modifier.padding(16.dp), content = content)
  }
}
