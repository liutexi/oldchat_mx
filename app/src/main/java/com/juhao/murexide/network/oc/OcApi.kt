package com.juhao.murexide.network.oc

import com.juhao.murexide.data.oc.OcStore
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * OC 高层 API：把文档第 2~5 章的方法封装成带缓存/增量的调用。
 * 所有"读"操作都先查本地缓存，参数一律携带增量水位（since_ms / known / pts / since_ver）。
 */
object OcApi {

    // -----------------------------------------------------------------------
    // 登录与资料
    // -----------------------------------------------------------------------

    suspend fun login(username: String, password: String): OcLoginResult {
        val params = buildJsonObject {
            put("username", username)
            put("password", password)
            put("model", "Murexide")
            put("os_version", "Android")
            put("client_version", "oc-bridge-1.0")
        }
        val r = OcGateway.callOne(null, "auth.login", params)
        val result = ocJson.decodeFromJsonElement(OcLoginResult.serializer(), r)
        OcStore.token = result.token
        OcStore.pts = result.pts
        OcStore.serverMs = System.currentTimeMillis()
        OcStore.saveMe(result.user.user_id, ocJson.encodeToString(OcPublicUser.serializer(), result.user))
        OcStore.mergeKnownVersions(mapOf(result.user.user_id.toString() to result.user.profile_ver))
        return result
    }

    suspend fun logout() {
        runCatching { OcGateway.callOne(OcStore.token, "auth.logout") }
        OcStore.clearSession()
    }

    suspend fun me(): OcPublicUser {
        val r = OcGateway.callOne(OcStore.token, "users.me")
        val obj = r as JsonObject
        val user = runCatching { ocJson.decodeFromJsonElement(OcPublicUser.serializer(), requireNotNull(obj["user"])) }.getOrNull()
            ?: return runCatching { ocJson.decodeFromString(OcPublicUser.serializer(), OcStore.meJson()) }.getOrDefault(OcPublicUser())
        OcStore.saveMe(user.user_id, ocJson.encodeToString(OcPublicUser.serializer(), user))
        OcStore.mergeKnownVersions(mapOf(user.user_id.toString() to user.profile_ver))
        return user
    }

