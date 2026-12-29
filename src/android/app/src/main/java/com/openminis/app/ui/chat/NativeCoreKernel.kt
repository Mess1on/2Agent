package com.openminis.app.ui.chat

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest

/** Per-process protocol state, not a replacement for either upstream loop.
 * Only an upstream request can advance the host. Retain hashes, not a second
 * transcript; never execute an argument or a command supplied by the child. */
internal class NativeCoreKernel(core: ChatCore) {
    private val engine = when (core) {
        ChatCore.PI -> "pi"
        ChatCore.FREEHAND -> "freehand"
        ChatCore.MINIS -> error("Minis has its own loop")
    }
    private enum class Phase { NEW, MODEL, REPLY, CLAIM, RESULT, DONE, CLOSED }
    private data class Expected(val id: String, val name: String, val hash: String)
    private var phase = Phase.NEW
    private var turn = 0
    private val pending = ArrayDeque<Expected>()
    private val parts = mutableListOf<String>()
    private var receipt = ""

    private fun requireFrame(valid: Boolean) {
        if (!valid) {
            phase = Phase.CLOSED
            throw IOException("$engine 核心回执不匹配，已停止，未重放工具。")
        }
    }

    fun start(tools: List<AgentToolDefinition>, text: String): JSONObject {
        requireFrame(phase == Phase.NEW)
        val schema = JSONArray()
        tools.forEach { schema.put(it.toResponsesAPIJson()) }
        receipt = sha(text)
        phase = Phase.MODEL
        return JSONObject().put("type", "start").put("protocol", 2).put("tools", schema).put("text", text)
    }

    private fun checkEvent(event: JSONObject, type: String, expected: Phase) {
        requireFrame(phase == expected && event.opt("type") == type && event.opt("engine") == engine &&
            event.opt("protocol") == 2 && event.opt("turn") == turn)
    }

    fun model(event: JSONObject) {
        checkEvent(event, "model", Phase.MODEL)
        requireFrame(event.opt("receipt") == receipt)
        phase = Phase.REPLY
    }

    fun reply(text: String, calls: List<Triple<String, String, JSONObject>>): JSONObject {
        requireFrame(phase == Phase.REPLY)
        val ids = HashSet<String>()
        val items = JSONArray()
        parts.clear()
        parts.add(sha(text))
        for ((id, name, args) in calls) {
            requireFrame(id.isNotBlank() && name.isNotBlank() && ids.add(id))
            val raw = args.toString()
            pending.addLast(Expected(id, name, sha(raw)))
            items.put(JSONObject().put("id", id).put("name", name).put("arguments", raw))
        }
        phase = if (pending.isEmpty()) Phase.DONE else Phase.CLAIM
        return JSONObject().put("type", "reply").put("turn", turn).put("text", text).put("calls", items)
    }

    fun claim(event: JSONObject, id: String) {
        checkEvent(event, "tool", Phase.CLAIM)
        val call = pending.first()
        requireFrame(id == call.id && event.opt("id") == id && event.opt("name") == call.name &&
            event.opt("argsHash") == call.hash)
        phase = Phase.RESULT
    }

    fun result(id: String, output: List<AgentContentPart>): JSONObject {
        requireFrame(phase == Phase.RESULT)
        val call = pending.removeFirst()
        val result = output.singleOrNull() as? AgentContentPart.ToolResult
            ?: throw IOException("$engine 缺少唯一工具回执，已停止。")
        requireFrame(id == call.id && result.id == id && result.name == call.name)
        // Binary media stays with the host's multimodal provider path.
        val packet = JSONObject().put("type", "result").put("turn", turn).put("id", id)
            .put("text", result.content).put("isError", result.isError)
        parts.add((if (result.isError) "1:" else "0:") + sha(result.content))
        if (pending.isEmpty()) {
            turn++
            receipt = sha(parts.joinToString("|"))
            phase = Phase.MODEL
        } else phase = Phase.CLAIM
        return packet
    }

    fun done(event: JSONObject) {
        checkEvent(event, "done", Phase.DONE)
        requireFrame(event.opt("receipt") == sha(parts.single()))
        phase = Phase.CLOSED
    }

    companion object {
        private const val HEX = "0123456789abcdef"
        internal fun sha(text: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return buildString(64) {
                for (byte in bytes) {
                    append(HEX[(byte.toInt() and 255) ushr 4])
                    append(HEX[byte.toInt() and 15])
                }
            }
        }
    }
}
