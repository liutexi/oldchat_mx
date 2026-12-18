package com.juhao.murexide.network.oc

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * oc.mcl0.cn 开放网关传输层。
 *
 * 严格遵守文档第 1 章：
 * - 单一端点 POST /open/api/rpc，只传 Content-Type，token 放 JSON 顶层；
 * - 支持单批 ≤16 条 calls；
 * - 网关级错误（400/403/405/413/429/502）与主服纯文本 FLOOD_WAIT_N 都统一解析；
 * - 遇到 429 / FLOOD_WAIT / 502 / 网络抖动做指数退避 2s→4s→8s→30s。
 */
object OcGateway {
    private const val TAG = "OcGateway"
    const val ENDPOINT = "https://oc.mcl0.cn/open/api/rpc"
    private const val MAX_CALLS_PER_BATCH = 16
    private const val MAX_ATTEMPTS = 4

    /** 可覆盖，便于测试或自建网关。 */
    @Volatile
    var endpoint: String = ENDPOINT

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            // sync.poll 需挂起最长 25 秒，读超时必须更大。
            .readTimeout(40, TimeUnit.SECONDS)
            .build()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /** 传输层异常：携带是否可重试与建议退避毫秒。 */
    class GatewayException(
        message: String,
        val retryable: Boolean = false,
        val retryAfterMs: Long = 0L,
        val code: Int? = null
    ) : IOException(message)

    /**
     * 发起一批 RPC 调用。
     * @param token 访问令牌；调用 auth.login 时传 null。
     * @param calls 调用列表，单批最多 16 条。
     * @return 与入参顺序一致的 OcResult 列表。
     */
    /** 单次 HTTP 尝试的结果。 */
    private sealed class Attempt {
        data class Success(val results: List<OcResult>) : Attempt()
        data class Retry(val waitMs: Long, val reason: String) : Attempt()
    }

