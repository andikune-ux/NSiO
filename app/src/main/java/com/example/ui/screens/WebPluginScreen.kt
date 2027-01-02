package com.example.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text as Material3Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

private data class WebPluginEntry(
    val id: String,
    val name: String,
    val url: String
)

private class WebPluginStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nsio_web_plugins", Context.MODE_PRIVATE)

    fun read(): List<WebPluginEntry> {
        val raw = prefs.getString("entries", "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            List(array.length()) { index ->
                val item = array.getJSONObject(index)
                WebPluginEntry(
                    id = item.getString("id"),
                    name = item.getString("name"),
                    url = item.getString("url")
                )
            }.filter { it.id.isNotBlank() && it.url.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun write(entries: List<WebPluginEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().put("id", entry.id).put("name", entry.name).put("url", entry.url))
        }
        prefs.edit().putString("entries", array.toString()).apply()
    }
}

private fun normalizeWebPluginUrl(raw: String): String? {
    val candidate = raw.trim()
    if (candidate.isBlank() || candidate.length > 2048) return null
    val withScheme = if (candidate.startsWith("https://", true) || candidate.startsWith("http://", true)) {
        candidate
    } else {
        "https://$candidate"
    }
    val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("http", "https")) return null
    if (uri.host.isNullOrBlank() || uri.userInfo != null) return null
    return uri.toString()
}

