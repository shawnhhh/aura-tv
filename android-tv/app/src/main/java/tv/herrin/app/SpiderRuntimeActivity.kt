package tv.herrin.app

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import androidx.fragment.app.FragmentActivity
import androidx.activity.OnBackPressedCallback
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Real same-:spider-process window for provider code using CatVod Runtime.activity().
 * It renders no QR, login state or media. Only the provider owns those operations. */
class SpiderRuntimeActivity : FragmentActivity() {
    private var ticket: String? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ticket = intent.getStringExtra(EXTRA_TICKET)
        if (!SpiderRuntimeActivityHost.attach(ticket, this)) { finish(); return }
        setContentView(View(this))
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { SpiderRuntimeActivityHost.cancel(ticket, this@SpiderRuntimeActivity) }
        })
    }
    override fun onResume() {
        super.onResume()
        SpiderRuntimeActivityHost.resumed(ticket, this, true)
    }
    override fun onPause() {
        SpiderRuntimeActivityHost.resumed(ticket, this, false)
        super.onPause()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && window.decorView.windowToken != null) SpiderRuntimeActivityHost.ready(ticket, this)
        else if (!hasFocus) SpiderRuntimeActivityHost.windowFocusLost(ticket, this)
    }
    override fun onDestroy() {
        SpiderRuntimeActivityHost.cancel(ticket, this)
        super.onDestroy()
    }
    companion object { internal const val EXTRA_TICKET = "spider.activity.ticket" }
}

/** Operation-scoped capability, never an Application cast or cross-process Activity object. */
internal object SpiderRuntimeActivityHost {
    private class Owner(val operation: Int, val request: (String) -> Unit, val cancel: (Boolean) -> Unit,
                        val authorizationActive: (Boolean) -> Unit) {
        val diagnosticId = PlaybackDiagnosticSession.id()
        val started = android.os.SystemClock.elapsedRealtime()
        val ticket = UUID.randomUUID().toString()
        val result = CompletableFuture<Activity>()
        var requested = false
        var resumed = false
        var activity = WeakReference<Activity>(null)
        val dialogs = java.util.concurrent.CopyOnWriteArrayList<Authorization>()
        var legacyDialogOpen = false
        var legacyDialogShownAt = 0L
        var legacyDialogAppeared = CompletableFuture<Boolean>()
        var legacyDialogClosed: CompletableFuture<Boolean>? = null
    }
    private class Authorization(val result: CompletableFuture<String>) {
        var window: tv.herrin.app.spiderdialog.SpiderDialog.Presentation? = null
        lateinit var timeout: Runnable
    }
    private val lock = Any()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var owner: Owner? = null

    fun begin(operation: Int, request: (String) -> Unit, cancel: (Boolean) -> Unit,
              authorizationActive: (Boolean) -> Unit = {}) {
        val previous = synchronized(lock) { owner.also { owner = Owner(operation, request, cancel, authorizationActive) } }
        previous?.let(::finish)
    }
    fun end(operation: Int? = null) {
        val previous = synchronized(lock) {
            owner?.takeIf { operation == null || it.operation == operation }?.also { owner = null }
        }
        previous?.let(::finish)
    }
    private fun finish(value: Owner) {
        value.dialogs.forEach { it.result.cancel(true) }
        value.legacyDialogAppeared.complete(false)
        value.legacyDialogClosed?.complete(false)
        value.result.completeExceptionally(IllegalStateException("Spider activity operation ended"))
        main.post { value.activity.get()?.takeUnless { it.isFinishing || it.isDestroyed }?.finish() }
    }

