package org.matrix.vector.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** A small high-contrast pill for a row that is hooked by the HyperOS runtime. */
@Composable
fun HyperOSPill(modifier: Modifier = Modifier) {
  val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
  val containerColor = if (isDark) Color(0xFF4A3500) else Color(0xFFFFF0C2)
  val contentColor = if (isDark) Color(0xFFFFE082) else Color(0xFF5C4100)
  val rimColor = if (isDark) Color(0xFFFFD54F).copy(alpha = 0.28f) else Color(0xFFD4A017).copy(alpha = 0.35f)
  val shape = RoundedCornerShape(999.dp)
  Text(
      text = stringResource(R.string.pill_hyperos),
      style = MaterialTheme.typography.labelSmall,
      fontWeight = FontWeight.SemiBold,
      color = contentColor,
      modifier =
          modifier
              .clip(shape)
              .background(containerColor)
              .border(0.75.dp, rimColor, shape)
              .padding(horizontal = 8.dp, vertical = 2.dp),
  )
}
