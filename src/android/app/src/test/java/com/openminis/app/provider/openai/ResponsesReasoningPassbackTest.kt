package com.openminis.app.provider.openai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesReasoningPassbackTest {
    private val item = """{"type":"reasoning","id":"rs_1","encrypted_content":"cipher","summary":[{"type":"summary_text","text":"brief"}]}"""

    @Test
    fun `collector keeps done and completed items once and drops server ids`() {
        val collector = ResponsesReasoningPassback.Collector()
        collector.done(JSONObject("""{"item":$item,"output_index":0}"""))
        val out = collector.complete(JSONObject("""{"status":"completed","output":[$item]}"""))
        assertEquals(1, out.size)
        assertFalse(out.single().contains("rs_1"))
        assertTrue(out.single().contains("cipher"))
    }

    @Test
    fun `collector refuses items from a non-completed response`() {
        val collector = ResponsesReasoningPassback.Collector()
        collector.done(JSONObject("""{"item":$item,"output_index":0}"""))
        assertTrue(collector.complete(JSONObject("""{"status":"in_progress","output":[$item]}""")).isEmpty())
    }

    @Test
    fun `replay requires the same serving scope`() {
        val encoded = ResponsesReasoningPassback.encode(listOf(item), "brief", "scope-a")!!
        assertNotNull(ResponsesReasoningPassback.wireItems(encoded, "scope-a").singleOrNull())
        assertTrue(ResponsesReasoningPassback.wireItems(encoded, "scope-b").isEmpty())
        assertTrue(ResponsesReasoningPassback.wireItems(encoded, null).isEmpty())
    }

    @Test
    fun `display text never exposes encrypted bytes`() {
        val encoded = ResponsesReasoningPassback.encode(listOf(item), "brief", "scope-a")!!
        val text = ResponsesReasoningPassback.displayText(encoded)
        assertEquals("brief", text)
        assertFalse(text.contains("cipher"))
        assertEquals("plain", ResponsesReasoningPassback.displayText("plain"))
        assertEquals("", ResponsesReasoningPassback.displayText("__responses_reasoning_v1__:broken"))
    }

    @Test
    fun `a plain summary item cannot be stored as replayable context`() {
        val summaryOnly = """{"type":"reasoning","summary":[{"type":"summary_text","text":"brief"}]}"""
        assertNull(ResponsesReasoningPassback.encode(listOf(summaryOnly), "brief", "scope-a"))
        assertNull(ResponsesReasoningPassback.encode(listOf(item), "brief", null))
    }

    @Test
    fun `continuation rejection matches the provider wording only`() {
        assertTrue(
            ResponsesReasoningPassback.isContinuationContextRejection(
                "[400] 检测到续链缺失完整推理上下文，请使用受支持的正规编程客户端且勿中途切换模型",
            ),
        )
        assertFalse(ResponsesReasoningPassback.isContinuationContextRejection("[400] context_length_exceeded"))
        assertFalse(ResponsesReasoningPassback.isContinuationContextRejection("HTTP 500"))
    }
}
