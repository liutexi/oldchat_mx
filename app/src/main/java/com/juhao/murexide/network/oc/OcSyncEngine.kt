package com.juhao.murexide.network.oc

import android.util.Log
import com.juhao.murexide.data.oc.OcStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.longOrNull

/**
 * 实时通道：用 sync.poll 长轮询替代原 WebSocket。
 *
 * 严格遵守文档 3.4：
 * - 单批挂起最多 25 秒，有新事件立即返回；
 * - pts 落盘后再发下一次；
 * - 网络错误 / 429 指数退避 2s→4s→8s→30s；
 * - 群聊消息不写 pts，故每次 poll 返回后顺手做一次带 since_ms 的 dialogs.get 对齐会话。
 *
 * 对外暴露与 WebSocket 类似的事件流，UI/通知层改动最小。
 */
object OcSyncEngine {
    private const val TAG = "OcSyncEngine"

    sealed class Event {
        data class NewMessages(val messages: List<com.juhao.murexide.data.MessageItem>) : Event()
        data class FriendRequest(val raw: JsonObject) : Event()
        data class ReadReceipt(val chatId: String, val seq: Long) : Event()
        data class ConversationChanged(val raw: JsonObject) : Event()
        object Connected : Event()
        object Disconnected : Event()
    }

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 64)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private var scope: CoroutineScope? = null
    private var job: Job? = null

    /** 会话对齐回调：由外部（Application）提供，用于群聊 top_seq 变动时补拉。 */
    var onDialogsChanged: (suspend () -> Unit)? = null

    fun connect() {
        if (job?.isActive == true || OcStore.token.isBlank()) return
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        job = scope?.launch {
            // 冷启动先用本地 pts；没有则向服务端取一次
            if (OcStore.pts == 0L) {
                runCatching { OcApi.syncState() }
                    .onFailure { Log.w(TAG, "sync.getState 失败: ${it.message}") }
            }
            var backoff = 2_000L
            while (isActive && OcStore.token.isNotBlank()) {
                try {
                    _connected.emit(true)
                    val result = OcApi.poll(OcStore.pts, timeout = 25)
                    backoff = 2_000L

                    val newMessages = mutableListOf<com.juhao.murexide.data.MessageItem>()
                    val currentUserId = OcStore.currentUserId()
                    val userCache = mutableMapOf<Long, OcPublicUser>()

                    for (event in result.events) {
                        val payload = event.payload
                        when (event.kind) {
                            1 -> {
                                // 私聊新消息：payload 为完整 Message
                                if (payload != null) {
                                    runCatching {
                                        ocJson.decodeFromJsonElement(OcMessage.serializer(), payload)
                                    }.getOrNull()?.let { msg ->
                                        // 补齐发送者资料（带 known）
                                        val users = runCatching { OcApi.users(listOf(msg.sender_id)) }.getOrDefault(emptyList())
                                        users.forEach { userCache[it.user_id] = it }
                                        newMessages += OcMappers.message(
                                            msg,
                                            userCache,
                                            currentUserId
                                        ).copy(chatType = 1)
                                    }
                                }
                            }
                            2 -> { // 收件箱已读
                                payload?.get("read_seq")?.let {
                                    _events.emit(Event.ReadReceipt("", (it as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull ?: 0L))
                                }
                            }
                            3 -> { // 对方已读回执
                                // 仅更新本地状态，UI 可忽略
                            }
                            4 -> { // 群内被 @ —— 由 dialogs 对齐触发补拉
                                runCatching { onDialogsChanged?.invoke() }
                            }
                            5, 6, 7 -> { // 加入/离开会话、会话设置变更
                                if (payload != null) _events.emit(Event.ConversationChanged(payload))
                                runCatching { onDialogsChanged?.invoke() }
                            }
                            8 -> { // 系统/好友/群务事件
                                val evName = payload?.get("event") as? kotlinx.serialization.json.JsonPrimitive
                                if (evName?.content == "friend_request") {
                                    if (payload != null) _events.emit(Event.FriendRequest(payload))
                                }
                                runCatching { onDialogsChanged?.invoke() }
                            }
                        }
                    }

                    if (newMessages.isNotEmpty()) _events.emit(Event.NewMessages(newMessages))

                    // 群聊消息不写 pts：每次 poll 后顺手增量对齐会话列表（必须带 since_ms）
                    runCatching { onDialogsChanged?.invoke() }

                    if (result.too_long) {
                        Log.i(TAG, "离线时间过长，已对齐会话列表")
                    }
                } catch (e: Exception) {
                    _connected.emit(false)
                    Log.w(TAG, "sync.poll 异常: ${e.message}，退避 ${backoff}ms")
                    delay(backoff)
                    backoff = minOf(backoff * 2, 30_000L)
                }
            }
            _connected.emit(false)
        }
    }

    fun disconnect() {
        job?.cancel()
        job = null
        scope = null
        _connected.value = false
    }
}
