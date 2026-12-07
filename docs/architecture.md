# Architecture

**English** · [Русский](ru/architecture.md)

```mermaid
flowchart TD
  B[Burp / Montoya] --> X[burp/ BurpAiExtension + ContextMenu]
  X --> A[AttachmentService]
  A --> W[WorkspaceService]
  X --> U[ui/ Swing MainPanel]
  U <--> S[ChatService]
  S --> DB[(storage/ SQLite)]
  S <--> G[PermissionBroker]
  G <--> U
  S <--> P[provider/ AdapterProvider × ProviderKind]
  P --> SV[ProcessSupervisor]
  P <-->|JSONL stdin/stdout| AD[adapter/adapter.mjs]
  AD <--> SDK[official Agent SDK]
  SDK <--> C[installed Claude Code CLI]
  P <-->|same JSONL protocol| CAD[adapter/codex-adapter.mjs]
  CAD <-->|JSON-RPC stdio| CX[installed codex app-server]
  C --> N[tools, OS programs, MCP, skills, subagents]
  CX --> N
```

## Packages (`src/main/kotlin/com/ondersec/burpai`)

| Package | Responsibility | Depends on |
|---|---|---|
| `domain/` | Models, `AiEvent`, `AiProvider`, `RunStateMachine`, `StreamAssembler`, error codes | kotlinx only |
| `application/` | `ChatService` (chats, drafts, single active run), `PermissionBroker` + `RuleMatcher`, `AttachmentService`, `WorkspaceService`, `PromptBuilder` | domain, security, storage |
| `provider/` | `AdapterProvider` (transport, one instance per `ProviderKind`: `CLAUDE`, `CODEX`), `EventMapper` (wire → domain), `ProcessSupervisor`, `AdapterInstaller` | domain |
| `security/` | `Redactor`, `Sanitizer`, `PathSafety` | — |
| `storage/` | `Database` (SQLite, migrations), `SettingsStore` (`settings.json`) | domain |
| `ui/` | Swing: `MainPanel`, `ConversationPanel`, views, dialogs, safe Markdown | application |
| `burp/` | Composition root, suite tab, context menu, unload | Montoya + everything |

Domain and application code never import Swing or Montoya. `ChatService` gets the providers as a map
by id and runs each chat on the provider stored in `chats.provider` (`claude-code` or `codex`). The UI never sees the adapter's JSON
(`EventMapper` is the only place that knows it). Manual DI happens in `BurpAiExtension.initialize`.

## Provider contract

```kotlin
interface AiProvider {
    suspend fun checkAvailability(): ProviderStatus      // --version, auth status, node, adapter; no model call
    suspend fun listModels(): List<ModelOption>          // aliases + pinned versions (SDK supportedModels); no prompt
    fun events(request: AiRequest): Flow<AiEvent>         // one run; cold flow, one adapter process
    suspend fun decidePermission(runId: String, requestId: String, decision: PermissionDecision)
    suspend fun cancel(runId: String)
    fun shutdown()
}
```

`AiEvent`: `SessionStarted`, `TextDelta`, `AssistantText` (final text per message id — used for dedup),
`ToolStarted`, `PermissionRequested`, `PermissionResolved`, `ToolResult`, `Status`, `Completed`,
`Failed`, `Cancelled`, `Unknown` (ignored). IDs kept: runId, chatId, sessionId, requestId, toolUseId,
parentToolUseId, agentId.

## Providers

| | Claude Code | Codex |
|---|---|---|
| Adapter | `adapter/adapter.mjs` | `adapter/codex-adapter.mjs` |
| Talks to | `@anthropic-ai/claude-agent-sdk` → `claude` | `codex app-server` (JSON-RPC over stdio), no npm deps |
| Session id | CLI session id (`resume`) | thread id (`thread/resume`) |
| Approvals | `PreToolUse` hook for every tool + `canUseTool` | server requests `item/commandExecution/requestApproval`, `item/fileChange/requestApproval`, `item/permissions/requestApproval`, `mcpServer/elicitation/request`; other server requests are refused |
| Policy | `permissionMode: default`, Ask-only `tools: []` | `approvalPolicy: untrusted`, `sandbox: read-only`; Ask-only declines every request |
| Models | SDK `supportedModels()` | `model/list` (+ `default` = config.toml) |
| Health check | `claude --version`, `claude auth status` | `codex --version`, `codex login status` |