    /** 批量取用户资料，必带 known_vers 让服务端跳过未变用户。 */
    suspend fun users(ids: Collection<Long>): List<OcPublicUser> {
        if (ids.isEmpty()) return emptyList()
        val known = OcStore.knownVersions()
        val params = buildJsonObject {
            val arr = kotlinx.serialization.json.buildJsonArray {
                ids.distinct().take(200).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            put("ids", arr)
            putJsonObject("known_vers") {
                known.forEach { (k, v) -> put(k, v) }
            }
        }
        val r = OcGateway.callOne(OcStore.token, "users.get", params)
        val result = ocJson.decodeFromJsonElement(OcUsersResult.serializer(), r)
        result.users.forEach {
            OcStore.mergeKnownVersions(mapOf(it.user_id.toString() to it.profile_ver))
        }
        return result.users
    }

    // -----------------------------------------------------------------------
    // 会话列表（强制 since_ms 增量）
    // -----------------------------------------------------------------------

    suspend fun dialogs(forceFull: Boolean = false): OcDialogsResult {
        val since = if (forceFull) 0L else OcStore.dialogsSinceMs
        val params = buildJsonObject {
            put("since_ms", since)
            put("limit", 200)
        }
        val r = OcGateway.callOne(OcStore.token, "dialogs.get", params)
        val result = ocJson.decodeFromJsonElement(OcDialogsResult.serializer(), r)
        if (result.server_ms > 0) OcStore.serverMs = result.server_ms
        if (result.server_ms > 0) OcStore.dialogsSinceMs = result.server_ms
        return result
    }

    suspend fun dialogSettings(chatId: Long, muted: Boolean, folded: Boolean) {
        val params = buildJsonObject {
            put("chat_id", chatId)
            put("muted", muted)
            put("folded", folded)
        }
        val r = OcGateway.callOne(OcStore.token, "dialogs.setSettings", params)
        val obj = r as JsonObject
        obj["server_ms"]?.let {
            val ms = (it as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull ?: 0L
            if (ms > 0) OcStore.dialogsSinceMs = ms
        }
    }

    // -----------------------------------------------------------------------
    // 消息历史（必带 known，按 seq 增量）
    // -----------------------------------------------------------------------

    suspend fun history(
        chatId: Long,
        anchorSeq: Long,
        dir: String,
        limit: Int,
        fetchUsers: Boolean = true
    ): OcHistoryResult {
        val known = OcStore.knownVersions()
        val params = buildJsonObject {
            put("chat_id", chatId)
            put("anchor_seq", anchorSeq)
            put("dir", dir)
            put("limit", limit.coerceIn(1, 100))
            if (fetchUsers) {
                putJsonObject("known") { known.forEach { (k, v) -> put(k, v) } }
            }
        }
        val r = OcGateway.callOne(OcStore.token, "messages.getHistory", params)
        val result = ocJson.decodeFromJsonElement(OcHistoryResult.serializer(), r)
        result.users.forEach {
            OcStore.mergeKnownVersions(mapOf(it.user_id.toString() to it.profile_ver))
        }
        result.messages.maxByOrNull { it.seq }?.let { OcStore.setLocalMaxSeq(chatId, it.seq) }
        return result
    }

    suspend fun send(
        chatId: Long,
        type: Int,
        body: String,
        mediaId: Long? = null,
        replySeq: Long? = null
    ): OcSendResult {
        val params = buildJsonObject {
            put("chat_id", chatId)
            put("random_id", System.currentTimeMillis())
            put("type", type)
            put("body", body)
            if (mediaId != null && mediaId > 0) put("media_id", mediaId)
            if (replySeq != null && replySeq > 0) put("reply_seq", replySeq)
        }
        val r = OcGateway.callOne(OcStore.token, "messages.send", params)
        return ocJson.decodeFromJsonElement(OcSendResult.serializer(), r)
    }

    suspend fun read(chatId: Long, maxSeq: Long) {
        val params = buildJsonObject {
            put("chat_id", chatId)
            put("max_seq", maxSeq)
        }
        runCatching { OcGateway.callOne(OcStore.token, "messages.read", params) }
    }

    suspend fun edit(chatId: Long, seq: Long, body: String) {
        val params = buildJsonObject {
            put("chat_id", chatId)
            put("seq", seq)
            put("body", body)
        }
        OcGateway.callOne(OcStore.token, "messages.edit", params)
    }

    suspend fun recall(chatId: Long, seq: Long) {
        val params = buildJsonObject {
            put("chat_id", chatId)
            put("seq", seq)
        }
        OcGateway.callOne(OcStore.token, "messages.delete", params)
    }

    // -----------------------------------------------------------------------
    // 好友
    // -----------------------------------------------------------------------

    suspend fun friends(): OcFriendsResult {
        val r = OcGateway.callOne(OcStore.token, "friends.list")
        return ocJson.decodeFromJsonElement(OcFriendsResult.serializer(), r)
    }

    suspend fun friendRequests(): OcFriendRequestsResult {
        val r = OcGateway.callOne(OcStore.token, "friends.requests")
        return ocJson.decodeFromJsonElement(OcFriendRequestsResult.serializer(), r)
    }

    suspend fun respondRequest(requestId: Long, accept: Boolean): JsonObject {
        val params = buildJsonObject {
            put("request_id", requestId)
            put("accept", accept)
        }
        return OcGateway.callOne(OcStore.token, "friends.respond", params)
    }

    suspend fun addFriend(target: String) {
        val params = buildJsonObject {
            if (target.toLongOrNull() != null) put("to_user_id", target.toLong())
            else put("target", target)
        }
        OcGateway.callOne(OcStore.token, "friends.request", params)
    }

    suspend fun remark(friendUserId: Long, remark: String) {
        val params = buildJsonObject {
            put("friend_user_id", friendUserId)
            put("remark", remark)
        }
        OcGateway.callOne(OcStore.token, "friends.remark", params)
    }

    // -----------------------------------------------------------------------
    // 群成员（增量 since_ver）
    // -----------------------------------------------------------------------

    suspend fun members(chatId: Long, forceFull: Boolean = false): OcMembersDiffResult {
        val since = if (forceFull) 0L else OcStore.membersVer(chatId)
        val params = buildJsonObject {
            put("chat_id", chatId)
            put("since_ver", since)
            put("limit", 200)
        }
        val r = OcGateway.callOne(OcStore.token, "chat.members.diff", params)
        val result = ocJson.decodeFromJsonElement(OcMembersDiffResult.serializer(), r)
        if (result.next_ver > 0) OcStore.setMembersVer(chatId, result.next_ver)
        result.users.forEach {
            OcStore.mergeKnownVersions(mapOf(it.user_id.toString() to it.profile_ver))
        }
        return result
    }

    suspend fun chatInfo(chatId: Long): OcChatInfoResult {
        val params = buildJsonObject { put("chat_id", chatId) }
        val r = OcGateway.callOne(OcStore.token, "chats.getInfo", params)
        return ocJson.decodeFromJsonElement(OcChatInfoResult.serializer(), r)
    }

    suspend fun openDirect(peerUserId: Long): JsonObject {
        val params = buildJsonObject { put("peer_user_id", peerUserId) }
        return OcGateway.callOne(OcStore.token, "chats.openDirect", params)
    }

    suspend fun createGroup(title: String, memberIds: List<Long>): JsonObject {
        val params = buildJsonObject {
            put("title", title)
            val arr = kotlinx.serialization.json.buildJsonArray {
                memberIds.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            put("member_ids", arr)
        }
        return OcGateway.callOne(OcStore.token, "chats.createGroup", params)
    }

    // -----------------------------------------------------------------------
    // 实时同步水位
    // -----------------------------------------------------------------------

    suspend fun syncState(): OcSyncStateResult {
        val r = OcGateway.callOne(OcStore.token, "sync.getState")
        val result = ocJson.decodeFromJsonElement(OcSyncStateResult.serializer(), r)
        OcStore.pts = result.pts
        if (result.server_ms > 0) OcStore.serverMs = result.server_ms
        return result
    }

    suspend fun poll(pts: Long, timeout: Int = 25, limit: Int = 200): OcPollResult {
        val params = buildJsonObject {
            put("pts", pts)
            put("timeout", timeout.coerceIn(1, 25))
            put("limit", limit.coerceIn(1, 200))
        }
        val r = OcGateway.callOne(OcStore.token, "sync.poll", params)
        val result = ocJson.decodeFromJsonElement(OcPollResult.serializer(), r)
        if (result.pts > 0) OcStore.pts = result.pts
        if (result.server_pts > 0) OcStore.pts = result.server_pts
        return result
    }

    // -----------------------------------------------------------------------
    // 朋友圈
    // -----------------------------------------------------------------------

    suspend fun moments(beforeId: Long, limit: Int, scope: String = ""): OcMomentsResult {
        val params = buildJsonObject {
            put("before_id", beforeId)
            put("limit", limit.coerceIn(1, 50))
            put("scope", scope)
        }
        val r = OcGateway.callOne(OcStore.token, "moments.feed", params)
        return ocJson.decodeFromJsonElement(OcMomentsResult.serializer(), r)
    }

    suspend fun momentCreate(body: String, mediaIds: List<Long>, visibility: Int): JsonObject {
        val params = buildJsonObject {
            put("body", body)
            val arr = kotlinx.serialization.json.buildJsonArray {
                mediaIds.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            put("media_ids", arr)
            put("visibility", visibility)
        }
        return OcGateway.callOne(OcStore.token, "moments.create", params)
    }
}
