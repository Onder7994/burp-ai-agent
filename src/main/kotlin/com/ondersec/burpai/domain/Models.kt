package com.ondersec.burpai.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

enum class Role { USER, ASSISTANT, TOOL, SYSTEM }

enum class MessageStatus { DRAFT, SENT, STREAMING, COMPLETE, FAILED, CANCELLED, INTERRUPTED }

/** Agent: tools available behind the permission policy. ASK_ONLY: no tools at all (not the "Ask" tool policy). */
enum class ChatMode { AGENT, ASK_ONLY }

data class Chat(
    val id: String,
    val title: String,
    val provider: String,
    val cliSessionId: String?,
    val model: String,
    val workspace: String,
    val createdAt: Long,
    val updatedAt: Long,
)

data class Message(
    val id: String,
    val chatId: String,
    val role: Role,
    val content: String,
    val status: MessageStatus,
    val runId: String?,
    val createdAt: Long,
)

/** Content of a TOOL message: the visible card for one tool call. */
@Serializable
data class ToolCard(
    val toolUseId: String,
    val name: String,
    val status: ToolStatus,
    val inputPreview: String,
    val result: String? = null,
    val parentToolUseId: String? = null,
    val decision: String? = null,
    val startedAt: Long = 0,
    val finishedAt: Long? = null,
)

@Serializable
enum class ToolStatus { REQUESTED, WAITING_PERMISSION, RUNNING, COMPLETED, ERROR, DENIED, CANCELLED }

@Serializable
data class AttachmentMeta(
    val id: String,
    val kind: AttachmentKind,
    val sourceTool: String,
    val displayName: String,
    val method: String? = null,
    val url: String? = null,
    val status: Int? = null,
    val timestamp: Long,
    val mime: String,
    val size: Long,
    val sha256: String,
    val inScope: Boolean? = null,
    val redacted: Boolean,
    val redactions: Int = 0,
    val binary: Boolean = false,
    val relativePath: String,
    val notes: List<String> = emptyList(),
)

@Serializable
enum class AttachmentKind { HTTP_REQUEST, HTTP_RESPONSE, HTTP_PAIR, RESPONSE_BODY, LOCAL_FILE }

enum class RunState { IDLE, STARTING, RUNNING, WAITING_PERMISSION, COMPLETED, FAILED, CANCELLING, CANCELLED }

enum class ErrorCode {
    CLI_NOT_FOUND, CLI_INCOMPATIBLE, AUTH_REQUIRED, RATE_LIMIT, NETWORK, PERMISSION_DENIED, PERMISSION_TIMEOUT,
    TRANSPORT_LOST, SESSION_NOT_FOUND, MALFORMED_OUTPUT, PROCESS_FAILED, WORKSPACE_LIMIT, STORAGE_ERROR,
    ADAPTER_NOT_INSTALLED;

    companion object {
        fun parse(s: String?): ErrorCode = entries.firstOrNull { it.name == s } ?: if (s == "ADAPTER_DEPS_MISSING") ADAPTER_NOT_INSTALLED else PROCESS_FAILED
    }
}

class AgentException(val code: ErrorCode, message: String) : Exception(message)

data class PermissionRequest(
    val runId: String,
    val chatId: String,
    val requestId: String,
    val toolUseId: String?,
    val toolName: String,
    val input: JsonElement?,
    val cwd: String?,
    val agentId: String?,
    val agentType: String?,
    val mcpServer: String?,
    val mcpSource: String?,
    val decisionReason: String?,
    val description: String?,
    val source: String,
    val receivedAt: Long,
)

enum class DecisionKind { ALLOW, DENY }

/** How a decision was reached; shown in the log and on the card. */
enum class DecisionSource { USER_ONCE, USER_DENY, SESSION_RULE, PERSISTENT_RULE, TIMEOUT, CANCELLED, TRANSPORT_LOST }

data class PermissionDecision(val kind: DecisionKind, val source: DecisionSource, val ruleId: String? = null, val message: String? = null)

enum class RuleScope { SESSION, PERSISTENT }

