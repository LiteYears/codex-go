// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ToolReasoningCacheTest {
    private val cache = ToolReasoningCache()
    private val url = "https://relay.example.org/v1"
    private val model = "deepseek-flash"
    private val route = cache.Route("a", url, model)

    private fun assistant(id: String, target: ToolReasoningCache.Route): JsonObject {
        val request = Json.parseToJsonElement("""
            {"input":[{"type":"message","role":"user","content":"check"},
              {"type":"function_call","call_id":"$id","name":"read","arguments":"{}"},
              {"type":"function_call_output","call_id":"$id","output":"done"}]}
        """).jsonObject
        return SolEmbeddedAgentRuntime.translateResponsesRequestToChat(request, model, "high", target)
            .getValue("messages").jsonArray[1].jsonObject
    }

    @Test fun parallelCallsReceiveTheSameOriginalFieldWithoutPuttingItOnTheSseStream() {
        val value = "  test-private-value\n第二行  "
        val reply = Json.parseToJsonElement("""
            {"choices":[{"message":{"content":null,"reasoning_content":${JsonPrimitive(value)},
              "tool_calls":[{"id":"a1","function":{"name":"read","arguments":"{}"}},
                            {"id":"a2","function":{"name":"read","arguments":"{}"}}]}}]}
        """).jsonObject
        val sse = SolEmbeddedAgentRuntime.buildResponsesSseFromChat(reply, replay = route)
        assertFalse("reasoning_content" in sse || "test-private-value" in sse)
        for (id in listOf("a1", "a2")) {
            assertEquals(JsonPrimitive(value), assistant(id, route)["reasoning_content"])
            assertEquals(JsonPrimitive(""), assistant(id, route)["content"])
        }
        assertFalse("reasoning_content" in SolEmbeddedAgentRuntime.buildResponsesSseFromChat(reply))
    }

    @Test fun onlyAssistantToolMessagesAfterTheLastUserReceiveTheField() {
        route.remember(listOf("old"), JsonPrimitive("prior"))
        route.remember(listOf("now"), JsonPrimitive("active"))
        val request = Json.parseToJsonElement("""
            {"input":[{"role":"user","content":"before"},
            {"type":"function_call","call_id":"old","name":"read","arguments":"{}"},
            {"type":"function_call_output","call_id":"old","output":"done"},
            {"role":"user","content":"after"},{"role":"assistant","content":"progress"},
            {"type":"function_call","call_id":"now","name":"read","arguments":"{}"},
            {"type":"function_call_output","call_id":"now","output":"done"}]}
        """).jsonObject
        val messages = SolEmbeddedAgentRuntime.translateResponsesRequestToChat(request, model, "high", route)
            .getValue("messages").jsonArray
        assertEquals(listOf(JsonPrimitive("active")), messages.mapNotNull { it.jsonObject["reasoning_content"] })
        assertEquals(6, messages.size)
        assertEquals(JsonPrimitive("active"), messages[4].jsonObject["reasoning_content"])
        assertEquals(JsonPrimitive("progress"), messages[4].jsonObject["content"])
        assertEquals("now", messages[4].jsonObject.getValue("tool_calls").jsonArray.single().jsonObject["id"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive("now"), messages[5].jsonObject["tool_call_id"])
    }

    @Test fun rejectedContinuationRetainsToolOutputAndDoesNotSendProviderState() {
        val original = Json.parseToJsonElement("""
            {"model":"deepseek-flash","reasoning_effort":"high","messages":[
             {"role":"assistant","reasoning_content":"private","content":"progress","tool_calls":[{"id":"r"}]},
             {"role":"tool","tool_call_id":"r","content":"9954"}]}
        """).jsonObject
        val retry = SolEmbeddedAgentRuntime.chatWithoutThinking(original)
        assertFalse("reasoning_content" in retry.toString() || "reasoning_effort" in retry)
        assertEquals("disabled", retry.getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(original.getValue("messages").jsonArray.last(), retry.getValue("messages").jsonArray.last())
        assertEquals(2, retry.getValue("messages").jsonArray.size)
    }

    @Test fun missingOrForeignCallsUseTheDeepSeekFallbackOnly() {
        route.remember(listOf("same"), JsonPrimitive("private"))
        for (foreign in listOf(cache.Route("b", url, model), cache.Route("a", "https://other.example/v1", model),
            cache.Route("a", url, "deepseek-v4.1-flash"), ToolReasoningCache().Route("a", url, model))) {
            assertEquals(JsonPrimitive(""), assistant("same", foreign)["reasoning_content"])
        }
        assertNull(assistant("same", cache.Route("a", url, "ordinary-model"))["reasoning_content"])
        route.remember(listOf("same"), JsonNull)
        assertEquals(JsonPrimitive(""), assistant("same", route)["reasoning_content"])
    }

    @Test fun boundedCacheEvictsOldEntriesAndDoesNotTruncate() {
        val limited = ToolReasoningCache(maxCalls = 2, maxChars = 4).Route("a", url, model)
        for (id in listOf("a", "b", "c")) limited.remember(listOf(id), JsonPrimitive(id))
        assertEquals(JsonPrimitive(""), assistant("a", limited)["reasoning_content"])
        limited.remember(listOf("long"), JsonPrimitive("1234"))
        assertEquals(JsonPrimitive(""), assistant("c", limited)["reasoning_content"])
        assertEquals(JsonPrimitive("1234"), assistant("long", limited)["reasoning_content"])
        limited.remember(listOf("long"), JsonPrimitive("12345"))
        assertEquals(JsonPrimitive(""), assistant("long", limited)["reasoning_content"])
    }

    @Test fun kimiAndGlmFamiliesGetEmptyReasoningPassbackAndReasoningFallbackIsCaptured() {
        for (modelId in listOf("moonshotai/kimi-k2.6", "moonshotai/Kimi-K3", "z-ai/glm-5.3", "z-ai/glm-5.3-flash", "glm-4.5")) {
            val r = cache.Route("a", "https://integrate.api.nvidia.com/v1", modelId)
            assertEquals(modelId, JsonPrimitive(""), assistant("c1", r)["reasoning_content"])
            assertEquals(modelId, JsonPrimitive(""), assistant("c1", r)["content"])
        }
        val ordinary = cache.Route("a", url, "ordinary-model")
        assertNull(assistant("c1", ordinary)["reasoning_content"])

        val fallbackReply = Json.parseToJsonElement("""
            {"choices":[{"message":{"content":null,"reasoning_content":"","reasoning":"alt-thought",
              "tool_calls":[{"id":"r1","function":{"name":"read","arguments":"{}"}}]}}]}
        """).jsonObject
        SolEmbeddedAgentRuntime.buildResponsesSseFromChat(fallbackReply, replay = ordinary)
        assertEquals(JsonPrimitive("alt-thought"), assistant("r1", ordinary)["reasoning_content"])
    }

    @Test fun stripAndEmptyReasoningRecoveryHelpersAndSessionFlags() {
        val original = Json.parseToJsonElement("""
            {"model":"moonshotai/kimi-k2.6","reasoning_effort":"high","thinking":{"type":"disabled"},"messages":[
             {"role":"user","content":"before"},
             {"role":"assistant","reasoning_content":"old","content":null,"tool_calls":[{"id":"old"}]},
             {"role":"tool","tool_call_id":"old","content":"ok"},
             {"role":"user","content":"now"},
             {"role":"assistant","content":null,"tool_calls":[{"id":"cur"}]},
             {"role":"tool","tool_call_id":"cur","content":"done"}]}
        """).jsonObject
        val stripped = SolEmbeddedAgentRuntime.chatWithoutReasoningContent(original)
        assertFalse("thinking" in stripped)
        assertEquals(JsonPrimitive("high"), stripped["reasoning_effort"])
        assertFalse("reasoning_content" in stripped.toString())

        val injected = SolEmbeddedAgentRuntime.chatWithEmptyReasoningContent(original)
        assertFalse("thinking" in injected)
        val msgs = injected.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(JsonPrimitive(""), msgs[4]["reasoning_content"])
        assertEquals(JsonPrimitive(""), msgs[4]["content"])
        assertEquals(JsonPrimitive("old"), msgs[1]["reasoning_content"])
    }

    @Test fun byokDefaultMaxTokensAndLongReasoningCoverNonGeminiModels() {
        val kimiMeta = ai.sol.next.core.net.SolProviderGateway.ModelMetadata(
            id = "moonshotai/kimi-k2.6",
            maxOutputTokens = 262_144L,
            supportsReasoning = true,
            reasoningEfforts = listOf("enabled"),
        )
        assertTrue(kimiMeta.supportedLevels.isEmpty())
        assertEquals(65_536, SolEmbeddedAgentRuntime.defaultChatMaxOutputTokens("moonshotai/kimi-k2.6", "https://integrate.api.nvidia.com/v1", kimiMeta))
        assertEquals(65_536, SolEmbeddedAgentRuntime.defaultChatMaxOutputTokens("z-ai/glm-5.3", "https://integrate.api.nvidia.com/v1", null))
        assertEquals(65_536, SolEmbeddedAgentRuntime.defaultChatMaxOutputTokens("deepseek-flash", "https://api.deepseek.com/v1", null))
        assertEquals(16_384, SolEmbeddedAgentRuntime.defaultChatMaxOutputTokens("my-local-model", "http://127.0.0.1:11434/v1", null))

        assertTrue(SolEmbeddedAgentRuntime.isLongReasoningRequest("moonshotai/kimi-k2.6", "https://integrate.api.nvidia.com/v1", "high", kimiMeta))
        assertTrue(SolEmbeddedAgentRuntime.isLongReasoningRequest("moonshotai/kimi-k2.6", "https://integrate.api.nvidia.com/v1", "auto", kimiMeta))
        assertTrue(SolEmbeddedAgentRuntime.isLongReasoningRequest("z-ai/glm-5.3", "https://integrate.api.nvidia.com/v1", "", null))
        assertTrue(SolEmbeddedAgentRuntime.isLongReasoningRequest("deepseek-flash", "https://api.deepseek.com/v1", "enabled", null))
        assertFalse(SolEmbeddedAgentRuntime.isLongReasoningRequest("moonshotai/kimi-k2.6", "https://integrate.api.nvidia.com/v1", "low", kimiMeta))
        assertFalse(SolEmbeddedAgentRuntime.isLongReasoningRequest("gpt-image-1", "https://api.openai.com/v1", "high", null))
    }
}
