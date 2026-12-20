package org.matrix.vector.manager.ui.components

import android.content.Context
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Arrays
import org.matrix.vector.manager.hyperlight.HyperLightSoftGlassClient

/** Applies real HyperOS4 SFG glass when HyperLight provides it; otherwise nothing is drawn. */
@Composable
fun HyperLightGlassLayer(
    enabled: Boolean,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
  if (!enabled) return
  val holder = remember { GlassClientHolder() }
  DisposableEffect(Unit) {
    onDispose { holder.stop() }
  }
  AndroidView(
      modifier = modifier,
      factory = { context: Context -> View(context) },
      update = { view ->
        val client = holder.start(view.context)
        view.post {
          val snapshot = client.snapshot
          if (!snapshot.softGlassEnabled) return@post
          val params =
              client.tuneGlassParams(
                  null,
                  HyperLightSoftGlassClient.Scene.DEFAULT,
                  HyperLightSoftGlassClient.Tint.NONE,
                  0f,
                  !dark,
                  true,
              )
          // Include the measured size so a resize refreshes SDF bounds even when params are unchanged.
          val mark = (31L * Arrays.hashCode(params) + view.width.toLong() * 100_003L + view.height).toInt()
          if (mark == view.getTag(APPLIED_TAG)) return@post
          view.setTag(APPLIED_TAG, mark)
          val blur = client.tuneGlassBlurRadius(36, 500)
          HyperLightSoftGlassClient.applySystemGlass(
              view,
              params,
              blur[0],
              blur[1],
              client.tuneBackgroundBlurRadius(100),
          )
        }
      },
  )
}

private const val APPLIED_TAG = 0x484C5348

private class GlassClientHolder {
  private var client: HyperLightSoftGlassClient? = null

  fun start(context: Context): HyperLightSoftGlassClient {
    if (client == null) {
      client =
          HyperLightSoftGlassClient(context, null, null, null, null).also {
            it.start()
            it.refreshAsync()
          }
    }
    return client!!
  }

  fun stop() {
    client?.stop()
    client = null
  }
}
