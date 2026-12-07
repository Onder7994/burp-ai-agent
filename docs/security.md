# Security model

**English** · [Русский](ru/security.md)

The policy below is written for Claude Code, where every tool call can be gated. Codex differs; see
[Codex](#codex) for what is and is not gated there.

## Permission policy

- **Availability ≠ permission.** Every tool call — Read/Grep/Glob, Write/Edit, Bash, WebFetch, MCP tools,
  `Agent` (subagents) and tools inside subagents, `ToolSearch`, unknown future tools — produces a
  permission card in Burp before it runs. There is no allow-list of tool or program names.
- **Allow once** answers exactly one `requestId`. The adapter additionally binds it to the `toolUseID`
  and the canonical SHA-256 of the input; a later identical call asks again.
- **Session rule** (explicit dialog, narrowest option preselected): exact input, path under a directory
  (normalized, traversal-proof), command prefix (refused if the command contains `; & | \` $( ${ < >`
  or newlines), or "any input" (labelled broad). Scoped to the chat, optional expiry, revocable in
  *Permissions*; revocation applies to the next call.
- **Persistent rules** need a second confirmation; persistent *allow* for "any input" is refused.
- **Deny** beats allow. CLI/organization deny rules are evaluated by the CLI and cannot be overridden
  from Burp (a hook `allow` does not skip them).
- **Fail closed:** permission timeout, Stop, transport loss, adapter crash, hook failure
  (`onFailure: 'block'`), and an unanswerable (id-less) request all deny. Late or duplicate answers are
  ignored. Nothing is auto-allowed from model text; descriptions shown on cards are informational.
- **Never used:** `bypassPermissions`, `--dangerously-skip-permissions`, `acceptEdits`, `auto` mode.
  `permissionMode` is set to `default` explicitly. Background tasks are disabled so nothing escapes
  the run.
- **Ask-only mode** (`tools: []`) runs with no tools at all. It is not the same as the "Ask" policy.

### What an approval does not cover

Approving `Bash` approves the shown command line, not each system call, file or network access of the
program it starts. A chat's working directory is **not** a sandbox. The optional CLI sandbox setting
(bubblewrap on Linux) is reported as *requested* — its effective scope is the CLI's. Burp's target scope
does **not** restrict external programs or MCP servers; cards only show whether URLs in the arguments
are in Burp scope.

## Codex

Codex (`codex app-server`) has no per-tool hook; it asks the client only when its approval policy and
sandbox require it. The adapter therefore pins the strictest settings that still let it work:

- Threads (new and resumed) use `approvalPolicy: "untrusted"` and `sandbox: "read-only"`. Codex then
  asks before every shell command that is not on its built-in list of known-safe read-only commands,
  before every file change (`apply_patch`) and before every sandbox escalation (`request_permissions`).
  Each such request becomes a normal permission card with the same Allow once / rules / Deny flow.
- **Not gated:** Codex's known-safe read-only commands (`ls`, `cat`, `grep`, …) run without a card,
  inside the read-only sandbox (no writes, no network). Reading files is therefore not approved
  per call as with Claude.
- Shell commands arrive as `<shell> -lc '<cmd>'`; the card and the rules use the inner command (only the
  exact single-quoted form is unwrapped), so a prefix rule cannot become "any command of this shell".
- Decisions are always one-time (`accept` / `decline`, permissions with scope `turn`). The adapter never
  answers `acceptForSession`, execpolicy or network amendments: standing grants live only in Burp rules.
- Server requests the adapter does not know (dynamic tools, user-input questions, token refresh,
  attestation, legacy v1 approvals) are answered with a JSON-RPC error, which Codex treats as a refusal.
- Fail closed as for Claude: timeout, Stop (`turn/interrupt`), transport loss and adapter exit decline.
- Web search is disabled (`web_search: "disabled"`) because it cannot be gated. MCP servers from
  `~/.codex/config.toml` are disabled by name while *strict MCP* is on; trusted MCP servers from the
  selected config file are passed as `mcp_servers`. Codex merges overrides into `config.toml` key by key,
  so a trusted server whose name also exists in `config.toml` replaces it: the `config.toml` entry is
  disabled and the trusted one is added as `<name>-trusted` (tools `mcp__<name>-trusted__…`), so it never
  inherits that entry's transport or `tools.*.approval_mode`. With *strict MCP* off, the other
  `config.toml` servers load as configured, including any `approval_mode = "approve"` (no card in Burp). Hooks, plugins and apps are off unless *Load hooks, plugins and apps from
  ~/.codex/config.toml* is enabled (separate from Claude's *user* setting source). `~/.codex/AGENTS.md` and model/profile settings always apply.
- **Ask-only** keeps the same policy and the adapter declines every approval request without asking;
  Codex's known-safe reads still run. `never`, `danger-full-access` and `workspace-write` are never used.
- `codex app-server` is experimental upstream; the adapter was verified against Codex CLI 0.170.0.

## Configuration trust

Defaults: `settingSources: []`, `strictMcpConfig: true`, no plugins, skills off. User/project/local
settings (which can contain hooks with side effects not controlled by this UI), an MCP config file and
plugin directories are loaded only when the user selects them in *Settings → Trusted config*, which has
separate sections for settings shared by both agents, Claude Code only and Codex only. Analysed
files and workspaces are never used as configuration. The extension never edits Claude's or Codex's
global config (Codex overrides are passed per thread).

## Data handling

- Nothing is sent before **Send**. Context-menu actions only fill the chat draft.
- First send shows a data-transfer warning; sends with attachments show metadata, scope, redaction
  status and a content preview first.
- HTTP snapshots are copied when the user acts; Burp's messages are never modified. Out-of-scope HTTP is
  blocked by default.
- Masking (best effort): `Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie`, API-key/token
  headers, and configurable query/form/JSON keys. Secrets inside JS bundles or other files are **not**
  guaranteed to be found. Local files are copied as-is (marked "not redacted").
- Only prepared copies are stored unless "keep unredacted originals" is enabled.
- Content-Encoding gzip/deflate is decoded with a size cap (decompression bomb guard); binary bodies are
  stored as `.bin` and never inlined as text. HTML is saved as `.html.txt` and never rendered.
- The prompt separates `<user_request>` from attachment references marked as untrusted data, and small
  attachments are inlined within limits (64 KiB/part, 256 KiB total, 10 attachments). Larger files are
  passed by path; the agent reads parts after approval. **Prompt injection is mitigated, not solved.**
  Whatever the agent reads is sent to the provider by the CLI.
- Rendering: Markdown with raw HTML escaped; images and links become inert text; nothing is fetched or
  opened. No embedded browser.
- Storage: SQLite is **not encrypted**; files are created 0600/0700 where POSIX permits. History can be
  turned off (in-memory DB) — this does not disable Claude Code's (`~/.claude/`) or Codex's
  (`~/.codex/`) own session history. Deleting a chat
  does not delete CLI history, backups or provider-side data.
- Logs/diagnostics contain no prompts, HTTP bodies, tokens or raw stderr. The decision log stores masked,
  truncated arguments. No telemetry.
- Paths handled by the extension itself are normalized and checked against traversal and symlink
  escape; writes are atomic and bounded by file/workspace quotas.

## Out of scope

The extension does not scan or exploit targets on its own, does not intercept traffic, and does not run
analysed JavaScript. Use it only on systems you are authorized to test.