    /** Original provider dialog, bound to this operation and its real window.
     * 未测试，待后续统一验证。 No host interpretation of login/cookies. */
    fun dialog(options: String, callback: java.util.function.Function<String, CompletableFuture<String>>?): CompletableFuture<String> {
        val current = synchronized(lock) { owner }
        val result = CompletableFuture<String>()
        val entry = Authorization(result)
        if (current == null) {
            result.completeExceptionally(IllegalStateException("No active Spider operation"))
            return result
        }
        synchronized(lock) {
            if (owner !== current || current.dialogs.size >= 3) {
                result.completeExceptionally(IllegalStateException("Spider authorization window is unavailable"))
                return result
            }
            current.dialogs.add(entry)
            current.authorizationActive(true)
        }
        RuntimeDiagnostics.record("AUTHORIZATION", "AUTH_REQUESTED", session = current.diagnosticId)
        val timeout = Runnable { abort(current, "AUTH_DIALOG_TIMEOUT") }
        entry.timeout = timeout
        result.whenComplete { _, _ ->
            main.removeCallbacks(timeout)
            synchronized(lock) {
                current.dialogs.remove(entry)
                if (owner === current) current.authorizationActive(current.dialogs.isNotEmpty())
            }
            RuntimeDiagnostics.record("AUTHORIZATION", if (result.isCancelled) "AUTH_REQUEST_CANCELLED" else "AUTH_REQUEST_FINISHED",
                session = current.diagnosticId)
            if (result.isCancelled) abort(current, "AUTH_DIALOG_CANCELLED", cancelled = true)
            else main.postDelayed({
                if (synchronized(lock) { owner === current })
                    current.dialogs.lastOrNull()?.takeIf { it.window != null }?.let { remaining ->
                        remaining.window?.setCovered(false)
                        main.removeCallbacks(remaining.timeout)
                        main.postDelayed(remaining.timeout, SpiderAuthorizationProtocol.TIMEOUT_MS)
                    }
            }, 180)
        }
        CompletableFuture.runAsync {
            if (result.isDone) return@runAsync
            val window = activity(current)
            main.post {
                if (result.isDone) return@post
                if (window == null || synchronized(lock) { owner !== current } ||
                    window.isFinishing || window.isDestroyed) {
                    abort(current, "AUTH_WINDOW_UNAVAILABLE")
                    result.cancel(true)
                    return@post
                }
                val guarded = callback?.let { action -> java.util.function.Function<String, CompletableFuture<String>> { event ->
                    val task = CompletableFuture<String>()
                    val provider = java.util.concurrent.atomic.AtomicReference<CompletableFuture<String>>()
                    result.whenComplete { _, _ ->
                        task.cancel(true)
                        provider.get()?.cancel(true)
                    }
                    CompletableFuture.runAsync {
                        if (task.isDone || synchronized(lock) { owner !== current }) return@runAsync
                        try {
                            val callbackResult = action.apply(event)
                            provider.set(callbackResult)
                            if (task.isCancelled) callbackResult.cancel(true)
                            else callbackResult.whenComplete { value, failure ->
                                if (failure == null) {
                                    RuntimeDiagnostics.record("AUTHORIZATION", "AUTH_CALLBACK_RETURNED",
                                        session = current.diagnosticId)
                                    task.complete(value)
                                } else {
                                    RuntimeDiagnostics.record("AUTHORIZATION", "AUTH_CALLBACK_FAILED",
                                        session = current.diagnosticId, error = failure, level = "ERROR")
                                    task.completeExceptionally(failure)
                                }
                            }
                        } catch (failure: Exception) {
                            task.completeExceptionally(failure)
                        }
                    }
                    task
                } }
                current.dialogs.filter { it !== entry && it.window != null }.forEach {
                    main.removeCallbacks(it.timeout)
                    it.window?.setCovered(true)
                }
                val presentation = try {
                    tv.herrin.app.spiderdialog.SpiderDialog.present(window as FragmentActivity, options, guarded) {
                        main.postDelayed(timeout, SpiderAuthorizationProtocol.TIMEOUT_MS)
                        val elapsed = android.os.SystemClock.elapsedRealtime() - current.started
                        RuntimeDiagnostics.record("AUTHORIZATION", "AUTH_WINDOW_SHOWN", "MS" to elapsed, session = current.diagnosticId)
                        android.util.Log.i("HerrinSpiderAuth", "event=AUTH_WINDOW_SHOWN operation_to_window_ms=$elapsed")
                    }
                } catch (failure: Exception) {
                    RuntimeDiagnostics.record("AUTHORIZATION", "AUTH_WINDOW_CREATION_FAILED",
                        session = current.diagnosticId, error = failure, level = "ERROR")
                    abort(current, "AUTH_WINDOW_CREATION_FAILED")
                    return@post
                }
                entry.window = presentation
                val original = presentation.completion
                result.whenComplete { _, _ -> if (!original.isDone) original.cancel(true) }
                original.whenComplete { value, failure ->
                    when {
                        result.isDone -> Unit
                        failure != null -> abort(current, "AUTH_DIALOG_FAILED")
                        value == null -> {
                            // Complete the dialog future with null so cooperative Spiders can
                            // handle cancellation or open a follow-up prompt without killing :spider.
                            RuntimeDiagnostics.record("AUTHORIZATION", "AUTH_DIALOG_DISMISSED", session = current.diagnosticId)
                            result.complete(null)
                        }
                        else -> {
                            RuntimeDiagnostics.record("AUTHORIZATION", "AUTH_PROVIDER_RESPONSE_RECEIVED", session = current.diagnosticId)
                            result.complete(value)
                        }
                    }
                }
            }
        }
        return result
    }

