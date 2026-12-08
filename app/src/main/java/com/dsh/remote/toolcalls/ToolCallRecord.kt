package com.dsh.remote.toolcalls

import org.json.JSONObject

/**
 * One tool invocation and its result, as the transcript records them.
 *
 * The wire shape (verified against a live Host on 2026-12-08):
 *
 * ```jsonc
 * // tool/call
 * { "turn": 14, "step": 40, "callId": "call_00_…",
 *   "name": "ops_bash",
 *   "arguments": "{\"command\":\"…\",\"description\":\"…\"}" }   // ← a JSON STRING
 *
 * // tool/result
 * { "turn": 14, "step": 40,
 *   "message": { "role": "tool", "toolCallId": "call_00_…",
 *                "content": [ { "type": "text", "text": "…" } ],
 *                "isError": false },
 *   "meta": { … } }
 * ```
 *
 * Two things worth knowing before touching this:
 *
 *  - `arguments` is a **JSON string**, not an object. Parsing it twice (once to see it is an
 *    object, once to read it) is what produced the "arguments is an object, not a string" bug in
 *    one earlier implementation.
 *  - the result is joined to the call by `callId` / `toolCallId`, NOT by position: a parallel tool
 *    batch can complete out of order.
 */
data class ToolCallRecord(
    val callId: String,
    /** Tool name, e.g. `ops_bash`, `edit`, `read`. */
    val name: String,
    /** The raw `arguments` string as it arrived. */
    val argumentsJson: String,
    /** The tool's own one-line description, when it supplied one. */
    val description: String = "",
    /** Result text, empty until the tool finishes. */
    val resultText: String = "",
    /** True when the Host reported the tool as failed. */
    val isError: Boolean = false,
    /** True once a result has been seen. */
    val hasResult: Boolean = false,
) {
    /**
     * The arguments as a pretty-printed JSON string.
     *
     * Falls back to the raw text when the arguments are not valid JSON, because showing the raw
     * string is still better than showing nothing.
     */
    val prettyArguments: String
        get() = ToolCallParser.prettyJson(argumentsJson)

    /**
     * A one-line summary of the arguments, for the collapsed row.
     *
     * Picks the field that identifies the work rather than dumping the whole JSON: a file path
     * for a file edit, a command for a shell, the first field otherwise.
     */
    val summary: String
        get() {
            val obj = runCatching { JSONObject(argumentsJson) }.getOrNull()
            if (obj != null) {
                for (key in SUMMARY_KEYS) {
                    val v = obj.optString(key).trim()
                    if (v.isNotEmpty()) return v
                }
            }
            return description.ifBlank { argumentsJson.take(80) }
        }

    companion object {
        /** Fields worth surfacing first, in order. */
        private val SUMMARY_KEYS = listOf(
            "description", "file_path", "path", "command", "pattern", "query", "url",
        )
    }
}

/**
 * Parse and merge tool calls and their results.
 *
 * Kept pure so it can be unit-tested: the transcript is a stream of events, and the UI needs a
 * per-call view of them that survives arriving out of order.
 */
object ToolCallParser {

    /** Read a `tool/call` event. Returns null when it is not one. */
    fun parseCall(event: JSONObject): ToolCallRecord? {
        if (event.optString("type") != "tool/call") return null
        val data = event.optJSONObject("data") ?: return null
        val callId = data.optString("callId").trim()
        if (callId.isEmpty()) return null
        val name = data.optString("name").trim()
        if (name.isEmpty()) return null
        val args = data.optString("arguments")
        val description = runCatching { JSONObject(args).optString("description") }.getOrNull().orEmpty()
        return ToolCallRecord(
            callId = callId,
            name = name,
            argumentsJson = args,
            description = description,
        )
    }

    /** Read a `tool/result` event. Returns null when it is not one. */
    fun parseResult(event: JSONObject): ToolCallRecord? {
        if (event.optString("type") != "tool/result") return null
        val data = event.optJSONObject("data") ?: return null
        val message = data.optJSONObject("message") ?: return null
        val callId = message.optString("toolCallId").trim()
        if (callId.isEmpty()) return null
        val text = message.optJSONArray("content")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("text")?.takeIf { it.isNotEmpty() }
            }.joinToString("\n")
        }.orEmpty()
        return ToolCallRecord(
            callId = callId,
            name = "",
            argumentsJson = "",
            resultText = text,
            isError = message.optBoolean("isError", false),
            hasResult = true,
        )
    }

    /**
     * Fold a call and its result into one list, keeping call order.
     *
     * A result that arrives BEFORE its call is still held: the transcript can deliver them out of
     * order, and dropping the result would leave the row stuck on "运行中" forever.
     */
    fun merge(
        existing: List<ToolCallRecord>,
        call: ToolCallRecord?,
        result: ToolCallRecord?,
    ): List<ToolCallRecord> {
        val out = existing.toMutableList()
        if (call != null) {
            val at = out.indexOfFirst { it.callId == call.callId }
            if (at >= 0) {
                // Keep a result that already arrived; a repeated call only refreshes the arguments.
                val prior = out[at]
                out[at] = call.copy(
                    resultText = prior.resultText,
                    isError = prior.isError,
                    hasResult = prior.hasResult,
                )
            } else {
                out += call
            }
        }
        if (result != null) {
            val at = out.indexOfFirst { it.callId == result.callId }
            if (at >= 0) {
                val prior = out[at]
                out[at] = prior.copy(
                    resultText = result.resultText,
                    isError = result.isError,
                    hasResult = true,
                )
            } else {
                // The result came first; keep a placeholder so the row exists and can be filled.
                out += result.copy(name = "?", argumentsJson = "")
            }
        }
        return out
    }

    /** Pretty-print JSON, or return the input unchanged when it is not JSON. */
    internal fun prettyJson(raw: String): String {
        if (raw.isBlank()) return ""
        return runCatching {
            val trimmed = raw.trim()
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                trimmed.startsWith("[") -> org.json.JSONArray(trimmed).toString(2)
                else -> trimmed
            }
        }.getOrDefault(raw)
    }
}
