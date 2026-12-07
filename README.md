# Burp AI Agent

**English** · [Русский](README.ru.md)

A Burp Suite extension that is a graphical client for AI agent CLIs. Two agents are supported, selectable
per chat:

- **Claude Code** (`claude`) through the official Claude Agent SDK;
- **Codex** (`codex`) through `codex app-server`.

Attach Proxy / Repeater messages or local files to a chat, talk to the agent, and approve its tool
actions in Burp before they run. No own model, orchestrator, scanner or cloud backend.

## Requirements

| Component | Version tested | Notes |
|---|---|---|
| Burp Suite (Pro/Community) | Montoya API 2026.7 (compile) | Java 21+ runtime (Burp's bundled JRE) |
| Node.js | 22.13 | ≥ 18; runs both adapters |
| Claude Code CLI *(for Claude chats)* | 2.1.335 | minimum accepted 2.1.259; must be logged in (`claude`) |
| `@anthropic-ai/claude-agent-sdk` *(for Claude chats)* | 0.3.335 (pinned) | installed into the adapter folder with your confirmation |
| Codex CLI *(for Codex chats)* | 0.170.0 | minimum accepted 0.170.0; must be logged in (`codex login`); no npm install needed |
| OS | Linux (primary) | Windows/macOS best effort, not tested |

You need only the CLI of the agent you use.

## Download

Prebuilt JARs are attached to [GitHub Releases](../../releases) together with a `SHA256SUMS` file.

## Build from source

```bash
./gradlew clean test shadowJar
# → build/libs/burp-ai-agent-<version>.jar  (Montoya not bundled; adapter sources embedded)
```

## Install

1. Burp → Extensions → Installed → Add → Extension type **Java** → select the JAR. An **AI** tab appears.
2. AI → **Settings** → *Diagnostics* → **Check CLI** (checks both agents). If Burp was started from a
   desktop launcher its `PATH` may not contain `claude`/`codex`/`node`: set their paths on the
   *Provider* tab (e.g. `~/.local/bin/claude`, `~/.nvm/versions/node/<v>/bin/codex`,
   `~/.nvm/versions/node/<v>/bin/node`). *Agent for new chats* picks the default agent.
3. **Claude Code only:** **Install adapter…** shows and, after your confirmation, runs in
   `~/.ondersec-burpai/adapter`: `npm ci --omit=optional --ignore-scripts --no-audit --no-fund`
   (downloads the pinned Agent SDK, ~70 MB). Manual alternative: run the same command yourself in that
   folder, or point *Adapter dir* to a checkout of this repo's `adapter/` after `npm ci --omit=optional`
   there. The SDK is not bundled in the JAR because its license does not allow redistribution by us.
   The Codex adapter (`codex-adapter.mjs`) has no dependencies and is ready after the JAR is loaded.

## Authorization

The extension uses each CLI's **existing login** (verified with a claude.ai subscription for Claude Code
and a ChatGPT login for Codex). It does not read, copy or store tokens and does not need an API key.
`Check CLI` runs only `claude --version` + `claude auth status` and `codex --version` +
`codex login status` — no model request. If a CLI is not logged in you get `AUTH_REQUIRED`; run `claude`
or `codex login` in a terminal. Usage counts against your Claude / ChatGPT plan limits as normal.

## Use

- **Chats** (left): new, search, sort, rename, delete (workspace deletion asked separately).
- **Agent** (top bar): *Claude Code* or *Codex* for the shown chat. A new chat uses *Agent for new
  chats* from Settings. Switching the agent of a chat starts a new agent session: earlier messages stay
  visible in Burp but are not sent to the new agent.
- **Context menu** in Proxy History, Repeater, Logger and other HTTP views (multi-select supported):
  *AI → Attach request + response to current chat / Attach to new chat / Attach request only /
  Attach response only / Attach response body as file / Analyze with custom prompt*. These only fill
  the draft; nothing is sent until **Send**. Out-of-scope items are blocked until you add them to
  Burp's target scope (or disable the requirement in Settings).
- **Attach file…** copies a local file into the chat workspace. Large files are passed to the agent by
  path; it reads the parts it needs.