    suspend fun call(
        token: String?,
        calls: List<OcCall>
    ): List<OcResult> = withContext(Dispatchers.IO) {
        require(calls.isNotEmpty()) { "calls 不能为空" }
        require(calls.size <= MAX_CALLS_PER_BATCH) { "单批最多 $MAX_CALLS_PER_BATCH 条 calls" }

        val envelope = buildJsonObject {
            if (!token.isNullOrBlank()) put("token", token)
            val array = kotlinx.serialization.json.buildJsonArray {
                calls.forEach { add(ocJson.encodeToJsonElement(OcCall.serializer(), it)) }
            }
            put("calls", array)
        }
        val body = ocJson.encodeToString(envelope).toRequestBody(jsonMediaType)

        var attempt = 0
        var backoffMs = 2_000L
        var lastRetryMs = backoffMs
        var finalResults: List<OcResult>? = null
        while (finalResults == null) {
            attempt++
            val outcome: Attempt = try {
                val request = Request.Builder()
                    .url(endpoint)
                    .post(body)
                    .header("Content-Type", "application/json")
                    .build()

                client.newCall(request).execute().use { response ->
                    val raw = response.body!!.string()
                    val code = response.code

                    when {
                        code == 429 -> {
                            val retryAfter = response.header("Retry-After")?.toLongOrNull()
                            val floodWait = Regex("FLOOD_WAIT_(\\d+)").find(raw)
                                ?.groupValues?.get(1)?.toLongOrNull()
                            val waitMs = when {
                                floodWait != null -> floodWait * 1000L
                                retryAfter != null -> retryAfter * 1000L
                                else -> backoffMs
                            }
                            if (attempt < MAX_ATTEMPTS) {
                                Log.w(TAG, "429 限流，退避 ${waitMs}ms（第 $attempt 次）: ${raw.take(80)}")
                                Attempt.Retry(waitMs, "429 限流")
                            } else {
                                throw GatewayException("触发限流，请稍后重试", true, waitMs, 429)
                            }
                        }

                        code == 502 -> {
                            if (attempt < MAX_ATTEMPTS) {
                                Attempt.Retry(backoffMs, "网关 502")
                            } else {
                                throw GatewayException("网关暂时不可用", true, backoffMs, 502)
                            }
                        }

                        code in 400..599 -> {
                            val err = runCatching { ocJson.decodeFromString<OcGatewayError>(raw) }.getOrNull()
                            val msg = err?.msg?.takeIf { it.isNotBlank() }
                                ?: raw.takeIf { it.isNotBlank() && it.length <= 200 && !it.startsWith("<") }
                                ?: "请求失败（HTTP $code）"
                            throw GatewayException(msg, false, code = code)
                        }

                        else -> {
                            // 200：解析统一响应。兼容顶层 results[] 与网关级 {ok,err,msg}。
                            val tree = runCatching { ocJson.parseToJsonElement(raw) }
                                .getOrElse { throw GatewayException("响应不是合法 JSON", false) }
                            val obj = tree as? JsonObject
                                ?: throw GatewayException("响应格式异常", false)

                            if (obj["results"] == null && obj["ok"]?.toString() == "false") {
                                val err = runCatching { ocJson.decodeFromString<OcGatewayError>(raw) }.getOrNull()
                                val retryable = err?.err in setOf("RATE_LIMITED", "SERVER_NOT_CONFIGURED", "PROXY_ERROR", "UPSTREAM_UNREACHABLE")
                                if (retryable && attempt < MAX_ATTEMPTS) {
                                    Attempt.Retry(backoffMs, err?.err ?: "网关暂时不可用")
                                } else {
                                    throw GatewayException(
                                        err?.msg?.takeIf { it.isNotBlank() } ?: (err?.err ?: "网关拒绝请求"),
                                        retryable
                                    )
                                }
                            } else {
                                val resultsArray = obj["results"] as? kotlinx.serialization.json.JsonArray
                                    ?: throw GatewayException("缺少 results 字段", false)
                                Attempt.Success(resultsArray.map { element ->
                                    runCatching {
                                        ocJson.decodeFromJsonElement(OcResult.serializer(), element)
                                    }.getOrDefault(
                                        OcResult(ok = false, err = "BAD_RESULT", msg = "结果解析失败")
                                    )
                                })
                            }
                        }
                    }
                }
            } catch (e: GatewayException) {
                if (e.retryable && attempt < MAX_ATTEMPTS) {
                    Attempt.Retry(e.retryAfterMs.coerceIn(2_000L, 30_000L), e.message ?: "可重试错误")
                } else {
                    throw e
                }
            } catch (e: IOException) {
                if (attempt < MAX_ATTEMPTS) {
                    Attempt.Retry(backoffMs, e.message ?: "网络错误")
                } else {
                    throw GatewayException("网络错误：${e.message}", false)
                }
            }

            when (outcome) {
                is Attempt.Success -> finalResults = outcome.results
                is Attempt.Retry -> {
                    lastRetryMs = outcome.waitMs.coerceIn(2_000L, 30_000L)
                    Log.w(TAG, "第 $attempt 次重试（${outcome.reason}），退避 ${lastRetryMs}ms")
                    delay(lastRetryMs)
                    backoffMs = min(backoffMs * 2, 30_000L)
                }
            }
        }
        finalResults
    }

    /** 单条调用，返回第一个结果对应的业务数据 r。失败时抛异常。 */
    suspend fun callOne(token: String?, method: String, params: JsonObject = buildJsonObject {}): JsonObject {
        val results = call(token, listOf(OcCall(id = 1, m = method, p = params)))
        val first = results.firstOrNull()
            ?: throw GatewayException("空响应", false)
        if (!first.ok) {
            throw GatewayException(
                first.msg?.takeIf { it.isNotBlank() } ?: (first.err ?: "调用失败"),
                retryable = false
            )
        }
        return first.r ?: buildJsonObject {}
    }

    /** 单条调用，返回原始 OcResult（含 err/msg，便于按错误码分支）。 */
    suspend fun callOneResult(token: String?, method: String, params: JsonObject = buildJsonObject {}): OcResult {
        val results = call(token, listOf(OcCall(id = 1, m = method, p = params)))
        return results.firstOrNull() ?: OcResult(ok = false, err = "EMPTY", msg = "空响应")
    }

    /** 参数构造helper。 */
    fun params(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject(block)
}
