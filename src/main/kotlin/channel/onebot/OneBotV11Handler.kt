package cn.jason31416.channel.onebot

import cn.jason31416.NeoagentRuntime
import cn.jason31416.channel.Channel
import cn.jason31416.channel.ChannelHandler
import cn.jason31416.channel.IMChat
import cn.jason31416.channel.IMEvent
import cn.jason31416.channel.IMMessage
import cn.jason31416.channel.IMMessageComponent
import cn.jason31416.channel.IMMessageContent
import cn.jason31416.channel.IMUser
import cn.jason31416.channel.NotSupportedException
import cn.jason31416.framework.ChannelConfig
import cn.jason31416.framework.ConfigField
import cn.jason31416.framework.ConfigSection
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

internal class OneBotV11Handler(channelId: String) : ChannelHandler {
    companion object {
        fun defaultConfig(): ChannelConfig = OneBotV11Config("defaults")
    }

    private val settings = OneBotV11Config(channelId)
    private lateinit var channel: Channel

    @Volatile
    private var self: IMUser? = null

    @Volatile
    private var connection: OneBotV11Connection? = null

    override val isConnected: Boolean get() = connection?.isConnected == true

    override fun getConfig(): ChannelConfig = settings

    override fun setChannel(channel: Channel) {
        check(!this::channel.isInitialized) { "OneBot handler is already attached" }
        this.channel = channel
    }

    override fun validateSettings(values: JsonObject, creating: Boolean): Map<String, String> = buildMap {
        val url = values["url"]
        if (creating || url != null || values["enabled"] == JsonPrimitive(true)) {
            val text = if (url == null && !creating) settings.url.value else values.stringValue("url")
            if (text.isNullOrBlank()) {
                put("url", "请输入连接地址")
            } else if (parseEndpoint(text) == null) {
                put("url", "请输入不含凭据、查询参数或片段的 ws:// 或 wss:// 地址")
            }
        }
        val token = values["access_token"]
        if (creating || token != null || values["enabled"] == JsonPrimitive(true)) {
            val text = when {
                token == null && !creating -> settings.accessToken.value
                values.stringValue("access_token") == ConfigField.SECRET_MASK && !creating -> settings.accessToken.value
                else -> values.stringValue("access_token")
            }
            when {
                text == null -> put("access_token", "访问令牌必须是文本")
                creating && text == ConfigField.SECRET_MASK -> put("access_token", "请输入实际令牌或留空")
                !isValidToken(text) -> put("access_token", "访问令牌不能包含空白或控制字符")
            }
        }
    }

    @Synchronized
    override fun start() {
        check(connection == null) { "OneBot channel is already started" }
        val endpoint = requireNotNull(parseEndpoint(settings.url.value)) {
            "connection.url must be a ws:// or wss:// URL without credentials, query or fragment"
        }
        val token = settings.accessToken.value.trim()
        require(isValidToken(token)) { "Invalid connection.access_token" }
        val socket = OneBotV11Connection(channel.id, endpoint, token, ::onReady, ::onEvent)
        connection = socket
        socket.start(NeoagentRuntime.coroutineScope)
    }

    @Synchronized
    override fun stop() {
        val previous = connection
        connection = null
        previous?.stop()
    }

    override fun getSelfUser(): IMUser = checkNotNull(self) { "OneBot account is not known yet" }

    override fun getUserFromId(id: String): IMUser? =
        if (!isAccountId(id)) null else self?.takeIf { it.id == id } ?: IMUser(channel, id)

    override fun getChatFromId(id: String): IMChat? {
        val kind = id.substringBefore(':').takeIf { it == "private" || it == "group" } ?: return null
        val target = id.substringAfter(':', "").takeIf(::isAccountId) ?: return null
        return Chat(kind, target)
    }

