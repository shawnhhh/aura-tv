package tv.herrin.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Player floating prompts:
 * - Bottom-right white rounded pill "跳过片头" matching NetEase Popcorn style when inside an intro window.
 * - Bottom-center translucent pill "再按一次退出播放" after the first Back press during playback.
 */
@Composable
internal fun BoxScope.SkipIntroAndExitOverlays(
    showSkipIntro: Boolean,
    controlsVisible: Boolean,
    showExitHint: Boolean,
    onSkipIntro: () -> Unit
) {
    AnimatedVisibility(
        visible = showSkipIntro,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(end = 44.dp, bottom = if (controlsVisible) 138.dp else 72.dp)
    ) {
        val shape = RoundedCornerShape(12.dp)
        Box(
            modifier = Modifier
                .testTag("player-skip-intro")
                .clip(shape)
                .background(Color(0xF5F6F8FB))
                .border(1.5.dp, Color.White, shape)
                .focusProperties { canFocus = false }
                .clickable(onClick = onSkipIntro)
                .padding(horizontal = 22.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "跳过片头",
                color = Color(0xFF10141A),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }

    AnimatedVisibility(
        visible = showExitHint,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = if (controlsVisible) 144.dp else 64.dp)
    ) {
        val shape = RoundedCornerShape(10.dp)
        Box(
            modifier = Modifier
                .testTag("player-back-exit-hint")
                .clip(shape)
                .background(Color(0xE8F4F6FA))
                .padding(horizontal = 22.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "再按一次退出播放",
                color = Color(0xFF11151C),
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}
