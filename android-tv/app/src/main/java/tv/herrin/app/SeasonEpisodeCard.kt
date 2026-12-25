package tv.herrin.app

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A single 16:9 viewport on every TV and source. Never inflates portraits into film stills. */
@Composable
internal fun SeasonEpisodeCard(
    entry: SeasonEpisode,
    metadata: TmdbEpisodeDisplay?,
    position: WatchPosition?,
    selected: Boolean,
    reduced: Boolean,
    modifier: Modifier = Modifier,
    onFocus: () -> Unit = {},
    backdrop: String? = null,
    retryKey: Int = 0,
    onClick: () -> Unit
) = PlaybackOptionCard(entry.displayTitle, metadata, backdrop, position, selected, reduced, modifier, onFocus, retryKey, onClick)

@Composable
internal fun PlaybackOptionCard(
    title: String, metadata: TmdbEpisodeDisplay?, backdrop: String?, position: WatchPosition?,
    selected: Boolean, reduced: Boolean, modifier: Modifier = Modifier,
    onFocus: () -> Unit = {}, retryKey: Int = 0, onClick: () -> Unit
) {
    val context = LocalContext.current
    val still = metadata?.stillUrl ?: backdrop
    val density = androidx.compose.ui.platform.LocalDensity.current
    val viewport = remember(density) { with(density) {
        android.util.Size(276.dp.roundToPx(), 156.dp.roundToPx())
    } }
    val initialExact = remember(still, viewport) {
        still?.let { AuthorizedPosterCache(context).peekMemory(it, viewport = viewport) }
    }
    var image by remember(still, viewport) {
        mutableStateOf(initialExact ?: backdrop?.takeIf { it != still }?.let {
            AuthorizedPosterCache(context).peekMemory(it, viewport = viewport)
        })
    }
    LaunchedEffect(still, backdrop, viewport, retryKey) {
        if (still == null) { image = null; return@LaunchedEffect }
        val cache = AuthorizedPosterCache(context)
        cache.peekMemory(still, viewport = viewport)?.let {
            image = it
            return@LaunchedEffect
        }
        val task = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelled = { task?.isActive == false }
        // Fast disk-cache hit first so warmed episode stills paint without waiting behind network slots.
        val diskHit = withContext(Dispatchers.IO) {
            kotlinx.coroutines.runInterruptible {
                cache.load(still, cancelled = cancelled, allowNetwork = false, viewport = viewport)
            }
        }
        if (diskHit != null) {
            image = diskHit
            return@LaunchedEffect
        }
        val loaded = withContext(Dispatchers.IO) {
            kotlinx.coroutines.runInterruptible {
                cache.load(still, cancelled = cancelled, viewport = viewport)
                    ?: backdrop?.takeIf { it != still && !cancelled() }
                        ?.let { cache.load(it, cancelled = cancelled, viewport = viewport) }
            }
        }
        if (loaded != null) image = loaded
    }
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused && !reduced) 1.045f else 1f,
        if (reduced) snap() else spring(dampingRatio = 0.82f, stiffness = 420f),
        label = "season-episode-scale")
    val focusStroke by animateColorAsState(if (focused) Color.White
        else if (selected) Color(0xFF60A5FA) else Color.Transparent,
        if (reduced) snap() else tween(175), label = "season-episode-stroke")
    val badgeText = when {
        position != null && position.positionMs > 0L -> if (position.durationMs > 0L) {
            "${formatSeasonClock(position.positionMs)}/${formatSeasonClock(position.durationMs)}"
        } else {
            formatSeasonClock(position.positionMs)
        }
        metadata?.runtimeMinutes != null && metadata.runtimeMinutes > 0 ->
            formatSeasonClock(metadata.runtimeMinutes * 60_000L)
        else -> null
    }
    val displayCardTitle = remember(title, metadata?.officialTitle) {
        val official = metadata?.officialTitle?.trim().orEmpty()
        if (official.isBlank()) title
        else {
            val numberOnly = Regex("""^第\s*(\d{1,3})\s*[集话]$""").matchEntire(title.trim())?.groupValues?.get(1)
            if (numberOnly != null) "$numberOnly. $official" else "$title · $official"
        }
    }
    Column(modifier.width(276.dp).padding(horizontal = 7.dp, vertical = 6.dp).graphicsLayer {
        scaleX = scale
        scaleY = scale
    }.onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() }
        .border(2.dp, focusStroke, RoundedCornerShape(14.dp))
        .clip(RoundedCornerShape(14.dp))
        .clickable(onClick = onClick)
        .padding(4.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(10.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF24354A), Color(0xFF101A29), Color(0xFF0B111B)))),
            contentAlignment = Alignment.Center) {
            if (image != null) Image(image!!.asImageBitmap(), null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop)
            // Textual cue remains visible when TMDB has no verified still.
            if (image == null) Text("HERRIN", fontSize = 14.sp, fontWeight = FontWeight.Light,
                letterSpacing = 2.sp, color = Color(0xFF7791AB))
            Box(Modifier.align(Alignment.Center)
                .size(40.dp).clip(RoundedCornerShape(20.dp))
                .background(Color(0xB80B0F17)), contentAlignment = Alignment.Center) {
                Text("▶", color = Color.White, fontSize = 17.sp)
            }
            if (badgeText != null) {
                Box(Modifier.align(Alignment.BottomEnd)
                    .padding(end = 8.dp, bottom = if (position != null && position.positionMs > 0L) 9.dp else 8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xBF000000))
                    .padding(horizontal = 6.dp, vertical = 2.dp)) {
                    Text(badgeText, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                }
            }
            if (position != null && position.positionMs > 0L) {
                Box(Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomStart)
                    .background(Color(0x664D657A))) {
                    Box(Modifier.fillMaxWidth(position.fraction).fillMaxHeight()
                        .background(Color(0xFF3B82F6)))
                }
            }
        }
        Text(displayCardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Color.White,
            modifier = Modifier.padding(horizontal = 2.dp))
    }
}

internal fun formatSeasonClock(milliseconds: Long): String {
    val seconds = (milliseconds.coerceAtLeast(0) / 1000)
    val minutes = seconds / 60
    return if (minutes >= 60) "%d:%02d:%02d".format(minutes / 60, minutes % 60, seconds % 60)
        else "%02d:%02d".format(minutes, seconds % 60)
}
