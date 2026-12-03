package cn.jason31416.agent

import cn.jason31416.NeoagentRuntime
import cn.jason31416.channel.*
import cn.jason31416.database.db
import cn.jason31416.framework.*
import cn.jason31416.providers.ModelProviderManager
import com.charleskorn.kaml.Yaml
import io.ktor.utils.io.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.insertIgnore
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Calendar
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

// Each row is a ContextEntry instance
object ContextTable: Table("context") {
    val id = integer("id").autoIncrement()
    // Agent's ID
    val agent = text("agent")
    val role = text("role")
    val content = text("content") // JSON list structured content block
    val toolCalls = text("toolCalls").nullable() // JSON list structured content tool calls
    val toolCallID = text("toolCallID").nullable()
    val reasoningContent = text("reasoningContent").nullable()

    override val primaryKey = PrimaryKey(id)
}

object AgentsTable: Table("agents") {
    val id = text("id")
    val contextHead = integer("context_head").default(0)

    override val primaryKey = PrimaryKey(id)
}

class AgentContext(val systemPrompt: ()->String, val agentId: String): Context {
    init {
        transaction(db) {
            AgentsTable.insertIgnore {
                it[AgentsTable.id] = agentId
            }
        }
    }

    private fun getContextHead(): Int = transaction(db) {
        AgentsTable.selectAll()
            .where { AgentsTable.id eq agentId }
            .firstOrNull()
            ?.get(AgentsTable.contextHead) ?: 0
    }

    override fun getActiveContext(): List<ContextEntry> = transaction(db) {
        val head = AgentsTable.selectAll()
            .where { AgentsTable.id eq agentId }
            .firstOrNull()?.get(AgentsTable.contextHead) ?: 0

        listOf(ContextEntry(Role.SYSTEM, mutableListOf(ContentBlock(ContentType.TEXT, systemPrompt()))))+
        ContextTable.selectAll()
            .where { (ContextTable.agent eq agentId) and (ContextTable.id greater head) }
            .orderBy(ContextTable.id)
            .map(::rowToEntry)
    }

    override fun getLastContext(): ContextEntry? = transaction(db) {
        val head = AgentsTable.selectAll()
            .where { AgentsTable.id eq agentId }
            .firstOrNull()?.get(AgentsTable.contextHead) ?: 0

        ContextTable.selectAll()
            .where { (ContextTable.agent eq agentId) and (ContextTable.id greater head) }
            .orderBy(ContextTable.id, SortOrder.DESC)
            .firstOrNull()
            ?.let(::rowToEntry)
    }

    override fun addEntry(entry: ContextEntry) {
        transaction(db) {
            ContextTable.insert {
                it[agent] = agentId
                it[role] = entry.role.name
                it[content] = Json.encodeToString(entry.content)
                it[toolCalls] = entry.toolCalls.takeIf { it.isNotEmpty() }
                    ?.let { Json.encodeToString(it) }
                it[toolCallID] = entry.toolCallID
                it[reasoningContent] = entry.reasoningContent
            }
        }
    }

    override fun appendToLast(block: ContentBlock) {
        transaction(db) {
            val head = getContextHead()
            val row = ContextTable.selectAll()
                .where { (ContextTable.agent eq agentId) and (ContextTable.id greater head) }
                .orderBy(ContextTable.id, SortOrder.DESC)
                .firstOrNull()
                ?: return@transaction

            if (Role.valueOf(row[ContextTable.role]) != Role.USER) {
                return@transaction
            }

            val content = Json.decodeFromString<List<ContentBlock>>(row[ContextTable.content]) + block
            ContextTable.update({ ContextTable.id eq row[ContextTable.id] }) {
                it[ContextTable.content] = Json.encodeToString(content)
            }
        }
    }

    override fun advanceHead() {
        transaction(db) {
            val lastId = ContextTable.selectAll()
                .where { ContextTable.agent eq agentId }
                .orderBy(ContextTable.id, SortOrder.DESC)
                .firstOrNull()
                ?.get(ContextTable.id)

            if (lastId != null) {
                AgentsTable.update({ AgentsTable.id eq agentId }) {
                    it[contextHead] = lastId
                }
            }
        }
    }

    private fun rowToEntry(row: ResultRow): ContextEntry = ContextEntry(
        role = Role.valueOf(row[ContextTable.role]),
        content = Json.decodeFromString(row[ContextTable.content]),
        toolCalls = row[ContextTable.toolCalls]
            ?.takeIf { it.isNotBlank() }
            ?.let { Json.decodeFromString(it) }
            ?: emptyList(),
        toolCallID = row[ContextTable.toolCallID],
        reasoningContent = row[ContextTable.reasoningContent],
    )
}

enum class AgentHandleMode {
    ALWAYS,
    MENTION
}

@Serializable
data class AgentInterfaceConfig(
    val handleMode: AgentHandleMode, // when should we trigger a round of agent?
)

@Serializable
data class AgentModelSpec(
    val model: String,
    val reasoningEffort: String? = null,
)

