package com.juhao.murexide.repository

import com.juhao.murexide.data.ContactGroup
import com.juhao.murexide.data.ContactItem
import com.juhao.murexide.data.ContactRequestItem
import com.juhao.murexide.data.ContactRequestList
import com.juhao.murexide.data.DeleteFriendResponse
import com.juhao.murexide.data.local.LocalCache
import com.juhao.murexide.network.NetworkClient
import com.juhao.murexide.network.oc.OcApi
import com.juhao.murexide.network.oc.OcMappers
import com.juhao.murexide.network.oc.OcPublicUser
import com.juhao.murexide.network.oc.OcFriendRequest
import com.juhao.murexide.proto.friend.address_book_list
import com.juhao.murexide.proto.friend.address_book_list_send
import com.juhao.murexide.proto.friend.request_list
import com.juhao.murexide.proto.friend.request_list_send
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private val protobufMediaType = "application/octet-stream".toMediaType()

internal fun createFriendRequestListBody() =
    request_list_send().encode().toRequestBody(protobufMediaType)

internal fun resolveInviterId(inviterId: String, alternateInviterId: String): String =
    inviterId.ifBlank { alternateInviterId }

class FriendRepository(
    private val client: OkHttpClient = NetworkClient.okHttpClient,
    baseUrl: String? = null
) {
    private val overrideBaseUrl = baseUrl
    private val baseUrl get() = overrideBaseUrl ?: NetworkClient.BASE_URL

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun syncCachedAddressBook(token: String): Result<List<ContactGroup>> {
        val accountId = LocalCache.currentAccountId()
        val md5 = accountId?.let { LocalCache.contactMd5(it) } ?: ""
        return getAddressBook(token, md5)
    }

    suspend fun getAddressBook(token: String, md5: String = ""): Result<List<ContactGroup>> {
        return withContext(Dispatchers.IO) {
            runCatching {
                val groups = OcMappers.contacts(OcApi.friends().friends)
                LocalCache.currentAccountId()?.let { cacheContacts(it, groups) }
                groups
            }
        }
    }

    suspend fun getRequests(token: String): Result<ContactRequestList> {
        return withContext(Dispatchers.IO) {
            runCatching {
                val requests = OcApi.friendRequests().requests.map { it.toContactRequest() }
                ContactRequestList(
                    requests = requests,
                    total = requests.size,
                    pending = requests.count { it.isPending }
                )
            }
        }
    }

    private suspend fun cacheContacts(accountId: String, groups: List<ContactGroup>) {
        LocalCache.putPayload(
            accountId = accountId,
            kind = LocalCache.KIND_CONTACTS,
            payload = json.encodeToString(ListSerializer(ContactGroup.serializer()), groups)
        )
    }

    suspend fun ignoreRequest(token: String, requestId: Int): Result<DeleteFriendResponse> {
        return withContext(Dispatchers.IO) {
            val payload = json.encodeToString(
                buildJsonObject {
                    put("id", requestId)
                    put("ignore", 1)
                }
            )
            postRequestResponse(token, payload, "/v1/friend/ignore-apply")
        }
    }

    suspend fun respondToRequest(
        token: String,
        requestId: Int,
        agree: Int,
        usesGroupAgreeInvite: Boolean
    ): Result<DeleteFriendResponse> {
        return withContext(Dispatchers.IO) {
            runCatching {
                OcApi.respondRequest(requestId.toLong(), agree == 1)
                DeleteFriendResponse(code = 1, msg = "")
            }
        }
    }

    private fun postRequestResponse(
        token: String,
        payload: String,
        path: String
    ): Result<DeleteFriendResponse> {
        return try {
            val requestBody = payload.toRequestBody("application/json".toMediaType())
            val httpRequest = Request.Builder()
                .url("$baseUrl$path")
                .post(requestBody)
                .header("token", token)
                .build()

            client.newCall(httpRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    return@use Result.failure(Exception("HTTP error: ${response.code}"))
                }

                val result = json.decodeFromString<DeleteFriendResponse>(response.body.string())
                if (result.code == 1) {
                    Result.success(result)
                } else {
                    Result.failure(Exception(result.msg.ifBlank { "处理失败" }))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun apply(token: String, chatId: String, chatType: Int, remark: String = ""): Result<DeleteFriendResponse> {
        return withContext(Dispatchers.IO) {
            runCatching {
                OcApi.addFriend(chatId)
                DeleteFriendResponse(code = 1, msg = "")
            }
        }
    }

    suspend fun isAdded(token: String, chatId: String, chatType: Int): Result<Boolean> {
        return getAddressBook(token).map { groups ->
            groups.any { g ->
                g.chatType == chatType && g.contacts.any { it.chatId == chatId }
            }
        }
    }

    suspend fun deleteFriend(token: String, id: String, type: Int = 1): Result<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                val params = buildJsonObject {
                    put("chatId", id)
                    put("chatType", type)
                }
                val requestBody = json.encodeToString(params).toRequestBody("application/json".toMediaType())

                val httpRequest = Request.Builder()
                    .url("$baseUrl/v1/friend/delete-friend")
                    .post(requestBody)
                    .header("token", token)
                    .build()

                client.newCall(httpRequest).execute().use { response ->
                    if (response.isSuccessful) {
                        val responseBody = response.body.string()
                        val result = json.decodeFromString<DeleteFriendResponse>(responseBody)

                        if (result.code == 1) {
                            Result.success(true)
                        } else {
                            Result.failure(Exception(result.msg.ifEmpty { "请求失败" }))
                        }
                    } else {
                        Result.failure(Exception("HTTP error: ${response.code}"))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun inviteBotToGroup(token: String, botId: String, groupId: String) =
        inviteToGroup(token, botId, 3, groupId)

    suspend fun inviteFriendToGroup(token: String, friendId: String, groupId: String) =
        inviteToGroup(token, friendId, 1, groupId)

    private suspend fun inviteToGroup(
        token: String, chatId: String, chatType: Int, groupId: String
    ): Result<DeleteFriendResponse> {
        return withContext(Dispatchers.IO) {
            try {
                val params = buildJsonObject {
                    put("chatId", chatId)
                    put("chatType", chatType)
                    put("groupId", groupId)
                }
                val request = Request.Builder()
                    .url("$baseUrl/v1/group/invite")
                    .post(json.encodeToString(params).toRequestBody("application/json".toMediaType()))
                    .header("token", token)
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(Exception("HTTP error: ${response.code}"))
                    }
                    val result = json.decodeFromString<DeleteFriendResponse>(response.body.string())
                    if (result.code == 1) Result.success(result)
                    else Result.failure(Exception(result.msg.ifBlank {
                        if (chatType == 3) "邀请机器人失败" else "邀请好友失败"
                    }))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun setNoNotify(token: String, chatId: String, muted: Boolean): Result<Boolean> {
        return withContext(Dispatchers.IO) {
            runCatching {
                OcApi.dialogSettings(chatId.toLongOrNull() ?: 0L, muted, folded = false)
                true
            }
        }
    }
}

/** OC 好友申请 → 通讯录申请项。 */
private fun OcFriendRequest.toContactRequest(): ContactRequestItem {
    val from = from_user
    val name = from.nickname.ifBlank { from.username.ifBlank { from.uid_code } }
    val avatar = from.avatar_url
    return ContactRequestItem(
        requestId = id.toInt(),
        requesterName = name,
        requesterAvatarUrl = avatar,
        receiverName = "",
        receiverAvatarUrl = "",
        groupName = "",
        groupAvatarUrl = "",
        botName = "",
        botAvatarUrl = "",
        inviterId = "",
        sourceType = 1,
        targetType = 1,
        targetId = from.user_id.toString(),
        receiverId = "",
        result = status,
        processedAt = 0,
        invitedAt = created_at,
        invitedAtText = "",
        processorName = "",
        note = ""
    )
}