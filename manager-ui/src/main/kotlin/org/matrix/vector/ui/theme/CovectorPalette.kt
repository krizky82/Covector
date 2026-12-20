package org.matrix.vector.ui.theme

import androidx.compose.ui.graphics.Color

/** Local palette for Covector status surfaces. Material You remains the app-wide scheme. */
object CovectorPalette {
  data class Colors(
      val base: Color,
      val card: Color,
      val cardAlt: Color,
      val accent: Color,
      val warn: Color,
      val bad: Color,
      val text: Color,
      val muted: Color,
  )

  /** HyperOS4 / MIUIX tokens translated from the ZN combined webroot. */
  fun hyperos4(dark: Boolean): Colors =
      if (dark) {
        Colors(
            base = Color(0xFF000000),
            card = Color(0xFF1C1C1E),
            cardAlt = Color(0xFF242428),
            accent = Color(0xFF3482FF),
            warn = Color(0xFFFFB340),
            bad = Color(0xFFFF6961),
            text = Color(0xFFFFFFFF),
            muted = Color(0xFFA8A8AD),
        )
      } else {
        Colors(
            base = Color(0xFFF4F5F7),
            card = Color(0xFFFFFFFF),
            cardAlt = Color(0xFFE9ECF1),
            accent = Color(0xFF2F6FED),
            warn = Color(0xFFB35C00),
            bad = Color(0xFFC62828),
            text = Color(0xFF1D1B20),
            muted = Color(0xFF625B71),
        )
      }

  fun of(dark: Boolean): Colors =
      if (dark) {
        Colors(
            base = Color(0xFF0E1114),
            card = Color(0xFF171C21),
            cardAlt = Color(0xFF20262C),
            accent = Color(0xFF2FD8A6),
            warn = Color(0xFFFFB454),
            bad = Color(0xFFFF6B5B),
            text = Color(0xFFE8ECEF),
            muted = Color(0xFF9AA5AD),
        )
      } else {
        Colors(
            base = Color(0xFFF5F7F8),
            card = Color(0xFFFFFFFF),
            cardAlt = Color(0xFFEDF1F3),
            accent = Color(0xFF00796B),
            warn = Color(0xFFA85C00),
            bad = Color(0xFFC0392B),
            text = Color(0xFF182025),
            muted = Color(0xFF5F6B72),
        )
      }
}
