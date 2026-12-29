package com.openminis.app.provider.openai

import org.json.JSONArray
import org.json.JSONObject

/** Store stateless Responses items separately from their display summary in the existing column. */
internal object ResponsesReasoningPassback {
    private const val PREFIX = "__responses_reasoning_v1__:"
    fun isEnvelope(raw: String?): Boolean = raw?.startsWith(PREFIX) == true
    fun plainOrNull(raw: String?): String? = raw?.takeUnless(::isEnvelope)

    /** Do not expose a response item echoed by a rejecting relay. */
    fun safeError(text: String): String = when {
        text.contains("encrypted_content", ignoreCase = true) || text.contains(PREFIX) ->
            "服务返回的错误包含推理数据，详情已隐藏。"
        else -> text
    }

    fun continuationError(): com.openminis.app.data.model.LLMError.ProviderError =
        com.openminis.app.data.model.LLMError.ProviderError(REJECTION, httpStatus = 400)

    fun isRejection(error: Throwable): Boolean =
        error is com.openminis.app.data.model.LLMError.ProviderError &&
            ((error.httpStatus == 400 && error.detail == REJECTION) ||
             (error.httpStatus in listOf(400, 422) && error.detail == INCLUDE_REJECTED))

    /** Only inspect actual error fields, never assistant text or tool arguments. */
    fun rejectFailedEvent(event: JSONObject, kind: String = "") {
        val type = event.optString("type", kind)
        val error = event.optJSONObject("response")?.optJSONObject("error")
            ?: event.optJSONObject("error")
            ?: if (type == "error" || type == "response.failed" || kind == "error") event else null
        if (error == null && event.opt("error") !is String) return
        val detail = error?.opt("message") as? String ?: event.opt("error") as? String
        if (isContinuationContextRejection(detail) || isContinuationContextRejection(error?.opt("code") as? String)) {
            throw continuationError()
        }
    }

    const val INCLUDE_REJECTED = "该服务不支持自动请求加密推理项，已为此模型停用该选项。请手动重试。"

    // Only a definite rejection of our optional field changes the next request.
    // No background replay, no global vendor blacklist, no credential material.
    private val unsupported = object : LinkedHashMap<String, Unit>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > 128
    }
    fun allowInclude(key: String) = synchronized(unsupported) { unsupported[key] == null }
    fun noteUnsupportedInclude(key: String?, status: Int, body: String): Boolean {
        if (key == null || status !in listOf(400, 422)) return false
        val obj = parse(body)
        val error = obj?.optJSONObject("error") ?: obj
        val message = ((error?.opt("message") as? String) ?: body.take(1000)).lowercase()
        val param = (error?.opt("param") as? String)?.lowercase().orEmpty().substringBefore('[')
        val code = (error?.opt("code") as? String)?.lowercase().orEmpty()
        val namesField = param == "include" || Regex("""\binclude\b""").containsMatchIn(message)
        val rejected = code in setOf("unknown_field", "unsupported_parameter", "extra_forbidden", "unknown_parameter") ||
            listOf("unsupported", "not supported", "not permitted", "unknown", "unrecognized", "not allowed", "不支持", "未知字段").any { it in message }
        if (!namesField || !rejected || isContinuationContextRejection(message)) return false
        synchronized(unsupported) { unsupported[key] = Unit }
        return true
    }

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
            "missing_reasoning_context" in text || "missing_encrypted_content" in text ||
            ("reasoning" in text && ("must be passed back" in text || "missing encrypted_content" in text))
    }
}
