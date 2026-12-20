package org.matrix.vector.ui.credits

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import org.matrix.vector.ui.theme.CovectorPalette

@Composable
fun CreditsCard(dark: Boolean, hyperos4: Boolean = false, modifier: Modifier = Modifier) {
  val c = if (hyperos4) CovectorPalette.hyperos4(dark) else CovectorPalette.of(dark)
  Card(
      modifier.fillMaxWidth(),
      colors = CardDefaults.cardColors(containerColor = c.cardAlt, contentColor = c.text),
      elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
  ) {
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
      Text(
          stringResource(R.string.credits_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
          color = c.text,
      )
      Spacer(Modifier.height(6.dp))
      Text(stringResource(R.string.credits_maintainer), color = c.muted)
      Spacer(Modifier.height(4.dp))
      Text(stringResource(R.string.credits_upstream), color = c.muted)
    }
  }
}
