package com.juhao.murexide.repository

import com.juhao.murexide.data.*
import com.juhao.murexide.data.local.LocalCache
import com.juhao.murexide.network.NetworkClient
import com.juhao.murexide.network.oc.OcApi
import com.juhao.murexide.network.oc.OcMappers
import com.juhao.murexide.data.oc.OcStore
import com.juhao.murexide.proto.conversation.ConversationListSend
import com.juhao.murexide.proto.conversation.ConversationList
import com.juhao.murexide.proto.list_message
import com.juhao.murexide.proto.list_message_send
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
private data class StickyListResponse(
    val code: Int = 0,
    val data: StickyData? = null,
    val msg: String = ""
)

@Serializable
private data class StickyData(
    val sticky: List<StickyItem> = emptyList()
)

class ConversationRepository {
    private val client = NetworkClient.okHttpClient
    private val baseUrl get() = NetworkClient.BASE_URL
    private val json = Json { ignoreUnknownKeys = true }

    private data class ConversationSnapshot(
        val items: List<ConversationItem>,
        val md5: String,
        val unchanged: Boolean
    )

    suspend fun getConversationList(token: String, md5: String = ""): Result<List<ConversationItem>> =
        fetchConversationList(token, md5).map { it.items }

    suspend fun syncCachedConversations(
        token: String,
        accountId: String,
        forceRefresh: Boolean = false
    ): Result<List<ConversationItem>?> {
        val md5 = conversationListRequestMd5(
            cachedMd5 = LocalCache.conversationMd5(accountId),
            forceRefresh = forceRefresh
        )
        return fetchConversationList(token, md5).map { snapshot ->
            if (!snapshot.unchanged) {
                LocalCache.replaceConversations(accountId, snapshot.items, snapshot.md5)
                snapshot.items
            } else {
                null
            }
        }
    }

    private suspend fun fetchConversationList(token: String, md5: String): Result<ConversationSnapshot> {
        return withContext(Dispatchers.IO) {
            runCatching {
                val result = OcApi.dialogs(forceFull = md5.isBlank())
                val users = OcMappers.usersById(OcApi.users(result.dialogs.mapNotNull {
                    it.peer_user_id.takeIf { id -> id > 0 }
                }))
                val me = OcStore.currentUserId()
                val items = result.dialogs.map { OcMappers.conversation(it, users, me) }
                    .sortedByDescending { it.timestampMs }
                ConversationSnapshot(
                    items = items,
                    md5 = result.server_ms.toString(),
                    unchanged = md5.isNotBlank() && md5 == result.server_ms.toString() && items.isEmpty()
                )
            }
        }
    }

    suspend fun getStickyList(
        token: String,
        accountId: String? = LocalCache.currentAccountId()
    ): Result<List<StickyItem>> {
        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url("$baseUrl/v1/sticky/list")
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .header("token", token)
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            Exception("HTTP error: ${response.code}")
                        )
                    }
                    val result = json.decodeFromString<StickyListResponse>(response.body.string())
                    if (result.code == 1) {
                        val sticky = result.data?.sticky.orEmpty()
                        accountId?.let { accountId ->
                            LocalCache.cacheSticky(accountId, sticky)
                        }
                        Result.success(sticky)
                    } else {
                        Result.failure(Exception(result.msg.ifBlank { "获取置顶会话失败" }))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    
    suspend fun addSticky(token: String, chatId: String, chatType: Int): Result<Unit> =
        postStickyAction(token, "/v1/sticky/add", chatId, chatType)

    suspend fun deleteSticky(token: String, chatId: String, chatType: Int): Result<Unit> =
        postStickyAction(token, "/v1/sticky/delete", chatId, chatType)

    private suspend fun postStickyAction(
        token: String,
        path: String,
        chatId: String,
        chatType: Int
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val body = json.encodeToString(
                buildJsonObject {
                    put("chatId", chatId)
                    put("chatType", chatType)
                }
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl$path")
                .post(body)
                .header("token", token)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@use Result.failure(Exception("HTTP error: ${response.code}"))
                }
                val result = json.decodeFromString<CommonResponse>(response.body.string())
                if (result.code == 1) Result.success(Unit)
                else Result.failure(Exception(result.msg.ifBlank { "操作失败" }))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteConversation(
        token: String,
        chatId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val body = json.encodeToString(
                buildJsonObject { put("chatId", chatId) }
            ).toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/v1/conversation/remove")
                .post(body)
                .header("token", token)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@use Result.failure(Exception("HTTP error: ${response.code}"))
                }
                val result = json.decodeFromString<CommonResponse>(response.body.string())
                if (result.code == 1) Result.success(Unit)
                else Result.failure(Exception(result.msg.ifBlank { "删除会话失败" }))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getLatestMessage(
        token: String,
        chatId: String,
        chatType: Int
    ): Result<MessageItem?> {
        return withContext(Dispatchers.IO) {
            runCatching {
                val cid = chatId.toLongOrNull() ?: return@runCatching null
                val result = OcApi.history(cid, anchorSeq = 0L, dir = "before", limit = 1)
                val msg = result.messages.firstOrNull() ?: return@runCatching null
                val users = OcMappers.usersById(result.users)
                OcMappers.message(msg, users, OcStore.currentUserId()).copy(chatType = chatType)
            }
        }
    }

    suspend fun dismissNotification(token: String, chatId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            return@withContext runCatching {
                val cid = chatId.toLongOrNull() ?: 0L
                val dlg = OcApi.dialogs().dialogs.firstOrNull { it.chat_id == cid }
                OcApi.read(cid, dlg?.top_seq ?: 0L)
            }
        }
}

internal fun conversationListRequestMd5(cachedMd5: String, forceRefresh: Boolean): String =
    if (forceRefresh) "" else cachedMd5

@Serializable
private data class DismissNotificationResponse(val code: Int = 0, val msg: String = "")