@Serializable
data class AgentConfig(
    val model: AgentModelSpec,
    val fallbackModels: List<AgentModelSpec> = emptyList(),
    val boundInterfaces: Map<String, AgentInterfaceConfig> = emptyMap(),
    val identity: String = "",
    val allowedTools: List<String> = emptyList(),
)

/** 旧版把 `model` 写成 "provider/model" 字符串；这里只用来读，写出去的一律是新结构。 */
@Serializable
private data class LegacyAgentConfig(
    val model: String,
    val boundInterfaces: Map<String, AgentInterfaceConfig> = emptyMap(),
    val identity: String = "",
    val allowedTools: List<String> = emptyList(),
)

private fun decodeAgentConfig(text: String): AgentConfig = try {
    Yaml.default.decodeFromString(AgentConfig.serializer(), text)
} catch (e: Exception) {
    val legacy = runCatching {
        Yaml.default.decodeFromString(LegacyAgentConfig.serializer(), text)
    }.getOrNull() ?: throw e
    AgentConfig(
        model = AgentModelSpec(legacy.model),
        boundInterfaces = legacy.boundInterfaces,
        identity = legacy.identity,
        allowedTools = legacy.allowedTools,
    )
}

object SystemPrompt {
    var basePrompt: String

    init {
        basePrompt = SystemPrompt.javaClass.classLoader.getResourceAsStream("system_prompt.md")!!
            .bufferedReader().use { it.readText() }
    }
}

/**
 * A single persistent agent's instance.
 *
 * binds to several [IMChat] instances or even [Channel] instances for account-level controls, holds an [AgentLoop] instance, and holds a list of available tools.
 * Multiple Agents could be active at the same time with different tools running in different chats.
 *
 * A design choice: A single agent is not designed to work in multiple chats with multiple person though it is technically possible.
 *
 * todo: Should we make it possible to make an agent handle all rejected traffic (no agent listening)? or maybe just all unknown pms?
 */
