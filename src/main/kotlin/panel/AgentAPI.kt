package cn.jason31416.panel

import cn.jason31416.agent.Agent
import cn.jason31416.agent.AgentConfig
import cn.jason31416.agent.AgentInterfaceConfig
import cn.jason31416.agent.AgentModelSpec
import cn.jason31416.agent.SystemPrompt
import cn.jason31416.channel.Channel
import cn.jason31416.channel.IMMessagesTable
import cn.jason31416.database.db
import cn.jason31416.framework.ToolRegistry
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.max
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

@Serializable
data class AgentView(
    val id: String,
    val phase: String,
    val model: AgentModelSpec,
    val fallbackModels: List<AgentModelSpec>,
    val boundInterfaces: Map<String, AgentInterfaceConfig>,
    val identity: String,
    val allowedTools: List<String>,
)

@Serializable
data class AgentInput(
    val id: String? = null,
    val model: AgentModelSpec,
    val fallbackModels: List<AgentModelSpec> = emptyList(),
    val boundInterfaces: Map<String, AgentInterfaceConfig> = emptyMap(),
    val identity: String = "",
    val allowedTools: List<String> = emptyList(),
)

@Serializable
data class ToolParameterView(
    val name: String,
    val type: String,
    val description: String,
    val required: Boolean,
)

@Serializable
data class ToolView(
    val name: String,
    val description: String,
    val parameters: List<ToolParameterView>,
)

@Serializable
data class RecentChatView(
    val interfaceId: String,
    val chat: String,
    val lastSender: String,
    val lastMessage: String,
    val timestamp: Long,
    val name: String? = null,
)

@Serializable
private data class AgentsResponse(
    val agents: List<AgentView>,
    val tools: List<ToolView>,
    val recentChats: List<RecentChatView>,
    val baseSystemPrompt: String,
)

@Serializable
private data class AgentResponse(val agent: AgentView)

@Serializable
private data class AgentSuccessResponse(val success: Boolean = true)

@Serializable
private data class AgentErrorResponse(val error: String)

private class AgentConflictException(message: String) : IllegalStateException(message)

private val agentApiJson = Json { ignoreUnknownKeys = false }

fun Route.agentRoutes() {
    get("/api/agents") {
        call.agentOperation {
            val response = withContext(Dispatchers.IO) { buildAgentsResponse() }
            call.respond(response)
        }
    }

    post("/api/agents") {
        call.agentOperation {
            val input = call.receiveAgentInput()
            val id = input.id?.trim().orEmpty()
            require(id.isNotEmpty()) { "请填写 Agent ID" }
            require(Agent.isValidId(id)) { "Agent ID 仅支持字母、数字、下划线和连字符" }
            val config = normalizeConfig(input)
            val created = withContext(Dispatchers.IO) {
                try {
                    Agent.createAgent(id, config)
                } catch (_: IllegalStateException) {
                    throw AgentConflictException("Agent ID 已存在：$id")
                }
            }
            call.respond(HttpStatusCode.Created, AgentResponse(created.toView()))
        }
    }

    post("/api/agents/reload") {
        call.agentOperation {
            val response = withContext(Dispatchers.IO) {
                Agent.reloadAgentConfigs()
                buildAgentsResponse()
            }
            call.respond(response)
        }
    }

    post("/api/agents/{id}") {
        call.agentOperation {
            val id = call.agentId()
            val input = call.receiveAgentInput()
            val config = normalizeConfig(input)
            val updated = withContext(Dispatchers.IO) { Agent.updateAgent(id, config) }
            call.respond(AgentResponse(updated.toView()))
        }
    }

    post("/api/agents/{id}/delete") {
        call.agentOperation {
            val id = call.agentId()
            withContext(Dispatchers.IO) { Agent.deleteAgent(id) }
            call.respond(AgentSuccessResponse())
        }
    }

    post("/api/agents/{id}/clear-context") {
        call.agentOperation {
            val id = call.agentId()
            val agent = Agent.agents[id] ?: throw NoSuchElementException("Agent '$id' not found")
            withContext(Dispatchers.IO) { agent.context.advanceHead() }
            call.respond(AgentSuccessResponse())
        }
    }
}

private fun Agent.toView(): AgentView {
    val cfg = agentConfig
    return AgentView(
        id = id,
        phase = agentLoop.currentPhase().name,
        model = cfg.model,
        fallbackModels = cfg.fallbackModels,
        boundInterfaces = cfg.boundInterfaces,
        identity = cfg.identity,
        allowedTools = cfg.allowedTools,
    )
}

