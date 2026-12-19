package com.kith.app.ui.aigc

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.compose.material3.ExperimentalMaterial3Api
import com.kith.app.kithGraph
import com.kith.app.ui.common.GlassTopBar
import com.kith.app.ui.common.StatItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 画布节点（世界坐标为 dp 值）。data 保留原始 JSON，兼容桌面端全部字段。 */
data class CNode(val id: String, val type: String, val x: Float, val y: Float, val data: JSONObject)

data class CLink(val id: String, val from: String, val fromPort: String, val to: String, val toPort: String)

data class CanvasUiState(
    val loading: Boolean = true,
    val name: String = "",
    val nodes: List<CNode> = emptyList(),
    val links: List<CLink> = emptyList(),
    val elements: Map<String, JSONObject> = emptyMap(),
    val missing: Boolean = false,
    val savedTick: Int = 0,
)

class AigcCanvasViewModel : ViewModel() {

    private val aigc = kithGraph.aigc
    private val _state = MutableStateFlow(CanvasUiState())
    val state: StateFlow<CanvasUiState> = _state.asStateFlow()

    private var pid = ""
    private var saveJob: kotlinx.coroutines.Job? = null

    fun load(projectId: String) {
        if (pid == projectId && !_state.value.loading) return
        pid = projectId
        viewModelScope.launch {
            val doc = withContext(Dispatchers.IO) { aigc.loadProject(projectId) }
            if (doc == null) {
                _state.value = CanvasUiState(loading = false, missing = true)
                return@launch
            }
            val elements = withContext(Dispatchers.IO) {
                aigc.listElements().associateBy { it.optString("id") }
            }
            _state.value = CanvasUiState(
                loading = false,
                name = doc.optString("name").ifEmpty { "未命名画布" },
                nodes = parseNodes(doc.optJSONArray("nodes")),
                links = parseLinks(doc.optJSONArray("links")),
                elements = elements,
            )
        }
    }

    private fun parseNodes(arr: JSONArray?): List<CNode> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val n = arr.optJSONObject(i) ?: return@mapNotNull null
            CNode(
                id = n.optString("id"),
                type = n.optString("type").ifEmpty { "prompt" },
                x = n.optDouble("x", 80.0).toFloat(),
                y = n.optDouble("y", 80.0).toFloat(),
                data = n.optJSONObject("data") ?: JSONObject(),
            )
        }
    }

    private fun parseLinks(arr: JSONArray?): List<CLink> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val l = arr.optJSONObject(i) ?: return@mapNotNull null
            CLink(
                id = l.optString("id"),
                from = l.optString("from"),
                fromPort = l.optString("fromPort").ifEmpty { "out" },
                to = l.optString("to"),
                toPort = l.optString("toPort").ifEmpty { "prompt" },
            )
        }
    }

    /** 变更统一入口：更新状态并安排防抖保存 */
    private fun commit(nodes: List<CNode>, links: List<CLink>) {
        _state.value = _state.value.copy(nodes = nodes, links = links)
        scheduleSave()
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(700)
            val s = _state.value
            val doc = JSONObject().put("id", pid).put("name", s.name)
            doc.put("nodes", JSONArray().apply {
                s.nodes.forEach { n ->
                    put(JSONObject().put("id", n.id).put("type", n.type)
                        .put("x", n.x.toDouble()).put("y", n.y.toDouble()).put("data", n.data))
                }
            })
            doc.put("links", JSONArray().apply {
                s.links.forEach { l ->
                    put(JSONObject().put("id", l.id).put("from", l.from).put("fromPort", l.fromPort)
                        .put("to", l.to).put("toPort", l.toPort))
                }
            })
            doc.put("updatedAt", System.currentTimeMillis())
            withContext(Dispatchers.IO) { aigc.saveProjectDoc(doc) }
            _state.value = _state.value.copy(savedTick = _state.value.savedTick + 1)
        }
    }

    fun rename(name: String) {
        _state.value = _state.value.copy(name = name)
        scheduleSave()
    }

    fun addNode(type: String, cx: Float, cy: Float) {
        val s = _state.value
        val seq = s.nodes.size + 1
        val id = "nd_" + System.currentTimeMillis().toString(36) + (0..999).random()
        val data = when (type) {
            "image" -> JSONObject().put("model", "").put("width", 1024).put("height", 1024)
                .put("negative", "").put("elementId", "").put("status", "").put("title", "图片 $seq")
            "video" -> JSONObject().put("model", "").put("seconds", 5).put("width", 1280).put("height", 704)
                .put("elementId", "").put("status", "").put("title", "视频 $seq")
            else -> JSONObject().put("text", "").put("title", "文字 $seq")
        }
        data.put("titleTouched", false)
        commit(s.nodes + CNode(id, type, cx, cy, data), s.links)
    }

    /** 拖拽用增量移动：始终基于最新状态，避免快速拖动时读到过期坐标 */
    fun moveNodeBy(id: String, dx: Float, dy: Float) {
        val s = _state.value
        _state.value = s.copy(nodes = s.nodes.map {
            if (it.id == id) it.copy(x = (it.x + dx).coerceAtLeast(20f), y = (it.y + dy).coerceAtLeast(20f)) else it
        })
        scheduleSave()
    }

    fun updateData(id: String, mutate: (JSONObject) -> Unit) {
        val s = _state.value
        commit(s.nodes.map { n ->
            if (n.id != id) n
            else {
                val d = JSONObject(n.data.toString())
                mutate(d)
                n.copy(data = d)
            }
        }, s.links)
    }

    fun deleteNode(id: String) {
        val s = _state.value
        commit(
            s.nodes.filterNot { it.id == id },
            s.links.filterNot { it.from == id || it.to == id },
        )
    }

    fun addLink(from: String, fromPort: String, to: String, toPort: String) {
        if (from == to) return
        val s = _state.value
        val id = "lk_" + System.currentTimeMillis().toString(36) + (0..999).random()
        // 同一输入口只保留一条线（替换语义，与桌面端一致）
        commit(s.nodes, s.links.filterNot { it.to == to && it.toPort == toPort } + CLink(id, from, fromPort, to, toPort))
    }

    fun removeLink(id: String) {
        val s = _state.value
        commit(s.nodes, s.links.filterNot { it.id == id })
    }
}

