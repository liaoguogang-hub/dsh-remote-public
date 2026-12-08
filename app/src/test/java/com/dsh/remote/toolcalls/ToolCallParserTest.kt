package com.dsh.remote.toolcalls

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tool calls are stored as their own transcript events, not as message content:
 *
 * ```jsonc
 * tool/call   { "turn": 14, "step": 40, "callId": "call_00_…", "name": "ops_bash",
 *               "arguments": "{\"command\":\"…\"}" }     // ← a JSON STRING
 * tool/result { "turn": 14, "step": 40,
 *               "message": { "toolCallId": "call_00_…", "content": [{"type":"text","text":"…"}],
 *                            "isError": false } }
 * ```
 *
 * Two traps this guards: `arguments` is a string (not an object), and the result is joined by
 * `callId`, not by position — a parallel tool batch can complete out of order.
 */
class ToolCallParserTest {

    private fun callEvent(
        callId: String = "call_00_a",
        name: String = "ops_bash",
        arguments: String = """{"command":"ls -la","description":"列目录"}""",
        turn: Int = 14,
    ) = JSONObject().apply {
        put("type", "tool/call")
        put("data", JSONObject().apply {
            put("turn", turn)
            put("step", 40)
            put("callId", callId)
            put("name", name)
            put("arguments", arguments)
        })
    }

    private fun resultEvent(
        callId: String = "call_00_a",
        text: String = "BUILD SUCCESSFUL",
        isError: Boolean = false,
        turn: Int = 14,
    ) = JSONObject().apply {
        put("type", "tool/result")
        put("data", JSONObject().apply {
            put("turn", turn)
            put("step", 40)
            put("message", JSONObject().apply {
                put("role", "tool")
                put("toolCallId", callId)
                put("content", org.json.JSONArray().apply {
                    put(JSONObject().put("type", "text").put("text", text))
                })
                put("isError", isError)
            })
        })
    }

    // --- parsing ---------------------------------------------------------------------------

    @Test
    fun `a call is parsed with its name and arguments`() {
        val call = ToolCallParser.parseCall(callEvent())!!
        assertEquals("call_00_a", call.callId)
        assertEquals("ops_bash", call.name)
        assertTrue(call.argumentsJson.contains("ls -la"))
    }

    @Test
    fun `the tool description is lifted out of the arguments`() {
        val call = ToolCallParser.parseCall(callEvent())!!
        assertEquals("列目录", call.description)
    }

    @Test
    fun `another event type is not a call`() {
        assertNull(ToolCallParser.parseCall(resultEvent()))
        assertNull(ToolCallParser.parseResult(callEvent()))
    }

    @Test
    fun `a call without an id or a name is refused`() {
        assertNull(ToolCallParser.parseCall(callEvent(callId = "")))
        assertNull(ToolCallParser.parseCall(callEvent(name = "")))
    }

    @Test
    fun `a result carries its text and error flag`() {
        val result = ToolCallParser.parseResult(resultEvent(text = "boom", isError = true))!!
        assertEquals("call_00_a", result.callId)
        assertEquals("boom", result.resultText)
        assertTrue(result.isError)
        assertTrue(result.hasResult)
    }

    @Test
    fun `several text blocks are joined`() {
        val ev = JSONObject().apply {
            put("type", "tool/result")
            put("data", JSONObject().apply {
                put("turn", 1)
                put("message", JSONObject().apply {
                    put("toolCallId", "c1")
                    put("content", org.json.JSONArray().apply {
                        put(JSONObject().put("type", "text").put("text", "first"))
                        put(JSONObject().put("type", "text").put("text", "second"))
                    })
                })
            })
        }
        assertEquals("first\nsecond", ToolCallParser.parseResult(ev)!!.resultText)
    }

    // --- merging ---------------------------------------------------------------------------

    @Test
    fun `a call then its result become one record`() {
        val call = ToolCallParser.parseCall(callEvent())!!
        val result = ToolCallParser.parseResult(resultEvent())!!

        val merged = ToolCallParser.merge(emptyList(), call, result)

        assertEquals(1, merged.size)
        assertEquals("ops_bash", merged[0].name)
        assertEquals("BUILD SUCCESSFUL", merged[0].resultText)
        assertTrue(merged[0].hasResult)
    }

