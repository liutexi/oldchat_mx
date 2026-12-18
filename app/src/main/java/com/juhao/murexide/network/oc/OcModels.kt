package com.juhao.murexide.network.oc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * 数据模型与协议常量，对应 oc.mcl0.cn 开放网关（/open/api/rpc）。
 *
 * 所有 DTO 均带默认值并开启 ignoreUnknownKeys，保证服务端后续新增字段不会导致解析失败。
 */
internal val ocJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    coerceInputValues = true
}

/** 统一请求信封里的单个调用。p 为方法参数对象。 */
@Serializable
data class OcCall(
    val id: Int,
    val m: String,
    val p: JsonObject
)

/** 统一响应里的单个结果。r 为业务数据，err 为错误码，msg 为可展示文案。 */
@Serializable
data class OcResult(
    val id: Int = 0,
    val ok: Boolean = false,
    val r: JsonObject? = null,
    val err: String? = null,
    val msg: String? = null
)

/** 网关级错误响应（400/403/405/413/429/502）。 */
@Serializable
data class OcGatewayError(
    val ok: Boolean = false,
    val err: String? = null,
    val msg: String? = null
)

// ---------------------------------------------------------------------------
// 登录与用户资料
// ---------------------------------------------------------------------------

@Serializable
data class OcPublicUser(
    val user_id: Long = 0,
    val username: String = "",
    val uid_code: String = "",
    val nickname: String = "",
    val avatar_media_id: Long = 0,
    val avatar_url: String = "",
    val cover_media_id: Long = 0,
    val cover_url: String = "",
    val bio: String = "",
    val title_id: Long = 0,
    val title: String = "",
    val title_color: String = "",
    val badge: String = "",
    val reputation_score: Long = 0,
    val profile_ver: Long = 0
)

@Serializable
data class OcLoginResult(
    val token: String = "",
    val device_id: Long = 0,
    val user: OcPublicUser = OcPublicUser(),
    val email: String = "",
    val coins: Long = 0,
    val pts: Long = 0,
    val reviewer: Boolean = false
)

@Serializable
data class OcUsersResult(
    val users: List<OcPublicUser> = emptyList()
)

@Serializable
data class OcUserProfileResult(
    val user: OcPublicUser = OcPublicUser(),
    val is_friend: Boolean = false,
    val coins: Long = 0,
    val reputation_score: Long = 0,
    val titles: List<OcTitle> = emptyList()
)

@Serializable
data class OcTitle(
    val id: Long = 0,
    val name: String = "",
    val color: String = ""
)

// ---------------------------------------------------------------------------
// 好友
// ---------------------------------------------------------------------------

@Serializable
data class OcFriendItem(
    val user: OcPublicUser = OcPublicUser(),
    val chat_id: Long = 0,
    val remark: String = "",
    val is_online: Boolean = false,
    val presence_status: String = ""
)

@Serializable
data class OcFriendsResult(
    val friends: List<OcFriendItem> = emptyList()
)

@Serializable
data class OcFriendRequest(
    val id: Long = 0,
    val from_user: OcPublicUser = OcPublicUser(),
    val status: Int = 0,
    val created_at: Long = 0
)

@Serializable
data class OcFriendRequestsResult(
    val requests: List<OcFriendRequest> = emptyList()
)

// ---------------------------------------------------------------------------
// 会话与群聊
// ---------------------------------------------------------------------------

@Serializable
data class OcDialog(
    val chat_id: Long = 0,
    val type: Int = 1,
    val top_seq: Long = 0,
    val read_seq: Long = 0,
    val outbox_read_seq: Long = 0,
    val unread: Int = 0,
    val mentions: Int = 0,
    val activity_ms: Long = 0,
    val last_preview: String = "",
    val title: String = "",
    val avatar_media_id: Long = 0,
    val avatar_url: String = "",
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val mute_until: Long = 0,
    val folded: Boolean = false,
    val role: Int = 0,
    val group_nick: String = "",
    val announcement: String = "",
    val members_ver: Long = 0,
    val member_count: Int = 0,
    val peer_user_id: Long = 0
)

@Serializable
data class OcDialogsResult(
    val dialogs: List<OcDialog> = emptyList(),
    val has_more: Boolean = false,
    val server_ms: Long = 0
)

@Serializable
data class OcChat(
    val chat_id: Long = 0,
    val type: Int = 1,
    val title: String = "",
    val avatar_media_id: Long = 0,
    val avatar_url: String = "",
    val announcement: String = "",
    val members_ver: Long = 0,
    val member_count: Int = 0,
    val peer_user_id: Long = 0
)

@Serializable
data class OcChatInfoResult(
    val chat: OcChat = OcChat(),
    val my_role: Int = 0,
    val pending_join_count: Int = 0
)

@Serializable
data class OcMember(
    val user_id: Long = 0,
    val role: Int = 0,
    val member_ver: Long = 0,
    val left: Boolean = false,
    val group_nick: String = "",
    val group_title: String = "",
    val ban_until: Long = 0
)

@Serializable
data class OcMembersDiffResult(
    val members: List<OcMember> = emptyList(),
    val users: List<OcPublicUser> = emptyList(),
    val next_ver: Long = 0,
    val has_more: Boolean = false
)

// ---------------------------------------------------------------------------
// 消息
// ---------------------------------------------------------------------------