- **Model** + **Version**: for Claude, the model family (opus, sonnet, haiku, fable, …) and either
  *latest* (an alias that follows the newest version) or a pinned version (e.g. `claude-opus-4-7`). For
  Codex, *default* (the model from `~/.codex/config.toml`) or a model from the CLI's list. The list comes
  from the CLI after a successful *Check CLI* (no prompt is sent, nothing billed). Stored per chat.
  **Mode**: *Agent* (tools behind the permission policy) or *Ask-only* (Claude: no tools at all;
  Codex: every approval request is declined automatically, see *Limitations*).
- **Permission cards** show tool name, real (masked) arguments, cwd, subagent/MCP provenance and Burp
  scope of URLs: **Allow once**, **Session rule…** (narrow rule, optional expiry), **Deny**. A top-bar
  indicator shows pending approvals from any chat. **Permissions** lists/revokes rules and adds deny rules.
  Codex tools appear as `shell` (command with the `bash -lc '…'` wrapper removed), `apply_patch`
  (file changes, with `path` for a single file), `request_permissions` (sandbox escalation) and
  `mcp__<server>` (MCP approvals).
- **Stop** cancels the run including a waiting approval; **Retry** re-sends the last message (warns
  about duplicate side effects).
- **Workspace / Tools** (right): file tree of `attachments/ scripts/ artifacts/ reports/`, text preview,
  export of a selected file, and the permission decision log.

Tip (Claude Code): it loads some tool schemas lazily through `ToolSearch`; that call also asks for
permission. Denying it hides the deferred tool (e.g. Grep) from the agent. A session rule
"ToolSearch — any input" is reasonable if you are comfortable with it (it only loads tool definitions).

## Permissions (summary — details in [docs/security.md](docs/security.md))

- **Claude Code:** every tool call asks by default, including reads, MCP tools and subagents.
- **Codex:** Codex has no per-tool hook. Threads run with approval policy `untrusted` and a `read-only`
  sandbox, so every shell command except Codex's own list of known-safe read-only commands (`ls`, `cat`,
  `grep`, …, run inside the read-only sandbox), every file change and every sandbox escalation asks in
  Burp. Web search is disabled; hooks, plugins, apps and the MCP servers from `~/.codex/config.toml` are
  off unless you trust them in *Settings → Trusted config* (section *Codex* for hooks/plugins/apps,
  *strict MCP* in *Both agents* for MCP servers).

For both: Allow once is bound to the exact call. Session rules are explicit and narrow; persistent rules
need a second confirmation. Deny wins; CLI/organization deny rules cannot be overridden. Timeouts, Stop,
adapter loss → deny. `bypassPermissions`, Codex's `never` approval policy and `danger-full-access` are
never used. Approving a command approves the shown command, not everything the started program does;
the chat folder is not a sandbox. Burp scope does not restrict external programs.

## Data

`~/.ondersec-burpai/`: `settings.json`, `history.db` (SQLite, **not encrypted**; history can be
turned off), `adapter/`, `workspaces/<chat>/`. Only prepared (masked, best effort) copies of HTTP data
are stored unless you opt in to originals. Everything the agent reads is sent to the model provider
(Anthropic or OpenAI) by the CLI. Claude Code keeps its own session history under `~/.claude/`, Codex
under `~/.codex/`, independently of this extension.

## Limitations

- One active generation at a time.
- Masking cannot find every secret; prompt injection from analysed content is mitigated, not solved.
- Command approvals cover the command line, not inner operations; network/file containment needs the
  optional CLI sandbox (Claude) / Codex's sandbox, or OS policy.
- Codex runs its known-safe read-only commands without asking (inside its read-only sandbox); in
  Ask-only mode every Codex approval request is declined automatically, but those reads still run. `~/.codex/AGENTS.md` and the model/profile settings of
  `config.toml` always apply.
- User/project hooks and plugins are off by default; when enabled their side effects are outside this UI.
- Background tasks are disabled (Claude) so subagents run inside the run's lifecycle.
- Approvals are not resumed after a Burp restart; interrupted runs are marked as such.
- `codex app-server` is marked experimental by OpenAI; a newer Codex may change its protocol.
- Windows/macOS not tested. Manual in-Burp checks are listed in [docs/testing.md](docs/testing.md).

## Documentation

[Architecture](docs/architecture.md) · [Security model](docs/security.md) · [Testing](docs/testing.md)

In Russian: [README](README.ru.md) · [Архитектура](docs/ru/architecture.md) ·
[Модель безопасности](docs/ru/security.md) · [Тестирование](docs/ru/testing.md)

## Disclaimer

Use only against systems you are authorized to test.
