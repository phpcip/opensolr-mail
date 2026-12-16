package com.opensolr.mail.ui

import com.opensolr.mail.Outside
import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import com.opensolr.mail.data.AccountStore
import com.opensolr.mail.data.Attachment
import com.opensolr.mail.jmap.Jmap
import kotlinx.coroutines.runBlocking
import java.io.File

/** One message body. Scripts never run; remote images only when allowed; inline images (cid:) come from the message itself. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MailWebView(html: String, acc: String, attachments: List<Attachment>, remoteImages: Boolean, modifier: Modifier = Modifier, onEdgeDrag: (Float) -> Unit = {}, onEdgeFling: (Float) -> Unit = {}, onZoomed: (Boolean) -> Unit = {}, attempt: Int = 0, onPictureMissing: () -> Unit = {}) {
    val pictureMissing by androidx.compose.runtime.rememberUpdatedState(onPictureMissing)
    val zoomedNow by androidx.compose.runtime.rememberUpdatedState(onZoomed)
    val textZoom = com.opensolr.mail.data.AppPrefs(androidx.compose.ui.platform.LocalContext.current).textScale
    val edgeDrag by androidx.compose.runtime.rememberUpdatedState(onEdgeDrag)
    val edgeFling by androidx.compose.runtime.rememberUpdatedState(onEdgeFling)
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val paper = com.opensolr.mail.ui.theme.LocalPalette.current.paper
    if (NoWebView(modifier)) return
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            FitWebView(ctx).apply {
                setBackgroundColor(paper.toArgb())
                // In the dark theme the message is darkened by the WebView itself, its own colours included,
                // instead of standing as a white block.
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.ALGORITHMIC_DARKENING)) {
                    androidx.webkit.WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, dark)
                }
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                isVerticalScrollBarEnabled = false
                // Read normally, the conversation scrolls the message along with everything else, smooth and with its
                // fling. Zoomed in, a finger on the message belongs to the message: it pans in every direction at once,
                // and only past its top or bottom does the drag go on to the conversation. Two fingers always zoom.
                onZoom = { z -> zoomedNow(z) }
                @SuppressLint("ClickableViewAccessibility")
                var lastY = 0f
                var edge = false
                var tracker: android.view.VelocityTracker? = null
                // Double tap zooms in where it lands and, zoomed, back out to the whole message. The page is marked
                // mobile-sized, and the WebView gives such pages no double tap of its own.
                val doubleTap = android.view.GestureDetector(ctx, object : android.view.GestureDetector.SimpleOnGestureListener() {
                    override fun onDoubleTapEvent(e: android.view.MotionEvent): Boolean {
                        if (e.actionMasked == android.view.MotionEvent.ACTION_UP) {
                            val x = e.x
                            val y = e.y
                            post { doubleTapZoom(x, y) }
                        }
                        return true
                    }
                })
                setOnTouchListener { v, e ->
                    if (!(v as FitWebView).synthetic) doubleTap.onTouchEvent(e)
                    if (e.actionMasked == android.view.MotionEvent.ACTION_POINTER_DOWN) v.parent?.requestDisallowInterceptTouchEvent(true)
                    if (!v.zoomed) return@setOnTouchListener false
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            lastY = e.rawY; edge = false
                            tracker?.recycle(); tracker = android.view.VelocityTracker.obtain()
                        }
                        android.view.MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1) {
                            val dy = e.rawY - lastY
                            lastY = e.rawY
                            // Past the message's top or bottom the drag moves the conversation instead.
                            edge = dy != 0f && !v.canScrollVertically(if (dy < 0) 1 else -1)
                            if (edge) edgeDrag(dy)
                        }
                        android.view.MotionEvent.ACTION_UP -> {
                            tracker?.let { t -> t.addMovement(e); t.computeCurrentVelocity(1000); if (edge) edgeFling(t.yVelocity) }
                            tracker?.recycle(); tracker = null
                        }
                        android.view.MotionEvent.ACTION_CANCEL -> { tracker?.recycle(); tracker = null }
                    }
                    if (e.actionMasked != android.view.MotionEvent.ACTION_UP) tracker?.addMovement(android.view.MotionEvent.obtain(e).also { it.setLocation(e.rawX, e.rawY) })
                    false
                }
                webViewClient = MailClient(ctx, acc, attachments) { post { pictureMissing() } }
            }
        },
        update = { w ->
            w.setBackgroundColor(paper.toArgb())
            // The reader's text size, from Preferences.
            w.settings.textZoom = textZoom
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.ALGORITHMIC_DARKENING)) {
                androidx.webkit.WebSettingsCompat.setAlgorithmicDarkeningAllowed(w.settings, dark)
            }
            // This setting stops the message's own pictures (cid:) too, so with any of those it stays off and the client
            // alone turns away what comes from the web.
            w.settings.blockNetworkImage = !remoteImages && !html.contains("cid:", ignoreCase = true)
            w.settings.blockNetworkLoads = !remoteImages
            (w.webViewClient as? MailClient)?.let { it.attachments = attachments; it.remote = remoteImages }
            val doc = "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
                "<style>body{margin:12px;font-family:sans-serif;font-size:15px;line-height:1.45;color:#111;overflow-wrap:break-word}td,th{overflow-wrap:normal;word-break:normal}" +
                "img{max-width:100%;height:auto}pre{white-space:pre-wrap}blockquote{margin:0 0 0 8px;padding-left:8px;border-left:2px solid #d9d4cc}" +
                "</style></head><body>" +
                html + "</body></html>"
            // Allowing pictures, or asking again for the message's own, loads the message again, so they appear at once.
            val tag = (doc.hashCode() * 31 + attempt) * 31 + if (remoteImages) 1 else 0
            if (w.tag != tag) {
                w.tag = tag
                w.loadDataWithBaseURL(null, doc, "text/html", "utf-8", null)
            }
        },
        // Only dropped, its memory in the web process would wait for the garbage collector.
        onRelease = { w -> w.stopLoading(); w.destroy() },
    )
}

private class MailClient(private val context: Context, private val acc: String, var attachments: List<Attachment>, private val onPictureMissing: () -> Unit) : WebViewClient() {

    /** Whether anything may be fetched from the web for this message. */
    @Volatile var remote = false

    /** A message wider than the screen (a fixed-width newsletter) opens zoomed out to fit it; one that fits is left as it is. */
    override fun onPageFinished(view: WebView, url: String?) {
        (view as? FitWebView)?.fitWidthSoon()
    }

    /** After a zoom the WebView takes the height of its zoomed content, so the whole message can be reached. */
    override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
        (view as? FitWebView)?.scaleChanged(newScale)
        view.post { view.requestLayout() }
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val uri = request.url
        if (uri.scheme == "http" || uri.scheme == "https" || uri.scheme == "mailto" || uri.scheme == "tel") {
            Outside.web(context, uri)
        }
        return true
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val uri: Uri = request.url
        if (uri.scheme != "cid") return if (remote || uri.scheme?.lowercase() !in WEB) null else blank()
        val cid = uri.schemeSpecificPart.trim('<', '>')
        val att = attachments.firstOrNull { it.cid?.trim('<', '>') == cid } ?: return empty()
        val account = AccountStore.get(context).get(acc) ?: return empty()
        return runCatching {
            val dir = File(context.cacheDir, "attachments/inline").apply { mkdirs() }
            val file = File(dir, att.blobId.filter { it.isLetterOrDigit() || it == '-' || it == '_' })
            if (!file.exists()) runBlocking { Jmap(context, account).download(att.blobId, att.name, att.type, file) }
            WebResourceResponse(att.type.ifBlank { "image/*" }, null, file.inputStream())
        }.getOrElse { onPictureMissing(); empty() }
    }

    // An empty picture where one from the web is not allowed: no broken-picture mark, nothing asked from its sender.
    private fun blank() = WebResourceResponse("image/gif", null, 200, "OK", mapOf("Cache-Control" to "no-store"), BLANK.inputStream())

    private companion object {
        val WEB = setOf("http", "https", "ftp", "ws", "wss")
        val BLANK: ByteArray = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", android.util.Base64.DEFAULT)
    }

    // Never kept, so a picture asked for again is really asked for.
    private fun empty() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", mapOf("Cache-Control" to "no-store"), "".byteInputStream())
}

