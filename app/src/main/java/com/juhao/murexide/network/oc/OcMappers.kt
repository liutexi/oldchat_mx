package com.juhao.murexide.network.oc

import com.juhao.murexide.data.ConversationItem
import com.juhao.murexide.data.ContactGroup
import com.juhao.murexide.data.ContactItem
import com.juhao.murexide.data.GroupMember
import com.juhao.murexide.data.MessageItem
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * OC DTO → App 现有数据模型的映射。
 *
 * chatId / senderId 等以字符串承载：私聊用对方 user_id，群聊用 chat_id。
 */
internal object OcMappers {

    /** app contentType → OC type */
    private val appToOcType = mapOf(
        MessageItem.CONTENT_TYPE_TEXT to 1,
        MessageItem.CONTENT_TYPE_IMAGE to 2,
        MessageItem.CONTENT_TYPE_AUDIO to 3,
        MessageItem.CONTENT_TYPE_FILE to 4,
        MessageItem.CONTENT_TYPE_TIP to 6
    )
    /** OC type → app contentType */
    private val ocToAppType = mapOf(
        1 to MessageItem.CONTENT_TYPE_TEXT,
        2 to MessageItem.CONTENT_TYPE_IMAGE,
        3 to MessageItem.CONTENT_TYPE_AUDIO,
        4 to MessageItem.CONTENT_TYPE_FILE,
        5 to MessageItem.CONTENT_TYPE_TEXT,      // 红包只读，按文本展示
        6 to MessageItem.CONTENT_TYPE_TIP,
        7 to MessageItem.CONTENT_TYPE_TEXT,      // 名片
        8 to MessageItem.CONTENT_TYPE_TEXT       // 小程序卡片
    )

    fun toOcContentType(appType: Int): Int = appToOcType[appType] ?: 1
    fun toAppContentType(ocType: Int): Int = ocToAppType[ocType] ?: MessageItem.CONTENT_TYPE_TEXT

    fun displayName(user: OcPublicUser): String =
        user.nickname.ifBlank { user.username.ifBlank { user.uid_code } }

    fun avatarOf(user: OcPublicUser): String =
        user.avatar_url.ifBlank { user.avatar_media_id.takeIf { it > 0 }?.let { "ocmedia://pub/$it/orig" } ?: "" }

    fun chatIdOf(dialog: OcDialog): String = dialog.chat_id.toString()
    fun chatIdOf(message: OcMessage): String = message.chat_id.toString()

    /** OC 会话 → ConversationItem */
    fun conversation(
        d: OcDialog,
        users: Map<Long, OcPublicUser>,
        currentUserId: String
    ): ConversationItem {
        val peer = users[d.peer_user_id]
        val isDirect = d.type == 1
        val name = if (isDirect) (peer?.let { displayName(it) } ?: d.title) else d.title
        val avatar = if (isDirect) (peer?.let { avatarOf(it) } ?: d.avatar_url) else d.avatar_url
        return ConversationItem(
            chatId = d.chat_id.toString(),
            chatType = d.type,
            name = name,
            chatContent = d.last_preview.ifBlank { "[消息]" },
            timestampMs = d.activity_ms,
            sendTimestamp = d.activity_ms,
            unreadMessage = d.unread,
            at = d.mentions,
            avatarUrl = avatar,
            doNotDisturb = if (d.muted) 1 else 0,
            latestMessageSeq = d.top_seq
        )
    }

    /** OC 好友列表 → 通讯录分组（好友为私聊联系人） */
    fun contacts(friends: List<OcFriendItem>): List<ContactGroup> {
        val items = friends.map { f ->
            ContactItem(
                chatId = f.chat_id.toString(),
                chatType = 1,
                remark = f.remark.ifBlank { null },
                avatarUrl = avatarOf(f.user),
                permissionLevel = 0,
                noDisturb = false,
                name = displayName(f.user)
            )
        }
        return listOf(ContactGroup(groupName = "好友", chatType = 1, contacts = items))
    }

    /** OC 成员 → GroupMember */
    fun member(m: OcMember, user: OcPublicUser?): GroupMember {
        val permission = when (m.role) {
            3 -> 100   // 群主
            2 -> 2     // 管理员
            else -> 0
        }
        return GroupMember(
            userId = m.user_id.toString(),
            name = m.group_nick.ifBlank { user?.let { displayName(it) } ?: m.user_id.toString() },
            avatarUrl = user?.let { avatarOf(it) } ?: "",
            permissionLevel = permission,
            isGag = m.ban_until > System.currentTimeMillis(),
            gagTime = m.ban_until
        )
    }

    /** OC 消息 → MessageItem */
    fun message(
        m: OcMessage,
        users: Map<Long, OcPublicUser>,
        currentUserId: String,
        mediaUri: (mediaId: Long, kind: String) -> String? = { _, _ -> null }
    ): MessageItem {
        val sender = users[m.sender_id]
        val appType = toAppContentType(m.type)
        val isMine = m.sender_id.toString() == currentUserId
        val kind = if (appType == MessageItem.CONTENT_TYPE_IMAGE) "thumb" else "orig"
        val mediaUrl = m.media_id?.let { mediaUri(it, kind) }

        var contentText = m.body
        var imageUrl: String? = null
        var fileUrl: String? = null
        var audioUrl: String? = null
        var imageWidth: Long? = null
        var imageHeight: Long? = null

        when (appType) {
            MessageItem.CONTENT_TYPE_IMAGE -> {
                imageUrl = mediaUrl
                m.ext.extra?.let { extra ->
                    imageWidth = (extra["w"] as? JsonPrimitive)?.longOrNull
                    imageHeight = (extra["h"] as? JsonPrimitive)?.longOrNull
                }
            }
            MessageItem.CONTENT_TYPE_AUDIO -> audioUrl = mediaUrl
            MessageItem.CONTENT_TYPE_FILE -> fileUrl = mediaUrl
        }

        val recalledBy = m.ext.recalled_by
        val isRecalled = m.deleted || recalledBy > 0

        return MessageItem(
            msgId = m.seq.toString(),
            senderId = m.sender_id.toString(),
            senderName = sender?.let { displayName(it) } ?: m.sender_id.toString(),
            senderAvatar = sender?.let { avatarOf(it) } ?: "",
            senderType = 1,
            chatId = m.chat_id.toString(),
            chatType = 1, // 由调用方按会话类型覆盖
            content = contentText,
            contentType = appType,
            timestamp = m.created_at,
            msgSeq = m.seq,
            direction = if (isMine) "right" else "left",
            isRecalled = isRecalled,
            recalledById = recalledBy.takeIf { it > 0 }?.toString(),
            hasReliableSender = sender != null,
            isEdited = m.edit_ver > 0,
            imageUrl = imageUrl,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            audioUrl = audioUrl,
            fileUrl = fileUrl,
            updateTimestamp = m.created_at
        ).withChatTypeFromDialog()
    }

    /** 由 chatId 推断 chatType 的占位；真实类型在仓库层用 copy 覆盖。 */
    private fun MessageItem.withChatTypeFromDialog(): MessageItem = this

    fun usersById(list: List<OcPublicUser>): Map<Long, OcPublicUser> = list.associateBy { it.user_id }
}