Both adapters speak the same protocol to Burp, so `AdapterProvider` and `EventMapper` are shared.
`ProviderKind` holds the per-agent differences: CLI name, adapter script, minimum version, settings keys.

Codex item mapping: `item/agentMessage/delta` → `text_delta`; `item/started` → `tool_started`
(`commandExecution` → `shell`, `fileChange` → `apply_patch`, `mcpToolCall` → `mcp__server__tool`);
`item/completed` → `assistant_text` / `tool_result`; `turn/completed` → `completed` / `failed` /
`cancelled`. Stop sends `turn/interrupt`. The thread config disables web search, the MCP servers of
`config.toml` (each by name: overrides merge) and, unless *Settings → Trusted config → Codex* allows them, hooks,
plugins and apps; developer instructions carry the same untrusted-data rules as the Claude system prompt.

## Adapter protocol (v1, JSON Lines)

Burp → adapter: `start {runId, prompt, options}`, `permission_response {runId, requestId, decision}`,
`cancel {runId}`, `shutdown`, `probe`, `models {options}` → `{type:"models", models:[{value, displayName, resolvedModel}]}` (SDK `supportedModels()` with a prompt that never yields: no model request).
Adapter → Burp: `ready`, `session`, `text_delta`, `assistant_text`, `tool_started`, `permission_request`,
`permission_resolved`, `tool_result`, `status`, `completed`, `failed`, `cancelled`, `idle`, `fatal`.
stdout carries protocol frames only; diagnostics go to stderr (bounded, never logged verbatim).
The prompt travels in the `start` frame on stdin — never argv. The adapter is started with
`ProcessBuilder([node, adapter.mjs | codex-adapter.mjs])`, no shell; the Codex adapter starts
`codex app-server` with `spawn` (argv, no shell).

## Run lifecycle

`IDLE → STARTING → RUNNING ↔ WAITING_PERMISSION → COMPLETED | FAILED | CANCELLING → CANCELLED`.
One run at a time globally. Events are bound to the run's chat; switching chats in the UI does not
change ownership; a top-bar indicator shows pending approvals of any chat.

Stop: state → CANCELLING, broker voids the run's cards, adapter gets `cancel` (denies pending requests,
aborts the SDK / sends Codex `turn/interrupt`); if the adapter has not exited after 5 s the supervisor terminates it and its
descendants (graceful, then forced). Generation timeout and permission timeout are separate settings.
Unload: stop, kill all owned processes, drop session rules, close the DB.

Assistant text is split into segments around tool cards so the timeline order is preserved. Streaming
updates are coalesced (80 ms) and applied on the EDT; autoscroll only when already at the bottom.

## Storage layout

```
~/.ondersec-burpai/            (0700)
  settings.json                  (0600, atomic writes)
  history.db                     (SQLite WAL, FK cascade; not encrypted)
  adapter/                       adapter.mjs, codex-adapter.mjs, package*.json (+ node_modules after user-confirmed npm ci)
  workspaces/<chat-uuid>/        CLI cwd for the chat
    attachments/ scripts/ artifacts/ reports/
```

Tables: chats (incl. `provider`, `cli_session_id` = Claude session or Codex thread), messages (roles USER/ASSISTANT/TOOL/SYSTEM; TOOL content = sanitized card JSON),
attachments, tool_events, permission_decisions, permission_rules (persistent only), settings (drafts),
schema_version. On start, messages left STREAMING/SENT become INTERRUPTED and in-flight tool events
CANCELLED; approvals are never resumed.
