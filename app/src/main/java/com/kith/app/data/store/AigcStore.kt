package com.kith.app.data.store

import android.content.Context
import android.util.Base64
import com.kith.app.core.Ids
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * AIGC 梳理模式的独立仓储，与社会模式的 SocietyStore 物理隔离。
 *
 * 目录布局：
 * ```
 * filesDir/aigc/
 *   projects/{projectId}.json    画布项目（nodes + links 原样 JSON）
 *   elements/{elementId}.json    元素库（图片 / 视频 / 文本 / 人物）
 *   media/                       元素引用的媒体文件
 * ```
 *
 * 存档格式 kith.aigc/1（*.kith-aigc.json），与社会存档 kith.society/1 刻意区分：
 * 导入时按顶层 schema 分流，格式不符直接报错，不会互相误吃。
 */
class AigcStore(private val context: Context) {

    private val root: File get() = File(context.filesDir, "aigc")
    private val projectsDir: File get() = File(root, "projects").apply { mkdirs() }
    private val elementsDir: File get() = File(root, "elements").apply { mkdirs() }
    private val mediaDir: File get() = File(root, "media").apply { mkdirs() }

    // ── 画布项目 ─────────────────────────────────────────────────────────────

    fun listProjects(): List<JSONObject> {
        val out = mutableListOf<Pair<Long, JSONObject>>()
        projectsDir.listFiles()?.filter { it.extension == "json" }?.forEach { f ->
            runCatching { JSONObject(f.readText()) }.onSuccess { doc ->
                out.add(doc.optLong("updatedAt") to doc)
            }
        }
        return out.sortedByDescending { it.first }.map { it.second }
    }

    fun saveProjectDoc(doc: JSONObject) {
        val id = doc.optString("id")
        if (id.isEmpty()) return
        val f = File(projectsDir, "$id.json")
        val tmp = File(projectsDir, "$id.json.tmp")
        tmp.writeText(doc.toString())
        tmp.renameTo(f)
    }

    fun loadProject(id: String): JSONObject? {
        val f = File(projectsDir, "$id.json")
        if (!f.exists()) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    fun deleteProject(id: String) = File(projectsDir, "$id.json").delete()

    // ── 元素库 ───────────────────────────────────────────────────────────────

    fun listElements(): List<JSONObject> {
        val out = mutableListOf<Pair<Long, JSONObject>>()
        elementsDir.listFiles()?.filter { it.extension == "json" }?.forEach { f ->
            runCatching { JSONObject(f.readText()) }.onSuccess { el ->
                out.add(el.optLong("createdAt") to el)
            }
        }
        return out.sortedByDescending { it.first }.map { it.second }
    }

    fun elementCount(): Int = elementsDir.listFiles()?.count { it.extension == "json" } ?: 0

    fun saveElement(el: JSONObject) {
        val id = el.optString("id").ifEmpty { Ids.new("elm") }.also { el.put("id", it) }
        if (el.optLong("createdAt") == 0L) el.put("createdAt", System.currentTimeMillis())
        val f = File(elementsDir, "$id.json")
        val tmp = File(elementsDir, "$id.json.tmp")
        tmp.writeText(el.toString())
        tmp.renameTo(f)
    }

    fun deleteElement(id: String): Boolean {
        val f = File(elementsDir, "$id.json")
        if (!f.exists()) return false
        runCatching { JSONObject(f.readText()) }.onSuccess { el ->
            el.optString("mediaFile").takeIf { it.isNotEmpty() }?.let { File(mediaDir, it).delete() }
        }
        return f.delete()
    }

    fun mediaFile(name: String): File = File(mediaDir, name)

    private fun saveMedia(bytes: ByteArray, ext: String): String {
        val name = "elm_${System.currentTimeMillis()}_${Ids.stableSeed(bytes.size.toString())}.$ext"
        File(mediaDir, name).writeBytes(bytes)
        return name
    }

    // ── 存档导出 / 导入 ──────────────────────────────────────────────────────

    /** 导出整份 AIGC 存档：全部画布 + 元素 + 媒体（base64 内嵌）。 */
    fun exportArchive(): String {
        val media = JSONObject()
        listElements().forEach { el ->
            val mf = el.optString("mediaFile")
            if (mf.isNotEmpty()) {
                val f = File(mediaDir, mf)
                if (f.exists()) {
                    media.put(mf, Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
                }
            }
        }
        val archive = JSONObject()
            .put("schema", ARCHIVE_SCHEMA)
            .put("exportedAt", System.currentTimeMillis())
            .put("projects", JSONArray().apply { listProjects().forEach { put(it) } })
            .put("elements", JSONArray().apply { listElements().forEach { put(it) } })
            .put("media", media)
        return archive.toString(2)
    }

    /**
     * 导入 AIGC 存档（kith.aigc/1）或产物文件（kith.elements/1，只进元素库）。
     * id 全部重映射避免互踩，画布节点的 elementId 同步改写。
     * 社会存档（kith.society/1）有自己的导入通道，在这里一律报错。
     */
    fun importArchive(raw: String): Result<Pair<Int, Int>> = runCatching {
        val text = raw.trim()
        if (text.isEmpty()) error("文件是空的，没有可导入的内容")
        val obj = JSONObject(text)
        val schema = obj.optString("schema")
        if (schema != ARCHIVE_SCHEMA && schema != ELEMENTS_SCHEMA) {
            error(
                if (schema == SocietyStore.ARCHIVE_SCHEMA || obj.optJSONObject("society") != null) {
                    "这是「社会模式」的存档，不是 AIGC 存档。社会存档请在首页「导入」导入"
                } else {
                    "这不是 AIGC 存档（顶层缺少 schema=$ARCHIVE_SCHEMA）"
                },
            )
        }

        val mediaJson = obj.optJSONObject("media") ?: JSONObject()
        val idMap = HashMap<String, String>()
        var elements = 0
        obj.optJSONArray("elements")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val oldId = o.optString("id")
                o.put("id", Ids.new("elm"))
                o.put("createdAt", if (o.optLong("createdAt") > 0) o.optLong("createdAt") else System.currentTimeMillis())
                val mf = o.optString("mediaFile")
                if (mf.isNotEmpty()) {
                    val b64 = mediaJson.optString(mf)
                    if (b64.isNotEmpty()) {
                        runCatching {
                            val ext = mf.substringAfterLast('.', "png").lowercase()
                                .let { if (it == "jpeg") "jpg" else it }
                            o.put("mediaFile", saveMedia(Base64.decode(b64, Base64.NO_WRAP), ext))
                        }
                    }
                }
                saveElement(o)
                idMap[oldId] = o.optString("id")
                elements++
            }
        }

        var projects = 0
        obj.optJSONArray("projects")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                p.put("id", Ids.new("aig"))
                p.put("createdAt", System.currentTimeMillis())
                p.put("updatedAt", System.currentTimeMillis())
                p.optJSONArray("nodes")?.let { nodes ->
                    for (j in 0 until nodes.length()) {
                        val n = nodes.optJSONObject(j) ?: continue
                        val d = n.optJSONObject("data") ?: continue
                        val ref = d.optString("elementId")
                        if (idMap.containsKey(ref)) d.put("elementId", idMap[ref])
                    }
                }
                saveProjectDoc(p)
                projects++
            }
        }
        projects to elements
    }

    companion object {
        const val ARCHIVE_SCHEMA = "kith.aigc/1"

        /** 桌面端「产物级导出」的格式：只含元素 + 媒体，无画布（*.kith-elems.json）。 */
        const val ELEMENTS_SCHEMA = "kith.elements/1"
    }
}
