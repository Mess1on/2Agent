package com.openminis.app.ui.chat

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.sandbox.AgentRuntime
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.Closeable

internal enum class ChatCore(val label: String) {
    MINIS("Minis"), FREEHAND("FreeHand"), PI("Pi");

    companion object {
        fun read(ctx: Context, sid: String): ChatCore {
            val raw = ctx.getSharedPreferences("minis_core", 0).getString("chat:$sid", null)
            return entries.firstOrNull { it.name == raw } ?: MINIS
        }
    }
}

/** One isolated child per active run. Empty-answer recovery and intentional
 * continuations after done start a new process; a failure never restarts it. */
internal class CoreRun(
    private val core: ChatCore,
    private val launch: () -> Process,
    private val live: () -> Boolean = { true },
) : Closeable {
    constructor(ctx: Context, core: ChatCore, sessionId: String,
                live: () -> Boolean = { true }) : this(
        core, {
            when (core) {
                ChatCore.PI -> AgentRuntime.startPi(ctx.applicationContext, sessionId)
                ChatCore.FREEHAND -> AgentRuntime.startFreeHand(ctx.applicationContext)
                ChatCore.MINIS -> error("Minis runs in process")
            }
        }, live,
    )

    init { require(core != ChatCore.MINIS) }
    private var wire: CoreWire? = null
    private var kernel = NativeCoreKernel(core)
    private var closed = false
    private var stage = "准备运行时"

    fun diagnostic(e: Exception): String {
        val detail = when (e) {
            is CoreTransportFailure -> e.message
            is com.openminis.app.sandbox.ChrootFailure -> e.stage
            is java.io.FileNotFoundException -> "文件缺失"
            is java.io.IOException -> if (stage == "启动进程") "进程启动失败" else "协议或回执不匹配"
            else -> e.javaClass.simpleName
        }
        return "$stage · $detail"
    }

    private suspend fun active() {
        currentCoroutineContext().ensureActive()
        if (closed || !live()) throw CancellationException("Inactive core turn")
    }

    // Serialize protocol steps through the host's existing ordered dispatch.
    // Assign wire before switching dispatchers back, so cancellation always
    // has an owner to reap, even while starting the interpreter.
    private suspend fun exchange(block: suspend () -> Unit) {
        try {
            withContext(Dispatchers.Default) {
                active()
                block()
                active()
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    suspend fun model(tools: List<AgentToolDefinition>, text: String) = exchange {
        if (wire == null) {
            val frame = kernel.start(tools, text)
            stage = "启动进程"
            withContext(Dispatchers.IO) {
                val process = launch()
                try { wire = CoreWire(process, core.label) }
                catch (t: Throwable) { process.destroyForcibly(); throw t }
            }
            active()
            stage = "首帧握手"
            checkNotNull(wire).send(frame)
        } else stage = "下一轮回执"
        kernel.model(checkNotNull(wire).receive())
    }

    suspend fun reply(text: String, calls: List<Triple<String, String, JSONObject>>) = exchange {
        val channel = checkNotNull(wire)
        channel.send(kernel.reply(text, calls))
        if (calls.isEmpty()) {
            kernel.done(channel.receive())
            channel.close()
            wire = null
            kernel = NativeCoreKernel(core)
        }
    }

    suspend fun claim(id: String) = exchange {
        kernel.claim(checkNotNull(wire).receive(), id)
    }

    suspend fun result(id: String, parts: List<AgentContentPart>) = exchange {
        checkNotNull(wire).send(kernel.result(id, parts))
    }

    /** Exercise the real startup route with a synthetic round trip. Pi uses
     * the Chroot launcher. No provider request or model-selected tool runs. */
    suspend fun selfCheck(): String {
        val name = "echo_test"
        val tools = listOf(AgentToolDefinition(name, "Local self-test", emptyMap()))
        try {
            model(tools, "自检")
            val calls = listOf("a", "b").map { Triple(it, name, JSONObject().put("key", "测试-$it")) }
            stage = "提交模拟回复"
            reply("检查中", calls)
            for ((id, _, _) in calls) {
                stage = "工具认领 $id"
                claim(id)
                stage = "工具结果 $id"
                result(id, listOf(AgentContentPart.ToolResult(id, name, "回执-$id", isError = id == "a")))
            }
            model(tools, "")
            stage = "结束回执"
            reply("完成", emptyList())
            return if (core == ChatCore.PI) "Pi Agent Core 1.11.0" else "FreeHand 0.1.6"
        } finally { close() }
    }

    override fun close() {
        closed = true
        wire?.close()
        wire = null
    }
}