class Agent(
    val id: String,
    @Volatile var agentConfig: AgentConfig
){
    init {
        if(agents.containsKey(id)) {
            throw IllegalArgumentException("Agent with id $id already exists")
        }
    }
    companion object {
        val agents = ConcurrentHashMap<String, Agent>()
        private val validIdPattern = Regex("[A-Za-z0-9_-]+")

        fun isValidId(id: String): Boolean =
            id.isNotBlank() && id.length <= 251 && !id.equals("reload", ignoreCase = true) && validIdPattern.matches(id)

        private fun configFile(id: String): File {
            val dir = File("agents/")
            if (!dir.exists()) dir.mkdirs()
            return File(dir, "$id.yml")
        }

        private fun writeConfigFile(id: String, config: AgentConfig) {
            val target = configFile(id).absoluteFile.toPath()
            Files.createDirectories(target.parent)
            val temp = Files.createTempFile(target.parent, "agent-$id-", ".tmp")
            try {
                Files.writeString(temp, Yaml.default.encodeToString(AgentConfig.serializer(), config))
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temp)
            }
        }

        @Synchronized
        fun createAgent(id: String, config: AgentConfig): Agent {
            require(isValidId(id)) { "Invalid agent ID" }
            val exists = agents.keys.any { it.equals(id, ignoreCase = true) } || configFile(id).exists()
            check(!exists) { "Agent '$id' already exists" }
            writeConfigFile(id, config)
            return Agent(id, config)
        }

        @Synchronized
        fun updateAgent(id: String, config: AgentConfig): Agent {
            val agent = agents[id] ?: throw NoSuchElementException("Agent '$id' not found")
            writeConfigFile(id, config)
            agent.agentConfig = config
            return agent
        }

        @Synchronized
        fun deleteAgent(id: String) {
            val agent = agents[id] ?: throw NoSuchElementException("Agent '$id' not found")
            Files.deleteIfExists(configFile(id).toPath())
            agent.deactivate()
        }

        fun getListeningAgents(i: AgentInterface) = agents.values.filter {
            it.agentConfig.boundInterfaces.containsKey(i.getInterfaceID())
        }

        @Synchronized
        fun loadAgents(){
            assert(agents.isEmpty())

            val agentConfigDir = File("agents/")
            if (!agentConfigDir.exists()) {
                agentConfigDir.mkdirs()
            }

            for(i in agentConfigDir.listFiles()!!) {
                if(i.isFile && i.extension == "yml") {
                    val config = try {
                        decodeAgentConfig(i.readText())
                    } catch (e: Exception) {
                        System.err.println("[agent] failed to read ${i.absolutePath}: ${e.message}")
                        continue
                    }
                    Agent(i.nameWithoutExtension, config)
                }
            }
        }

        @Synchronized
        fun reloadAgentConfigs(){
            val agentConfigDir = File("agents/")
            if (!agentConfigDir.exists()) {
                agentConfigDir.mkdirs()
            }
            val agentTmp = agents.keys.toMutableList()
            for(i in agentConfigDir.listFiles()!!) {
                if(i.isFile && i.extension == "yml") {
                    val config = try {
                        decodeAgentConfig(i.readText())
                    } catch (e: Exception) {
                        agentTmp.remove(i.nameWithoutExtension)
                        System.err.println("[agent] failed to read ${i.absolutePath}: ${e.message}. Running with old config.")
                        continue
                    }
                    if(agents.containsKey(i.nameWithoutExtension)) {
                        agentTmp.remove(i.nameWithoutExtension)
                        agents[i.nameWithoutExtension]?.agentConfig = config
                    }else{
                        Agent(i.nameWithoutExtension, config)
                    }
                }
            }
            for(i in agentTmp){
                agents[i]?.deactivate()
            }
        }
    }

    // The interfaces (IMChat or Channel) that the agent handle.

    val context = AgentContext({ "${SystemPrompt.basePrompt}\n\n${agentConfig.identity}"}, id)
    val agentLoop = AgentLoop(
        model = { ModelProviderManager.getModel(agentConfig.model.model)?: error("Agent $id: model '${agentConfig.model.model}' not found") },
        context = context,
        coroutineScope = NeoagentRuntime.coroutineScope,
        tools = {
            ToolRegistry.tools.filter {it.key in agentConfig.allowedTools}
        },
        modelRoutes = {
            (listOf(agentConfig.model) + agentConfig.fallbackModels).map { spec ->
                ModelRoute(
                    model = { ModelProviderManager.getModel(spec.model) },
                    effort = spec.reasoningEffort?.takeIf { it.isNotBlank() },
                )
            }
        }
    )

    val replyWorker = NeoagentRuntime.coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
        agentLoop.events.collect { event ->
            when(event){
                is AgentEvent.AssistantReplied -> {
                    // this is mostly redundant because usually agent only reply with one text component.
                    val str = event.message.content.map { if(it.type == ContentType.TEXT) it.content else "" }.joinToString("\n")
                    if(str.trim().isEmpty() || str.trim() == "<empty>") return@collect

                    if(currentChat == null){
                        // todo: set a `home chat` for this message to go maybe?
                        error("Agent without any channel configured is trying to send a message!")
                        return@collect
                    }

                    try {
                        // todo: Make this split configurable.
                        var cnt = 0;
                        str.split("\n\n").forEach {
                            if(it.isNotEmpty()) {
                                currentChat!!.sendMessage(IMMessageContent().text(it))
                                cnt++;
                                delay(350)
                            }
                        }
                        agentLoop.queueMessage(Message.SimpleTextMessage(
                            "Sent ${cnt} messages in ${currentChat!!.id}",
                            "chat"
                        ))
                        agentLoop.writeAgentLog(File("debug_agent_log.txt"))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        System.err.println("Agent $id message failed to send: ${e.message}")
                        agentLoop.send(Message.SimpleTextMessage(
                            "Failed to send message to user through chat ${currentChat!!.id} in channel ${currentChat!!.channel.id}: ${e.message}",
                            "chat"
                        ))
                    }
                }
                else -> {}
            }
        }
    }

    init {
        agents[id] = this
    }

    @Volatile
    var currentChat: IMChat? = null

    fun handleMessage(message: IMMessage) {
        var mentioned = false

        val content = mutableListOf<String>()

        message.content.forEachComponent {
            when(it) {
                is IMMessageComponent.Mention -> {
                    if(message.channel.getSelfUser() == it.target) {
                        mentioned = true
                        content.add("@${it.target.displayName} [${it.target.id}, you]")
                    }else {
                        content.add("@${it.target.displayName} [${it.target.id}]")
                    }
                }
                is IMMessageComponent.MentionAll -> content.add("@all")
                is IMMessageComponent.TextMessage -> {
                    content.add(it.text)
                }
                is IMMessageComponent.FileMessage -> {
                    //todo: A tool should be designed to download the file to the disk. Also more info such as size should be passed in as well.
                }
                //todo: images goes before send
            }
        }
        val date = Date(message.timestamp)
        val attrs = mutableMapOf(
            "time" to "${date.hours}:${date.minutes}:${date.seconds}",
            "sender" to message.sender.id,
            "id" to message.id, // todo: optimization: try to use a mapping of numbers instead of chaotic strings for token's sake
            "chat" to message.chat.id,
        )
        if(message.replyTo != null){
            attrs["replyTo"] = message.replyTo
            message.chat.fetchMessageContentFromId(message.replyTo)?.let {
                agentLoop.queueMessage(Message.TextMessage(
                    it,
                    "reference",
                    mutableMapOf(
                        "id" to message.replyTo
                    )
                ))
            }
        }
        val msg = Message.TextMessage(
            content.joinToString("\n"),
            "message",
            attrs
        )

        if(mentioned || agentConfig.boundInterfaces[message.chat.getInterfaceID()]?.handleMode == AgentHandleMode.ALWAYS) {
            agentLoop.send(msg) // This immediately triggers a round.
            currentChat = message.chat
        }else{
            agentLoop.queueMessage(msg)
        }
    }

    fun deactivate(){
        agents.remove(id)
        agentLoop.worker.cancel()
        replyWorker.cancel()
        //todo: when shut down: tool call-respond pair might break
    }
}
