package com.ondersec.burpai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import com.ondersec.burpai.application.AttachmentService
import com.ondersec.burpai.application.ChatService
import com.ondersec.burpai.application.WorkspaceService
import com.ondersec.burpai.domain.AiEvent
import com.ondersec.burpai.domain.AiProvider
import com.ondersec.burpai.domain.ModelOption
import com.ondersec.burpai.domain.ModelCatalog
import com.ondersec.burpai.domain.AiRequest
import com.ondersec.burpai.domain.ChatMode
import com.ondersec.burpai.domain.DecisionKind
import com.ondersec.burpai.domain.DecisionSource
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.domain.MessageStatus
import com.ondersec.burpai.domain.PermissionDecision
import com.ondersec.burpai.domain.ProviderStatus
import com.ondersec.burpai.domain.Role
import com.ondersec.burpai.domain.RunState
import com.ondersec.burpai.provider.AdapterProvider
import com.ondersec.burpai.provider.ProcessSupervisor
import com.ondersec.burpai.provider.ProviderKind
import com.ondersec.burpai.storage.Database
import com.ondersec.burpai.storage.Settings
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Drives the real adapter/adapter.mjs over JSONL with a fake SDK module (no network, no subscription).
 * Proves at the adapter boundary: no tool runs before a decision, Deny does not run it, Allow once is not
 * inherited, Stop while waiting denies, timeouts deny, malformed transport fails closed.
 */
class AdapterIntegrationTest {
    private val node = ProcessSupervisor.locate("", "node", System.getenv("PATH") ?: "")
    private val adapterDir = Path.of(System.getProperty("adapter.dir"))
    private val fixtures = Path.of(System.getProperty("fixtures.dir"))
    private val markers: Path = Files.createTempDirectory("markers")
    private val cwd: Path = Files.createTempDirectory("cwd")

    private fun provider(scenario: String, settings: Settings = Settings(), dir: Path = adapterDir) = AdapterProvider(
        { settings.copy(cliPath = "/bin/true", nodePath = node!!, adapterDir = dir.toString()) }, Files.createTempDirectory("home"),
        extraEnv = mapOf("BURP_CLAUDE_ADAPTER_FAKE_SDK" to fixtures.resolve("fake-sdk.mjs").toString(), "FAKE_SCENARIO" to scenario, "FAKE_MARKER_DIR" to markers.toString()),
    )

    private fun request(resume: String? = null, mode: ChatMode = ChatMode.AGENT) = AiRequest("run-" + UUID.randomUUID(), "chat-1", "hello <b>", cwd.toString(), "haiku", resume, mode)

    /** Collects events, answering permission requests with [answer] (null = do not answer). */
    private fun run(p: AdapterProvider, r: AiRequest, answer: (AiEvent.PermissionRequested) -> DecisionKind?): List<AiEvent> = runBlocking {
        withTimeout(30_000) {
            val events = mutableListOf<AiEvent>()
            p.events(r).collect { ev ->
                events += ev
                if (ev is AiEvent.PermissionRequested) {
                    val toolId = ev.request.toolUseId
                    assertFalse(Files.exists(markers.resolve("executed-$toolId")), "tool $toolId ran before the decision")
                    answer(ev)?.let { k -> launch { p.decidePermission(r.runId, ev.request.requestId, PermissionDecision(k, DecisionSource.USER_ONCE)) } }
                }
            }
            events
        }
    }

    private fun requireNode() = assumeTrue(node != null, "node not on PATH")

    @Test
    fun `streaming text, session id and safe options`() {
        requireNode()
        val ev = run(provider("text"), request()) { null }
        assertEquals("sess-text", (ev.first { it is AiEvent.SessionStarted } as AiEvent.SessionStarted).sessionId)
        assertEquals(listOf("Hel", "lo"), ev.filterIsInstance<AiEvent.TextDelta>().map { it.text })
        assertEquals("Hello", ev.filterIsInstance<AiEvent.AssistantText>().single().text)
        assertTrue(ev.last() is AiEvent.Completed)
        // The prompt went through stdin into the SDK, not argv; safe options were set.
        assertEquals("\"hello <b>\"", Files.readString(markers.resolve("prompt.txt")))
        val opts = Files.readString(markers.resolve("options.json"))
        assertTrue(opts.contains("\"permissionMode\":\"default\""))
        assertTrue(opts.contains("\"settingSources\":[]"))
        assertTrue(opts.contains("\"strictMcpConfig\":true"))
        assertTrue(opts.contains("\"pathToClaudeCodeExecutable\":\"/bin/true\""))
        assertTrue(opts.contains("\"BG\":\"1\""), "background tasks disabled")
        assertFalse(opts.contains("bypassPermissions"))
    }

