package cn.jason31416.channel

import cn.jason31416.agent.Agent
import cn.jason31416.agent.CommandHandler
import cn.jason31416.agent.hasPermission
import cn.jason31416.database.db
import cn.jason31416.framework.ChannelConfig
import cn.jason31416.framework.ConfigManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException


object IMMessagesTable : Table("im_messages") {
    val id = text("id")
    val user = text("user")
    val chat = text("chat")
    val timestamp = long("timestamp")
    val message = text("message") // original content if TEXT, else it will only be a placeholder text such as `[image]` or `[file:test.txt]`.

    override val primaryKey = PrimaryKey(chat, id)
}

class IMUser(val channel: Channel, val id: String, val displayName: String?=null) {
    override fun equals(other: Any?): Boolean {
        if(other is IMUser) {
            return channel.id == other.channel.id && id == other.id
        }
        return false
    }

    override fun hashCode(): Int {
        return 31 * channel.id.hashCode() + id.hashCode()
    }

    fun getKey(): String {
        return channel.id+":"+id
    }
}


/**
 * A single section of a message that is the same type
 */
interface IMMessageComponent {
    // example: @jason31416
    data class Mention(val target: IMUser) : IMMessageComponent
    data object MentionAll : IMMessageComponent
    data class TextMessage(val text: String): IMMessageComponent
//    data class ImageMessage(val imageFile: File): IMMessageComponent
    data class FileMessage(val fileName: String, val fileFetcher: suspend ()->File?): IMMessageComponent

    //todo: forward message (basically a list of IMMessageComponent but all with sender)
}

/**
 * The content of a message. Only created when a message is going to be sent or when a message is received.
 */
class IMMessageContent(val content: List<IMMessageComponent> = listOf<IMMessageComponent>()){
    fun text(x: String) = IMMessageContent(content+IMMessageComponent.TextMessage(x))
    // todo: image
    fun file(file: File) = IMMessageContent(content+IMMessageComponent.FileMessage(file.name) {file})

    // only for log display
    fun asString(): String {
        return content.map {
            when (it) {
                is IMMessageComponent.Mention -> "@${it.target.id}"
                IMMessageComponent.MentionAll -> "@all"
                is IMMessageComponent.TextMessage -> it.text
                is IMMessageComponent.FileMessage -> "[file:${it.fileName}]"
                else -> "[unknown]"
            }
        }.joinToString("\n")
    }

    fun forEachComponent(f: (IMMessageComponent) -> Unit) {
        for (item in content) {
            f(item)
        }
    }
}


/**
 * A single sent message in a chat. Only created by the channel.
 * When agent needs to fetch a message, fetch stringified content from database.
 */
class IMMessage(val id: String, val chat: IMChat, val sender: IMUser, val timestamp: Long, val content: IMMessageContent, val replyTo: String?=null){
    val channel: Channel
        get() = chat.channel
}

class NotSupportedException(msg: String): Exception(msg)

internal class ChannelInputException(val fields: Map<String, String>) : IllegalArgumentException()
internal class ChannelConflictException : IllegalStateException()

interface AgentInterface {
    fun getInterfaceID(): String
    // Functions that the agent can actively call, for both IMChat and Channel
    fun executeFunction(operation: String, parameters: Map<String, String>): String {
        throw NotSupportedException("Operation not supported: $operation")
    }
}

/**
 * A single chat in the im service
 * Can be a private chat or a group chat
 *
 * This should be implemented by the channels to provide the functionalities.
 */
interface IMChat: AgentInterface {
    val channel: Channel
    val id: String
    // Some group chats can be set to require @ for the agent to be summoned
    val isGroup: Boolean

    fun getKey(): String {
        return channel.id+":"+id
    }

    override fun getInterfaceID(): String = "chat-"+getKey()

    fun fetchMessageContentFromId(id: String): String? {
        val row = transaction(db) {
            IMMessagesTable.selectAll().where {
                IMMessagesTable.id eq id
            }.firstOrNull()
        }
        if(row == null) return null
        return "${row.get(IMMessagesTable.user)}: ${row.get(IMMessagesTable.message)}"
    }

    // Must implement functions
    suspend fun _sendMessage(message: IMMessageContent, replyTo: String?=null): IMMessage

