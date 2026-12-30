package com.example

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.delay
import java.io.IOException

class MainActivity : ComponentActivity() {

    private lateinit var networkMonitor: NetworkMonitor
    private var gameWebView: WebView? = null
    private var pendingFileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExport: PendingFileExport? = null

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            val callback = pendingFileChooserCallback
            pendingFileChooserCallback = null
            if (uri != null) {
                callback?.onReceiveValue(arrayOf(uri))
            } else {
                callback?.onReceiveValue(null)
            }
        }

    private val createDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri: Uri? ->
            val export = pendingExport
            pendingExport = null
            if (uri == null || export == null) return@registerForActivityResult
            try {
                contentResolver.openOutputStream(uri)?.use { stream ->
                    stream.write(export.bytes)
                    stream.flush()
                }
                Toast.makeText(
                    this,
                    getString(R.string.file_saved_message),
                    Toast.LENGTH_SHORT
                ).show()
            } catch (_: IOException) {
                Toast.makeText(
                    this,
                    getString(R.string.file_save_error_message),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Prevent screen from dimming or turning off during gameplay.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        enableEdgeToEdge()
        applyImmersiveFullscreen()

        networkMonitor = NetworkMonitor(this)
        networkMonitor.start()

        setContent {
            MyApplicationTheme {
                val isOnline by networkMonitor.isOnline.collectAsStateWithLifecycle()

                ZupZupGameScreen(
                    isOnline = isOnline,
                    onWebViewCreated = { webView ->
                        gameWebView = webView
                    },
                    onShowFileChooser = { callback ->
                        pendingFileChooserCallback?.onReceiveValue(null)
                        pendingFileChooserCallback = callback
                        openDocumentLauncher.launch(arrayOf("*/*"))
                    },
                    onRequestSaveFile = { export ->
                        runOnUiThread {
                            pendingExport = export
                            createDocumentLauncher.launch(export.fileName)
                        }
                    },
                    onExitApp = {
                        finish()
                    }
                )
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        gameWebView?.onResume()
        gameWebView?.resumeTimers()
    }

    override fun onPause() {
        gameWebView?.onPause()
        gameWebView?.pauseTimers()
        super.onPause()
    }

    override fun onDestroy() {
        pendingFileChooserCallback?.onReceiveValue(null)
        pendingFileChooserCallback = null
        networkMonitor.stop()
        gameWebView?.let { webView ->
            webView.stopLoading()
            webView.destroy()
        }
        gameWebView = null
        super.onDestroy()
    }

    private fun applyImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}

@Composable
private fun ZupZupGameScreen(
    isOnline: Boolean,
    onWebViewCreated: (WebView) -> Unit,
    onShowFileChooser: (ValueCallback<Array<Uri>>) -> Unit,
    onRequestSaveFile: (PendingFileExport) -> Unit,
    onExitApp: () -> Unit
) {
    val context = LocalContext.current
    val webViewDescription = stringResource(R.string.webview_content_description)
    val exitConfirmMessage = stringResource(R.string.exit_confirm_message)

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var lastBackPressMs by remember { mutableLongStateOf(0L) }
    var showStatusBanner by remember { mutableStateOf(!isOnline) }
    var initialCheckDone by remember { mutableStateOf(false) }

    LaunchedEffect(isOnline) {
        webViewRef?.let { ZupZupWebViewHost.updateNetworkMode(it, isOnline) }
        if (!initialCheckDone) {
            initialCheckDone = true
            if (!isOnline) {
                showStatusBanner = true
                delay(3500L)
                showStatusBanner = false
            }
            return@LaunchedEffect
        }
        showStatusBanner = true
        delay(2800L)
        showStatusBanner = false
    }

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            val now = System.currentTimeMillis()
            if (now - lastBackPressMs < 2000L) {
                onExitApp()
            } else {
                lastBackPressMs = now
                Toast.makeText(context, exitConfirmMessage, Toast.LENGTH_SHORT).show()
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF101830))
    ) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("game_webview")
                .semantics { contentDescription = webViewDescription },
            factory = { ctx ->
                ZupZupWebViewHost.createGameWebView(
                    context = ctx,
                    isOnline = isOnline,
                    onShowFileChooser = onShowFileChooser,
                    onRequestSaveFile = onRequestSaveFile
                ).also { wv ->
                    webViewRef = wv
                    onWebViewCreated(wv)
                }
            }
        )

        AnimatedVisibility(
            visible = showStatusBanner,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 12.dp)
        ) {
            ConnectivityStatusPill(isOnline = isOnline)
        }
    }
}

@Composable
private fun ConnectivityStatusPill(isOnline: Boolean) {
    val bgColor = if (isOnline) Color(0xE615803D) else Color(0xE692400E)
    val icon = if (isOnline) Icons.Rounded.Wifi else Icons.Rounded.WifiOff
    val label = stringResource(
        if (isOnline) R.string.status_online else R.string.status_offline
    )

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bgColor,
        shadowElevation = 6.dp,
        modifier = Modifier.testTag("connectivity_pill")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = Color.White,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = label,
                color = Color.White,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            )
        }
    }
}