    @Test
    fun `resume passes the explicit session id and ask-only disables tools`() {
        requireNode()
        val ev = run(provider("text"), request(resume = "prev-session", mode = ChatMode.ASK_ONLY)) { null }
        assertEquals("prev-session", (ev.first { it is AiEvent.SessionStarted } as AiEvent.SessionStarted).sessionId)
        val opts = Files.readString(markers.resolve("options.json"))
        assertTrue(opts.contains("\"resume\":\"prev-session\"") && opts.contains("\"tools\":[]"))
    }

    @Test
    fun `allow once runs exactly that call, identical next call asks again`() {
        requireNode()
        val asked = mutableListOf<String>()
        val ev = run(provider("tool"), request()) { asked += it.request.toolUseId!!; DecisionKind.ALLOW }
        // canUseTool for the already-approved identical input did not create a second prompt for t1.
        assertEquals(listOf("t1", "t2"), asked)
        assertTrue(Files.exists(markers.resolve("executed-t1")) && Files.exists(markers.resolve("executed-t2")))
        assertTrue(ev.last() is AiEvent.Completed)
    }

    @Test
    fun `deny does not execute`() {
        requireNode()
        val ev = run(provider("tool"), request()) { DecisionKind.DENY }
        assertFalse(Files.exists(markers.resolve("executed-t1")))
        assertFalse(Files.exists(markers.resolve("executed-t2")))
        assertEquals(2, ev.filterIsInstance<AiEvent.PermissionResolved>().count { !it.allowed })
    }

    @Test
    fun `changed input after approval asks again`() {
        requireNode()
        val asked = mutableListOf<String>()
        run(provider("canuse_changed"), request()) { asked += it.request.source; if (it.request.source == "hook") DecisionKind.ALLOW else DecisionKind.DENY }
        assertEquals(listOf("hook", "canUseTool"), asked)
        assertFalse(Files.exists(markers.resolve("executed-t1")))
    }

    @Test
    fun `unknown future tool gets a normal permission request`() {
        requireNode()
        val ev = run(provider("unknown_tool"), request()) { DecisionKind.DENY }
        assertEquals("FutureTool", ev.filterIsInstance<AiEvent.PermissionRequested>().single().request.toolName)
        assertEquals("parent-1", ev.filterIsInstance<AiEvent.ToolStarted>().single().parentToolUseId)
    }

    @Test
    fun `concurrent permission requests are correlated`() {
        requireNode()
        run(provider("concurrent"), request()) { if (it.request.toolUseId == "t1") DecisionKind.DENY else DecisionKind.ALLOW }
        assertFalse(Files.exists(markers.resolve("executed-t1")))
        assertTrue(Files.exists(markers.resolve("executed-t2")))
    }

    @Test
    fun `stop while waiting for permission cancels, denies and ends processes`() {
        requireNode()
        val p = provider("hang")
        val r = request()
        val ev = runBlocking {
            withTimeout(30_000) {
                val out = mutableListOf<AiEvent>()
                p.events(r).collect { e -> out += e; if (e is AiEvent.PermissionRequested) launch { p.cancel(r.runId) } }
                out
            }
        }
        assertTrue(ev.last() is AiEvent.Cancelled, "got ${ev.last()}")
        assertFalse(Files.exists(markers.resolve("executed-t1")))
        Thread.sleep(500)
        assertEquals(0, p.liveProcesses())
    }