    override suspend fun getChatName(chatId: String): String? {
        val socket = connection?.takeIf { it.isConnected } ?: return null
        val kind = chatId.substringBefore(':', "")
        val target = chatId.substringAfter(':', "")
        if (!isAccountId(target)) return null
        return when (kind) {
            "group" -> socket.call(
                "get_group_info",
                buildJsonObject { put("group_id", target.toLong()) },
            ).value("group_name")
            "private" -> socket.call(
                "get_stranger_info",
                buildJsonObject { put("user_id", target.toLong()) },
            ).value("nickname")
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

    private fun onReady(info: JsonObject) {
        val id = info.value("user_id")?.takeIf(::isAccountId)
            ?: throw OneBotV11Connection.LoginException("Missing or invalid account ID in get_login_info")
        if (self?.id?.let { it != id } == true) {
            throw OneBotV11Connection.LoginException("OneBot replied with a different account; use a different channel ID")
        }
        self = IMUser(channel, id, info.value("nickname"))
    }

    private fun onEvent(event: JsonObject) {
        when (val type = event.value("post_type")) {
            "message_sent", "meta_event" -> return
            "message" -> receiveMessage(event)
            "notice", "request" -> {
                val eventType = event.value("${type}_type") ?: error("Missing ${type}_type")
                val chat = event.value("group_id")?.takeIf(::isAccountId)?.let { Chat("group", it) }
                channel.receiveEvent(IMEvent(chat, "$type.$eventType", event.toString()))
            }
            else -> throw OneBotV11Connection.EventException("Unsupported OneBot event type")
        }
    }

    private fun receiveMessage(event: JsonObject) {
        val senderId = event.requiredAccountId("user_id")
        val selfId = getSelfUser().id
        check(event.requiredAccountId("self_id") == selfId) { "Message belongs to a different OneBot account" }
        if (senderId == selfId) return

        val chat = when (event.value("message_type")) {
            "private" -> {
                if (event.value("sub_type") == "group") {
                    throw OneBotV11Connection.EventException("OneBot group temporary sessions are not supported")
                }
                Chat("private", senderId)
            }
            "group" -> Chat("group", event.requiredAccountId("group_id"))
            else -> throw OneBotV11Connection.EventException("Unsupported OneBot message type")
        }
        val segments = event["message"] as? JsonArray
            ?: throw OneBotV11Connection.EventException("OneBot requires an array in message; CQ strings are not supported")
        val sender = event["sender"] as? JsonObject
        val displayName = sender?.value("card")?.takeIf { it.isNotBlank() }
            ?: sender?.value("nickname")?.takeIf { it.isNotBlank() }
        val components = mutableListOf<IMMessageComponent>()
        var replyTo: String? = null
        for (segment in segments) {
            val part = segment as? JsonObject ?: error("Expected a OneBot message segment object")
            val type = part.value("type") ?: error("Missing OneBot segment type")
            val data = part["data"] as? JsonObject
            when (type) {
                "text" -> {
                    val text = data?.value("text") ?: error("Missing OneBot text segment content")
                    val previous = components.lastOrNull()
                    if (previous is IMMessageComponent.TextMessage) {
                        components[components.lastIndex] = IMMessageComponent.TextMessage(previous.text + text)
                    } else {
                        components.add(IMMessageComponent.TextMessage(text))
                    }
                }
                "at" -> {
                    val target = data?.value("qq") ?: error("Missing OneBot mention target")
                    if (target == "all") {
                        components.add(IMMessageComponent.MentionAll)
                    } else {
                        val user = if (target == senderId) IMUser(channel, senderId, displayName) else getUserFromId(target)
                        components.add(IMMessageComponent.Mention(user ?: error("Invalid OneBot mention target")))
                    }
                }
                "reply" -> {
                    check(replyTo == null) { "A OneBot message must not contain multiple reply targets" }
                    replyTo = data?.requiredMessageId("id") ?: error("Missing OneBot reply data")
                }
                else -> throw OneBotV11Connection.EventException("Unsupported OneBot message segment")
            }
        }
        val time = event.value("time")?.toLongOrNull()?.let { Math.multiplyExact(it, 1_000L) }
            ?: error("Missing or invalid OneBot event time")
        channel.receiveMessage(IMMessage(
            event.requiredMessageId("message_id"), chat, IMUser(channel, senderId, displayName),
            time, IMMessageContent(components), replyTo,
        ))
    }

    private inner class Chat(private val kind: String, private val target: String) : IMChat {
        override val channel: Channel get() = this@OneBotV11Handler.channel
        override val id: String = "$kind:$target"
        override val isGroup: Boolean get() = kind == "group"

        override suspend fun _sendMessage(message: IMMessageContent, replyTo: String?): IMMessage {
            val socket = checkNotNull(connection) { "OneBot channel is not started" }
            check(message.content.isNotEmpty()) { "Cannot send an empty OneBot message" }
            val segments = buildList {
                if (replyTo != null) {
                    require(isMessageId(replyTo)) { "Invalid OneBot reply ID" }
                    add(segment("reply", "id", replyTo))
                }
                message.forEachComponent {
                    add(when (it) {
                        is IMMessageComponent.TextMessage -> segment("text", "text", it.text)
                        is IMMessageComponent.Mention -> {
                            require(it.target.channel.id == channel.id && isAccountId(it.target.id)) {
                                "OneBot mention must target a user from this channel"
                            }
                            segment("at", "qq", it.target.id)
                        }
                        IMMessageComponent.MentionAll -> segment("at", "qq", "all")
                        else -> throw NotSupportedException("Unsupported outgoing OneBot message segment")
                    })
                }
            }
            val result = socket.call(if (isGroup) "send_group_msg" else "send_private_msg", buildJsonObject {
                put(if (isGroup) "group_id" else "user_id", target.toLong())
                put("message", JsonArray(segments))
            })
            return IMMessage(result.requiredMessageId("message_id"), this, getSelfUser(),
                System.currentTimeMillis(), message, replyTo)
        }
    }
}

private class OneBotV11Config(id: String) : ChannelConfig(id, id) {
    private val connection = ConfigSection("connection", "WebSocket", this)
    val url = connection.text("url", "连接地址", required = true, placeholder = "ws://127.0.0.1:3001/")
    val accessToken = connection.secret("access_token", "访问令牌")
    override val sections = listOf(connection)
}

private fun parseEndpoint(value: String): URI? {
    val endpoint = try {
        URI(value.trim())
    } catch (_: java.net.URISyntaxException) {
        return null
    }
    return endpoint.takeIf {
        it.scheme in setOf("ws", "wss") && it.host != null &&
            (it.port == -1 || it.port in 1..65535) && it.userInfo == null &&
            it.fragment == null && it.rawQuery == null
    }
}

private fun isValidToken(value: String): Boolean =
    value.trim().none { it.isWhitespace() || it.isISOControl() }

private fun JsonObject.stringValue(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.value(key: String): String? = (get(key) as? JsonPrimitive)
    ?.takeUnless { it == JsonNull }?.content

private fun JsonObject.requiredAccountId(key: String): String = value(key)?.takeIf(::isAccountId)
    ?: error("Missing or invalid OneBot $key")

private fun JsonObject.requiredMessageId(key: String): String = value(key)?.takeIf(::isMessageId)
    ?: error("Missing or invalid OneBot $key")

private fun isAccountId(value: String): Boolean = value.toLongOrNull()?.let { it > 0 && it.toString() == value } == true

private val messageIdFormat = Regex("-?[0-9]+")
private fun isMessageId(value: String): Boolean = messageIdFormat.matches(value)

private fun segment(type: String, key: String, value: String): JsonObject = buildJsonObject {
    put("type", type)
    put("data", buildJsonObject { put(key, value) })
}
