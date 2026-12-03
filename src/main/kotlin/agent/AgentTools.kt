package cn.jason31416.agent

import cn.jason31416.channel.IMMessage
import cn.jason31416.framework.ContentBlock
import cn.jason31416.framework.Description
import cn.jason31416.framework.ToolRegistry
import java.io.File

// These are things intentionally left unimplemented for now. Use TODO() for placeholder for now.
// todo: Integrate remote machine connection via desktop app/ssh
// todo: webfetch image
// todo: windows support

interface FileHandle {
    fun isDirectory(): Boolean
    fun writeFile(old: String?, new: String): String // file only
    fun readFile(): String? // file only. Return encoded & compressed base64 url if is image
    fun readDirectory(): String? // directory only
    fun exec(cmd: String)
}

class LocalFileHandle(val file: File): FileHandle {
    override fun isDirectory(): Boolean {
        return file.isDirectory
    }

    override fun writeFile(old: String?, new: String): String {
        val oldLines = (old?.split("\n")?.size?:0)
        val newLines = new.split("\n").size
        if(!file.exists()){
            file.writeText(new)
            return "Successfully created and written new file: +${newLines} lines"
        } else if(old.isNullOrEmpty()) {
            val content = file.readText()
            file.writeText(new)
            return "Successfully override file: -${content.split("\n").size} lines, +${newLines} lines"
        } else {
            val content = file.readText()
            val cnt = content.split(old).size
            if(cnt == 1) return "No matching old text found in ${file.name}."
            if(cnt >= 3) return "Multiple matching old text found in ${file.name}. Make sure your old text can identify a specific section of the file by adding more context."
            file.writeText(content.replace(old, new))
            return "Successfully patched file: replaced ${oldLines} lines with ${newLines} lines"
        }
    }

    override fun readFile(): String? {
        if(!file.exists() || file.isDirectory) return null
        return file.readText()
    }

    override fun readDirectory(): String? {
        if(!file.exists() || !file.isDirectory) return null
        if(file.listFiles().isEmpty()) return "(Empty directory)"
        return file.listFiles().map { "${it.name}: ${if(it.isFile) "file" else "directory"} ${if(it.isFile) "size: ${it.length()/1024.0} KB" else "-"}" }.joinToString("\n")
    }

    override fun exec(cmd: String) {
        TODO("Not yet implemented")
    }
}

interface AgentPathResolver {
    fun getFile(path: String): FileHandle?
}

class LocalPathResolver(rootDir: File): AgentPathResolver {
    override fun getFile(path: String): FileHandle {
        return LocalFileHandle(File(path))
    }
}

class WebPathResolver: AgentPathResolver {
    override fun getFile(path: String): FileHandle? {
        TODO()
    }
}

//todo: turn this into a Tool class extension definition instead of function definition for more flexibility

object AgentTools {
    @Description(
        "Read file (text and image)/web page/directory. Always prioritize this tool before the exec tool for read actions.\n" +
        "Relative paths will be interpreted as relative to the working directory of the agent.\n" +
        "Absolute paths (starting with `/` or `C:\\`, etc, depending on the platform) will be interpreted as an absolute path on the local machine.\n" +
        "Paths referring to directories will return a list of files that is in the directory.\n" +
        "Paths starting with `(something)://` are treated as special paths with different functions:\n" +
        "- `https://` or `http://`: paths starting with them are treated as URLs. The tool will return the webpage's raw content.\n" +
        "- `memory://`: This resolves the file path relative to the memory directory. You may store things worth remembering (including the core `memory://memory.md`) in this directory.\n" +
        "- `skill://`: This resolves the file path relative to the skill directory. You may read `skill://(skill name)/SKILL.md` to load a skill.\n" +
        "- `(remote machine id)://`: This resolves to another connected machine's root directory. For example, if a connected machine has an id `minecraftserver`, you may use `minecraftserver://some/directory/file.txt` to resolve to a file at `/some/directory/file.txt` on the machine."
    )
    fun read(
        @Description("The path of the target") path: String,
        @Description("The offset of the content in lines to start reading. Default 0") offset: Int = 0,
        @Description("The maximum line count this tool will return. Default 100 lines") limit: Int = 100,
    ): List<ContentBlock>{
        TODO()
    }

    @Description(
        "Write/edit a file. Always prioritize this tool before the exec tool for write/edit actions.\n" +
                "Paths are interpreted just like in the read tool, except `http://` or `https://` paths or paths that resolves to a directory are invalid for this tool.\n" +
                "This tool can be used to create a new file (Will also create the directories on its path if they doesn't exist) or edit an existing file\n"
    )
    fun write(
        @Description("The path of the target") path: String,
        @Description("The new text to be written into the file.") new_text: String,
        @Description("The old text to be replaced when editing a file. This must occur in the file exactly once. When creating a new file, this can be left blank.") old_text: String = "",
    ): List<ContentBlock>{
        TODO()
    }

    @Description(
        "Executes a command (bash or powershell depending on the platform)."
    )
    fun exec(
        @Description("The command to execute.") command: String,
        @Description("The working directory that this command will be executed. Can also be remote directory (same format as read tool). Default blank represents using the agent's working directory") path: String="",
        @Description("The timeout in seconds to wait. Default 10 seconds. When timeout is set to -1, the command will be running in the background and a background task will be created for it.") timeout: Int = 10,
    ): List<ContentBlock> {
        // todo: Background task system.
        TODO()
    }

    // todo: a tool to finish the turn explicitly (Implicitly called when no tool call are returned in a turn.)

    fun registerAll(){
        ToolRegistry.registerTool(::write)
        ToolRegistry.registerTool(::read)
        ToolRegistry.registerTool(::exec)
    }
}