@Serializable
data class OcExt(
    val mentions: List<Long> = emptyList(),
    val burn_after: Long = 0,
    val extra: JsonObject? = null,
    val file_expires_at: Long = 0,
    val recalled_by: Long = 0,
    val quote: JsonObject? = null
)

@Serializable
data class OcMessage(
    val chat_id: Long = 0,
    val seq: Long = 0,
    val sender_id: Long = 0,
    val random_id: Long = 0,
    val type: Int = 1,
    val body: String = "",
    val media_id: Long? = null,
    val reply_seq: Long? = null,
    val edit_ver: Long = 0,
    val deleted: Boolean = false,
    val ext: OcExt = OcExt(),
    val created_at: Long = 0
)

@Serializable
data class OcHistoryResult(
    val messages: List<OcMessage> = emptyList(),
    val users: List<OcPublicUser> = emptyList(),
    val members: List<OcMember> = emptyList(),
    val has_more_before: Boolean = false,
    val has_more_after: Boolean = false,
    val outbox_read_seq: Long = 0
)

@Serializable
data class OcSendResult(
    val seq: Long = 0,
    val created_at: Long = 0,
    val deduped: Boolean = false,
    val message: OcMessage? = null
)

// ---------------------------------------------------------------------------
// 实时同步
// ---------------------------------------------------------------------------

@Serializable
data class OcSyncStateResult(
    val pts: Long = 0,
    val server_ms: Long = 0
)

@Serializable
data class OcEvent(
    val pts: Long = 0,
    val kind: Int = 0,
    val chat_id: Long = 0,
    val payload: JsonObject? = null,
    val created_at: Long = 0
)

@Serializable
data class OcPollResult(
    val too_long: Boolean = false,
    val pts: Long = 0,
    val server_pts: Long = 0,
    val has_more: Boolean = false,
    val events: List<OcEvent> = emptyList()
)

// ---------------------------------------------------------------------------
// 媒体
// ---------------------------------------------------------------------------

@Serializable
data class OcMediaItem(
    val media_id: Long = 0,
    val kind: String = "thumb",
    val url: String = "",
    val fallback_url: String = "",
    val expires_at: Long = 0,
    val ttl_ms: Long = 0,
    val err: String? = null
)

@Serializable
data class OcMediaUrlsResult(
    val urls: List<OcMediaItem> = emptyList()
)

@Serializable
data class OcMediaCheckResult(
    val exists: Boolean = false,
    val media_id: Long = 0,
    val media_ref: String = "",
    val size: Long = 0,
    val mime: String = "",
    val md5: String = "",
    val url: String = ""
)

@Serializable
data class OcUploadInitResult(
    val exists: Boolean = false,
    val media_id: Long = 0,
    val upload_id: String = "",
    val mode: String = "proxy",
    val put_url: String = "",
    val put_headers: Map<String, String> = emptyMap(),
    val post_url: String = "",
    val form_fields: Map<String, String> = emptyMap(),
    val expires_at: Long = 0
)

@Serializable
data class OcUploadChunkResult(
    val upload_id: String = "",
    val next_offset: Long = 0
)

@Serializable
data class OcUploadCompleteResult(
    val media_id: Long = 0,
    val media_ref: String = "",
    val size: Long = 0,
    val mime: String = "",
    val md5: String = "",
    val width: Long = 0,
    val height: Long = 0,
    val url: String = ""
)

// ---------------------------------------------------------------------------
// 朋友圈
// ---------------------------------------------------------------------------

@Serializable
data class OcMoment(
    val id: Long = 0,
    val author: OcPublicUser = OcPublicUser(),
    val body: String = "",
    val media_ids: List<Long> = emptyList(),
    val media_urls: List<String> = emptyList(),
    val location: String = "",
    val like_count: Int = 0,
    val comment_count: Int = 0,
    val liked: Boolean = false,
    val created_at: Long = 0
)

@Serializable
data class OcMomentsResult(
    val moments: List<OcMoment> = emptyList(),
    val has_more: Boolean = false
)

/** 把 JsonElement 按给定 DTO 反序列化（内联 reified serializer）。 */
internal inline fun <reified T> JsonElement.asModel(): T =
    ocJson.decodeFromJsonElement(serializer<T>(), this)

/** 反序列化失败时返回默认值。 */
internal inline fun <reified T> JsonElement.asModelOrNull(): T? =
    runCatching { ocJson.decodeFromJsonElement(serializer<T>(), this) }.getOrNull()

/** 解析 ocmedia:// 引用。第1组 pub 或 chatId，第2组 mediaId，第3组 kind。 */
data class OcMediaRef(val chatId: Long, val mediaId: Long, val kind: String)

private val ocMediaRegex = Regex("^ocmedia://(pub|\\d+)/(\\d+)/(orig|thumb)$")

fun parseOcMediaRef(value: String?): OcMediaRef? {
    if (value.isNullOrBlank()) return null
    val m = ocMediaRegex.matchEntire(value) ?: return null
    val chatId = if (m.groupValues[1] == "pub") 0L else m.groupValues[1].toLongOrNull() ?: 0L
    val mediaId = m.groupValues[2].toLongOrNull() ?: return null
    return OcMediaRef(chatId, mediaId, m.groupValues[3])
}
