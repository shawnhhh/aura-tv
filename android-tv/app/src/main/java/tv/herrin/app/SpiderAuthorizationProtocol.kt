package tv.herrin.app

import org.json.JSONArray
import org.json.JSONObject
import tv.herrin.app.spiderdialog.AuthorizationPrompt
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/** Documented subset of CatVod Runtime.dialog, matching FongMi SpiderDialog's QR/button wire format.
 * No URL polling, cookie/token extraction, browser injection or platform login bypass.
 */
internal object SpiderAuthorizationProtocol {
    const val CANCELLED_RESULT = "AUTH_USER_CANCELLED"
    const val MAX_CHARS = 350_000
    const val TIMEOUT_MS = 300_000L
    const val FOREGROUND_LIMIT_MS = 540_000L
    class Button(val id: String, val label: String, val close: Boolean, val enabled: Boolean,
                 val validate: Set<String>? = null) {
        val skipValidation: Boolean get() = validate?.isEmpty() == true
        fun validates(name: String): Boolean = validate?.contains(name) ?: true
    }
    // Deliberately not data classes: toString must never expose the QR payload.
    class Input(val name: String, val label: String, val type: String,
                val required: Boolean, val maxLength: Int, val enabled: Boolean,
                val initial: String = "", val choices: List<String> = emptyList(),
                val choiceLabels: List<String> = emptyList())
    class Options(val qr: String?, val image: String?, val buttons: List<Button>,
                  val inputs: List<Input> = emptyList(), val busy: Boolean = false, val invalid: Boolean = false,
                  val instruction: String = "")

    fun parse(raw: String): Options {
        require(raw.length <= MAX_CHARS) { "Authorization payload too large" }
        val json = JSONObject(raw)
        val rawInputs = json.optJSONArray("inputs") ?: JSONArray()
        require(rawInputs.length() <= 3) { "Authorization form has too many fields" }
        val inputs = (0 until rawInputs.length()).map { index ->
            val entry = rawInputs.getJSONObject(index)
            val name = entry.getString("name")
            require(name.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) { "Invalid authorization input name" }
            val type = entry.optString("type", "text")
            require(type in listOf("text", "password", "number", "phone", "textarea", "select")) { "Unsupported authorization input type" }
            val maximum = entry.optInt("maxLength", 512)
            require(maximum in 1..512) { "Invalid authorization input maxLength" }
            val choices = if(type == "select") {
                val array = entry.getJSONArray("options")
                require(array.length() in 1..32)
                (0 until array.length()).map { i ->
                    val option = array.get(i)
                    (if(option is JSONObject) option.getString("value") else option as String)
                        .also { require(it.length in 1..512) }
                }.also { require(it.distinct().size == it.size) }
            } else emptyList()
            val labels = choices.indices.map { i ->
                val item = entry.getJSONArray("options").get(i)
                val label = (if(item is JSONObject) item.optString("label") else item as String)
                    .filterNot(Char::isISOControl).trim().take(64)
                label.takeIf { it.isNotBlank() && !Regex("(?i)https?://|[?&](?:token|ticket|sign|auth)=").containsMatchIn(it) }
                    ?: "选项 ${i + 1}"
            }
            val initial = entry.optString("value")
            require(initial.length <= maximum && (choices.isEmpty() || initial.isEmpty() || initial in choices))
            Input(name, if (type == "password" || name.contains("pass", true) ||
                name.contains("pwd", true) || name.contains("code", true)) "网盘访问码 / 密码"
                else "授权内容", type, entry.optBoolean("required", false),
                maximum, entry.optBoolean("enabled", true), initial, choices, labels)
        }
        require(inputs.map { it.name }.distinct().size == inputs.size) { "Duplicate authorization fields" }
        val qr = json.optString("qrcode").takeIf { it.isNotEmpty() }
        val image = json.optString("image").takeIf { it.isNotEmpty() }
        require(qr == null || qr.length <= 4096) { "Authorization QR payload too large" }
        require(image == null || image.startsWith("data:image/") && image.contains(";base64,")) { "Authorization image must be embedded" }
        val array = json.optJSONArray("buttons") ?: JSONArray().put(JSONObject().put("id", "ok").put("label", "确认"))
        require(array.length() in 1..3) { "Authorization requires 1 to 3 buttons" }
        val buttons = (0 until array.length()).map { index ->
            val button = array.getJSONObject(index)
            val id = button.getString("id")
            require(id.length in 1..64) { "Invalid authorization action" }
            // Plugin messages and arbitrary labels can contain credentials. Render fixed captions only.
            val label = when (button.optString("label").lowercase()) {
                "刷新", "refresh", "重试", "retry" -> "刷新"
                "注销", "logout", "退出登录" -> "注销"
                "取消", "cancel", "关闭", "close" -> "取消"
                else -> if (index == 0) "确认" else "操作 ${index + 1}"
            }
            val validate = if (button.has("validate")) button.getJSONArray("validate").let { names ->
                (0 until names.length()).map { names.getString(it) }.toSet().also { selected ->
                    require(selected.all { name -> inputs.any { it.name == name } }) { "Unknown validation field" }
                }
            } else null
            Button(id, label, button.optBoolean("close", true), button.optBoolean("enabled", true), validate)
        }
        require(buttons.map { it.id }.distinct().size == buttons.size) { "Duplicate authorization action" }
        val instruction = AuthorizationPrompt.instruction(qr, json.optString("message", json.optString("instruction")), image != null)
        return Options(qr, image, buttons, inputs, invalid = json.optBoolean("invalid"), instruction = instruction)
    }