/** The message WebView, able to tell how wide its content is, to open every message fitted to the screen. */
/** The phone's WebView can be turned off like any app: then a line says so where the text would be. True when it is off. */
@Composable
fun NoWebView(modifier: Modifier = Modifier): Boolean {
    val off = androidx.compose.runtime.remember { WebView.getCurrentWebViewPackage() == null }
    if (off) androidx.compose.material3.Text(
        androidx.compose.ui.res.stringResource(com.opensolr.mail.R.string.no_webview),
        style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
        color = com.opensolr.mail.ui.theme.LocalPalette.current.ink, modifier = modifier,
    )
    return off
}

private class FitWebView(context: Context) : WebView(context) {
    private var fitted = false
    /** The scale the message opened at (fitted to the screen); zoomed means clearly larger than that. */
    private var baseScale = 0f
    var zoomed = false
        private set
    var onZoom: ((Boolean) -> Unit)? = null

    /** Destroyed: what was put off until later must not touch it any more. */
    private var gone = false

    override fun destroy() {
        gone = true
        super.destroy()
    }

    /** Called for each new message: once it is laid out, zoom out so its full width shows. */
    fun fitWidthSoon() {
        fitted = false
        baseScale = 0f
        setZoomed(false)
        postDelayed({ fitWidth() }, 60)
        postDelayed({ fitWidth() }, 400)
        @Suppress("DEPRECATION")
        postDelayed({ if (!gone && baseScale == 0f) baseScale = scale }, 800)
    }