    // helper
    fun sendMessage(message: IMMessageContent, replyTo: String?=null): IMMessage {
        val ret = runBlocking { _sendMessage(message, replyTo) }
        transaction(db) {
            IMMessagesTable.insert {
                it[IMMessagesTable.id] = ret.id
                it[IMMessagesTable.user] = ret.sender.getKey()
                it[IMMessagesTable.chat] = getKey()
                it[IMMessagesTable.timestamp] = ret.timestamp
                it[IMMessagesTable.message] = message.asString()
            }
        }
        return ret
    }
}




data class IMEvent(val chat: IMChat?, val type: String, val content: String)

/**
 * The channel, which is an instance representing a platform connected to the Neoagent.
 * Actual handling is done by [ChannelHandler], while this class essentially acts as a bridge between the agent side and the channel side.
 */
class Channel(private val channelHandler: ChannelHandler): AgentInterface {
    val config: ChannelConfig = channelHandler.getConfig()
    val id: String = config.id
    val isConnected: Boolean get() = channelHandler.isConnected
    private var initialSettings = settingsSnapshot()

    init {
        channelHandler.setChannel(this)
    }

    override fun getInterfaceID(): String = "channel-$id"

    fun start() = channelHandler.start()
    fun stop() = channelHandler.stop()

    private fun settingsSnapshot(): List<Any?> = listOf(config.enabled) +
        config.sections.flatMap { section -> section.fieldList.map { it.value } }

    @Synchronized
    fun configView(): Map<String, Any?> {
        val view = config.channelView(if (isConnected) "running" else "stopped")
        val type = (view["type"] as? String).orEmpty()
        return view + ("typeName" to ChannelHandler.displayName(type)) +
            ("restartRequired" to (settingsSnapshot() != initialSettings))
    }