// ── 端口几何（世界坐标 dp）────────────────────────────────────────────────
private const val NODE_W = 200f
private const val TITLE_DY = 17f
private const val NEG_DY = 49f
private const val PORT_RADIUS = 55f
/** 圆点半径 13dp：圆点在卡片内，锚点 = 边缘内缩 13dp */
private const val PORT_INSET = 13f

// 拖线手势的累计状态。onDrag 回调里的 amt 是每帧增量，
// 必须累加到 b 上，不能用起点 + 单帧增量。
private class WireDrag {
    var a: Offset? = null
    var b: Offset = Offset.Zero

    fun start(p: Offset) {
        a = p
        b = p
    }

    fun drag(dx: Float, dy: Float) {
        b = Offset(b.x + dx, b.y + dy)
    }

    fun clear() {
        a = null
    }
}

private fun inPortsOf(type: String): List<Pair<String, Float>> = when (type) {
    "image" -> listOf("prompt" to TITLE_DY, "negative" to NEG_DY)
    "video", "chat" -> listOf("prompt" to TITLE_DY)
    else -> emptyList()
}

/** 节点呈现类型：element 节点按其元素的实际种类渲染 */
private fun displayKind(n: CNode, elements: Map<String, JSONObject>): String {
    if (n.type != "element") return n.type
    val el = elements[n.data.optString("elementId")]
    return el?.optString("kind")?.ifEmpty { "text" } ?: "text"
}