private suspend fun buildAgentsResponse(): AgentsResponse {
    val agents = Agent.agents.values
        .sortedBy { it.id }
        .map { it.toView() }

    val tools = ToolRegistry.allTools().values
        .sortedBy { it.meta.name }
        .map { tool ->
            ToolView(
                name = tool.meta.name,
                description = tool.meta.description,
                parameters = tool.meta.parameters.map { param ->
                    ToolParameterView(
                        name = param.name,
                        type = param.type.name.lowercase(),
                        description = param.description,
                        required = param.required,
                    )
                },
            )
        }

    val recentChats = runCatching {
        transaction(db) {
            // 每个聊天只取最后一条消息，返回所有有记录的聊天，而不只是最近用过的。
            val latest: Map<String, Long> = IMMessagesTable
                .select(IMMessagesTable.chat, IMMessagesTable.timestamp.max())
                .groupBy(IMMessagesTable.chat)
                .associate { row ->
                    row[IMMessagesTable.chat] to (row[IMMessagesTable.timestamp.max()] as Long)
                }
            if (latest.isEmpty()) return@transaction emptyList<RecentChatView>()

            val match = latest.entries
                .map { (chat, timestamp) ->
                    (IMMessagesTable.chat eq chat) and (IMMessagesTable.timestamp eq timestamp)
                }
                .reduce { left, right -> left or right }

            IMMessagesTable
                .selectAll()
                .where(match)
                .orderBy(IMMessagesTable.timestamp, SortOrder.DESC)
                .map { row ->
                    val chatKey = row[IMMessagesTable.chat]
                    RecentChatView(
                        interfaceId = "chat-$chatKey",
                        chat = chatKey,
                        lastSender = row[IMMessagesTable.user],
                        lastMessage = row[IMMessagesTable.message].take(80),
                        timestamp = row[IMMessagesTable.timestamp],
                    )
                }
                .distinctBy { it.chat }
        }
    }.getOrDefault(emptyList())

    return AgentsResponse(
        agents = agents,
        tools = tools,
        recentChats = withChatNames(recentChats),
        baseSystemPrompt = SystemPrompt.basePrompt,
    )
}

private val chatNameCache = ConcurrentHashMap<String, String>()

/**
 * 聊天名称通过频道去查，查到的结果缓存在进程里。
 * 查不到（频道没连上、平台不支持、没有权限）就只显示聊天 id。
 */
private suspend fun withChatNames(chats: List<RecentChatView>): List<RecentChatView> {
    if (chats.isEmpty()) return chats
    val names = coroutineScope {
        chats.map { chat ->
            async(Dispatchers.IO) {
                chatNameCache[chat.chat]?.let { return@async it }
                val separator = chat.chat.indexOf(':')
                if (separator <= 0) return@async null
                val channelId = chat.chat.substring(0, separator)
                val chatId = chat.chat.substring(separator + 1)
                val channel = Channel.channels.find { it.id == channelId } ?: return@async null
                val name = withTimeoutOrNull(2_000) {
                    try {
                        channel.getChatName(chatId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }?.takeIf { it.isNotBlank() }
                if (name != null) chatNameCache[chat.chat] = name
                name
            }
        }.awaitAll()
    }
    return chats.mapIndexed { index, chat -> chat.copy(name = names[index]) }
}

private fun normalizeSpec(spec: AgentModelSpec, label: String): AgentModelSpec {
    val modelKey = spec.model.trim()
    require(modelKey.isNotBlank()) { "${label}不能为空" }
    val effort = spec.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }
    return AgentModelSpec(model = modelKey, reasoningEffort = effort)
}

private fun normalizeConfig(input: AgentInput): AgentConfig {
    val primary = normalizeSpec(input.model, "主模型")
    val fallbacks = input.fallbackModels.mapIndexed { index, spec ->
        normalizeSpec(spec, "备选模型 #${index + 1}")
    }
    val interfaces = linkedMapOf<String, AgentInterfaceConfig>()
    for ((rawKey, value) in input.boundInterfaces) {
        val key = rawKey.trim()
        require(key.isNotEmpty()) { "绑定会话标识不能为空" }
        interfaces[key] = value
    }
    val allowedTools = input.allowedTools
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

    return AgentConfig(
        model = primary,
        fallbackModels = fallbacks,
        boundInterfaces = interfaces,
        identity = input.identity,
        allowedTools = allowedTools,
    )
}

private fun ApplicationCall.agentId(): String =
    parameters["id"]?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("缺少 Agent ID")

private suspend fun ApplicationCall.receiveAgentInput(): AgentInput = try {
    val body = receive<JsonObject>()
    agentApiJson.decodeFromJsonElement<AgentInput>(body)
} catch (e: CancellationException) {
    throw e
} catch (_: BadRequestException) {
    throw IllegalArgumentException("Agent 配置请求格式不正确")
} catch (_: ContentTransformationException) {
    throw IllegalArgumentException("Agent 配置请求格式不正确")
} catch (_: SerializationException) {
    throw IllegalArgumentException("Agent 配置请求参数不正确")
}

private suspend fun ApplicationCall.agentOperation(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: NoSuchElementException) {
        respond(HttpStatusCode.NotFound, AgentErrorResponse(e.message ?: "Agent 不存在"))
    } catch (e: AgentConflictException) {
        respond(HttpStatusCode.Conflict, AgentErrorResponse(e.message ?: "Agent ID 已存在"))
    } catch (e: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest, AgentErrorResponse(e.message ?: "Agent 配置参数不正确"))
    } catch (_: Exception) {
        respond(HttpStatusCode.InternalServerError, AgentErrorResponse("Agent 操作失败"))
    }
}
