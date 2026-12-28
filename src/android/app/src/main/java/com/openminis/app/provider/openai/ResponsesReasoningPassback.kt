package com.openminis.app.provider.openai

import org.json.JSONArray
import org.json.JSONObject

/** Store stateless Responses items separately from their display summary in the existing column. */
internal object ResponsesReasoningPassback {
    private const val PREFIX = "__responses_reasoning_v1__:"
    fun isEnvelope(raw: String?): Boolean = raw?.startsWith(PREFIX) == true

    // Do not copy arbitrary response fields into the transcript or a later request.
    private fun item(o: JSONObject?): JSONObject? {
        if (o == null || o.opt("type") != "reasoning") return null
        val opaque = (o.opt("encrypted_content") as? String)?.takeIf { it.isNotBlank() } ?: return null
        return JSONObject().apply {
            put("type", "reasoning")
            put("encrypted_content", opaque)
            put("summary", o.optJSONArray("summary") ?: JSONArray())
            o.optJSONArray("content")?.let { put("content", it) }
        }
    }

    /** One attempt only. Some endpoints supply items on done, on completed, or both. */
    class Collector {
        private val pending = linkedMapOf<String, Pair<Int, JSONObject>>()

        private fun remember(o: JSONObject?, index: Int) {
            val clean = item(o) ?: return
            val id = (o?.opt("id") as? String)?.takeIf { it.isNotBlank() }
            val key = if (id != null) "id:$id" else "data:${clean.getString("encrypted_content")}"
            pending[key] = index to clean
        }

        fun done(event: JSONObject) {
            remember(event.optJSONObject("item"), event.optInt("output_index", pending.size))
        }

        fun complete(response: JSONObject): List<String> {
            if (response.opt("status") != "completed") return emptyList()
            response.optJSONArray("output")?.let { output ->
                for (i in 0 until output.length()) remember(output.optJSONObject(i), i)
            }
            return pending.values.sortedBy { it.first }.distinctBy { it.second.getString("encrypted_content") }
                .map { it.second.toString() }
        }
    }

    fun encode(items: List<String>, summary: String?, scope: String?): String? {
        if (items.isEmpty() || scope.isNullOrBlank()) return null
        val array = JSONArray()
        for (raw in items) array.put(item(parse(raw)) ?: return null)
        return PREFIX + JSONObject().put("scope", scope).put("items", array).put("summary", summary).toString()
    }

    private fun parse(raw: String) = try { JSONObject(raw) } catch (_: org.json.JSONException) { null }

    /** Never fall back to the serialized envelope, even for damaged or summary-free rows. */
    fun displayText(raw: String?): String = if (!isEnvelope(raw)) raw.orEmpty()
        else (parse(raw!!.removePrefix(PREFIX))?.opt("summary") as? String).orEmpty()

    fun wireItems(raw: String?, scope: String?): List<JSONObject> {
        if (!isEnvelope(raw) || scope.isNullOrBlank()) return emptyList()
        val envelope = parse(raw!!.removePrefix(PREFIX)) ?: return emptyList()
        if (envelope.opt("scope") != scope) return emptyList()
        val array = envelope.optJSONArray("items") ?: return emptyList()
        return (0 until array.length()).map { item(array.optJSONObject(it)) ?: return emptyList() }
    }

    const val REJECTION = "[400] 续链缺失完整推理上下文。请保持原服务和模型；旧记录缺失时，请新建会话。"

    fun isContinuationContextRejection(detail: String?): Boolean {
        val text = detail?.lowercase().orEmpty()
        return "缺失完整推理上下文" in text || "missing reasoning context" in text ||
            ("reasoning" in text && ("must be passed back" in text || "missing encrypted_content" in text))
    }
}
