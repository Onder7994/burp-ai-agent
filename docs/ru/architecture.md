# Архитектура

[English](../architecture.md) · **Русский**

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
  AD <--> SDK[официальный Agent SDK]
  SDK <--> C[установленный Claude Code CLI]
  P <-->|тот же JSONL-протокол| CAD[adapter/codex-adapter.mjs]
  CAD <-->|JSON-RPC stdio| CX[установленный codex app-server]
  C --> N[инструменты, программы ОС, MCP, skills, субагенты]
  CX --> N
```

## Пакеты (`src/main/kotlin/com/ondersec/burpai`)

| Пакет | Ответственность | Зависит от |
|---|---|---|
| `domain/` | Модели, `AiEvent`, `AiProvider`, `RunStateMachine`, `StreamAssembler`, коды ошибок | только kotlinx |
| `application/` | `ChatService` (чаты, черновики, единственный активный запуск), `PermissionBroker` + `RuleMatcher`, `AttachmentService`, `WorkspaceService`, `PromptBuilder` | domain, security, storage |
| `provider/` | `AdapterProvider` (транспорт, по экземпляру на `ProviderKind`: `CLAUDE`, `CODEX`), `EventMapper` (протокол → домен), `ProcessSupervisor`, `AdapterInstaller` | domain |
| `security/` | `Redactor`, `Sanitizer`, `PathSafety` | — |
| `storage/` | `Database` (SQLite, миграции), `SettingsStore` (`settings.json`) | domain |
| `ui/` | Swing: `MainPanel`, `ConversationPanel`, представления, диалоги, безопасный Markdown | application |
| `burp/` | Корень композиции, вкладка, контекстное меню, выгрузка | Montoya + всё остальное |

Код domain и application никогда не импортирует Swing или Montoya. `ChatService` получает провайдеров
в виде словаря по id и запускает каждый чат на провайдере, сохранённом в `chats.provider` (`claude-code`
или `codex`). UI никогда не видит JSON адаптера (о нём знает только `EventMapper`). Ручное DI выполняется
в `BurpAiExtension.initialize`.

## Контракт провайдера

```kotlin
interface AiProvider {
    suspend fun checkAvailability(): ProviderStatus      // --version, статус входа, node, адаптер; без вызова модели
    suspend fun listModels(): List<ModelOption>          // алиасы + закреплённые версии; без промпта
    fun events(request: AiRequest): Flow<AiEvent>         // один запуск; холодный flow, один процесс адаптера
    suspend fun decidePermission(runId: String, requestId: String, decision: PermissionDecision)
    suspend fun cancel(runId: String)
    fun shutdown()
}
```

`AiEvent`: `SessionStarted`, `TextDelta`, `AssistantText` (итоговый текст по id сообщения — для
дедупликации), `ToolStarted`, `PermissionRequested`, `PermissionResolved`, `ToolResult`, `Status`,
`Completed`, `Failed`, `Cancelled`, `Unknown` (игнорируется). Сохраняемые id: runId, chatId, sessionId,
requestId, toolUseId, parentToolUseId, agentId.

## Провайдеры

| | Claude Code | Codex |
|---|---|---|
| Адаптер | `adapter/adapter.mjs` | `adapter/codex-adapter.mjs` |
| Работает с | `@anthropic-ai/claude-agent-sdk` → `claude` | `codex app-server` (JSON-RPC по stdio), без npm-зависимостей |
| Id сессии | id сессии CLI (`resume`) | id треда (`thread/resume`) |
| Одобрения | хук `PreToolUse` на каждый инструмент + `canUseTool` | запросы сервера `item/commandExecution/requestApproval`, `item/fileChange/requestApproval`, `item/permissions/requestApproval`, `mcpServer/elicitation/request`; остальные запросы сервера отклоняются |
| Политика | `permissionMode: default`, Ask-only `tools: []` | `approvalPolicy: untrusted`, `sandbox: read-only`; в Ask-only каждый запрос отклоняется |
| Модели | SDK `supportedModels()` | `model/list` (+ `default` = config.toml) |
| Проверка | `claude --version`, `claude auth status` | `codex --version`, `codex login status` |

Оба адаптера говорят с Burp по одному протоколу, поэтому `AdapterProvider` и `EventMapper` общие.
`ProviderKind` хранит различия агентов: имя CLI, скрипт адаптера, минимальную версию, ключи настроек.

Отображение элементов Codex: `item/agentMessage/delta` → `text_delta`; `item/started` → `tool_started`
(`commandExecution` → `shell`, `fileChange` → `apply_patch`, `mcpToolCall` → `mcp__server__tool`);
`item/completed` → `assistant_text` / `tool_result`; `turn/completed` → `completed` / `failed` /
`cancelled`. Stop отправляет `turn/interrupt`. Конфигурация треда отключает веб-поиск, MCP-серверы из
`config.toml` (каждый по имени: переопределения сливаются с файлом) и, если это не разрешено в *Settings → Trusted config → Codex*,
хуки, плагины и apps; developer instructions содержат те же правила о недоверенных данных,
что и системный промпт Claude.

## Протокол адаптера (v1, JSON Lines)

Burp → адаптер: `start {runId, prompt, options}`, `permission_response {runId, requestId, decision}`,
`cancel {runId}`, `shutdown`, `probe`, `models {options}` → `{type:"models", models:[{value, displayName, resolvedModel}]}`
(Claude: SDK `supportedModels()` с промптом, который ничего не выдаёт; Codex: `model/list`; запросов к
модели нет).
Адаптер → Burp: `ready`, `session`, `text_delta`, `assistant_text`, `tool_started`, `permission_request`,
`permission_resolved`, `tool_result`, `status`, `completed`, `failed`, `cancelled`, `idle`, `fatal`.
stdout несёт только кадры протокола; диагностика идёт в stderr (ограничена, дословно не логируется).
Промпт передаётся в кадре `start` через stdin — никогда через argv. Адаптер запускается через
`ProcessBuilder([node, adapter.mjs | codex-adapter.mjs])` без shell; адаптер Codex запускает
`codex app-server` через `spawn` (argv, без shell).

## Жизненный цикл запуска

`IDLE → STARTING → RUNNING ↔ WAITING_PERMISSION → COMPLETED | FAILED | CANCELLING → CANCELLED`.
Глобально идёт один запуск. События привязаны к чату запуска; переключение чатов в UI не меняет
владельца; индикатор на верхней панели показывает ожидающие одобрения любого чата.

Stop: состояние → CANCELLING, брокер аннулирует карточки запуска, адаптер получает `cancel` (отклоняет
ожидающие запросы, прерывает SDK / отправляет Codex `turn/interrupt`); если адаптер не завершился за 5 с,
супервизор завершает его и его потомков (сначала мягко, затем принудительно). Тайм-аут генерации и
тайм-аут разрешения — отдельные настройки. Выгрузка: остановка, завершение всех своих процессов, сброс
правил сессии, закрытие БД.

Текст ассистента делится на сегменты вокруг карточек инструментов, чтобы сохранить порядок в ленте.
Обновления стриминга объединяются (80 мс) и применяются в EDT; автопрокрутка — только если лента уже внизу.

## Структура хранилища

```
~/.ondersec-burpai/            (0700)
  settings.json                  (0600, атомарная запись)
  history.db                     (SQLite WAL, каскад FK; не зашифрована)
  adapter/                       adapter.mjs, codex-adapter.mjs, package*.json (+ node_modules после подтверждённого npm ci)
  workspaces/<chat-uuid>/        cwd CLI для чата
    attachments/ scripts/ artifacts/ reports/
```

Таблицы: chats (включая `provider` и `cli_session_id` = сессия Claude или тред Codex), messages (роли
USER/ASSISTANT/TOOL/SYSTEM; содержимое TOOL = очищенный JSON карточки), attachments, tool_events,
permission_decisions, permission_rules (только постоянные), settings (черновики), schema_version. При
старте сообщения в состоянии STREAMING/SENT становятся INTERRUPTED, а незавершённые события инструментов —
CANCELLED; одобрения никогда не восстанавливаются.