    @Test
    fun `permission timeout denies`() {
        requireNode()
        val ev = run(provider("hang", Settings(permissionTimeoutSec = 1)), request()) { null }
        assertEquals("timeout", ev.filterIsInstance<AiEvent.PermissionResolved>().single().reason)
        assertFalse(Files.exists(markers.resolve("executed-t1")))
    }

    @Test
    fun `provider errors are typed`() {
        requireNode()
        val ev = run(provider("network"), request()) { null }
        assertEquals(ErrorCode.NETWORK, (ev.last() as AiEvent.Failed).code)
    }

    @Test
    fun `malformed adapter output and lost transport fail closed`() {
        requireNode()
        val dir = Files.createTempDirectory("badadapter")
        Files.copy(fixtures.resolve("garbage-adapter.mjs"), dir.resolve("adapter.mjs"))
        val ev = run(provider("text", dir = dir), request()) { null }
        assertTrue(ev.any { it is AiEvent.Status && it.code == ErrorCode.MALFORMED_OUTPUT.name })
        assertFalse(ev.any { it is AiEvent.TextDelta }, "frames of another run are never applied")
        val last = ev.last() as AiEvent.Failed
        assertEquals(ErrorCode.TRANSPORT_LOST, last.code)
        assertFalse(last.message.contains("xxxx"), "stderr content is not surfaced")
    }

    @Test
    fun `model list comes from the SDK without a prompt, errors are typed`() {
        requireNode()
        val models = runBlocking { provider("models").listModels() }
        assertEquals(listOf("default", "opus", "sonnet", "claude-opus-4-7"), models.map { it.value })
        assertFalse(Files.exists(markers.resolve("prompt.txt")), "no prompt may be sent")
        val opus = ModelCatalog.families(models).first { it.name == "opus" }
        assertEquals(listOf("opus", "claude-opus-4-7"), opus.versions.map { it.value })
        val e = kotlin.test.assertFailsWith<IllegalStateException> { runBlocking { provider("models_error").listModels() } }
        assertTrue(e.message!!.startsWith("NETWORK"), e.message)
    }

    @Test
    fun `an old CLI first on PATH is skipped for a compatible one`() {
        fun fakeCli(version: String): Path = Files.createTempDirectory("cli").also { d ->
            d.resolve("claude").toFile().apply { writeText("#!/bin/sh\necho '$version (Claude Code)'\n"); setExecutable(true) }
        }
        val old = fakeCli("2.1.222"); val new = fakeCli("2.1.336")
        val p = AdapterProvider({ Settings(extraPath = "$old${java.io.File.pathSeparator}$new") }, Files.createTempDirectory("h"))
        val st = runBlocking { p.checkAvailability() }
        assertEquals(new.resolve("claude").toString(), st.cliPath)
        assertEquals("2.1.336", st.cliVersion)
        assertEquals(st.cliPath, p.locateCli())
        assertFalse(st.problems.any { it.first == ErrorCode.CLI_INCOMPATIBLE })
    }

    @Test
    fun `missing adapter is reported, not crashed`() {
        val p = AdapterProvider({ Settings(cliPath = "/bin/true", nodePath = node ?: "/bin/true", adapterDir = "/nonexistent") }, Files.createTempDirectory("h"))
        val ev = runBlocking { p.events(request()).toList() }
        assertEquals(ErrorCode.ADAPTER_NOT_INSTALLED, (ev.single() as AiEvent.Failed).code)
    }
}

/**
 * Drives the real adapter/codex-adapter.mjs over JSONL with a fake `codex app-server` (no network, no subscription).
 * Proves: commands and file changes run only after an Allow in Burp, Deny/timeout/Stop decline, unsupported server
 * requests are refused, user config.toml MCP servers are disabled, errors are typed.
 */
class CodexAdapterIntegrationTest {
    private val node = ProcessSupervisor.locate("", "node", System.getenv("PATH") ?: "")
    private val adapterDir = Path.of(System.getProperty("adapter.dir"))
    private val fixtures = Path.of(System.getProperty("fixtures.dir"))
    private val markers: Path = Files.createTempDirectory("markers")
    private val cwd: Path = Files.createTempDirectory("cwd")