    @Synchronized
    internal fun saveSettings(values: JsonObject, createType: String? = null): Map<String, Any?> {
        val creating = createType != null
        val enabledInput = values["enabled"]
        val enabled = (enabledInput as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val errors = channelHandler.validateSettings(values, creating).toMutableMap()
        if (enabledInput != null && (creating || enabled == null)) {
            errors["enabled"] = if (creating) "新频道默认停用" else "启用状态必须是布尔值"
        }
        if (errors.isNotEmpty()) throw ChannelInputException(errors)

        ConfigManager.saveTransaction(config.path, create = creating) {
            if (creating) {
                config.type = createType
                config.enabled = false
            } else if (enabled != null) {
                config.enabled = enabled
            }
            config.applyJson(values)
        }
        if (creating) initialSettings = settingsSnapshot()
        return configView()
    }

    companion object {
        @Volatile
        var channels: List<Channel> = emptyList()
            private set

        @Synchronized
        internal fun create(id: String?, type: String?, values: JsonObject): Map<String, Any?> {
            val errors = mutableMapOf<String, String>()
            val factory = type?.let { ChannelHandler.findFactory(it) }
            when {
                id.isNullOrEmpty() -> errors["id"] = "请输入频道标识"
                !ChannelConfig.isValidId(id) -> errors["id"] = "频道标识仅支持字母、数字、下划线和连字符"
                id.equals("create", ignoreCase = true) -> errors["id"] = "此频道标识为保留字"
                id.length > 251 -> errors["id"] = "频道标识不能超过 251 个字符"
                channels.any { it.id.equals(id, ignoreCase = true) } || configExists(id) ->
                    throw ChannelConflictException()
            }
            if (factory == null) errors["type"] = "请选择受支持的频道类型"
            if (errors.isNotEmpty()) throw ChannelInputException(errors)

            val channel = Channel(checkNotNull(factory)(checkNotNull(id)))
            val view = try {
                channel.saveSettings(values, createType = checkNotNull(type))
            } catch (_: FileAlreadyExistsException) {
                throw ChannelConflictException()
            }
            channels = (channels + channel).sortedBy { it.id }
            return view
        }

        private fun configExists(id: String): Boolean {
            val directory = ChannelConfig.directory
            if (!directory.exists()) return false
            val files = directory.list() ?: throw IOException("Cannot list channel configs")
            return files.any { it.equals("$id.yml", ignoreCase = true) }
        }

        @Synchronized
        fun loadChannels() {
            val directory = ChannelConfig.directory
            if (!directory.exists()) return
            check(channels.isEmpty()) { "Channels have already been loaded" }
            val files = checkNotNull(directory.listFiles()) { "Cannot list channel configs in $directory" }
            channels = files.asSequence()
                .filter { it.isFile && it.extension == "yml" }
                .sortedBy { it.name }
                .map { file ->
                    val id = file.nameWithoutExtension
                    Channel(ChannelHandler.createChannelHandler(ChannelConfig.readType(id), id))
                }
                .toList()
        }
    }

    fun getSelfUser(): IMUser = channelHandler.getSelfUser()
    fun getUserFromId(id: String) = channelHandler.getUserFromId(id)
    fun getChatFromId(id: String): IMChat? = channelHandler.getChatFromId(id)
    suspend fun getChatName(chatId: String): String? = channelHandler.getChatName(chatId)

    fun receiveMessage(message: IMMessage){
        if(message.sender.hasPermission("blacklisted")) return

        transaction(db) {
            IMMessagesTable.insert {
                it[IMMessagesTable.id] = message.id
                it[IMMessagesTable.user] = message.sender.getKey()
                it[IMMessagesTable.chat] = message.chat.getKey()
                it[IMMessagesTable.timestamp] = message.timestamp
                it[IMMessagesTable.message] = message.content.asString()
            }
        }

        if(message.content.content.size == 1) {
            val component = message.content.content[0]
            if(component is IMMessageComponent.TextMessage && component.text.startsWith("/")) {
                CommandHandler.executeCommand(component.text.drop(1), message.chat, message.sender)
                    ?.let { message.chat.sendMessage(IMMessageContent().text(it), replyTo = message.id) }
                return
            }
        }

        Agent.getListeningAgents(message.chat).forEach { agent -> agent.handleMessage(message)}
    }

    fun receiveEvent(event: IMEvent){
        // Event可以是account-level（即无绑定imchat）或者是chat-level（即存在绑定imchat），分别分配给不同agent处理
        // todo: agent不仅能绑定到imchat上，也可以绑定到channel上（也就是操控账号层级的内容，例如加好友等）
    }
}

/**
 * The handler for messages, implemented by providers.
 *
 * Basic functionalities include sending/receiving messages from different users and group chats and identification of users
 * When applicable: fetching potential information about the IM account, fetching information about group chats, etc.
 * Examples containing the wechat/qq/feishu integrations and the webui channel.
 *
 * Responsible for calling [Channel.receiveMessage] when received a message.
 * Responsible for calling [Channel.receiveEvent] when received a non-message event (such as someone trying to add the bot, or someone just joined a group chat that the bot is in).
 *
 * The web ui is a special instance of this that only provide certain functionalities
 */
interface ChannelHandler {
    companion object {
        private data class Registration(
            val name: String,
            val defaultConfig: () -> ChannelConfig,
            val factory: (channelID: String) -> ChannelHandler,
        )

        private val channelHandlers = mutableMapOf<String, Registration>()

        /** [defaultConfig] constructs the settings declaration without loading a saved channel. */
        fun registerChannelHandler(
            id: String,
            name: String,
            defaultConfig: () -> ChannelConfig,
            channelHandler: (channelID: String) -> ChannelHandler,
        ) {
            check(channelHandlers.putIfAbsent(id, Registration(name, defaultConfig, channelHandler)) == null) {
                "Channel handler '$id' is already registered"
            }
        }

        internal fun findFactory(id: String): ((String) -> ChannelHandler)? = channelHandlers[id]?.factory

        internal fun displayName(id: String): String = channelHandlers[id]?.name ?: id

        internal fun typesView(): List<Map<String, Any?>> = channelHandlers.map { (id, registration) ->
            linkedMapOf(
                "id" to id,
                "name" to registration.name,
                "groups" to registration.defaultConfig().defaultSectionsView(),
            )
        }

        fun createChannelHandler(id: String, channelID: String): ChannelHandler {
            val factory = findFactory(id) ?: error("Channel '$channelID' has unknown type '$id'")
            return factory(channelID)
        }
    }

    val isConnected: Boolean
    fun validateSettings(values: JsonObject, creating: Boolean): Map<String, String> = emptyMap()
    fun start()
    fun stop()
    fun getConfig(): ChannelConfig

    fun setChannel(channel: Channel)

    fun getChatFromId(id: String): IMChat?
    suspend fun getChatName(chatId: String): String? = null
    fun getUserFromId(id: String): IMUser?
    fun getSelfUser(): IMUser
}