@Composable
fun AigcCanvasScreen(projectId: String, onBack: () -> Unit) {
    val vm: AigcCanvasViewModel = viewModel(factory = viewModelFactory { initializer { AigcCanvasViewModel() } })
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(projectId) { vm.load(projectId) }

    var scale by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset(60f, 40f)) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var addOpen by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    // 拖线进行中：起点（世界坐标）→ 当前点（世界坐标）。
    // 手势回调中的 MutableState 写入在帧间会被回滚，累计必须走普通字段；
    // tick 状态只负责触发连线层重绘。
    val wire = remember { WireDrag() }
    var wireTick by remember { mutableIntStateOf(0) }

    val cfg = LocalConfiguration.current
    val screenDp = Offset(cfg.screenWidthDp.toFloat(), cfg.screenHeightDp.toFloat())

    Column(Modifier.fillMaxSize()) {
        GlassTopBar(
            title = state.name.ifEmpty { "画布" },
            subtitle = "点节点编辑 · 拖金点连线 · 拖空白移动画布",
            onBack = onBack,
            statusBarPadding = WindowInsets.statusBars.asPaddingValues().calculateTopPadding(),
            stats = listOf(
                StatItem("节点", state.nodes.size.toString()),
                StatItem("连线", state.links.size.toString()),
            ),
            actions = {
                TextButton(onClick = { renameOpen = true }) { Text("改名") }
                TextButton(onClick = { addOpen = true }) { Text("+ 节点") }
            },
        )

        if (state.missing) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("画布不存在（可能已被删除）", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return
        }
        if (state.loading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("读取画布…") }
            return
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .pointerInput(Unit) {
                    // 平移 + 缩放。必须等触摸 slop 之后才开始消费事件，
                    // 否则会抢走节点拖拽 / 端口连线的手势（它们依赖 slop 竞争）。
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var moved = 0f
                        var sawConsumed = false
                        val slop = viewConfiguration.touchSlop
                        do {
                            val event = awaitPointerEvent()
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            if (event.changes.any { it.isConsumed }) {
                                sawConsumed = true
                                continue
                            }
                            var dragDist = 0f
                            event.changes.forEach { dragDist += it.positionChange().getDistance() }
                            moved += dragDist
                            // 本手势内出现过被消费的帧（子手势接管过），剩余帧不再触发平移，
                            // 避免拖线 / 拖节点放手时画布抖动
                            if (!sawConsumed && (zoomChange != 1f || moved > slop)) {
                                val f = event.changes.first().position
                                val d = density
                                val wx = (f.x / d - pan.x) / scale
                                val wy = (f.y / d - pan.y) / scale
                                scale = (scale * zoomChange).coerceIn(0.35f, 2.6f)
                                pan = Offset(
                                    (f.x + panChange.x) / d - wx * scale,
                                    (f.y + panChange.y) / d - wy * scale,
                                )
                                event.changes.forEach { it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                },
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = TransformOrigin(0f, 0f)
                        translationX = pan.x * density
                        translationY = pan.y * density
                    },
            ) {
                // 连线层（画布坐标即世界 dp 坐标）
                Canvas(Modifier.fillMaxSize()) {
                    // 读 tick 触发拖线临时线的重绘
                    @Suppress("UNUSED_VARIABLE") val tick = wireTick
                    fun portPos(nodeId: String, port: String): Offset? {
                        val node = state.nodes.find { it.id == nodeId } ?: return null
                        return when {
                            port == "out" -> Offset((node.x + NODE_W - PORT_INSET) * density, (node.y + TITLE_DY) * density)
                            port == "negative" -> Offset((node.x + PORT_INSET) * density, (node.y + NEG_DY) * density)
                            else -> Offset((node.x + PORT_INSET) * density, (node.y + TITLE_DY) * density)
                        }
                    }
                    fun bezier(p1: Offset, p2: Offset): Path {
                        val midX = (p1.x + p2.x) / 2f
                        return Path().apply {
                            moveTo(p1.x, p1.y)
                            cubicTo(midX, p1.y, midX, p2.y, p2.x, p2.y)
                        }
                    }
                    state.links.forEach { l ->
                        val p1 = portPos(l.from, l.fromPort) ?: return@forEach
                        val p2 = portPos(l.to, l.toPort) ?: return@forEach
                        drawPath(
                            bezier(p1, p2),
                            color = Color(0xFF8B7FD6),
                            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                    wire.a?.let { a ->
                        val b = wire.b
                        drawPath(
                            bezier(Offset(a.x * density, a.y * density), Offset(b.x * density, b.y * density)),
                            color = Color(0xFFC9A227),
                            style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                }

                // 节点层
                state.nodes.forEach { n ->
                    val kind = displayKind(n, state.elements)
                    CanvasNodeCard(
                        node = n,
                        kind = kind,
                        element = state.elements[n.data.optString("elementId")],
                        selected = selectedId == n.id,
                        onTap = { selectedId = n.id },
                        onMove = { dx, dy -> vm.moveNodeBy(n.id, dx, dy) },
                        onWireStart = {
                            wire.start(Offset(n.x + NODE_W - PORT_INSET, n.y + TITLE_DY))
                            wireTick++
                        },
                        onWireDrag = { dx, dy ->
                            wire.drag(dx, dy)
                            wireTick++
                        },
                        onWireEnd = {
                            val started = wire.a != null
                            val end = wire.b
                            wire.clear()
                            wireTick++
                            if (started) {
                                // 几何最近输入口判定（与桌面端一致）
                                var bestId: String? = null
                                var bestPort = ""
                                var bestDist = PORT_RADIUS
                                state.nodes.forEach { t ->
                                    if (t.id == n.id) return@forEach
                                    inPortsOf(t.type).forEach { (port, dy) ->
                                        val d2 = (t.x + PORT_INSET - end.x) * (t.x + PORT_INSET - end.x) +
                                            (t.y + dy - end.y) * (t.y + dy - end.y)
                                        if (d2 < bestDist * bestDist) {
                                            bestDist = sqrt(d2)
                                            bestId = t.id
                                            bestPort = port
                                        }
                                    }
                                }
                                if (bestId != null) vm.addLink(n.id, "out", bestId!!, bestPort)
                            }
                        },
                        modifier = Modifier.offset {
                            IntOffset(n.x.dp.roundToPx(), n.y.dp.roundToPx())
                        },
                    )
                }
            }

            if (state.nodes.isEmpty()) {
                Text(
                    "空画布 · 右上角「+ 节点」添加文字 / 图片 / 视频",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
    }

    if (addOpen) {
        AlertDialog(
            onDismissRequest = { addOpen = false },
            title = { Text("添加节点") },
            text = {
                Column {
                    listOf("prompt" to "文字（剧本 / 说明）", "image" to "图片", "video" to "视频").forEach { (t, label) ->
                        TextButton(onClick = {
                            addOpen = false
                            vm.addNode(t, (screenDp.x - pan.x) / scale - NODE_W / 2, (screenDp.y - pan.y) / scale - 60f)
                        }) { Text(label) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { addOpen = false }) { Text("取消") } },
        )
    }

    if (renameOpen) {
        var nameInput by remember { mutableStateOf(state.name) }
        AlertDialog(
            onDismissRequest = { renameOpen = false },
            title = { Text("画布名称") },
            text = {
                OutlinedTextField(value = nameInput, onValueChange = { nameInput = it }, singleLine = true)
            },
            confirmButton = {
                Button(onClick = {
                    vm.rename(nameInput.trim())
                    renameOpen = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { renameOpen = false }) { Text("取消") } },
        )
    }

    selectedId?.let { id ->
        state.nodes.find { it.id == id }?.let { node ->
            NodeEditSheet(
                node = node,
                kind = displayKind(node, state.elements),
                nodes = state.nodes,
                links = state.links,
                onUpdate = { mutate -> vm.updateData(node.id, mutate) },
                onDelete = {
                    vm.deleteNode(node.id)
                    selectedId = null
                },
                onRemoveLink = { vm.removeLink(it) },
                onDismiss = { selectedId = null },
            )
        }
    }
}

@Composable
private fun CanvasNodeCard(
    node: CNode,
    kind: String,
    element: JSONObject?,
    selected: Boolean,
    onTap: () -> Unit,
    onMove: (Float, Float) -> Unit,
    onWireStart: () -> Unit,
    onWireDrag: (Float, Float) -> Unit,
    onWireEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = when (kind) {
        "image" -> Color(0xFF5B8FD6)
        "video" -> Color(0xFFB06AD6)
        else -> Color(0xFF8B7FD6)
    }
    val title = node.data.optString("title").ifEmpty {
        when (kind) { "image" -> "图片"; "video" -> "视频"; else -> "文字" }
    }
    Column(
        modifier
            .width(NODE_W.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) accent else MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(12.dp),
            )
            .clickable { onTap() }
            .pointerInput(node.id) {
                detectDragGestures(
                    onDrag = { change, amt ->
                        change.consume()
                        // PointerInputScope 的 density 是 Float：px → dp
                        onMove(amt.x / density, amt.y / density)
                    },
                )
            },
    ) {
        // 标题行：左入端口 + 标题 + 右出端口
        Box(Modifier.fillMaxWidth().height(34.dp).background(accent.copy(alpha = 0.16f))) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 26.dp),
            )
            inPortsOf(node.type).forEach { (port, dy) ->
                PortDot(
                    color = Color(0xFF8B7FD6),
                    // 圆点完全在卡片内（卡片 clip 会吃掉越界触摸），锚点与之一致
                    modifier = Modifier.align(Alignment.CenterStart)
                        .offset(y = (dy - TITLE_DY).dp),
                )
            }
            PortDot(
                color = Color(0xFFC9A227),
                draggable = true,
                onDragStart = onWireStart,
                onDrag = onWireDrag,
                onDragEnd = onWireEnd,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
        // 内容区
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            val prompt = node.data.optString("prompt")
            val text = node.data.optString("text")
            val elId = node.data.optString("elementId")
            if (elId.isNotEmpty() && element != null && element.optString("mediaFile").isNotEmpty()) {
                val f = kithGraph.aigc.mediaFile(element.optString("mediaFile"))
                if (f.exists()) {
                    if (kind == "image") {
                        coil.compose.AsyncImage(
                            model = f,
                            contentDescription = null,
                            modifier = Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Box(
                            Modifier.fillMaxWidth().height(70.dp).clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF241F33)),
                            contentAlignment = Alignment.Center,
                        ) { Text("▶ 视频", color = Color.White, fontSize = 13.sp) }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
            if (kind == "image" || kind == "video") {
                Text(
                    prompt.ifEmpty { "提示词待填写" },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (prompt.isEmpty()) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text.ifEmpty { "（空文字）" },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (text.isEmpty()) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PortDot(
    color: Color,
    draggable: Boolean = false,
    onDragStart: () -> Unit = {},
    onDrag: (Float, Float) -> Unit = { _, _ -> },
    onDragEnd: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .size(26.dp)
            .pointerInput(draggable) {
                if (draggable) {
                    detectDragGestures(
                        onDragStart = { onDragStart() },
                        onDrag = { change, amt ->
                            change.consume()
                            onDrag(amt.x / density, amt.y / density)
                        },
                        onDragEnd = { onDragEnd() },
                        onDragCancel = { onDragEnd() },
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(11.dp)
                .clip(CircleShape)
                .background(color)
                .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NodeEditSheet(
    node: CNode,
    kind: String,
    nodes: List<CNode>,
    links: List<CLink>,
    onUpdate: ((JSONObject) -> Unit) -> Unit,
    onDelete: () -> Unit,
    onRemoveLink: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑节点 · ${kindLabel(kind)}") },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
            Text("编辑节点", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))

            var title by remember(node.id, node.data.optString("title")) {
                mutableStateOf(node.data.optString("title"))
            }
            OutlinedTextField(
                value = title,
                onValueChange = {
                    title = it
                    onUpdate { d -> d.put("title", it).put("titleTouched", true) }
                },
                label = { Text("名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))

            if (kind == "image" || kind == "video") {
                var prompt by remember(node.id, node.data.optString("prompt")) {
                    mutableStateOf(node.data.optString("prompt"))
                }
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it; onUpdate { d -> d.put("prompt", it) } },
                    label = { Text("提示词") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kind == "image") {
                    Spacer(Modifier.height(8.dp))
                    var negative by remember(node.id, node.data.optString("negative")) {
                        mutableStateOf(node.data.optString("negative"))
                    }
                    OutlinedTextField(
                        value = negative,
                        onValueChange = { negative = it; onUpdate { d -> d.put("negative", it) } },
                        label = { Text("反向提示词（可空）") },
                        minLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                var text by remember(node.id, node.data.optString("text")) {
                    mutableStateOf(node.data.optString("text"))
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; onUpdate { d -> d.put("text", it) } },
                    label = { Text("内容") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // 连线管理
            val related = links.filter { it.from == node.id || it.to == node.id }
            if (related.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text("连线", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                related.forEach { l ->
                    val otherId = if (l.from == node.id) l.to else l.from
                    val otherTitle = nodes.find { it.id == otherId }?.data?.optString("title") ?: otherId
                    val dir = if (l.from == node.id) "→" else "←"
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "$dir $otherTitle · ${l.toPort}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(onClick = { onRemoveLink(l.id) }) { Text("断开") }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            OutlinedButton(
                onClick = onDelete,
                modifier = Modifier.fillMaxWidth(),
                colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) { Text("删除节点") }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

private fun kindLabel(kind: String): String = when (kind) {
    "image" -> "图片"; "video" -> "视频"; else -> "文字"
}