    private fun provider(scenario: String, settings: Settings = Settings()) = AdapterProvider(
        { settings.copy(codexCliPath = "/bin/true", nodePath = node!!, adapterDir = adapterDir.toString()) }, Files.createTempDirectory("home"), ProviderKind.CODEX,
        extraEnv = mapOf("BURP_CODEX_ADAPTER_FAKE_SERVER" to fixtures.resolve("fake-codex-server.mjs").toString(), "FAKE_SCENARIO" to scenario, "FAKE_MARKER_DIR" to markers.toString()),
    )

    private fun request(resume: String? = null, mode: ChatMode = ChatMode.AGENT) = AiRequest("run-" + UUID.randomUUID(), "chat-1", "hello <b>", cwd.toString(), "default", resume, mode)

    private fun run(p: AdapterProvider, r: AiRequest, answer: (AiEvent.PermissionRequested) -> DecisionKind?): List<AiEvent> = runBlocking {
        withTimeout(30_000) {
            val events = mutableListOf<AiEvent>()
            p.events(r).collect { ev ->
                events += ev
                if (ev is AiEvent.PermissionRequested) {
                    assertFalse(Files.exists(markers.resolve("executed-${ev.request.toolUseId}")), "tool ran before the decision")
                    answer(ev)?.let { k -> launch { p.decidePermission(r.runId, ev.request.requestId, PermissionDecision(k, DecisionSource.USER_ONCE)) } }
                }
            }
            events
        }
    }

    private fun requireNode() = assumeTrue(node != null, "node not on PATH")
    private fun options() = Files.readString(markers.resolve("options.json"))

    @Test
    fun `streaming text, thread id and safe thread options`() {
        requireNode()
        val ev = run(provider("text"), request()) { null }
        assertEquals("thread-text", (ev.first { it is AiEvent.SessionStarted } as AiEvent.SessionStarted).sessionId)
        assertEquals(listOf("Hel", "lo"), ev.filterIsInstance<AiEvent.TextDelta>().map { it.text })
        assertEquals("Hello", ev.filterIsInstance<AiEvent.AssistantText>().single().text)
        assertEquals("thread-text", (ev.last() as AiEvent.Completed).sessionId)
        assertTrue(Files.readString(markers.resolve("prompt.txt")).contains("hello <b>"), "prompt went through stdin")
        val o = options()
        assertTrue(o.contains("\"approvalPolicy\":\"untrusted\"") && o.contains("\"sandbox\":\"read-only\""), o)
        assertTrue(o.contains("\"model\":null"), "default model = Codex config")
        assertTrue(o.contains("\"burp\":{\"enabled\":false}"), "config.toml MCP servers disabled")
        assertTrue(o.contains("\"web_search\":\"disabled\"") && o.contains("\"hooks\":false"), o)
        // Claude's "user" setting source does not switch on Codex's user config.
        run(provider("text", Settings(settingSources = listOf("user"))), request()) { null }
        assertTrue(options().contains("\"hooks\":false"))
        run(provider("text", Settings(codexUserConfig = true)), request()) { null }
        assertFalse(options().contains("\"features\""))
        assertFalse(o.contains("danger-full-access") || o.contains("\"never\""))
    }

    @Test
    fun `trusted MCP server with a config toml name does not merge into it`() {
        requireNode()
        // config.toml (fake config/read) has a stdio "burp"; the trusted file defines an http "burp".
        val mcp = Files.createTempFile("mcp", ".json").also { Files.writeString(it, """{"mcpServers":{"burp":{"type":"http","url":"http://127.0.0.1:9876/mcp"},"other":{"command":"x"}}}""") }
        run(provider("text", Settings(strictMcpConfig = false, mcpConfigPath = mcp.toString())), request()) { null }
        val o = options()
        assertTrue(o.contains("\"burp\":{\"enabled\":false}"), o)
        assertTrue(o.contains("\"burp-trusted\":{\"url\":\"http://127.0.0.1:9876/mcp\",\"enabled\":true}"), o)
        assertTrue(o.contains("\"other\":{\"command\":\"x\""), o)
    }

