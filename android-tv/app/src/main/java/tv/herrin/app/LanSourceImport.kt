package tv.herrin.app

import android.content.Context
import org.json.JSONObject
import java.util.UUID

/** Durable candidate and bounded progress. A phone save never replaces the working root. */
internal class LanSourceImport(private val context: Context) {
    private val prefs = context.getSharedPreferences("herrin", Context.MODE_PRIVATE)
    data class Pending(val id: String, val url: String, val state: String, val code: String,
        val displayUrl: String = TvBoxUrl.display(url), val reviewedRuntime: String = "")

    data class RuntimeConfirmation(val importId: String, val root: String, val warehouse: String,
        val pinnedJars: List<String>) {
        val identity = SourceHealthIndex.digest((listOf(root, warehouse) + pinnedJars).joinToString("\u0000"))
    }
    fun current(): Pending? = synchronized(lock) {
        val raw = prefs.getString("phone_source_import", null) ?: return@synchronized null
        val json = JSONObject(raw)
        Pending(json.getString("id"), json.getString("url"), json.getString("state"), json.optString("code"),
            json.optString("displayUrl", TvBoxUrl.display(json.getString("url"))), json.optString("reviewedRuntime"))
    }
    fun save(url: String, displayUrl: String = TvBoxUrl.display(url)): Pending = synchronized(lock) {
        val pending = Pending(UUID.randomUUID().toString(), url, "SAVED", "", displayUrl)
        write(pending); pending
    }
    fun update(id: String, state: String, code: String = ""): Boolean = synchronized(lock) {
        val pending = current()?.takeIf { it.id == id } ?: return@synchronized false
        write(pending.copy(state = state, code = code)); true
    }
    fun isActive(id: String): Boolean = synchronized(lock) {
        val pending = current() ?: return@synchronized false
        pending.id == id && pending.state == "ACTIVE" &&
            prefs.getString("tvbox_warehouse_url", "") == pending.url
    }
    fun activate(id: String): Boolean = synchronized(lock) {
        val pending = current()?.takeIf { it.id == id } ?: return@synchronized false
        val edit = prefs.edit().putString("tvbox_warehouse_url", pending.url)
        edit.putString("tvbox_warehouse_display_url", pending.displayUrl)
        if (!TvBoxUrl.same(prefs.getString("tvbox_warehouse_url", "").orEmpty(), pending.url)) {
            edit.putString("tvbox_trusted_spider_root", "").putString("tvbox_trusted_spider_jar", "").remove("tvbox_runtime_grants")
        }
        check(edit.putString("phone_source_import", encode(pending.copy(state = "ACTIVE", code = ""))).commit())
        true
    }

    /** Only the TV can review a loaded request. Saving a URL never grants execution rights. */
    fun runtimeConfirmation(importId: String?, warehouse: String, config: TvBoxConfig.Single): RuntimeConfirmation? =
        synchronized(lock) {
            val pending = current()?.takeIf { it.id == importId && isActive(it.id) } ?: return@synchronized null
            val grants = Preferences(context).tvBoxRuntimeGrants(pending.url)
            val jars = config.sites.asSequence()
                .filter { it.searchable != 0 && it.spiderApi != null && it.scriptApi == null }
                .mapNotNull { TvBoxSpiderPolicy.pinnedJar(it.jar ?: config.spiderJar.orEmpty()) }
                .distinct().sorted().toList()
            if (jars.isEmpty() || jars.all { grants.approves(warehouse, it) }) return@synchronized null
            RuntimeConfirmation(pending.id, pending.url, warehouse, jars).takeUnless {
                it.identity == pending.reviewedRuntime
            }
        }

    /** The review belongs to the active import generation, including the exact child and hashes. */
    fun reviewRuntime(request: RuntimeConfirmation, accepted: Boolean): Boolean = synchronized(lock) {
        val pending = current()?.takeIf { it.id == request.importId && isActive(it.id) &&
            TvBoxUrl.same(it.url, request.root) && it.reviewedRuntime != request.identity }
            ?: return@synchronized false
        if (request.pinnedJars.isEmpty() || request.pinnedJars.any {
            TvBoxSpiderPolicy.grantKey(request.root, request.warehouse, it) == null ||
                TvBoxSpiderPolicy.pinnedJar(it) != it
        }) return@synchronized false
        if (accepted) {
            val settings = Preferences(context)
            request.pinnedJars.forEach { settings.approveTvBoxRuntime(request.root, request.warehouse, it) }
        }
        write(pending.copy(reviewedRuntime = request.identity))
        true
    }
    fun saveFromTv(raw: String, expectedPhoneId: String?): Boolean = synchronized(lock) {
        // A phone save can arrive between the suspendable fetch and TV commit.
        // A newer candidate always owns the next application.
        if (current()?.id != expectedPhoneId) return@synchronized false
        val canonical = TvBoxUrl.normalize(raw, true) ?: return@synchronized false
        val old = prefs.getString("tvbox_warehouse_url", "").orEmpty()
        val edit = prefs.edit().putString("tvbox_warehouse_url", canonical)
            .putString("tvbox_warehouse_display_url", raw.trim())
        if (!TvBoxUrl.same(old, canonical)) {
            edit.putString("tvbox_trusted_spider_root", "").putString("tvbox_trusted_spider_jar", "").remove("tvbox_runtime_grants")
        }
        edit.commit()
    }
    fun status(id: String): JSONObject {
        val pending = current()?.takeIf { it.id == id }
        return JSONObject().put("importId", id).put("state", pending?.state ?: "SUPERSEDED")
            .put("code", pending?.code.orEmpty())
    }
    private fun encode(p: Pending) = JSONObject().put("id", p.id).put("url", p.url)
        .put("displayUrl", p.displayUrl).put("state", p.state).put("code", p.code)
        .put("reviewedRuntime", p.reviewedRuntime).toString()
    private fun write(p: Pending) { check(prefs.edit().putString("phone_source_import", encode(p)).commit()) }
    companion object {
        private val lock = Any()
        fun failure(reason: String): String = when {
            "HTTP 403" in reason -> "SOURCE_HTTP_403"
            "HTTP 404" in reason -> "SOURCE_HTTP_404"
            "WAREHOUSE_TIMEOUT" in reason -> "SOURCE_TIMEOUT"
            "WAREHOUSE_HTTP_ERROR" in reason -> "SOURCE_HTTP_ERROR"
            "WAREHOUSE_PARSE_FAILED" in reason -> "SOURCE_WAREHOUSE_PARSE_FAILED"
            "WAREHOUSE_FORMAT_INVALID" in reason -> "SOURCE_BODY_INVALID"
            "WAREHOUSE_URL_INVALID" in reason -> "SOURCE_URL_INVALID"
            "WAREHOUSE_" in reason -> "SOURCE_FETCH_FAILED"
            else -> "SOURCE_WAREHOUSE_PARSE_FAILED"
        }
    }
}
