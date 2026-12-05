package tv.herrin.app

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.NetworkInterface

internal class NoLanAddress : java.io.IOException()
internal fun openLanConfigServer(context: Context, applied: (String) -> Unit): LanConfigServer {
    val host = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().asSequence()
        .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList().asSequence() }
        .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
        ?: throw NoLanAddress()
    return LanConfigServer(context, host, applied)
}
internal fun configurationQr(value: String, pixels: Int = 480): Bitmap {
    val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, pixels, pixels)
    val colors = IntArray(matrix.width * matrix.height) { i ->
        if (matrix[i % matrix.width, i / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(colors, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

/** A confirmed phone belongs to the TV Activity, independently of the QR dialog. */
internal class LanConfigLifetime {
    var retained: LanConfigServer? = null
    fun close(reason: String) {
        retained?.end(reason)
        retained = null
    }
}

/** Separate modal window: QR and controls never live inside the settings LazyColumn. */
@Composable
internal fun LanConfigDialog(onDismiss: () -> Unit, onApplied: (String) -> Unit,
    serverFactory: (Context, (String) -> Unit) -> LanConfigServer = ::openLanConfigServer,
    qrFactory: ((String) -> Bitmap)? = null,
    lifetime: LanConfigLifetime? = null) {
    val context = LocalContext.current
    val qrSize = 232.dp
    val qrPixels = with(LocalDensity.current) { qrSize.roundToPx() }
    val callback by rememberUpdatedState(onApplied)
    var server by remember { mutableStateOf<LanConfigServer?>(null) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var pending by remember { mutableStateOf(false) }
    var connected by remember { mutableStateOf(false) }
    var epoch by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("正在开启临时 HTTPS 服务…") }
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(epoch) {
        var created: LanConfigServer? = null
        bitmap = null; failed = false; pending = false; connected = false
        message = "正在开启临时 HTTPS 服务…"
        // Publish the modal's skeleton before certificate/KeyStore or interface work starts.
        withFrameNanos { }
        val diagnosticStart = android.os.SystemClock.elapsedRealtime()
        HerrinPlaybackDiagnosticJournal.record("CONFIG", "DIALOG_VISIBLE")
        try {
            val existing = lifetime?.retained?.takeIf { it.hasPairedPhone() }
            val started = existing ?: withContext(Dispatchers.IO) {
                serverFactory(context) { module -> main.post { callback(module) } }
                    .also { created = it }.apply { start(5000, true) }
            }
            check(lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
            HerrinPlaybackDiagnosticJournal.record("CONFIG", "HTTPS_LISTENING",
                "MS=${(android.os.SystemClock.elapsedRealtime()-diagnosticStart).coerceAtMost(99999)}")
            server = started
            if (existing == null) {
                bitmap = withContext(Dispatchers.Default) {
                    qrFactory?.invoke(started.qr) ?: configurationQr(started.qr, qrPixels)
                }
                RuntimeDiagnostics.record("SETTINGS", "PHONE_QR_VISIBLE",
                    "MS" to (android.os.SystemClock.elapsedRealtime() - diagnosticStart))
            }
            message = "请用手机扫码，再在电视上确认配对。"
            while (!started.expired()) {
                pending = started.pairing.pending()
                connected = started.hasPairedPhone()
                if (connected) {
                    lifetime?.retained = started
                    bitmap = null
                    message = "手机已连接"
                }
                delay(350)
            }
            message = "会话已结束，请重新开启"
            failed = true
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: NoLanAddress) {
            failed = true; message = "没有可用局域网 IPv4。请检查电视网络与手机是否互通；也可使用遥控器手动配置。"
        } catch (_: Exception) {
            failed = true; message = "服务启动或二维码生成失败。请重试，或使用遥控器手动配置。"
        } finally {
            val opened = created
            if (opened != null && lifetime != null && opened.keepsApprovedPhone()) lifetime.retained = opened
            else opened?.end()
            // A cancelled attempt must not clear the next attempt's UI.
            if (server === created) {
                server = null; bitmap = null; pending = false
            }
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) server?.end("PHONE_ACTIVITY_STOPPED")
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.width(800.dp).testTag("phone-config-dialog"), color = Color(0xFF171719),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp)) {
            Column(Modifier.padding(26.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("手机扫码配置", fontSize = 26.sp, color = Color.White)
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(qrSize).background(Color.White), contentAlignment = Alignment.Center) {
                        val qr = bitmap
                        if (qr != null) Image(qr.asImageBitmap(), "手机扫码配置二维码",
                            Modifier.fillMaxSize().testTag("phone-config-qr"), filterQuality = FilterQuality.None)
                        else Text(if (connected) "手机已连接" else if (failed) "二维码不可用" else "正在准备二维码…", color = Color.Black)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("共用配对会话：TMDB、影视源、直播、NAS / 云盘。", fontSize = 16.sp, color = Color.White)
                        server?.let { current ->
                            Text(current.origin, fontSize = 17.sp, color = Color.White, modifier = Modifier.testTag("phone-config-address"))
                            Text("证书 SHA-256：\n${current.fingerprint}", fontSize = 13.sp, lineHeight = 18.sp, color = Color(0xFFD4D4D6))
                        }
                        Text("核对证书指纹后继续连接。无法核对时，请用遥控器配置。", fontSize = 14.sp, lineHeight = 20.sp, color = Color(0xFFD4D4D6))
                        Text(message, fontSize = 14.sp, lineHeight = 20.sp, color = Color.White, modifier = Modifier.testTag("phone-config-status"))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (pending) TvButton("确认此手机配对", Modifier.testTag("phone-config-approve")) { server?.confirmPairing() }
                    if (failed) TvButton("重试", Modifier.testTag("phone-config-retry")) { epoch++ }
                    TvButton("结束配置", Modifier.testTag("phone-config-close"), ) {
                        server?.end("PHONE_EXPLICITLY_ENDED")
                        lifetime?.close("PHONE_EXPLICITLY_ENDED")
                        onDismiss()
                    }
                }
            }
        }
    }
}