    @Test
    fun `resume uses the thread id, missing thread is typed, ask-only never asks`() {
        requireNode()
        val ev = run(provider("tool"), request(resume = "prev-thread", mode = ChatMode.ASK_ONLY)) { error("ask-only must not ask") }
        assertEquals("prev-thread", (ev.first { it is AiEvent.SessionStarted } as AiEvent.SessionStarted).sessionId)
        assertTrue(options().contains("\"method\":\"thread/resume\"") && options().contains("\"approvalPolicy\":\"untrusted\""))
        assertFalse(Files.exists(markers.resolve("executed-c1")))
        val missing = run(provider("text"), request(resume = "missing")) { null }
        assertEquals(ErrorCode.SESSION_NOT_FOUND, (missing.last() as AiEvent.Failed).code)
    }

    @Test
    fun `allow once runs exactly that command, identical next command asks again`() {
        requireNode()
        val asked = mutableListOf<AiEvent.PermissionRequested>()
        val ev = run(provider("tool"), request()) { asked += it; DecisionKind.ALLOW }
        assertEquals(listOf("c1", "c2"), asked.map { it.request.toolUseId })
        // The shell wrapper is unwrapped so Burp rules see the real command.
        assertEquals("shell", asked[0].request.toolName)
        assertEquals("echo hi", (asked[0].request.input as kotlinx.serialization.json.JsonObject)["command"]!!.toString().trim('"'))
        assertTrue(Files.exists(markers.resolve("executed-c1")) && Files.exists(markers.resolve("executed-c2")))
        assertEquals(listOf("c1", "c2"), ev.filterIsInstance<AiEvent.ToolResult>().map { it.toolUseId })
        assertTrue(ev.last() is AiEvent.Completed)
    }

    @Test
    fun `deny does not execute commands or file changes`() {
        requireNode()
        val ev = run(provider("tool"), request()) { DecisionKind.DENY }
        assertFalse(Files.exists(markers.resolve("executed-c1")) || Files.exists(markers.resolve("executed-c2")))
        assertTrue(ev.filterIsInstance<AiEvent.ToolResult>().all { it.isError })
        val files = run(provider("file"), request()) { DecisionKind.DENY }
        assertEquals("/w/reports/r.md", RuleMatcherPath(files.filterIsInstance<AiEvent.PermissionRequested>().single()))
        assertFalse(Files.exists(markers.resolve("executed-f1")))
    }

    private fun RuleMatcherPath(e: AiEvent.PermissionRequested) = com.ondersec.burpai.application.RuleMatcher.targetPath(e.request.input)

    @Test
    fun `unsupported server requests are refused`() {
        requireNode()
        val ev = run(provider("unsupported"), request()) { DecisionKind.ALLOW }
        assertFalse(Files.exists(markers.resolve("executed-d1")))
        assertTrue(ev.none { it is AiEvent.PermissionRequested })
    }

    @Test
    fun `stop while waiting for approval cancels, declines and ends processes`() {
        requireNode()
        val p = provider("hang")
        val r = request()
        val ev = runBlocking {
            withTimeout(30_000) {
                val out = mutableListOf<AiEvent>()
                p.events(r).collect { e -> out += e; if (e is AiEvent.PermissionRequested) launch { p.cancel(r.runId) } }
                out
            }
        }
        assertTrue(ev.last() is AiEvent.Cancelled, "got ${ev.last()}")
        assertFalse(Files.exists(markers.resolve("executed-c1")))
        Thread.sleep(1500)
        assertEquals(0, p.liveProcesses())
    }

    @Test
    fun `approval timeout declines`() {
        requireNode()
        val ev = run(provider("hang", Settings(permissionTimeoutSec = 1)), request()) { null }
        assertEquals("timeout", ev.filterIsInstance<AiEvent.PermissionResolved>().single().reason)
        assertFalse(Files.exists(markers.resolve("executed-c1")))
    }

    @Test
    fun `usage limit is typed`() {
        requireNode()
        assertEquals(ErrorCode.RATE_LIMIT, (run(provider("limit"), request()) { null }.last() as AiEvent.Failed).code)
    }

