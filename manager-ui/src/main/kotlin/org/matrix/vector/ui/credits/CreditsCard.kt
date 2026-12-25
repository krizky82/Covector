package org.matrix.vector.ui.credits

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.matrix.vector.ui.R

@Composable
fun CreditsCard(dark: Boolean, hyperos4: Boolean = false, modifier: Modifier = Modifier) {
  val colors = MaterialTheme.colorScheme
  Card(
      modifier.fillMaxWidth(),
      shape = RoundedCornerShape(22.dp),
      colors =
          CardDefaults.cardColors(
              containerColor = colors.surfaceContainer,
              contentColor = colors.onSurface,
          ),
      elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
  ) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
      Text(
          stringResource(R.string.credits_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
          color = colors.onSurface,
      )
      Spacer(Modifier.height(6.dp))
      Text(
          stringResource(R.string.credits_maintainer),
          style = MaterialTheme.typography.bodyMedium,
          color = colors.onSurfaceVariant,
      )
      Spacer(Modifier.height(4.dp))
      Text(
          stringResource(R.string.credits_upstream),
          style = MaterialTheme.typography.bodySmall,
          color = colors.onSurfaceVariant,
      )
    }
  }
}
