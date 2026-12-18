package com.juhao.murexide.network.oc

import android.util.Log
import com.juhao.murexide.data.oc.OcStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 媒体解析器：严格遵守文档第 4 章缓存铁律。
 *
 * - 命中本地 (media_id, kind) 文件直接返回，绝不调用 media.getUrls；
 * - 未命中时内存 inFlight 去重，同一 key 并发只发一次请求；
 * - 同屏未命中项合并进一次 media.getUrls（每批 ≤20）；
 * - 下载后按 (media_id, kind) 落盘永久复用，临时 URL 不做缓存键；
 * - 负缓存 FILE_EXPIRED / MEDIA_NOT_FOUND / PERMISSION_DENIED。
 */
object OcMediaResolver {
    private const val TAG = "OcMediaResolver"
    private const val BATCH_LIMIT = 20

    data class Req(val chatId: Long, val mediaId: Long, val kind: String)

    private val inFlight = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<File?>>()
    private val batchMutex = Mutex()

    fun cacheKey(mediaId: Long, kind: String): String =
        "media:$mediaId:${if (kind == "orig") "orig" else "thumb"}"

    /**
     * 解析单个媒体为本地文件。列表/气泡场景请优先用 resolveBatch 合并请求。
     * @return 本地文件（可立即读取），失败返回 null。
     */
    suspend fun resolve(token: String, req: Req): File? = resolveBatch(token, listOf(req))[req.cacheKey()]

    private fun Req.cacheKey() = cacheKey(mediaId, kind)

    /**
     * 批量解析。返回 key(cacheKey) → 本地文件。
     */
    suspend fun resolveBatch(token: String, requests: List<Req>): Map<String, File?> = withContext(Dispatchers.IO) {
        val result = LinkedHashMap<String, File?>()
        if (requests.isEmpty()) return@withContext result

        // 1) 本地命中
        val missing = LinkedHashMap<String, Req>()
        for (req in requests) {
            val key = req.cacheKey()
            if (OcStore.hasMedia(req.mediaId, req.kind)) {
                result[key] = OcStore.mediaFile(req.mediaId, req.kind)
                continue
            }
            if (OcStore.isMediaUnavailable(req.mediaId, req.kind)) {
                result[key] = null
                continue
            }
            missing.putIfAbsent(key, req)
        }

        // 2) 并发去重 + 合并批量拉取
        batchMutex.withLock {
            val toFetch = LinkedHashMap<String, Req>()
            val localFutures = LinkedHashMap<String, java.util.concurrent.CompletableFuture<File?>>()
            for ((key, req) in missing) {
                val existing = inFlight[key]
                if (existing != null) {
                    localFutures[key] = existing
                } else {
                    val future = java.util.concurrent.CompletableFuture<File?>()
                    inFlight[key] = future
                    toFetch[key] = req
                }
            }

            // 按 chat_id 分组，每批最多 20 项
            val groups = toFetch.values.groupBy { it.chatId }
            for ((chatId, reqs) in groups) {
                reqs.chunked(BATCH_LIMIT).forEach { chunk ->
                    runCatching { fetchAndStore(token, chatId, chunk) }
                        .onFailure { Log.w(TAG, "批量取媒体地址失败: ${it.message}") }
                }
            }

            // 等待已有 in-flight 结果
            for ((key, future) in localFutures) {
                result[key] = runCatching { future.get() }.getOrNull()
            }
            // 本次新拉取的结果（fetchAndStore 已落盘并完成 future；此处仅兜底读取）
            for ((key, req) in toFetch) {
                result[key] = if (OcStore.hasMedia(req.mediaId, req.kind)) OcStore.mediaFile(req.mediaId, req.kind) else null
            }
        }

        result
    }

    /** 调 media.getUrls 并把二进制落盘；负缓存错误项。 */
    private suspend fun fetchAndStore(token: String, chatId: Long, chunk: List<Req>) {
        val items = kotlinx.serialization.json.buildJsonArray {
            chunk.forEach { req ->
                add(kotlinx.serialization.json.buildJsonObject {
                    put("media_id", req.mediaId)
                    put("kind", req.kind)
                })
            }
        }
        val params = kotlinx.serialization.json.buildJsonObject {
            put("chat_id", chatId)
            put("items", items)
        }
        val r = OcGateway.callOne(token, "media.getUrls", params)
        val urls = runCatching { ocJson.decodeFromJsonElement(OcMediaUrlsResult.serializer(), r) }
            .getOrElse { OcMediaUrlsResult() }

        for (item in urls.urls) {
            val kind = item.kind.ifBlank { "thumb" }
            val key = cacheKey(item.media_id, kind)
            when {
                !item.err.isNullOrBlank() -> {
                    if (item.err in setOf("FILE_EXPIRED", "MEDIA_NOT_FOUND", "PERMISSION_DENIED")) {
                        OcStore.markMediaUnavailable(item.media_id, kind)
                    }
                    inFlight.remove(key)?.complete(null)
                }
                item.url.isNotBlank() -> {
                    val bytes = download(item.url, item.fallback_url)
                    if (bytes != null) {
                        val file = OcStore.writeMedia(item.media_id, kind, bytes)
                        inFlight.remove(key)?.complete(file)
                    } else {
                        inFlight.remove(key)?.complete(null)
                    }
                }
                else -> inFlight.remove(key)?.complete(null)
            }
        }
        // 未返回结果的项也要释放 future，避免永久挂起
        chunk.forEach { req ->
            val key = req.cacheKey()
            inFlight.remove(key)?.complete(
                if (OcStore.hasMedia(req.mediaId, req.kind)) OcStore.mediaFile(req.mediaId, req.kind) else null
            )
        }
    }

    private fun download(url: String, fallback: String): ByteArray? {
        for (candidate in listOf(url, fallback).filter { it.isNotBlank() }) {
            try {
                val request = Request.Builder().url(candidate).build()
                OcGateway.client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) return response.body!!.bytes()
                }
            } catch (e: Exception) {
                Log.w(TAG, "下载媒体失败($candidate): ${e.message}")
            }
        }
        return null
    }

    /** 生成给 UI（Coil）加载的本地文件 URI。 */
    fun fileUri(mediaId: Long, kind: String): String? =
        if (OcStore.hasMedia(mediaId, kind)) OcStore.mediaFile(mediaId, kind).toURI().toString() else null
}