    @Test
    fun `model list comes from model list without a turn`() {
        requireNode()
        val models = runBlocking { provider("models").listModels() }
        assertEquals(listOf("default", "gpt-x"), models.map { it.value })
        assertFalse(Files.exists(markers.resolve("prompt.txt")))
    }

    @Test
    fun `codex CLI version and login are checked`() {
        val dir = Files.createTempDirectory("codexcli")
        dir.resolve("codex").toFile().apply {
            writeText("#!/bin/sh\nif [ \"$1\" = login ]; then echo 'Not logged in' >&2; exit 1; fi\necho 'codex-cli 0.171.2'\n"); setExecutable(true)
        }
        val p = AdapterProvider({ Settings(extraPath = dir.toString(), adapterDir = adapterDir.toString()) }, Files.createTempDirectory("h"), ProviderKind.CODEX)
        val st = runBlocking { p.checkAvailability() }
        assertEquals(dir.resolve("codex").toString(), st.cliPath)
        assertEquals("0.171.2", st.cliVersion)
        assertEquals(false, st.loggedIn)
        assertTrue(st.problems.any { it.first == ErrorCode.AUTH_REQUIRED })
        assertTrue(st.adapterInstalled, "codex adapter needs no npm install")
    }
}

/** ChatService with a scripted provider: session resume per chat, no mixing, partial text, recovery. */
class ChatServiceTest {
    private class Scripted : AiProvider {
        val requests = mutableListOf<AiRequest>()
        var script: (AiRequest) -> List<AiEvent> = { r -> listOf(AiEvent.SessionStarted(r.runId, "s-${r.chatId.take(4)}", null, null, emptyList(), emptyList(), emptyList()), AiEvent.TextDelta(r.runId, "m", null, "Hi"), AiEvent.AssistantText(r.runId, "m", null, "Hi"), AiEvent.Completed(r.runId, "s-${r.chatId.take(4)}", 0.0, 1)) }
        val decisions = mutableListOf<Pair<String, PermissionDecision>>()
        override suspend fun checkAvailability(): ProviderStatus = throw UnsupportedOperationException()
        override suspend fun listModels(): List<ModelOption> = emptyList()
        var flowScript: ((AiRequest) -> Flow<AiEvent>)? = null
        override fun events(request: AiRequest): Flow<AiEvent> = flowScript?.let { f -> requests += request; f(request) } ?: flow { requests += request; script(request).forEach { emit(it) } }
        override suspend fun decidePermission(runId: String, requestId: String, decision: PermissionDecision) { decisions += requestId to decision }
        override suspend fun cancel(runId: String) {}
        override fun shutdown() {}
    }

    private val root = Files.createTempDirectory("ws")
    private val dbFile = Files.createTempDirectory("db").resolve("h.db")
    private val settings = Settings()

    private fun service(db: Database, p: AiProvider): ChatService {
        val ws = WorkspaceService({ root }, { settings.maxWorkspaceBytes }, { id -> db.chat(id)?.workspace?.let { Path.of(it) } })
        return ChatService(db, mapOf("claude-code" to p), ws, AttachmentService({ settings }, ws), { settings })
    }

    private fun awaitIdle(s: ChatService) { val t = System.currentTimeMillis(); while (s.runState != RunState.IDLE && System.currentTimeMillis() - t < 5000) Thread.sleep(20) }

    @Test
    fun `each chat resumes its own CLI session and history survives restart`() {
        val p = Scripted()
        Database.open(dbFile).use { db ->
            val s = service(db, p)
            val a = s.createChat(); val b = s.createChat()
            s.setDraftText(a.id, "first"); s.send(a.id); awaitIdle(s)
            s.setDraftText(b.id, "other"); s.send(b.id); awaitIdle(s)
            s.setDraftText(a.id, "follow-up"); s.send(a.id); awaitIdle(s)
            assertEquals(listOf(null, null, "s-${a.id.take(4)}"), p.requests.map { it.resumeSessionId })
            assertEquals(a.workspace, p.requests[2].cwd, "stable cwd per chat")
            assertEquals(listOf("first", "Hi", "follow-up", "Hi"), s.messages(a.id).map { it.content })
            assertEquals("first", s.chat(a.id)?.title, "local auto title")
        }
        Database.open(dbFile).use { db ->
            val s = service(db, p)
            assertEquals(2, s.chats().size)
            assertTrue(s.chats().all { it.cliSessionId != null })
        }
    }