    @Test
    fun `a result arriving BEFORE its call is still kept`() {
        // The transcript can deliver them out of order; dropping the result would leave the row
        // stuck on "运行中" forever.
        val call = ToolCallParser.parseCall(callEvent())!!
        val result = ToolCallParser.parseResult(resultEvent())!!

        val merged = ToolCallParser.merge(emptyList(), null, result)
        assertEquals(1, merged.size)
        assertTrue(merged[0].hasResult)

        val after = ToolCallParser.merge(merged, call, null)
        assertEquals(1, after.size)
        assertEquals("ops_bash", after[0].name)
        assertEquals("BUILD SUCCESSFUL", after[0].resultText)
    }

    @Test
    fun `two calls stay two records`() {
        val a = ToolCallParser.parseCall(callEvent(callId = "c1", name = "edit"))!!
        val b = ToolCallParser.parseCall(callEvent(callId = "c2", name = "read"))!!
        val merged = ToolCallParser.merge(emptyList(), a, null)
        val merged2 = ToolCallParser.merge(merged, b, null)
        assertEquals(2, merged2.size)
        assertEquals(listOf("edit", "read"), merged2.map { it.name })
    }

    @Test
    fun `a repeated call refreshes the arguments but keeps the result`() {
        val call = ToolCallParser.parseCall(callEvent())!!
        val result = ToolCallParser.parseResult(resultEvent(text = "old result"))!!
        val withResult = ToolCallParser.merge(emptyList(), call, result)

        // The transcript can replay a call event (dedupe is by seq, and a reconnect re-sends).
        val replay = ToolCallParser.parseCall(callEvent(arguments = """{"command":"ls"}"""))!!
        val after = ToolCallParser.merge(withResult, replay, null)

        assertEquals(1, after.size)
        assertEquals("old result", after[0].resultText)
        assertTrue(after[0].hasResult)
    }

    @Test
    fun `parallel calls complete out of order and are still matched by id`() {
        // The classic bug this guards: joining a result to its call by POSITION. Two tools run
        // in parallel and finish in the opposite order, so position-matching would put the
        // second tool's output under the first tool's name.
        val callA = ToolCallParser.parseCall(callEvent(callId = "c1", name = "edit"))!!
        val callB = ToolCallParser.parseCall(callEvent(callId = "c2", name = "read"))!!
        var list = ToolCallParser.merge(emptyList(), callA, null)
        list = ToolCallParser.merge(list, callB, null)

        // c2 finishes first.
        val resultB = ToolCallParser.parseResult(resultEvent(callId = "c2", text = "output of c2"))!!
        list = ToolCallParser.merge(list, null, resultB)
        // then c1.
        val resultA = ToolCallParser.parseResult(resultEvent(callId = "c1", text = "output of c1"))!!
        list = ToolCallParser.merge(list, null, resultA)

        assertEquals(2, list.size)
        assertEquals("edit", list[0].name)
        assertEquals("output of c1", list[0].resultText)
        assertEquals("read", list[1].name)
        assertEquals("output of c2", list[1].resultText)
    }

    @Test
    fun `call order is preserved`() {
        var list = emptyList<ToolCallRecord>()
        for (i in 1..3) {
            list = ToolCallParser.merge(list, ToolCallParser.parseCall(callEvent(callId = "c$i"))!!, null)
        }
        assertEquals(listOf("c1", "c2", "c3"), list.map { it.callId })
    }

    // --- summary and formatting ------------------------------------------------------------

    @Test
    fun `the summary prefers the description`() {
        val call = ToolCallParser.parseCall(callEvent())!!
        assertEquals("列目录", call.summary)
    }

    @Test
    fun `a file path is used when there is no description`() {
        val call = ToolCallParser.parseCall(
            callEvent(name = "edit", arguments = """{"file_path":"C:\\a\\b.kt"}""")
        )!!
        assertEquals("C:\\a\\b.kt", call.summary)
    }

    @Test
    fun `a command is used when there is nothing better`() {
        val call = ToolCallParser.parseCall(
            callEvent(name = "bash", arguments = """{"command":"git status"}""")
        )!!
        assertEquals("git status", call.summary)
    }

    @Test
    fun `non-json arguments fall back to the raw text`() {
        val call = ToolCallParser.parseCall(callEvent(arguments = "not json"))!!
        assertEquals("not json", call.summary)
        assertEquals("not json", call.prettyArguments)
    }

    @Test
    fun `pretty printing indents json`() {
        val call = ToolCallParser.parseCall(callEvent())!!
        assertTrue(call.prettyArguments.contains("\n"))
        assertTrue(call.prettyArguments.contains("command"))
    }

    @Test
    fun `an empty argument string yields an empty pretty form`() {
        val call = ToolCallRecord("c1", "x", "")
        assertEquals("", call.prettyArguments)
    }
}
