package tv.herrin.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.sp
import java.util.Locale

@Composable
internal fun SubtitleAdjustment(clock: SubtitleClock) {
    val offset = clock.offset
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text(String.format(Locale.ROOT, "偏移 %+.1f 秒", offset / 1000.0), color = Color.White,
            fontSize = 14.sp, modifier = Modifier.testTag("subtitle-offset"))
        PlayerTextButton({ clock.adjust(null) },Modifier.testTag("subtitle-default")) { Text("恢复默认", fontSize = 13.sp) }
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
        for (delta in listOf(-500L,-100L,100L,500L)) {
            PlayerTextButton({ clock.adjust(delta) },Modifier.weight(1f).testTag("subtitle-step-$delta")) {
                Text((if (delta < 0) "提前" else "延后") + "\n" + (if (kotlin.math.abs(delta)==100L) "0.1s" else "0.5s"),
                    fontSize = 12.sp, lineHeight = 15.sp)
            }
        }
    }
}
