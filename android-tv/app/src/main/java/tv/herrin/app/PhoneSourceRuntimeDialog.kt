package tv.herrin.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import java.net.URI

@Composable
internal fun PhoneSourceRuntimeDialog(request: LanSourceImport.RuntimeConfirmation, respond: (Boolean) -> Unit) {
    val later = remember(request.identity) { PlacedFocusRequester() }
    val warehouse = remember(request.identity) { runCatching { URI(request.warehouse).host }.getOrNull() }
    Dialog(onDismissRequest = { respond(false) }) {
        Surface(Modifier.widthIn(max = 520.dp).testTag("phone-runtime-review"), color = Color(0xFF18191D),
            shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.padding(26.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("允许运行影视源", color = Color.White, fontSize = 24.sp)
                Text(if (warehouse == null) "允许此影视源运行组件，用于自动搜索和播放。"
                    else "允许来自 $warehouse 的影视源运行组件，用于自动搜索和播放。",
                    color = Color.White, fontSize = 17.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvButton("暂不", later.modifier().testTag("phone-runtime-later")) { respond(false) }
                    TvButton("允许", Modifier.testTag("phone-runtime-allow")) { respond(true) }
                }
            }
        }
        LaunchedEffect(later) { later.awaitAndRequest() }
    }
}
