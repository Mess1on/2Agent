package com.openminis.app.ui.chat

import com.openminis.app.data.model.AgentContentPart.ToolResult
import com.openminis.app.data.model.AgentToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class NativeCoreKernelTest {
    private val tools = listOf(AgentToolDefinition("read", "读取", emptyMap()))
    private val args = JSONObject().put("path", "文档/📝.txt").put("offset", 5)
    private val call = Triple("c1", "read", args)
    private fun hash(text: String) = NativeCoreKernel.sha(text)
    private fun event(kind: String, turn: Int = 0, engine: String = "pi") =
        JSONObject().put("protocol", 2).put("engine", engine).put("type", kind).put("turn", turn)
    private fun model(engine: String = "pi") = event("model", engine = engine).put("receipt", hash("输入"))
    private fun claim(id: String = "c1", engine: String = "pi") = event("tool", engine = engine)
        .put("name", "read").put("id", id).put("argsHash", hash(args.toString()))
    private fun active() = NativeCoreKernel(ChatCore.PI).apply { start(tools, "输入"); model(model()) }
    private fun pending() = active().apply { reply("中间回答", listOf(call)) }

    @Test fun actualPayloadAndErrorStatusReachBothEngines() {
        for (core in listOf(ChatCore.FREEHAND, ChatCore.PI)) {
            val engine = core.name.lowercase()
            val k = NativeCoreKernel(core)
            val start = k.start(tools, "输入")
            assertEquals("输入", start.getString("text"))
            assertEquals("读取", start.getJSONArray("tools").getJSONObject(0).getString("description"))
            k.model(model(engine))
            val frame = k.reply("中间回答", listOf(call, call.copy(first = "c2")))
            assertEquals("中间回答", frame.getString("text"))
            assertEquals(args.toString(), frame.getJSONArray("calls").getJSONObject(0).getString("arguments"))
            k.claim(claim(engine = engine), "c1")
            val failed = k.result("c1", listOf(ToolResult("c1", "read", "拒绝", isError = true)))
            assertTrue(failed.getBoolean("isError"))
            assertEquals("拒绝", failed.getString("text"))
            k.claim(claim("c2", engine), "c2")
            val ok = k.result("c2", listOf(ToolResult("c2", "read", "ok!", imageData = byteArrayOf(1,2))))
            assertFalse(ok.has("imageData"))
            val digest = hash(hash("中间回答") + "|1:" + hash("拒绝") + "|0:" + hash("ok!"))
            k.model(event("model", 1, engine).put("receipt", digest))
            k.reply("", emptyList())
            k.done(event("done", 1, engine).put("receipt", hash(hash(""))))
            assertThrows(IOException::class.java) { k.model(model(engine)) }
        }
    }

    @Test fun invalidOrStaleClaimTerminatesBeforeExecution() {
        for (event in listOf(claim("wrong"), claim().put("name", "write"), claim().put("argsHash", hash("{}")),
                claim().put("turn", 1), claim().put("protocol", 1), claim().put("engine", "freehand"), model())) {
            val k = pending()
            assertThrows(IOException::class.java) { k.claim(event, "c1") }
            assertThrows(IOException::class.java) { k.claim(claim(), "c1") }
        }
    }

    @Test fun duplicateIdsDoubleClaimsAndMissingResultsFailClosed() {
        assertThrows(IOException::class.java) { active().reply("", listOf(call, call)) }
        val k = pending()
        k.claim(claim(), "c1")
        assertThrows(IOException::class.java) { k.claim(claim(), "c1") }
        val m = pending()
        m.claim(claim(), "c1")
        assertThrows(IOException::class.java) { m.result("c1", emptyList()) }
        assertThrows(IOException::class.java) { pending().model(model()) }
    }

    @Test fun receiptCoversBodyAndStatus() {
        val k = pending()
        k.claim(claim(), "c1")
        k.result("c1", listOf(ToolResult("c1", "read", "fine")))
        val altered = hash(hash("中间回答") + "|1:" + hash("fine"))
        assertThrows(IOException::class.java) { k.model(event("model", 1).put("receipt", altered)) }
    }

    @Test fun failedStartDoesNotReplayOrPrintInternalPaths() {
        var launches = 0
        val run = CoreRun(ChatCore.PI, { launches++; throw IOException("secret/path") })
        val error = assertThrows(IOException::class.java) { runBlocking { run.model(tools, "") } }
        assertTrue(run.diagnostic(error).contains("启动进程"))
        assertFalse(run.diagnostic(error).contains("secret"))
        assertThrows(CancellationException::class.java) { runBlocking { run.model(tools, "") } }
        assertEquals(1, launches)
    }

    @Test fun protocolErrorIsRedactedAndExitCodeIsVisible() {
        val process = object : Process() {
            override fun getOutputStream() = java.io.ByteArrayOutputStream()
            override fun getInputStream() = "{\"type\":\"error\",\"message\":\"private body\"}\n".byteInputStream()
            override fun getErrorStream() = "private stderr".byteInputStream()
            override fun waitFor() = 27
            override fun exitValue() = 27
            override fun destroy() = Unit
        }
        CoreWire(process, "Pi", 2000).use { wire ->
            val e = assertThrows(CoreTransportFailure::class.java) { runBlocking { wire.receive() } }
            assertTrue(e.message.orEmpty().contains("exit=27"))
            assertFalse(e.message.orEmpty().contains("private"))
        }
    }

    @Test fun piAlwaysUsesTheSameChrootLauncher() {
        val src = com.openminis.app.ProductionSources.read("ui/chat/ChatCore.kt")
        assertTrue(src.contains("ChatCore.PI -> AgentRuntime.startPi(ctx.applicationContext, sessionId)"))
        assertTrue(src.contains("ChatCore.FREEHAND -> AgentRuntime.startFreeHand(ctx.applicationContext)"))
        val runtime = com.openminis.app.ProductionSources.read("sandbox/AgentRuntime.kt")
        assertTrue(runtime.substringAfter("fun startPi(").substringBefore("private fun sha(").contains("CoreSandbox.start("))
        assertFalse(runtime.contains("v8-pool-size"))
        assertFalse(com.openminis.app.ProductionSources.read("ui/chat/CorePicker.kt").contains("selectedCompat"))
    }

    @Test fun closedOutputWith159GivesSignalHintNotArbitraryStderr() {
        val process = object : Process() {
            override fun getOutputStream() = java.io.ByteArrayOutputStream()
            override fun getInputStream() = "".byteInputStream()
            override fun getErrorStream() = "private details".byteInputStream()
            override fun waitFor() = 159
            override fun exitValue() = 159
            override fun destroy() = Unit
        }
        CoreWire(process, "Pi", 2000).use { wire ->
            val e = assertThrows(CoreTransportFailure::class.java) { runBlocking { wire.receive() } }
            assertTrue(e.message.orEmpty().contains("exit=159"))
            assertTrue(e.message.orEmpty().contains("SIGSYS"))
            assertFalse(e.message.orEmpty().contains("private"))
        }
    }

    @Test fun obsoleteTurnNeverStartsAChild() {
        var started = false
        val driver = CoreRun(ChatCore.PI, { started = true; error("unexpected") }) { false }
        assertThrows(CancellationException::class.java) { runBlocking { driver.model(tools, "") } }
        assertFalse(started)
    }
}
