package cn.jason31416

import cn.jason31416.agent.Agent
import cn.jason31416.agent.AgentTools
import cn.jason31416.channel.Channel
import cn.jason31416.channel.ChannelHandler
import cn.jason31416.channel.onebot.OneBotV11Handler
import cn.jason31416.database.DatabaseHandler
import cn.jason31416.panel.startWebServer
import cn.jason31416.providers.ModelProviderManager

fun main(){
    DatabaseHandler.init()
    ModelProviderManager.reload()
    AgentTools.registerAll()
    Agent.loadAgents()
    ChannelHandler.registerChannelHandler(
        id = "onebot-v11",
        name = "OneBot v11",
        defaultConfig = OneBotV11Handler.Companion::defaultConfig,
        channelHandler = ::OneBotV11Handler,
    )
    Channel.loadChannels()
    try {
        Channel.channels.filter { it.config.enabled }.forEach { channel ->
            try {
                channel.start()
            } catch (e: IllegalArgumentException) {
                System.err.println("[channel ${channel.id}] ${e.message}")
            }
        }
        println("http://localhost:8080/register?token=${NeoagentRuntime.secret}")
        startWebServer()
    } finally {
        Channel.channels.forEach { it.stop() }
    }
}
