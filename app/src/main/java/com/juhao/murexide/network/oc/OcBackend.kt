package com.juhao.murexide.network.oc

/**
 * 后端模式开关。
 *
 * enabled = true 时，核心仓库（登录/会话/消息/好友/群成员/资料）走 oc.mcl0.cn 开放网关。
 * 集市、Bot、表情、网盘等开放网关未放行的能力仍走原云湖后端，会在文档中标注。
 */
object OcBackend {
    @Volatile
    var enabled: Boolean = true
}