@Composable
fun WebPluginScreen() {
    val context = LocalContext.current
    val store = remember(context) { WebPluginStore(context) }
    var entries by remember { mutableStateOf(store.read()) }
    var urlDraft by rememberSaveable { mutableStateOf("") }
    var nameDraft by rememberSaveable { mutableStateOf("") }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var validationMessage by remember { mutableStateOf<String?>(null) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    val webViewRef = remember { java.util.concurrent.atomic.AtomicReference<WebView?>(null) }
    val selected = entries.firstOrNull { it.id == selectedId }

    fun persist(next: List<WebPluginEntry>) {
        entries = next
        store.write(next)
    }

    BackHandler(enabled = selected != null) {
        val current = webView
        if (current?.canGoBack() == true) current.goBack() else {
            selectedId = null
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (selected == null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.Language, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Material3Text("Tambah Web Plugin", style = MaterialTheme.typography.titleMedium)
                            Material3Text("Masukkan alamat website untuk dibuka di dalam NSiO.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it.take(48) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Material3Text("Nama plugin (opsional)") }
                    )
                    OutlinedTextField(
                        value = urlDraft,
                        onValueChange = { urlDraft = it.take(2048) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Material3Text("URL website") },
                        placeholder = { Material3Text("https://contoh.com") }
                    )
                    Button(
                        onClick = {
                            val normalized = normalizeWebPluginUrl(urlDraft)
                            if (normalized == null) {
                                validationMessage = "URL tidak valid. Gunakan alamat HTTP atau HTTPS yang memiliki domain."
                            } else if (entries.any { it.url.equals(normalized, true) }) {
                                validationMessage = "Website ini sudah ada di daftar Web Plugin."
                            } else {
                                val host = Uri.parse(normalized).host.orEmpty()
                                val entry = WebPluginEntry(
                                    id = java.util.UUID.randomUUID().toString(),
                                    name = nameDraft.trim().ifBlank { host },
                                    url = normalized
                                )
                                persist(entries + entry)
                                urlDraft = ""
                                nameDraft = ""
                                selectedId = entry.id
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Material3Text("Tambah dan Buka Plugin") }
                }
            }
            if (entries.isEmpty()) {
                Material3Text("Belum ada Web Plugin. Tambahkan URL website di atas.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            } else {
                Material3Text("Plugin tersimpan • ${entries.size}", style = MaterialTheme.typography.titleSmall)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                    items(entries, key = { it.id }) { entry ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Default.Language, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f)) {
                                    Material3Text(entry.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                                    Material3Text(entry.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                TextButton(onClick = { selectedId = entry.id }) { Material3Text("Buka") }
                                IconButton(onClick = { persist(entries.filterNot { it.id == entry.id }) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Hapus plugin")
                                }
                            }
                        }
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(onClick = {
                    if (webView?.canGoBack() == true) webView?.goBack()
                    else { selectedId = null }
                }) { Icon(Icons.Default.ArrowBack, contentDescription = "Kembali") }
                Column(Modifier.weight(1f)) {
                    Material3Text(selected.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    Material3Text(selected.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                IconButton(onClick = { webView?.reload() }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Muat ulang")
                }
                IconButton(onClick = { selectedId = null }) {
                    Icon(Icons.Default.OpenInBrowser, contentDescription = "Daftar plugin")
                }
            }
            var proxyReady by remember(selected.id) { mutableStateOf(false) }
            var proxyStatus by remember(selected.id) {
                mutableStateOf("Menyiapkan DNS-over-HTTPS untuk Web Plugin…")
            }
            DisposableEffect(selected.id) {
                val proxyServer = DnsWebPluginProxyServer()
                val disposed = AtomicBoolean(false)
                val applied = AtomicBoolean(false)
                val cleanupStarted = AtomicBoolean(false)
                val mainExecutor = java.util.concurrent.Executor { command ->
                    Handler(Looper.getMainLooper()).post(command)
                }
                var proxyRequested = false

                fun clearProxyAndStop() {
                    if (!cleanupStarted.compareAndSet(false, true)) return
                    runCatching {
                        ProxyController.getInstance().clearProxyOverride(mainExecutor) {
                            proxyServer.close()
                        }
                    }.onFailure {
                        proxyServer.close()
                    }
                }

                if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    proxyStatus = "DNS-over-HTTPS tidak didukung oleh WebView perangkat ini. Menggunakan DNS jaringan."
                    proxyReady = true
                } else {
                    try {
                        val port = proxyServer.start()
                        val proxyConfig = ProxyConfig.Builder()
                            .addProxyRule("127.0.0.1:$port", ProxyConfig.MATCH_HTTP)
                            .addProxyRule("127.0.0.1:$port", ProxyConfig.MATCH_HTTPS)
                            .build()
                        proxyRequested = true
                        ProxyController.getInstance().setProxyOverride(proxyConfig, mainExecutor) {
                            applied.set(true)
                            if (disposed.get()) {
                                clearProxyAndStop()
                            } else {
                                proxyStatus = "DNS-over-HTTPS aktif • proxy sementara berlaku untuk WebView NSiO selama plugin dibuka."
                                proxyReady = true
                            }
                        }
                    } catch (error: Exception) {
                        proxyRequested = false
                        proxyServer.close()
                        proxyStatus = "DNS-over-HTTPS gagal diaktifkan. WebView memakai DNS jaringan: ${error.message ?: "kesalahan tidak diketahui"}"
                        proxyReady = true
                    }
                }

                onDispose {
                    disposed.set(true)
                    webViewRef.getAndSet(null)?.apply {
                        stopLoading()
                        loadUrl("about:blank")
                        removeAllViews()
                        destroy()
                    }
                    webView = null
                    if (proxyRequested) {
                        if (applied.get()) clearProxyAndStop()
                    } else {
                        proxyServer.close()
                    }
                }
            }
            Material3Text(
                proxyStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (proxyReady) {
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { viewContext ->
                        createPluginWebView(viewContext).also { view ->
                            webView = view
                            webViewRef.set(view)
                            view.tag = selected.url
                            view.loadUrl(selected.url)
                        }
                    },
                    update = { view ->
                        if (view.tag != selected.url) {
                            view.tag = selected.url
                            view.loadUrl(selected.url)
                        }
                    }
                )
            } else {
                Material3Text(
                    "Menghubungkan jalur DNS aman…",
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
        }
    }

    validationMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { validationMessage = null },
            title = { Material3Text("Web Plugin") },
            text = { Material3Text(message) },
            confirmButton = { TextButton(onClick = { validationMessage = null }) { Material3Text("Tutup") } }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createPluginWebView(context: Context): WebView {
    return WebView(context).apply {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            loadsImagesAutomatically = true
            builtInZoomControls = true
            displayZoomControls = false
            setGeolocationEnabled(false)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                return scheme !in setOf("http", "https")
            }
        }
        setDownloadListener { url, _, _, _, _ ->
            // Downloads are deliberately not handed to an external app automatically.
            // The host can add an explicit, permission-aware download flow later.
        }
        tag = ""
    }
}