    fun activity(): Activity? = synchronized(lock) { owner }?.let(::activity)

    private fun activity(current: Owner): Activity? {
        if (synchronized(lock) { owner !== current }) return null
        current.activity.get()?.takeUnless { it.isFinishing || it.isDestroyed }?.let {
            // The real window must have completed attachment before first use.
            if (current.result.isDone && !current.result.isCompletedExceptionally) return it
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Blocking this looper would prevent the requested Activity attaching.
            SpiderNetworkTrace.event("ACTIVITY_REQUIRES_WORKER_THREAD"); return null
        }
        val start = synchronized(lock) {
            if (owner !== current) return null
            if (current.requested) false else { current.requested = true; true }
        }
        if (start) try {
            current.request(current.ticket)
            SpiderNetworkTrace.event("ACTIVITY_HOST_REQUESTED")
        } catch (_: Exception) {
            abort(current, "ACTIVITY_HOST_SEND_FAILED"); return null
        }
        return try {
            current.result.get(10, TimeUnit.SECONDS).takeUnless { it.isFinishing || it.isDestroyed }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            abort(current, "ACTIVITY_HOST_INTERRUPTED"); null
        } catch (_: java.util.concurrent.TimeoutException) {
            abort(current, "ACTIVITY_HOST_TIMEOUT"); null
        } catch (_: java.util.concurrent.ExecutionException) {
            SpiderNetworkTrace.event("ACTIVITY_HOST_UNAVAILABLE"); null
        }
    }
    fun denied(operation: Int, ticket: String?) {
        val current = synchronized(lock) { owner?.takeIf { it.operation == operation && it.ticket == ticket } } ?: return
        abort(current, "ACTIVITY_FOREGROUND_HOST_DENIED")
    }
    fun attach(ticket: String?, activity: Activity): Boolean = synchronized(lock) {
        val current = owner?.takeIf { it.requested && it.ticket == ticket && !it.result.isCompletedExceptionally }
            ?: return false
        if (current.activity.get()?.let { it !== activity } == true) return false
        current.activity = WeakReference(activity)
        true
    }
    fun resumed(ticket: String?, activity: Activity, value: Boolean) {
        val close = synchronized(lock) {
            val current = owner?.takeIf { it.ticket == ticket && it.activity.get() === activity } ?: return
            current.resumed = value
            if (!value && current.legacyDialogOpen) {
                current.legacyDialogOpen = false
                current.authorizationActive(current.dialogs.isNotEmpty())
                current.legacyDialogClosed.also { current.legacyDialogClosed = null }
            } else null
        }
        close?.complete(false)
    }
    fun ready(ticket: String?, activity: Activity) {
        val close = synchronized(lock) {
            val current = owner?.takeIf { it.ticket == ticket && it.activity.get() === activity } ?: return
            if (current.result.complete(activity)) SpiderNetworkTrace.event("ACTIVITY_REAL_WINDOW_READY")
            if (current.legacyDialogOpen) {
                current.legacyDialogOpen = false
                current.authorizationActive(current.dialogs.isNotEmpty())
                current.legacyDialogClosed.also { current.legacyDialogClosed = null }
            } else null
        }
        close?.complete(true)
    }
    fun windowFocusLost(ticket: String?, activity: Activity) {
        val (current, opened) = synchronized(lock) {
            val active = owner?.takeIf { it.ticket == ticket && it.activity.get() === activity } ?: return
            if (!active.resumed || !active.result.isDone || active.result.isCompletedExceptionally ||
                activity.isFinishing || activity.isDestroyed || active.dialogs.isNotEmpty()) return
            if (active.legacyDialogOpen) return
            active.legacyDialogOpen = true
            active.legacyDialogShownAt = android.os.SystemClock.elapsedRealtime()
            active.legacyDialogClosed = CompletableFuture()
            active.authorizationActive(true)
            active to active.legacyDialogAppeared
        }
        RuntimeDiagnostics.record("AUTHORIZATION", "LEGACY_AUTH_DIALOG_SHOWN", session = current.diagnosticId)
        opened.complete(true)
    }

