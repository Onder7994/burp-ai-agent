package com.ondersec.burpai.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import com.ondersec.burpai.domain.AiEvent
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.domain.ModelOption
import com.ondersec.burpai.domain.PermissionRequest

/**
 * Adapter JSONL frame → domain event. The UI never sees the wire schema.
 * Unknown frame types become [AiEvent.Unknown] (ignored); malformed lines become a MALFORMED_OUTPUT status.
 */
class EventMapper(private val runId: String, private val chatId: String, private val clock: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true }

    sealed interface Frame {
        data class Event(val event: AiEvent) : Frame
        data class Ready(val sdkVersion: String?, val protocol: Int?) : Frame
        data class Fatal(val code: ErrorCode, val message: String) : Frame
        data object Idle : Frame
        data class Probe(val sdkVersion: String?, val nodeVersion: String?) : Frame
        data class Models(val models: List<ModelOption>, val code: ErrorCode?, val message: String?) : Frame
    }

    fun map(line: String): Frame {
        val obj = try {
            json.parseToJsonElement(line) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return Frame.Event(AiEvent.Status(runId, ErrorCode.MALFORMED_OUTPUT.name, "Malformed adapter output line ignored"))
        val type = obj.str("type") ?: return Frame.Event(AiEvent.Unknown(runId, "<none>"))
        // Frames of another run must never be applied to this one.
        val frameRun = obj.str("runId")
        if (frameRun != null && frameRun != runId) return Frame.Event(AiEvent.Unknown(runId, "foreign-run"))
        val ev: AiEvent = when (type) {
            "ready" -> return Frame.Ready(obj.str("sdkVersion"), obj.int("protocol"))
            "probe_result" -> return Frame.Probe(obj.str("sdkVersion"), obj.str("nodeVersion"))
            "fatal" -> return Frame.Fatal(ErrorCode.parse(obj.str("code")), obj.str("message") ?: "Adapter failed")
            "idle" -> return Frame.Idle
            "models" -> return Frame.Models(
                (obj["models"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { e ->
                    val m = e as? JsonObject ?: return@mapNotNull null
                    val value = m.str("value") ?: return@mapNotNull null
                    ModelOption(value, m.str("displayName") ?: value, m.str("resolvedModel"))
                } ?: emptyList(),
                obj.str("code")?.let(ErrorCode::parse), obj.str("message"),
            )
            "session" -> AiEvent.SessionStarted(
                runId, obj.str("sessionId") ?: return bad("session without id"), obj.str("model"), obj.str("cliVersion"),
                obj.strList("tools"), (obj["mcpServers"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonObject)?.let { s -> "${s.str("name")} (${s.str("status")})" } } ?: emptyList(),
                obj.strList("agents"),
            )
            "text_delta" -> AiEvent.TextDelta(runId, obj.str("messageId"), obj.str("parentToolUseId"), obj.str("text") ?: "")
            "assistant_text" -> AiEvent.AssistantText(runId, obj.str("messageId"), obj.str("parentToolUseId"), obj.str("text") ?: "")
            "tool_started" -> AiEvent.ToolStarted(
                runId, obj.str("toolUseId") ?: return bad("tool_started without id"), obj.str("name") ?: "unknown", obj["input"].orNull(), obj.str("parentToolUseId"),
            )
            "permission_request" -> {
                // A request we cannot answer by id is left to the adapter, which denies it on timeout.
                val requestId = obj.str("requestId") ?: return bad("permission_request without requestId")
                val mcp = obj["mcpServer"] as? JsonObject
                AiEvent.PermissionRequested(
                    runId,
                    PermissionRequest(
                        runId = runId, chatId = chatId, requestId = requestId, toolUseId = obj.str("toolUseId"),
                        toolName = obj.str("toolName") ?: "unknown", input = obj["input"].orNull(), cwd = obj.str("cwd"),
                        agentId = obj.str("agentId"), agentType = obj.str("agentType"), mcpServer = mcp?.str("name"), mcpSource = mcp?.str("source"),
                        decisionReason = obj.str("decisionReason"), description = obj.str("description") ?: obj.str("title"),
                        source = obj.str("source") ?: "unknown", receivedAt = clock(),
                    ),
                )
            }
            "permission_resolved" -> AiEvent.PermissionResolved(
                runId, obj.str("requestId") ?: return bad("permission_resolved without id"), obj.str("toolUseId"),
                obj.str("decision") == "allow", obj.str("reason") ?: "user",
            )
            "tool_result" -> AiEvent.ToolResult(
                runId, obj.str("toolUseId") ?: return bad("tool_result without id"), obj.bool("isError") ?: false,
                obj.str("content") ?: "", obj.str("parentToolUseId"),
            )
            "status" -> AiEvent.Status(runId, obj.str("code") ?: "INFO", obj.str("message") ?: "")
            "completed" -> AiEvent.Completed(runId, obj.str("sessionId"), obj.double("costUsd"), obj.int("numTurns"))
            "failed" -> AiEvent.Failed(runId, ErrorCode.parse(obj.str("code")), obj.str("message") ?: "Run failed", obj.str("sessionId"))
            "cancelled" -> AiEvent.Cancelled(runId, obj.str("sessionId"))
            else -> AiEvent.Unknown(runId, type)
        }
        return Frame.Event(ev)
    }

    private fun bad(what: String) = Frame.Event(AiEvent.Status(runId, ErrorCode.MALFORMED_OUTPUT.name, what))

    private fun JsonElement?.orNull(): JsonElement? = if (this == null || this is JsonNull) null else this
    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.double(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull
    private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.strList(k: String): List<String> =
        runCatching { this[k]!!.jsonArray.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }.getOrDefault(emptyList())
}
