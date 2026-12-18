package com.juhao.murexide.data.oc

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * OC 后端本地持久化存储。
 *
 * 对应文档 6.1 推荐缓存表：
 * - kv_meta：token / me_user / pts / dialogs_since_ms / server_ms / members_ver / known 版本表
 * - users：以 user_id 为键的完整 PublicUser + profile_ver
 * - dialogs：以 chat_id 为键的会话 + local_max_seq
 * - messages：以 (chat_id, seq) 为键
 * - media_cache：以 (media_id, kind) 为键的二进制文件
 *
 * 全部从服务器拉取的数据一律先落盘，再次读取优先命中本地，避免重复拉取。
 */
object OcStore {
    private const val PREFS = "oc_store"
    private lateinit var prefs: SharedPreferences
    private lateinit var mediaDir: File
    private var initialized = false

    fun initialize(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        mediaDir = File(app.filesDir, "oc_media").apply { mkdirs() }
        initialized = true
    }

    private fun ensureInit() {
        check(initialized) { "OcStore 未初始化：请在 Application.onCreate 调用 OcStore.initialize(this)" }
    }

    // -----------------------------------------------------------------------
    // kv_meta
    // -----------------------------------------------------------------------

    fun getString(key: String, def: String = ""): String {
        ensureInit(); return prefs.getString(key, def) ?: def
    }

    fun putString(key: String, value: String) {
        ensureInit(); prefs.edit().putString(key, value).apply()
    }

    fun getLong(key: String, def: Long = 0L): Long {
        ensureInit(); return prefs.getLong(key, def)
    }

    fun putLong(key: String, value: Long) {
        ensureInit(); prefs.edit().putLong(key, value).apply()
    }

    fun getInt(key: String, def: Int = 0): Int {
        ensureInit(); return prefs.getInt(key, def)
    }

    fun putInt(key: String, value: Int) {
        ensureInit(); prefs.edit().putInt(key, value).apply()
    }

    fun getBoolean(key: String, def: Boolean = false): Boolean {
        ensureInit(); return prefs.getBoolean(key, def)
    }

    fun putBoolean(key: String, value: Boolean) {
        ensureInit(); prefs.edit().putBoolean(key, value).apply()
    }

    fun remove(key: String) {
        ensureInit(); prefs.edit().remove(key).apply()
    }

    fun clearSession() {
        ensureInit()
        prefs.edit().apply {
            remove(KEY_TOKEN)
            remove(KEY_PTS)
            remove(KEY_SERVER_MS)
            remove(KEY_DIALOGS_SINCE_MS)
            remove(KEY_ME)
        }.apply()
    }

    // -----------------------------------------------------------------------
    // 会话级常用键（按 token 维度保存，切换账号互不干扰）
    // -----------------------------------------------------------------------

    private fun scoped(key: String) = "u:${currentUserId()}:$key"

    fun currentUserId(): String = getString(KEY_ME_ID)

    var token: String
        get() = getString(KEY_TOKEN)
        set(value) = putString(KEY_TOKEN, value)

    var pts: Long
        get() = getLong(KEY_PTS)
        set(value) = putLong(KEY_PTS, value)

    var serverMs: Long
        get() = getLong(KEY_SERVER_MS)
        set(value) = putLong(KEY_SERVER_MS, value)

    var dialogsSinceMs: Long
        get() = getLong(scoped(KEY_DIALOGS_SINCE_MS))
        set(value) = putLong(scoped(KEY_DIALOGS_SINCE_MS), value)

    fun saveMe(userId: Long, userJson: String) {
        putString(KEY_ME_ID, userId.toString())
        putString(KEY_ME, userJson)
    }

    fun meJson(): String = getString(KEY_ME)

    fun membersVer(chatId: Long): Long = getLong(scoped("members_ver:$chatId"))
    fun setMembersVer(chatId: Long, ver: Long) = putLong(scoped("members_ver:$chatId"), ver)

    fun localMaxSeq(chatId: Long): Long = getLong(scoped("max_seq:$chatId"))
    fun setLocalMaxSeq(chatId: Long, seq: Long) = putLong(scoped("max_seq:$chatId"), seq)

    // -----------------------------------------------------------------------
    // users：{user_id: profile_ver}，用于 known / known_vers 增量参数
    // -----------------------------------------------------------------------

    fun knownVersions(): Map<String, Long> {
        ensureInit()
        val raw = prefs.getString(scoped(KEY_KNOWN_VERS), null) ?: return emptyMap()
        val result: Map<String, Long> = runCatching {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(raw)
                    as kotlinx.serialization.json.JsonObject
            obj.entries.associate { (k, v) ->
                k to ((v as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0L)
            }
        }.getOrDefault(emptyMap<String, Long>())
        return result
    }

    fun mergeKnownVersions(versions: Map<String, Long>) {
        if (versions.isEmpty()) return
        val merged = knownVersions().toMutableMap()
        merged.putAll(versions)
        val json = kotlinx.serialization.json.buildJsonObject {
            merged.forEach { (k, v) -> put(k, kotlinx.serialization.json.JsonPrimitive(v)) }
        }.toString()
        putString(scoped(KEY_KNOWN_VERS), json)
    }

    // -----------------------------------------------------------------------
    // 媒体缓存：(media_id, kind) → 本地文件，永久复用
    // -----------------------------------------------------------------------

    fun mediaFile(mediaId: Long, kind: String): File {
        ensureInit()
        val safeKind = if (kind == "orig") "orig" else "thumb"
        return File(mediaDir, "${mediaId}_$safeKind")
    }

    fun hasMedia(mediaId: Long, kind: String): Boolean {
        val f = mediaFile(mediaId, kind)
        return f.exists() && f.length() > 0
    }

    /** 负缓存：FILE_EXPIRED / MEDIA_NOT_FOUND / PERMISSION_DENIED 不再重试。 */
    fun markMediaUnavailable(mediaId: Long, kind: String) {
        putBoolean("media_dead:${mediaId}:${if (kind == "orig") "orig" else "thumb"}", true)
    }

    fun isMediaUnavailable(mediaId: Long, kind: String): Boolean =
        getBoolean("media_dead:${mediaId}:${if (kind == "orig") "orig" else "thumb"}")

    private val fileMutex = Mutex()

    /** 原子写入媒体文件（临时文件 + rename，避免半截文件被命中）。 */
    suspend fun writeMedia(mediaId: Long, kind: String, bytes: ByteArray): File = withContext(Dispatchers.IO) {
        val target = mediaFile(mediaId, kind)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        fileMutex.withLock {
            tmp.writeBytes(bytes)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
        target
    }

}

private const val KEY_TOKEN = "token"
private const val KEY_PTS = "pts"
private const val KEY_SERVER_MS = "server_ms"
private const val KEY_ME = "me_user"
private const val KEY_ME_ID = "me_user_id"
private const val KEY_DIALOGS_SINCE_MS = "dialogs_since_ms"
private const val KEY_KNOWN_VERS = "known_vers"