    /**
     * Legacy CatVod/pan Spiders often post an AlertDialog QR window onto MainLooper
     * via Init.run(...) and return an empty playerContent string immediately.
     * Keep SpiderRuntimeActivity alive until that child dialog finishes so the user
     * can scan; return true when a real authorization interaction likely completed.
     */
    fun awaitLegacyDialogIfShown(): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val current = synchronized(lock) { owner } ?: return false
        val drained = CompletableFuture<Unit>()
        main.post { drained.complete(Unit) }
        runCatching { drained.get(1, TimeUnit.SECONDS) }
        val appeared = synchronized(lock) {
            if (owner !== current) return false
            if (current.legacyDialogOpen) true else null
        } ?: runCatching {
            current.legacyDialogAppeared.get(350, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!appeared) return false
        val (closedFuture, shownAt) = synchronized(lock) {
            if (owner !== current || !current.legacyDialogOpen) return false
            (current.legacyDialogClosed ?: return false) to current.legacyDialogShownAt
        }
        val completedNormally = try {
            closedFuture.get(SpiderAuthorizationProtocol.TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: java.util.concurrent.TimeoutException) {
            abort(current, "LEGACY_AUTH_DIALOG_TIMEOUT")
            false
        } catch (_: Exception) {
            false
        }
        if (!completedNormally) return false
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - shownAt
        RuntimeDiagnostics.record("AUTHORIZATION", "LEGACY_AUTH_DIALOG_CLOSED", "MS" to elapsedMs,
            session = current.diagnosticId)
        return elapsedMs >= 1_500L
    }

    private fun abort(current: Owner, reason: String, cancelled: Boolean = false) {
        synchronized(lock) {
            if (owner !== current) return
            owner = null
        }
        RuntimeDiagnostics.record("AUTHORIZATION", reason, session = current.diagnosticId,
            level = if (cancelled) "INFO" else "WARN")
        SpiderNetworkTrace.event(reason)
        // Retire the operation before waking a provider waiting on its dialog.
        // A provider swallowing cancellation cannot return admitted media.
        current.cancel(cancelled)
        finish(current)
    }

    fun cancel(ticket: String?, activity: Activity) {
        val current = synchronized(lock) {
            owner?.takeIf { it.ticket == ticket && it.activity.get() === activity }
        } ?: return
        abort(current, "ACTIVITY_AUTH_CANCELLED", cancelled = true)
    }
}
