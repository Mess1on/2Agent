package com.openminis.app.ui.chat

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Created only from fixed host labels and an optional process exit code. */
internal class CoreTransportFailure(description: String) : IOException(description)

/** Private bounded stdio. The engine returns only claims and receipts;
 * never trust it to supply tool arguments or grant permission. */
internal class CoreWire(private val process: Process, private val label: String,
                        private val deadline: Long = 30000L) : Closeable {
    private val closed = AtomicBoolean()
    private val events = Channel<JSONObject>(1)
    private val sends = Channel<String>(1)
    private fun failure(reason: String): IOException {
        val code = runCatching { process.exitValue() }.getOrNull()
        val status = when (code) {
            null -> ""
            159 -> " · exit=159（疑似 SIGSYS，系统调用受限）"
            else -> " · exit=$code"
        }
        return CoreTransportFailure("$label · $reason$status")
    }
    init {
        thread(name="core-stderr",isDaemon=true) {
            runCatching { process.errorStream.use { val b=ByteArray(4096); while(it.read(b) != -1) Unit } }
        }
        thread(name="core-stdin",isDaemon=true) {
            try {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { w ->
                    runBlocking { for(line in sends) { w.write(line); w.newLine(); w.flush() } }
                }
            } catch (_: Exception) { events.close(failure("写入失败")) }
        }
        thread(name="core-stdout",isDaemon=true) {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    val s = StringBuilder()
                    val buf = CharArray(8192)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        for (i in 0 until n) {
                            val c = buf[i]
                            if (c == '\n') {
                                val event = JSONObject(s.toString()); s.setLength(0)
                                runBlocking { events.send(event) }
                            } else {
                                check(s.length < 16384)
                                s.append(c)
                            }
                        }
                    }
                }
            } catch (_: Exception) { events.close(failure("输出帧异常")) }
            finally {
                if (!closed.get()) {
                    runCatching { process.waitFor(150, java.util.concurrent.TimeUnit.MILLISECONDS) }
                    events.close(failure("输出已关闭"))
                }
            }
        }
    }
    suspend fun send(frame: JSONObject) {
        val body = withContext(Dispatchers.Default) { frame.toString() }
        check(body.length <= 16777216) { "$label 消息过大，未执行新工具。" }
        withTimeoutOrNull(deadline) { sends.send(body); true } ?: throw failure("写入超时")
    }
    suspend fun receive(): JSONObject {
        val event = withTimeoutOrNull(deadline) { events.receive() } ?: throw failure("等待回执超时")
        if (event.opt("type") == "error") throw failure("引擎拒绝请求")
        return event
    }
    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        sends.cancel(); events.cancel()
        runCatching { process.destroyForcibly() }
    }
}