    /** True while the pinch of a double tap is being played, so it is not taken for taps of its own. */
    var synthetic = false
        private set

    /** Zoomed in: back to the size the message opened at. Otherwise twice as close, around the point tapped. */
    fun doubleTapZoom(x: Float, y: Float) {
        if (gone) return
        @Suppress("DEPRECATION")
        val now = scale
        val target = if (zoomed && baseScale > 0f) baseScale / now else 2f
        pinch(x, y, target.coerceIn(0.1f, 4f))
    }

    /** A two-finger pinch around ([x], [y]) that scales by [factor]: the same zoom a reader's own fingers make. */
    private fun pinch(x: Float, y: Float, factor: Float) {
        val start = 60f * resources.displayMetrics.density
        val props = Array(2) { i -> android.view.MotionEvent.PointerProperties().apply { id = i; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER } }
        fun coords(half: Float) = arrayOf(
            android.view.MotionEvent.PointerCoords().apply { this.x = x - half; this.y = y; pressure = 1f; size = 1f },
            android.view.MotionEvent.PointerCoords().apply { this.x = x + half; this.y = y; pressure = 1f; size = 1f },
        )
        val down = android.os.SystemClock.uptimeMillis()
        var at = down
        fun send(action: Int, pointers: Int, half: Float) {
            val ev = android.view.MotionEvent.obtain(down, at, action, pointers, props, coords(half), 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            dispatchTouchEvent(ev)
            ev.recycle()
        }
        val second = 1 shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT
        synthetic = true
        try {
            send(android.view.MotionEvent.ACTION_DOWN, 1, start)
            at += 8; send(android.view.MotionEvent.ACTION_POINTER_DOWN or second, 2, start)
            val steps = 10
            for (i in 1..steps) { at += 12; send(android.view.MotionEvent.ACTION_MOVE, 2, start * (1f + (factor - 1f) * i / steps)) }
            at += 8; send(android.view.MotionEvent.ACTION_POINTER_UP or second, 2, start * factor)
            at += 8; send(android.view.MotionEvent.ACTION_UP, 1, start * factor)
        } finally {
            synthetic = false
        }
    }

    fun scaleChanged(newScale: Float) {
        if (baseScale > 0f) setZoomed(newScale > baseScale * 1.08f)
    }

    private fun setZoomed(z: Boolean) {
        if (z != zoomed) { zoomed = z; onZoom?.invoke(z) }
    }

    private fun fitWidth() {
        if (gone || fitted || width <= 0) return
        val content = computeHorizontalScrollRange()
        if (content > width * 1.02f) {
            fitted = true
            zoomBy((width.toFloat() / content).coerceIn(0.05f, 1f))
            scrollTo(0, 0)
        }
    }
}
