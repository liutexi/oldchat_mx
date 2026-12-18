# Murexide

![图片](https://github.com/user-attachments/assets/71bcceba-5960-4ec1-957e-09b799ead637)

一个基于 [旧聊第三版（旧聊 Next / oc.mcl0.cn）开放网关](https://oc.mcl0.cn/api-docs) 的第三方客户端，采用 Material 3 Expressive 设计。

项目已完全切换到旧聊第三版开放网关：登录、资料、好友、会话、消息、群聊、实时同步与媒体全部通过
`POST https://oc.mcl0.cn/open/api/rpc` 完成，不再连接原云湖（chat-go.jwzhd.com）服务器。

# 构建

项目使用 litehtml 原生子模块渲染静态 HTML 消息。克隆后先初始化子模块：

```shell
git submodule update --init --recursive
```

Android 构建环境需要 CMake 3.22.1 和 NDK 29.0.14033849。

## 固定签名

项目内置了一份固定的 release 签名（`app/keystore/release.jks`），debug 与 release 构建均使用它，
保证任何环境打出的包签名一致、可覆盖安装升级。签名信息：

| 项 | 值 |
| --- | --- |
| 文件 | `app/keystore/release.jks` |
| 别名 / 密码 | `murexide` / `murexide-oc-2026` |
| 有效期 | 2026-12-18 至 2054-05-05 |
| SHA-256 | `2A:30:22:80:94:48:63:61:9E:8B:2B:FD:F9:94:04:9B:37:90:61:23:D0:56:36:B9:C1:FB:2E:BC:0F:BA:EB:49` |

如需换成自己的签名，替换该 keystore 并同步修改 `app/build.gradle.kts` 中 `signingConfigs` 的别名与密码即可。

# 旧聊第三版开放网关（oc.mcl0.cn）

本项目完全对接 [旧聊第三版开放网关](https://oc.mcl0.cn/api-docs)：核心聊天能力（登录/资料、好友、会话、消息、群成员、实时同步、媒体）
全部走 `POST https://oc.mcl0.cn/open/api/rpc`，原云湖后端及其开关已移除，主导航与设置中开放网关不支持的入口（社区、机器人广场、改资料、账号安全设置等）已删除。

## 代码结构

| 文件 | 职责 |
| --- | --- |
| `network/oc/OcGateway.kt` | 统一 RPC 信封（token/calls/results）、批量合并（≤16）、错误码解析、429/`FLOOD_WAIT_N`/502 指数退避 |
| `network/oc/OcApi.kt` | 文档 2~5 章方法的高层封装，强制携带 `since_ms` / `known` / `pts` / `since_ver` 增量参数 |
| `network/oc/OcModels.kt` | 网关请求/响应 DTO、`ocmedia://` 引用解析 |
| `network/oc/OcMappers.kt` | OC DTO → App 现有数据模型映射 |
| `network/oc/OcMediaResolver.kt` | 媒体按 `(media_id, kind)` 永久落盘复用、in-flight 去重、`getUrls` 批量合并（≤20）、负缓存 |
| `network/oc/OcSyncEngine.kt` | `sync.poll(timeout=25)` 长轮询 + pts 水位增量 + 退避，替代 WebSocket 实时通道 |
| `data/oc/OcStore.kt` | 本地持久化（token/pts/since_ms/known 版本表/媒体文件） |

## 遵循的缓存铁律

1. 登录态、用户资料、会话、消息、群成员、朋友圈一律落盘复用，冷启动优先读本地。
2. 图片/头像默认取 `thumb`，点击大图才取 `orig`，二进制按 `media_id:kind` 永久缓存。
3. 同一资源 in-flight 去重，同屏媒体合并进一次 `getUrls`。
4. 列表与消息全量拉取只做一次并记住水位，之后一律增量；实时用长轮询，无高频定时轮询。

## 能力边界

开放网关仅放行 31 个方法；注册/找回密码、改资料、删好友、群管理/禁言/踢人、红包拆分、消息搜索、主题市场、小程序商店、举报等在网关侧返回 `403`，客户端不做对应改造。

# 声明
此项目（Murexide）仅为个人兴趣开发, 只可用于学习和测试，请于下载后24小时内删除。 所用API皆从官方网站收集, 不提供任何破解内容。

# 致谢
[Yhchat_MD3](https://github.com/Kauid323/Yhchat_MD3)
[yhchat_old](https://github.com/Kauid323/yhchat_old)
[Maodouchat](https://github.com/xalor888/Maodouchat)