    @Test
    fun `permission waits for the user and the decision reaches the provider`() {
        val p = Scripted()
        Database.open(null).use { db ->
            val s = service(db, p)
            val c = s.createChat()
            val gate = java.util.concurrent.CountDownLatch(1)
            p.flowScript = { r ->
                flow {
                    val pr = req("Bash", """{"command":"id"}""", chat = c.id, id = "q1", run = r.runId)
                    emit(AiEvent.SessionStarted(r.runId, "s", null, null, emptyList(), emptyList(), emptyList()))
                    emit(AiEvent.ToolStarted(r.runId, "tu-q1", "Bash", pr.input, null))
                    emit(AiEvent.PermissionRequested(r.runId, pr))
                    gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    emit(AiEvent.PermissionResolved(r.runId, "q1", "tu-q1", false, "user"))
                    emit(AiEvent.Completed(r.runId, "s", null, 1))
                }
            }
            s.setDraftText(c.id, "go")
            Thread { s.send(c.id) }.start()
            val t = System.currentTimeMillis()
            while (s.broker.pending().isEmpty() && System.currentTimeMillis() - t < 5000) Thread.sleep(10)
            assertEquals(RunState.WAITING_PERMISSION, s.runState)
            s.decide("q1", DecisionKind.DENY)
            val t2 = System.currentTimeMillis()
            while (p.decisions.isEmpty() && System.currentTimeMillis() - t2 < 5000) Thread.sleep(10)
            gate.countDown()
            awaitIdle(s)
            assertEquals(DecisionKind.DENY, p.decisions.single().second.kind)
            val card = s.messages(c.id).single { it.role == Role.TOOL }
            assertTrue(card.content.contains("\"DENIED\""))
            assertEquals("DENY", db.decisions().single().decision)
        }
    }

    @Test
    fun `each chat runs on its own agent, switching agent drops the old session`() {
        val claude = Scripted(); val codex = Scripted()
        Database.open(null).use { db ->
            val ws = WorkspaceService({ root }, { settings.maxWorkspaceBytes }, { id -> db.chat(id)?.workspace?.let { Path.of(it) } })
            val s = ChatService(db, mapOf("claude-code" to claude, "codex" to codex), ws, AttachmentService({ settings }, ws), { settings })
            val a = s.createChat(provider = "codex", model = "default")
            s.setDraftText(a.id, "x"); s.send(a.id); awaitIdle(s)
            assertEquals(1, codex.requests.size); assertEquals(0, claude.requests.size)
            assertEquals("default", codex.requests.single().model)
            assertTrue(s.chat(a.id)!!.cliSessionId != null)
            s.setChatProvider(a.id, "claude-code", "sonnet")
            assertEquals(Triple("claude-code", null, "sonnet"), s.chat(a.id)!!.let { Triple(it.provider, it.cliSessionId, it.model) })
            s.setDraftText(a.id, "y"); s.send(a.id); awaitIdle(s)
            assertEquals(null, claude.requests.single().resumeSessionId)
        }
    }

    @Test
    fun `failure keeps partial text and records a typed error`() {
        val p = Scripted()
        p.script = { r -> listOf(AiEvent.TextDelta(r.runId, "m", null, "partial"), AiEvent.Failed(r.runId, ErrorCode.RATE_LIMIT, "limit")) }
        Database.open(null).use { db ->
            val s = service(db, p)
            val c = s.createChat()
            s.setDraftText(c.id, "x"); s.send(c.id); awaitIdle(s)
            val msgs = s.messages(c.id)
            assertEquals(MessageStatus.FAILED, msgs.single { it.role == Role.ASSISTANT }.status)
            assertEquals("partial", msgs.single { it.role == Role.ASSISTANT }.content)
            assertTrue(msgs.single { it.role == Role.SYSTEM }.content.contains("RATE_LIMIT"))
            assertEquals(1, p.requests.size, "no automatic retry")
        }
    }
}
