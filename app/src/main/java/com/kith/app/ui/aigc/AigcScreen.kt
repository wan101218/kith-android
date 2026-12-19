package com.kith.app.ui.aigc

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.kith.app.kithGraph
import com.kith.app.ui.common.EmptyState
import com.kith.app.ui.common.GlassTopBar
import com.kith.app.ui.common.KithCard
import com.kith.app.ui.common.KithIcon
import com.kith.app.ui.common.KithIcons
import com.kith.app.ui.common.Pill
import com.kith.app.ui.common.StatItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** AIGC 梳理页状态：画布项目 + 元素库（数据来自独立 AigcStore，与社会存档隔离）。 */
data class AigcUiState(
    val loading: Boolean = true,
    val projects: List<ProjectRow> = emptyList(),
    val elements: List<ElementRow> = emptyList(),
    val message: String = "",
)

data class ProjectRow(val id: String, val name: String, val nodeCount: Int, val updatedAt: Long)

data class ElementRow(
    val id: String,
    val kind: String,
    val title: String,
    val text: String,
    val mediaFile: String,
)

class AigcViewModel : ViewModel() {

    private val aigc = kithGraph.aigc
    private val _state = MutableStateFlow(AigcUiState())
    val state: StateFlow<AigcUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val projects = withContext(Dispatchers.IO) { aigc.listProjects() }
            val elements = withContext(Dispatchers.IO) { aigc.listElements() }
            _state.value = AigcUiState(
                loading = false,
                projects = projects.map { p ->
                    ProjectRow(
                        id = p.optString("id"),
                        name = p.optString("name").ifEmpty { "未命名画布" },
                        nodeCount = p.optJSONArray("nodes")?.length() ?: 0,
                        updatedAt = p.optLong("updatedAt"),
                    )
                },
                elements = elements.map { e ->
                    ElementRow(
                        id = e.optString("id"),
                        kind = e.optString("kind"),
                        title = e.optString("title").ifEmpty { "未命名" },
                        text = (e.optString("text").ifEmpty { e.optString("prompt") }).take(90),
                        mediaFile = e.optString("mediaFile"),
                    )
                },
            )
        }
    }

    fun importArchive(raw: String, onDone: suspend (String) -> Unit) {
        viewModelScope.launch {
            aigc.importArchive(raw)
                .onSuccess { (p, e) ->
                    refresh()
                    onDone("已导入 AIGC 存档：$p 块画布 · $e 个元素")
                }
                .onFailure { onDone("导入失败：${it.message}") }
        }
    }

    suspend fun buildArchive(): String = withContext(Dispatchers.IO) { aigc.exportArchive() }
}

@Composable
fun AigcScreen(onBack: () -> Unit, onOpenCanvas: (String) -> Unit = {}) {
    val context = LocalContext.current
    val vm: AigcViewModel = viewModel(factory = viewModelFactory { initializer { AigcViewModel() } })
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var pendingExport by remember { mutableStateOf(false) }

    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        vm.refresh()
        onPauseOrDispose { }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val json = vm.buildArchive()
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) }
            }.isSuccess
            snackbar.showSnackbar(if (ok) "已导出 AIGC 存档" else "写入文件失败")
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val raw = runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            if (raw.isNullOrBlank()) {
                snackbar.showSnackbar("读取文件失败")
            } else {
                vm.importArchive(raw) { snackbar.showSnackbar(it) }
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize()) {
            GlassTopBar(
                title = "AIGC 梳理",
                subtitle = "画布工作流生成元素，收编进社会参与剧情",
                onBack = onBack,
                stats = listOf(
                    StatItem("块画布", state.projects.size.toString()),
                    StatItem("个元素", state.elements.size.toString()),
                ),
                actions = {
                    IconButton(onClick = {
                        pendingExport = true
                        exportLauncher.launch("Kith-AIGC.kith-aigc.json")
                    }) { KithIcon(KithIcons.Export, contentDescription = "导出 AIGC 存档", size = 21.dp) }
                    IconButton(onClick = {
                        importLauncher.launch(arrayOf("application/json", "*/*"))
                    }) { KithIcon(KithIcons.Import, contentDescription = "导入 AIGC 存档", size = 21.dp) }
                },
            )

            if (state.projects.isEmpty() && state.elements.isEmpty()) {
                Spacer(Modifier.height(40.dp))
                EmptyState(
                    iconRes = KithIcons.Spark,
                    title = "还没有 AIGC 内容",
                    subtitle = "在电脑端画布里生成元素后，通过同步桥把 AIGC 存档导入到这里；" +
                        "也可以直接导入一份 .kith-aigc.json 存档文件。",
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (state.projects.isNotEmpty()) {
                        item {
                            Text(
                                "画布",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        items(state.projects.size, key = { state.projects[it].id }) { i ->
                            val p = state.projects[i]
                            KithCard(onClick = { onOpenCanvas(p.id) }) {
                                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        Modifier.size(44.dp).clip(RoundedCornerShape(11.dp))
                                            .background(
                                                Brush.linearGradient(
                                                    listOf(Color(0xFFF5B544), Color(0xFF6B5BD2)),
                                                ),
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) { Text("✦", color = Color.White, fontWeight = FontWeight.Bold) }
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(p.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${p.nodeCount} 个节点 · " +
                                                SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(p.updatedAt)),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (state.elements.isNotEmpty()) {
                        item {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "元素库",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        items(state.elements.size, key = { state.elements[it].id }) { i ->
                            val e = state.elements[i]
                            ElementRowView(e)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ElementRowView(e: ElementRow) {
    KithCard(onClick = { }) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val media = if (e.mediaFile.isNotEmpty()) {
                runCatching { kithGraph.aigc.mediaFile(e.mediaFile) }.getOrNull()
            } else null
            Box(
                Modifier.size(52.dp).clip(RoundedCornerShape(11.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (e.kind == "image" && media != null && media.exists()) {
                    coil.compose.AsyncImage(
                        model = media,
                        contentDescription = null,
                        modifier = Modifier.size(52.dp),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    )
                } else {
                    Text(
                        when {
                            e.kind == "video" -> "▶"
                            e.kind == "character" -> "☺"
                            else -> (e.text.ifEmpty { "文" }).take(2)
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(e.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (e.text.isNotBlank()) {
                    Text(
                        e.text,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Pill(
                when (e.kind) {
                    "image" -> "图片"
                    "video" -> "视频"
                    "character" -> "人物"
                    else -> "文本"
                },
                MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}
