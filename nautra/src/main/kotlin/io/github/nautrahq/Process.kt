// SPDX-License-Identifier: Apache-2.0
package io.github.nautrahq

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONArray
import org.json.JSONObject

/** A running program. */
public class Process internal constructor(
    private val box: NautraBox,
    private val arguments: List<String>,
    private val onRefusal: (Refusal) -> Unit,
    private val onInterruption: (Duration) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val pieces = Channel<Output>(Channel.UNLIMITED)
    private val ended = CompletableDeferred<Int>()
    private val store = box.storage?.let(::Store)
    private val wire = Wire(box.network.endpoints) { main.post { if (isRunning) onRefusal(it) } }
    private val sizes: List<Long> = box.image.layers.map { if (it.isFile && it.canRead()) it.length() else throw NautraException.UnreadableLayer(it) }

    // Of the main thread.
    private var view: WebView? = null
    private var early: MutableList<ByteArray>? = mutableListOf() // input given before the program is up
    private var closed = false

    // Of the thread the page calls on.
    private val kernelSaid = StringBuilder()

    /** What the program writes, in order. Ends when it does. Each piece goes to one collector only. */
    public val output: Flow<Output> = pieces.receiveAsFlow()
    public val isRunning: Boolean get() = !ended.isCompleted

    init {
        main.post { if (isRunning) try { open() } catch (e: Exception) { end(NautraException.Unsupported("there is no WebView: $e")) } }
    }

    /** Waits for the program's end. Throws a [NautraException] if it did not come to one of its own. */
    public suspend fun exitCode(): Int = ended.await()

    public fun write(data: ByteArray) {
        val copy = data.copyOf()
        main.post { if (!closed) early?.add(copy) ?: give(copy) }
    }

    /** Tells the program that no more input comes. */
    public fun closeInput() {
        main.post {
            if (!closed) {
                closed = true
                if (early == null) call("finish()")
            }
        }
    }

    /** Ends the program now. What it had not yet written to its storage is lost. */
    public fun terminate() { end(NautraException.Terminated()) }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun open() {
        val view = WebView(box.context)
        this.view = view
        view.settings.apply {
            javaScriptEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            blockNetworkLoads = true // the page is served by Page below, and reaches nothing else
            allowFileAccess = false
            allowContentAccess = false
        }
        // By default a view nobody sees gives its importance up.
        view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        view.addJavascriptInterface(Bridge(), "bridge")
        view.webViewClient = Page()
        view.loadUrl("https://$HOST/box.html")
        beat(SystemClock.elapsedRealtime())
    }

    /** Notices when the app was stopped for a while. */
    private fun beat(last: Long) {
        main.postDelayed({
            if (isRunning) {
                val now = SystemClock.elapsedRealtime()
                if (now - last > LATE_MS) onInterruption((now - last).milliseconds)
                beat(now)
            }
        }, BEAT_MS)
    }

    private fun give(data: ByteArray) {
        for (at in data.indices step CHUNK) call("give('${Base64.encodeToString(data, at, minOf(CHUNK, data.size - at), Base64.NO_WRAP)}')")
    }

    private fun call(script: String) { view?.evaluateJavascript(script, null) }

    private fun end(why: NautraException) { if (ended.completeExceptionally(why)) close() }

    private fun close() {
        wire.close()
        pieces.close()
        main.post {
            early = null
            closed = true
            view?.destroy()
            view = null
        }
    }

    /** What the page calls. Calls come one at a time, on a thread of the web view's. */
    private inner class Bridge {
        @JavascriptInterface fun tell(message: String) {
            if (!isRunning) return
            val m = JSONObject(message)
            when (m.getString("t")) {
                "up" -> main.post {
                    val held = early.orEmpty()
                    early = null
                    held.forEach(::give)
                    if (closed) call("finish()")
                }
                "output" -> pieces.trySend(Output(m.getInt("fd") == 2, decode(m.getString("data"))))
                "file" -> keep { write(m.getString("path"), decode(m.getString("data"))) }
                "directory" -> keep { write(m.getString("path"), null) }
                "gone" -> keep { remove(m.getString("path")) }
                "refused" -> Refusal.Kind.entries.find { it.name.equals(m.optString("kind"), ignoreCase = true) }?.let { kind ->
                    val refusal = Refusal(kind, m.optString("name"), m.optInt("port"))
                    main.post { if (isRunning) onRefusal(refusal) }
                }
                "kernel" -> kernelSaid.appendLine(m.optString("text"))
                "unsupported" -> end(NautraException.Unsupported("WebView ${WebView.getCurrentWebViewPackage()?.versionName} lacks JavaScript Promise Integration"))
                "exit" -> if (kernelSaid.isNotEmpty()) end(NautraException.Failed(kernelSaid.trim().toString())) else if (ended.complete(m.getInt("code"))) close()
                "fail" -> end(NautraException.Failed(m.optString("why")))
            }
        }

        @JavascriptInterface fun wire(id: Int, message: String) {
            wire.ask(JSONObject(message)) { value, error -> main.post { call("answer($id,${literal(value)},${literal(error)})") } }
        }

        private fun keep(change: Store.() -> Unit) {
            try { store?.change() } catch (e: IOException) { end(NautraException.StorageFailed(e.toString())) }
        }
    }

    /** Serves the page: the library's own files, what to run, and the parts of the layers that are asked for. */
    private inner class Page : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
            try { content(request.url) } catch (_: Exception) { WebResourceResponse("text/plain", null, 404, "Not Found", emptyMap(), "".byteInputStream()) }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            end(NautraException.EndedBySystem())
            return true
        }

        private fun content(url: Uri): WebResourceResponse {
            if (url.host != HOST) throw IOException("elsewhere")
            return when (val name = url.lastPathSegment!!) {
                "config.json" -> answer("application/json", config().toString().byteInputStream())
                "layer" -> answer("application/octet-stream", part(url.number("index").toInt(), url.number("from"), url.number("count")).inputStream())
                else -> answer(TYPES.getValue(name.substringAfterLast('.')), box.context.assets.open("nautra/$name"))
            }
        }

        private fun Uri.number(name: String) = getQueryParameter(name)!!.toLong()

        private fun part(index: Int, from: Long, count: Long): ByteArray {
            require(from >= 0 && count >= 0)
            return RandomAccessFile(box.image.layers[index], "r").use { file ->
                ByteArray(minOf(count, MOST_READ, maxOf(0, sizes[index] - from)).toInt()).also { file.seek(from); file.readFully(it) }
            }
        }

        private fun answer(type: String, body: java.io.InputStream) = WebResourceResponse(type, null, 200, "OK", HEADERS, body)

        private fun config() = JSONObject().apply {
            put("arguments", JSONArray(arguments))
            put("environment", JSONArray(box.environment.map { "${it.key}=${it.value}" }.sorted()))
            put("names", JSONArray(box.network.endpoints.map { it.host }.distinct().sorted()))
            put("memoryMiB", box.memoryMiB)
            put("layers", JSONArray(sizes))
            store?.let {
                val files = JSONObject()
                it.load().forEach { (path, data) -> files.put(path, data?.let(::encode) ?: JSONObject.NULL) }
                put("storage", JSONObject().put("guest", it.storage.guestPath).put("files", files).put("immediately", JSONArray(it.storage.immediately)))
            }
        }
    }

    private companion object {
        const val HOST = "nautra.invalid" // a name that leads nowhere
        const val CHUNK = 3 shl 16 // a multiple of three, so that a piece in Base64 has no padding but the last
        const val MOST_READ = 1L shl 20
        const val BEAT_MS = 1000L
        const val LATE_MS = 3000L
        val TYPES = mapOf("html" to "text/html", "js" to "text/javascript", "mjs" to "text/javascript", "wasm" to "application/wasm")
        val HEADERS = mapOf("Cache-Control" to "no-store", "Content-Security-Policy" to "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; connect-src 'self'")

        /** A value as JavaScript writes it. */
        fun literal(value: Any?): String = if (value is String) JSONObject.quote(value) else value.toString()
    }
}

internal fun encode(data: ByteArray): String = Base64.encodeToString(data, Base64.NO_WRAP)
internal fun decode(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