    fun publicPayload(raw: String): String {
        val options = parse(raw)
        return JSONObject().apply {
            options.qr?.let { put("qrcode", it) }
            options.image?.let { put("image", it) }
            options.instruction.takeIf(String::isNotBlank)?.let { put("instruction", it) }
            put("invalid", options.invalid)
            put("inputs", JSONArray().apply { options.inputs.forEach { field ->
                put(JSONObject().put("name", field.name).put("label", field.label)
                    .put("type", field.type).put("required", field.required)
                    .put("maxLength", field.maxLength).put("enabled", field.enabled).put("value", field.initial)
                    .apply { if(field.choices.isNotEmpty()) put("options", JSONArray().apply {
                        field.choices.forEachIndexed { i, value -> put(JSONObject().put("value",value).put("label",field.choiceLabels[i])) }
                    }) })
            } })
            put("buttons", JSONArray().apply { options.buttons.forEach { button ->
                put(JSONObject().put("id", button.id).put("label", button.label)
                    .put("close", button.close).put("enabled", button.enabled).apply {
                        button.validate?.let { put("validate", JSONArray(it.toList())) }
                    })
            } })
        }.toString()
    }

    fun event(id: String, values: JSONObject = JSONObject()): String =
        JSONObject().put("button", id).put("values", values).toString()

    /** Validate the app-supplied event before it reaches any plugin callback. */
    fun validatedEvent(options: Options, action: String): String? {
        val source = runCatching {
            if (action.trimStart().startsWith("{")) JSONObject(action)
            else JSONObject().put("button", action).put("values", JSONObject())
        }.getOrNull() ?: return null
        val id = source.optString("button")
        val selected = options.buttons.firstOrNull { it.id == id && it.enabled } ?: return null
        val values = source.optJSONObject("values") ?: JSONObject()
        if (values.keys().asSequence().any { name -> options.inputs.none { it.name == name } })
            return null
        val clean = JSONObject()
        for (input in options.inputs) {
            val value = values.optString(input.name)
            if (value.length > input.maxLength || (!input.enabled && value != input.initial)) return null
            if (input.choices.isNotEmpty() && value.isNotEmpty() && value !in input.choices) return null
            if (selected.validates(input.name) && input.required && input.enabled && value.isBlank()) return null
            clean.put(input.name, value)
        }
        return event(id, clean)
    }
}

