package com.kith.app.ui.sync

import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.kith.app.data.store.AigcStore
import com.kith.app.kithGraph
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * 应用内同步桥：WebView 打开电脑端 /sync 页。
 *
 * 注入 KithBridge 后，页面能感知「正跑在 App 里」：
 *  - 存档列表合并本机数据，统一显示；
 *  - 「导入」直接把存档 JSON 递给原生层入库，下载即导入，不再手动选文件；
 *  - 本机存档也能「上传」回电脑。
 * 存档按顶层 schema 自动分流：kith.aigc/1 进 AIGC 仓储，其余走社会仓储。
 */
@Composable
fun SyncScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val graph = kithGraph
    var url by remember { mutableStateOf(graph.settings.current.desktopSyncUrl) }
    var loaded by remember { mutableStateOf(false) }
    val bridge = remember { KithBridge() }
    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(bridge, "KithBridge")
            webViewClient = WebViewClient()
        }
    }

    Column(Modifier.fillMaxSize()) {
        com.kith.app.ui.common.GlassTopBar(
            title = "同步桥",
            subtitle = "与电脑互相导入存档",
            onBack = onBack,
        )

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                singleLine = true,
                placeholder = { Text("电脑显示的局域网地址，如 http://192.168.1.5:19287/sync") },
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    var u = url.trim()
                    if (u.isNotEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
                    if (u.isNotEmpty()) {
                        graph.settings.setDesktopSyncUrl(u)
                        webView.loadUrl(u)
                        loaded = true
                    }
                },
                modifier = Modifier.padding(start = 8.dp),
            ) { Text(if (loaded) "刷新" else "打开") }
        }

        if (loaded) {
            AndroidView(
                factory = { webView },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** 暴露给 /sync 页面 JS 的原生桥。方法都同步返回字符串，内部用 runBlocking 桥接挂起仓储。 */
class KithBridge {

    private val store get() = kithGraph.store
    private val aigc get() = kithGraph.aigc

    private fun reply(ok: Boolean, name: String = "", kind: String = "", error: String = ""): String =
        JSONObject()
            .put("ok", ok)
            .put("name", name)
            .put("kind", kind)
            .put("error", error)
            .toString()

    /** 本机存档列表 + AIGC 元素数，供同步页做统一显示。 */
    @JavascriptInterface
    fun listArchives(): String = runBlocking {
        val arr = org.json.JSONArray()
        store.list().forEach { s ->
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("coverSeed", s.coverSeed)
                    .put("characterCount", s.characterCount)
                    .put("relationCount", s.relationCount),
            )
        }
        JSONObject()
            .put("societies", arr)
            .put("aigcElements", aigc.elementCount())
            .toString()
    }

    /** 导入一份存档 JSON：按 schema 分流，返回 {ok, kind, name|error}。 */
    @JavascriptInterface
    fun importArchive(raw: String): String {
        val head = raw.trimStart().take(400)
        val schema = Regex("\"schema\"\\s*:\\s*\"([^\"]+)\"").find(head)?.groupValues?.get(1).orEmpty()
        // kith.aigc/1（整份）与 kith.elements/1（产物级）都进 AIGC 仓储
        return if (schema == AigcStore.ARCHIVE_SCHEMA || schema == AigcStore.ELEMENTS_SCHEMA) {
            aigc.importArchive(raw).fold(
                onSuccess = { (p, e) ->
                    val label = if (schema == AigcStore.ELEMENTS_SCHEMA) "产物（$e 个元素）" else "AIGC 存档（$p 画布 · $e 元素）"
                    reply(true, label, "aigc")
                },
                onFailure = { reply(false, error = it.message ?: "导入失败") },
            )
        } else {
            runBlocking {
                store.importArchive(raw).fold(
                    onSuccess = { s -> reply(true, s.name, "society") },
                    onFailure = { reply(false, error = it.message ?: "导入失败") },
                )
            }
        }
    }

    /** 导出本机一个社会的存档 JSON（上传到电脑用）；读不到返回空串。 */
    @JavascriptInterface
    fun exportArchive(societyId: String): String = runBlocking {
        store.exportArchive(societyId) ?: ""
    }

    /** 导出整份 AIGC 存档；本机没有任何 AIGC 内容时返回空串。 */
    @JavascriptInterface
    fun exportAigc(): String {
        return if (aigc.elementCount() > 0) aigc.exportArchive() else ""
    }
}
