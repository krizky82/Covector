package org.matrix.vector.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** A small pill for a row that is hooked by the HyperOS runtime. */
@Composable
fun HyperOSPill(modifier: Modifier = Modifier) {
  Text(
      text = stringResource(R.string.pill_hyperos),
      style = MaterialTheme.typography.labelSmall,
      fontWeight = FontWeight.SemiBold,
      color = MaterialTheme.colorScheme.tertiary,
      modifier =
          modifier
              .clip(RoundedCornerShape(999.dp))
              .background(MaterialTheme.colorScheme.tertiaryContainer)
              .padding(horizontal = 8.dp, vertical = 2.dp),
  )
}
