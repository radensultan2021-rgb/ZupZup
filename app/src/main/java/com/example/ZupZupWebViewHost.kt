package com.example

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Message
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.example.vault.AssetVault
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

data class PendingFileExport(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray
)

object ZupZupWebViewHost {
    const val LOCAL_HOST = "zupzup.local"
    const val ENTRY_URL = "https://$LOCAL_HOST/assets/zupzup.html"
    private const val ASSETS_PREFIX = "/assets/"

    @SuppressLint("SetJavaScriptEnabled")
    fun createGameWebView(
        context: Context,
        isOnline: Boolean,
        onShowFileChooser: (ValueCallback<Array<Uri>>) -> Unit,
        onRequestSaveFile: (PendingFileExport) -> Unit
    ): WebView {
        // Prevent Chrome DevTools remote inspection (chrome://inspect) from dumping HTML/JS.
        WebView.setWebContentsDebuggingEnabled(false)

        return WebView(context).apply {
            setBackgroundColor(Color.parseColor("#101830"))
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isLongClickable = false
            isHapticFeedbackEnabled = false
            setOnLongClickListener { true }
            overScrollMode = View.OVER_SCROLL_NEVER
            setLayerType(View.LAYER_TYPE_HARDWARE, null)

            // Block common desktop/keyboard shortcuts used to inspect or save page source.
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val isDevShortcut = keyCode == KeyEvent.KEYCODE_F12 ||
                        (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_U) ||
                        (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_S) ||
                        (event.isCtrlPressed && event.isShiftPressed &&
                            (keyCode == KeyEvent.KEYCODE_I || keyCode == KeyEvent.KEYCODE_J ||
                                keyCode == KeyEvent.KEYCODE_C))
                    if (isDevShortcut) return@setOnKeyListener true
                }
                false
            }

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(true)
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = false
                displayZoomControls = false
                setSupportZoom(false)
                cacheMode = if (isOnline) {
                    WebSettings.LOAD_DEFAULT
                } else {
                    WebSettings.LOAD_CACHE_ELSE_NETWORK
                }
            }

            addJavascriptInterface(
                AndroidGameBridge(onRequestSaveFile),
                "AndroidBridge"
            )

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    if (uri.scheme == "https" && uri.host == LOCAL_HOST) {
                        val path = uri.path ?: return null
                        if (path.startsWith(ASSETS_PREFIX)) {
                            val assetPath = path.removePrefix(ASSETS_PREFIX)
                                .replace("..", "")
                                .trimStart('/')
                            return loadEncryptedAsset(context, assetPath)
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    return handleNavigation(context, uri)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    if (filePathCallback == null) return false
                    onShowFileChooser(filePathCallback)
                    return true
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val tempWebView = WebView(context).apply {
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val targetUri = request?.url ?: return false
                                openExternalUri(context, targetUri)
                                view?.destroy()
                                return true
                            }
                        }
                    }
                    transport.webView = tempWebView
                    resultMsg.sendToTarget()
                    return true
                }
            }

            setDownloadListener { url, _, _, mimeType, _ ->
                if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    openExternalUri(context, Uri.parse(url))
                } else if (!url.isNullOrBlank() && url.startsWith("data:")) {
                    handleDataUriDownload(url, mimeType, onRequestSaveFile)
                }
            }

            loadUrl(ENTRY_URL)
        }
    }

    fun updateNetworkMode(webView: WebView, isOnline: Boolean) {
        webView.settings.cacheMode = if (isOnline) {
            WebSettings.LOAD_DEFAULT
        } else {
            WebSettings.LOAD_CACHE_ELSE_NETWORK
        }
    }

    private fun handleNavigation(context: Context, uri: Uri): Boolean {
        if (uri.scheme == "https" && uri.host == LOCAL_HOST) {
            return false
        }
        if (uri.scheme == "http" || uri.scheme == "https") {
            openExternalUri(context, uri)
            return true
        }
        return false
    }

    private fun openExternalUri(context: Context, uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                context,
                context.getString(R.string.no_browser_message),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun loadEncryptedAsset(context: Context, assetPath: String): WebResourceResponse {
        val stream = try {
            AssetVault.openDecryptedAsset(context, assetPath)
        } catch (_: Exception) {
            null
        }
        if (stream == null) {
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                404,
                "Not Found",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(ByteArray(0))
            )
        }
        return WebResourceResponse(
            guessMimeType(assetPath),
            "UTF-8",
            200,
            "OK",
            mapOf("Cache-Control" to "no-store, no-cache, must-revalidate"),
            stream
        )
    }

    private fun guessMimeType(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".html") -> "text/html"
            lower.endsWith(".js") -> "application/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".mp3") -> "audio/mpeg"
            else -> "application/octet-stream"
        }
    }

    private fun handleDataUriDownload(
        dataUri: String,
        fallbackMimeType: String?,
        onRequestSaveFile: (PendingFileExport) -> Unit
    ) {
        val commaIndex = dataUri.indexOf(',')
        if (commaIndex <= 0) return
        val meta = dataUri.substring(5, commaIndex)
        val payload = dataUri.substring(commaIndex + 1)
        val mime = meta.substringBefore(';').ifBlank { fallbackMimeType ?: "application/octet-stream" }
        val bytes = try {
            if (meta.endsWith(";base64")) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                payload.toByteArray(StandardCharsets.UTF_8)
            }
        } catch (_: IllegalArgumentException) {
            return
        }
        val extension = if (mime.contains("jpeg")) "jpg" else "bin"
        onRequestSaveFile(PendingFileExport("ZupZup_Download.$extension", mime, bytes))
    }

    private class AndroidGameBridge(
        private val onRequestSaveFile: (PendingFileExport) -> Unit
    ) {
        @JavascriptInterface
        fun saveTextFile(content: String, fileName: String, mimeType: String) {
            val safeName = sanitizeFileName(fileName, "ZupZup_Save.zup")
            val safeMime = mimeType.ifBlank { "application/octet-stream" }
            val bytes = content.toByteArray(StandardCharsets.UTF_8)
            onRequestSaveFile(PendingFileExport(safeName, safeMime, bytes))
        }

        @JavascriptInterface
        fun saveBlobFile(base64Data: String, fileName: String, mimeType: String) {
            val safeName = sanitizeFileName(fileName, "ZupZup_File.bin")
            val safeMime = mimeType.ifBlank { "application/octet-stream" }
            val bytes = try {
                Base64.decode(base64Data, Base64.DEFAULT)
            } catch (_: IllegalArgumentException) {
                return
            }
            onRequestSaveFile(PendingFileExport(safeName, safeMime, bytes))
        }

        private fun sanitizeFileName(raw: String, fallback: String): String {
            val cleaned = raw
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .trim('_')
            return cleaned.take(80).ifBlank { fallback }
        }
    }
}