enum class MatcherKind {
    /** Same tool and byte-identical canonical input. */
    EXACT_INPUT,
    /** File tools: target path is inside the directory (normalized, no traversal). */
    PATH_PREFIX,
    /** Bash: command starts with the prefix and contains no shell control operators. */
    COMMAND_PREFIX,
    /** Any input for this exact tool name. Broad: only on explicit user choice. */
    ANY_INPUT,
}

data class PermissionRule(
    val id: String,
    val scope: RuleScope,
    val toolName: String,
    val matcher: MatcherKind,
    val value: String?,
    val decision: DecisionKind,
    val chatId: String?,
    val createdAt: Long,
    val expiresAt: Long?,
) {
    fun describe(): String = when (matcher) {
        MatcherKind.EXACT_INPUT -> "$toolName with this exact input"
        MatcherKind.PATH_PREFIX -> "$toolName on paths under $value"
        MatcherKind.COMMAND_PREFIX -> "$toolName commands starting with \"$value\" (no ; | & > < \$( ` )"
        MatcherKind.ANY_INPUT -> "$toolName with ANY input"
    }
}

data class ProviderStatus(
    val cliPath: String?,
    val cliVersion: String?,
    val loggedIn: Boolean?,
    val authMethod: String?,
    val subscription: String?,
    val nodePath: String?,
    val nodeVersion: String?,
    val adapterDir: String?,
    val adapterInstalled: Boolean,
    val sdkVersion: String?,
    val sandboxAvailable: Boolean,
    val problems: List<Pair<ErrorCode, String>>,
) {
    val ready: Boolean get() = problems.isEmpty()
}

data class AiRequest(
    val runId: String,
    val chatId: String,
    val prompt: String,
    val cwd: String,
    val model: String,
    val resumeSessionId: String?,
    val mode: ChatMode,
)

sealed interface AiEvent {
    val runId: String

    data class SessionStarted(
        override val runId: String, val sessionId: String, val model: String?, val cliVersion: String?,
        val tools: List<String>, val mcpServers: List<String>, val agents: List<String>,
    ) : AiEvent
    data class TextDelta(override val runId: String, val messageId: String?, val parentToolUseId: String?, val text: String) : AiEvent
    data class AssistantText(override val runId: String, val messageId: String?, val parentToolUseId: String?, val text: String) : AiEvent
    data class ToolStarted(override val runId: String, val toolUseId: String, val name: String, val input: JsonElement?, val parentToolUseId: String?) : AiEvent
    data class PermissionRequested(override val runId: String, val request: PermissionRequest) : AiEvent
    data class PermissionResolved(override val runId: String, val requestId: String, val toolUseId: String?, val allowed: Boolean, val reason: String) : AiEvent
    data class ToolResult(override val runId: String, val toolUseId: String, val isError: Boolean, val content: String, val parentToolUseId: String?) : AiEvent
    data class Status(override val runId: String, val code: String, val message: String) : AiEvent
    data class Completed(override val runId: String, val sessionId: String?, val costUsd: Double?, val numTurns: Int?) : AiEvent
    data class Failed(override val runId: String, val code: ErrorCode, val message: String, val sessionId: String? = null) : AiEvent
    data class Cancelled(override val runId: String, val sessionId: String?) : AiEvent
    data class Unknown(override val runId: String, val type: String) : AiEvent

    val terminal: Boolean get() = this is Completed || this is Failed || this is Cancelled
}

/** Concept from the specification, refined by the real SDK: decisions are correlated by requestId. */
interface AiProvider {
    suspend fun checkAvailability(): ProviderStatus
    /** Models (aliases and pinned versions) the provider offers; no model request is made. */
    suspend fun listModels(): List<ModelOption>
    fun events(request: AiRequest): kotlinx.coroutines.flow.Flow<AiEvent>
    suspend fun decidePermission(runId: String, requestId: String, decision: PermissionDecision)
    suspend fun cancel(runId: String)
    fun shutdown()
}

/** Abstraction over Burp scope so domain code does not depend on Montoya. */
fun interface ScopeChecker {
    fun isInScope(url: String): Boolean
}
