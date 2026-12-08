package tv.herrin.app

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * H-078 primary detail CTA: white rounded pill with black play icon and black label.
 * Keeps focus scaling strictly in GPU layer so neighbour geometry stays stationary.
 */
@Composable
internal fun DetailPlayCta(
    label: String,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
    onFocus: () -> Unit = {},
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val focusTarget = remember { Any() }
    val shape = RoundedCornerShape(24.dp)
    val scale by animateFloatAsState(
        targetValue = if (focused && !reduced) 1.045f else 1f,
        animationSpec = if (reduced) snap() else spring(dampingRatio = 0.89f, stiffness = 760f),
        label = "detail-play-cta-scale"
    )
    val liftPx = with(LocalDensity.current) { 2.dp.toPx() }
    val ink = Color(0xFF111318)
    Row(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationY = -liftPx * ((scale - 1f) / 0.045f).coerceIn(0f, 1f)
            }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) {
                    RemoteInteractionDiagnostics.focused(focusTarget)
                    onFocus()
                }
            }
            .drawWithContent {
                drawContent()
                if (focused) RemoteInteractionDiagnostics.drawn(focusTarget)
            }
            .border(if (focused) 2.5.dp else 1.dp, if (focused) Color.White else Color(0xCCFFFFFF), shape)
            .clip(shape)
            .background(Color.White)
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Canvas(Modifier.size(13.dp)) {
            drawPath(
                Path().apply {
                    moveTo(size.width * 0.2f, size.height * 0.12f)
                    lineTo(size.width * 0.9f, size.height * 0.5f)
                    lineTo(size.width * 0.2f, size.height * 0.88f)
                    close()
                },
                color = ink
            )
        }
        Text(label, color = ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * H-078 horizontal plain-text season tab: bold pure white + white bottom bar when
 * selected, muted gray when unselected, with clear focus outline for TV D-pad.
 */
@Composable
internal fun DetailSeasonTab(
    label: String,
    selected: Boolean,
    reduced: Boolean = false,
    modifier: Modifier = Modifier,
    onFocus: () -> Unit = {},
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val focusTarget = remember { Any() }
    val shape = RoundedCornerShape(8.dp)
    val scale by animateFloatAsState(
        targetValue = if (focused && !reduced) 1.03f else 1f,
        animationSpec = if (reduced) snap() else spring(dampingRatio = 0.89f, stiffness = 760f),
        label = "detail-season-tab-scale"
    )
    val textColor = when {
        focused -> Color.White
        selected -> Color.White
        else -> Color(0xFFA8B1BE)
    }
    Column(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) {
                    RemoteInteractionDiagnostics.focused(focusTarget)
                    onFocus()
                }
            }
            .drawWithContent {
                drawContent()
                if (focused) RemoteInteractionDiagnostics.drawn(focusTarget)
            }
            .border(if (focused) 2.dp else 0.dp, if (focused) Color.White else Color.Transparent, shape)
            .clip(shape)
            .background(if (focused) Color(0x28FFFFFF) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 15.sp,
            fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium
        )
        Box(
            Modifier
                .width(24.dp)
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(if (selected) Color.White else Color.Transparent)
        )
    }
}
