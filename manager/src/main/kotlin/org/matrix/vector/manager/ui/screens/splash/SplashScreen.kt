package org.matrix.vector.manager.ui.screens.splash

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.matrix.vector.manager.BuildConfig
import org.matrix.vector.manager.R
import org.matrix.vector.manager.di.ServiceLocator
import org.matrix.vector.manager.logW

/** How long the animation itself needs, so the statue is never cut off mid-fade. */
private const val ANIMATION_MS = 800L

/** The longest we wait on the daemon before showing the UI anyway, in its "not activated" state. */
private const val DAEMON_TIMEOUT_MS = 2_500L

/**
 * The Winged Victory, fading and scaling in — Covector, from *Victoria*.
 *
 * The handover is gated on the daemon rather than on a fixed timer, because arriving at Home before
 * the binder is up shows "Not Activated" on a device that is activated. [DAEMON_TIMEOUT_MS] is the
 * ceiling, so a daemon that never answers costs that much and no more.
 *
 * [ANIMATION_MS] is then spent after the handshake rather than overlapped with it, so a binder that
 * resolves instantly still leaves the fade its full length instead of a flash of half-drawn artwork.
 */
@Composable
fun SplashGate(content: @Composable () -> Unit) {
    var ready by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        // The handshake first, under a ceiling; then the artwork's own duration.
        val bound =
            withTimeoutOrNull(DAEMON_TIMEOUT_MS) { ServiceLocator.service.first { it != null } }
        if (bound == null) {
            logW("splash: no daemon binder after ${DAEMON_TIMEOUT_MS}ms, continuing unactivated")
        }
        delay(ANIMATION_MS)
        ready = true
    }

    Crossfade(targetState = ready, animationSpec = tween(320), label = "splashHandoff") { done ->
        if (done) content() else WingedVictory()
    }
}

/** The splash artwork, also summoned by the header's easter egg. */
@Composable
fun WingedVictory() {
    var started by remember { mutableStateOf(false) }
    val alpha by
        animateFloatAsState(
            targetValue = if (started) 1f else 0f,
            animationSpec = tween(durationMillis = ANIMATION_MS.toInt()),
            label = "splashAlpha",
        )
    val scale by
        animateFloatAsState(
            targetValue = if (started) 1f else 0.86f,
            animationSpec = tween(durationMillis = ANIMATION_MS.toInt()),
            label = "splashScale",
        )

    val appName = stringResource(R.string.app_name)

    LaunchedEffect(Unit) { started = true }

    Box(
        modifier =
            Modifier.fillMaxSize()
                .background(Color(0xFF0A0F0E))
                .semantics { contentDescription = appName },
    ) {
        Image(
            painter = painterResource(id = R.drawable.splash_covector_bg),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().scale(scale).alpha(alpha),
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 64.dp)
                    .alpha(alpha),
        ) {
            Text(
                text = appName,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.4.sp,
                color = Color(0xFFE6F5F2),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "v${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.labelMedium,
                letterSpacing = 0.8.sp,
                color = Color(0xFF5EEAD4).copy(alpha = 0.82f),
            )
        }
    }
}
