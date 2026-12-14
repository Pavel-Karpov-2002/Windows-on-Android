package io.github.jherobred.pane

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal const val MicrosoftIso = "https://www.microsoft.com/software-download/windows11arm64"

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun MicrosoftIsoPicker(onLink: (String) -> Unit, onDismiss: () -> Unit, onBrowser: () -> Unit) {
    val download by rememberUpdatedState(onLink)

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Workspace).safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) { Text("‹  Назад") }
                Text("Microsoft", fontWeight = FontWeight.SemiBold)
                TextButton(onClick = onBrowser) { Text("В браузере") }
            }
            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                onRelease = { webView -> webView.stopLoading(); webView.destroy() },
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                if (!request.isForMainFrame) return false
                                val url = request.url
                                if (officialPage(url)) return false
                                if (url.lastPathSegment?.endsWith(".iso", true) == true) download(url.toString())
                                return true
                            }
                        }
                        setDownloadListener { url, _, _, _, _ -> download(url) }
                        loadUrl(MicrosoftIso)
                    }
                },
            )
        }
    }
}

private fun officialPage(uri: Uri): Boolean =
    uri.scheme == "https" && uri.host == "www.microsoft.com" &&
        (uri.path?.contains("/software-download/windows11arm64") == true || uri.path?.startsWith("/fwlink/") == true)