/** Process-local broker. Only the current same-app IPC operation owns the callback and result. */
internal class SpiderAuthorizationSession(private val publish: (Int, String?) -> Unit) {
    private var sequence = 0
    private var active: Active? = null
    private class Active(val id: Int, var raw: String, var options: SpiderAuthorizationProtocol.Options,
                         val callback: Function<String, CompletableFuture<String>>?,
                         val result: CompletableFuture<String>) {
        var busy = false
        var action: CompletableFuture<String>? = null
    }
    @Synchronized fun show(raw: String, callback: Function<String, CompletableFuture<String>>?): CompletableFuture<String> {
        cancel()
        val options = SpiderAuthorizationProtocol.parse(raw)
        require(callback != null || options.buttons.all { it.close }) { "Nonclosing actions require a callback" }
        val current = Active(++sequence, raw, options, callback, CompletableFuture())
        active = current
        current.result.whenComplete { _, _ -> synchronized(this) {
            if (active === current) { active = null; publish(current.id, null) }
            current.action?.cancel(true)
        } }
        publish(current.id, SpiderAuthorizationProtocol.publicPayload(raw))
        return current.result
    }
    @Synchronized fun action(id: Int, buttonId: String?) {
        val current = active?.takeIf { it.id == id } ?: return
        if (buttonId == null) { cancel(); return }
        if (current.busy || buttonId.length > 2400) return
        val event = SpiderAuthorizationProtocol.validatedEvent(current.options, buttonId)
            ?: return
        val confirmed = JSONObject(event).getString("button")
        val button = current.options.buttons.firstOrNull { it.id == confirmed && it.enabled } ?: return
        if (current.callback == null) { current.result.complete(event); return }
        current.busy = true
        val future = try { current.callback.apply(event) } catch (_: Exception) {
            current.result.completeExceptionally(IllegalStateException("Authorization action failed")); return
        }
        current.action = future
        future.whenComplete { patch, error -> synchronized(this) {
            if (active !== current || current.result.isDone) return@synchronized
            current.action = null
            if (error != null) {
                current.result.completeExceptionally(IllegalStateException("Authorization action failed")); return@synchronized
            }
            try {
                val update = patch?.let(::JSONObject) ?: JSONObject()
                val merged = JSONObject(current.raw)
                for (field in listOf("qrcode", "image", "message")) if (update.has(field)) merged.put(field, update.get(field))
                // Apply source-declared states by identity, as SpiderDialog does.
                // Returned values/credentials and arbitrary error text never reach the UI.
                fun applyStates(field: String, identity: String) {
                    val patches = update.optJSONArray(field) ?: return
                    val entries = merged.optJSONArray(field) ?: JSONArray()
                    val seen = hashSetOf<String>()
                    for (i in 0 until patches.length()) {
                        val patch = patches.getJSONObject(i)
                        val name = patch.getString(identity)
                        require(seen.add(name)) { "Duplicate authorization state" }
                        val entry = (0 until entries.length()).map { entries.getJSONObject(it) }
                            .firstOrNull { it.getString(identity) == name }
                            ?: error("Unknown authorization state")
                        if (patch.has("enabled")) entry.put("enabled", patch.getBoolean("enabled"))
                    }
                }
                applyStates("buttons", "id")
                applyStates("inputs", "name")
                update.optJSONObject("values")?.let { values ->
                    for(name in values.keys()) {
                        require(current.options.inputs.any { it.name == name })
                        val fields = merged.getJSONArray("inputs")
                        (0 until fields.length()).map { fields.getJSONObject(it) }.first { it.getString("name") == name }
                            .put("value", values.getString(name))
                    }
                }
                val errors = update.optJSONObject("errors")
                require(errors == null || errors.keys().asSequence().all { name -> current.options.inputs.any { it.name == name } })
                val invalid = errors?.let { fields -> fields.keys().asSequence().any {
                    !fields.isNull(it) && fields.getString(it).isNotEmpty()
                } } == true
                merged.put("invalid", invalid)
                if (update.optBoolean("close", button.close) && !invalid) current.result.complete(event)
                else {
                    current.raw = merged.toString()
                    current.options = SpiderAuthorizationProtocol.parse(current.raw)
                    current.busy = false
                    publish(current.id, SpiderAuthorizationProtocol.publicPayload(current.raw))
                }
            } catch (_: Exception) { current.result.completeExceptionally(IllegalStateException("Invalid authorization update")) }
        } }
    }
    @Synchronized fun cancel() { active?.result?.complete(null) }
    @Synchronized fun cancel(id: Int) { if (active?.id == id) cancel() }
}
