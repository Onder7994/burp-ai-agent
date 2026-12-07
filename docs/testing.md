# Testing

**English** · [Русский](ru/testing.md)

## Automated (`./gradlew clean test`) — no network, no subscription

Requires a JDK ≥ 21 and `node` on `PATH` for the adapter integration tests (they are skipped, not
failed, without Node).

| Suite | Covers |
|---|---|
| `RunStateMachineTest` | lifecycle, cancel from WAITING_PERMISSION, late events rejected |
| `StreamAssemblerTest` | delta/final dedup, multi-block messages, subagent text excluded |
| `EventMapperTest` | frame mapping, malformed/foreign/unknown frames, id-less permission request, bounded line reader, version check |
| `RedactorTest` | headers, query, form, JSON, custom fields |
| `PathSafetyTest` | traversal, absolute paths, symlink escape, safe names, atomic 0600 writes |
| `RuleMatcherTest` | shell operators never match prefixes, path normalization, exact input, chat scope, expiry, unknown tools |
| `PromptBuilderTest` | request/attachment separation, wrapper cannot be closed by content |
| `PermissionBrokerTest` | correlation, duplicates, stale answers, allow-once not inherited, concurrent requests, session/persistent rules, deny wins, expiry, revocation, cancel/timeout/transport voiding |
| `DatabaseTest` | migration, CRUD, restart, cascade delete, INTERRUPTED recovery, history-off (memory) |
| `AttachmentServiceTest` | scope block, redaction, Burp bytes untouched, gzip + bomb cap, binary handling, large JS passed by path with original unchanged, file/workspace quotas, preview/export safety |
| `AdapterIntegrationTest` | **real `adapter/adapter.mjs`** + `fixtures/fake-sdk.mjs`: streaming, safe SDK options, resume, Ask-only, tool never runs before a decision, Deny does not run, allow-once not inherited, changed input re-asks, unknown tool card, concurrent requests, Stop while waiting (no execution, no live processes), permission timeout, typed errors, model list (no prompt sent; error typed), old CLI first on PATH skipped for a compatible one, garbage adapter output + stderr flood + lost transport, missing adapter |
| `CodexAdapterIntegrationTest` | **real `adapter/codex-adapter.mjs`** + `fixtures/fake-codex-server.mjs` (fake `codex app-server`): streaming, thread id, safe thread options (`untrusted`, `read-only`, web search/hooks off, config.toml MCP servers disabled), resume and missing thread typed, Ask-only never asks, command/file change never runs before a decision, Deny does not run, allow-once not inherited, shell wrapper unwrapped for rules, unsupported server requests refused, Stop while waiting (no execution, no live processes), approval timeout, usage limit typed, model list without a turn, `codex --version` / `login status` check |
| `ModelCatalogTest` | model families: alias "latest" first, pinned versions grouped, unknown stored id kept selectable |
| `ChatServiceTest` | per-chat agent routing and agent switch dropping the old session, per-chat session resume and cwd, no mixing between chats, restart, UI decision reaching the provider, decision log, partial text on failure, no auto-retry |

The fake SDK and the fake Codex server "execute" a tool by writing a marker file only after the hook (and, when consulted,
`canUseTool`, or the Codex approval answer) allowed it; tests assert the marker is absent whenever a permission request arrives.
Mock tests do not prove CLI behaviour; run the manual checks below against a real CLI before a release.

## UI check without Burp (no model requests)

`./gradlew runDev -Pmain=com.ondersec.burpai.UiHarnessKt -Pargs=/tmp/ui.png` opens the real
`MainPanel` with sample history and writes a screenshot (Markdown table, code block + Copy, escaped
HTML, inert links/images, tool cards, draft attachment chip, workspace tree).

## Manual checks in Burp

1. `./gradlew clean test shadowJar` → `build/libs/burp-ai-agent-<version>.jar`.
2. Extensions → Add → Java → the JAR. Expect a "AI" tab, no errors in the extension output.
3. Settings → Diagnostics → Check CLI (both agents); Install adapter (confirm the shown `npm ci`) if
   needed for Claude Code.
4. Proxy History and Repeater: multi-select → right click → AI → each item; verify the draft, scope
   block for out-of-scope items, preview, masking.
5. Send a harmless prompt; approve/deny a Read; create and revoke a session rule; Stop while a card waits.
   Repeat with a Codex chat: ask it to write a file in `reports/` (an `apply_patch` card) and to run a
   command that is not read-only (a `shell` card); deny one, allow the other; Stop while a card waits.
   Switch a chat's agent and confirm the next message starts a new session.
6. Switch chats during a run: the pending indicator stays; events stay in their chat.
7. Restart Burp: history restored, unfinished runs marked interrupted, no approvals resumed.
8. Unload the extension: no `node`/`claude`/`codex` processes left (`pgrep -af 'adapter.mjs|codex app-server'`).
9. Theme switch (light/dark) and font scaling.
