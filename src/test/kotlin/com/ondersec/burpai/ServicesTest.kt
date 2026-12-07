package com.ondersec.burpai

import kotlinx.coroutines.runBlocking
import com.ondersec.burpai.application.AttachmentService
import com.ondersec.burpai.application.HttpPart
import com.ondersec.burpai.application.HttpSnapshot
import com.ondersec.burpai.application.PermissionBroker
import com.ondersec.burpai.application.WorkspaceService
import com.ondersec.burpai.domain.AgentException
import com.ondersec.burpai.domain.Chat
import com.ondersec.burpai.domain.DecisionKind
import com.ondersec.burpai.domain.DecisionSource
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.domain.MatcherKind
import com.ondersec.burpai.domain.Message
import com.ondersec.burpai.domain.MessageStatus
import com.ondersec.burpai.domain.PermissionDecision
import com.ondersec.burpai.domain.PermissionRequest
import com.ondersec.burpai.domain.Role
import com.ondersec.burpai.domain.RuleScope
import com.ondersec.burpai.storage.Database
import com.ondersec.burpai.storage.Settings
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PermissionBrokerTest {
    private class MemRules : PermissionBroker.RuleStore {
        val rules = mutableListOf<com.ondersec.burpai.domain.PermissionRule>()
        override fun loadRules() = rules.toList()
        override fun saveRule(rule: com.ondersec.burpai.domain.PermissionRule) { rules += rule }
        override fun deleteRule(id: String) { rules.removeIf { it.id == id } }
    }

    private val sent = mutableListOf<Pair<PermissionRequest, PermissionDecision>>()
    private var now = 1000L
    private val store = MemRules()
    private val broker = PermissionBroker(store, { r, d -> sent += r to d }, { now })

    @Test
    fun `default is ask, decision is correlated and single-use`() = runBlocking {
        assertNull(broker.onRequest(req("Read", """{"file_path":"/ws/a"}""", id = "a")))
        assertNull(broker.onRequest(req("Read", """{"file_path":"/ws/a"}""", id = "a")), "duplicate frame ignored")
        assertEquals(1, broker.pending().size)
        assertTrue(broker.decide("a", DecisionKind.ALLOW))
        assertFalse(broker.decide("a", DecisionKind.DENY), "second answer ignored")
        assertFalse(broker.decide("stale-or-unknown", DecisionKind.ALLOW))
        assertEquals(listOf("a" to DecisionKind.ALLOW), sent.map { it.first.requestId to it.second.kind })
        // Allow once is not inherited by an identical later call.
        assertNull(broker.onRequest(req("Read", """{"file_path":"/ws/a"}""", id = "b")))
        assertEquals(1, broker.pending().size)
    }

    @Test
    fun `concurrent requests are answered independently`() = runBlocking {
        broker.onRequest(req("Read", """{"file_path":"a"}""", id = "1"))
        broker.onRequest(req("Bash", """{"command":"id"}""", id = "2"))
        broker.decide("2", DecisionKind.DENY)
        broker.decide("1", DecisionKind.ALLOW)
        assertEquals(mapOf("2" to DecisionKind.DENY, "1" to DecisionKind.ALLOW), sent.associate { it.first.requestId to it.second.kind })
        assertEquals(DecisionSource.USER_DENY, sent.first().second.source)
    }

    @Test
    fun `session rule auto-answers future and waiting requests, revocation is immediate`() = runBlocking {
        broker.onRequest(req("Bash", """{"command":"git status"}""", id = "1"))
        broker.onRequest(req("Bash", """{"command":"git log"}""", id = "2"))
        broker.decide("1", DecisionKind.ALLOW, PermissionBroker.RuleDraft(RuleScope.SESSION, MatcherKind.COMMAND_PREFIX, "git", null))
        assertEquals(DecisionSource.SESSION_RULE, sent.single { it.first.requestId == "2" }.second.source)
        val auto = broker.onRequest(req("Bash", """{"command":"git diff"}""", id = "3"))
        assertEquals(DecisionKind.ALLOW, auto?.kind)
        assertNull(broker.onRequest(req("Bash", """{"command":"git diff; rm -rf x"}""", id = "4")), "operators never match a prefix rule")
        assertNull(broker.onRequest(req("Bash", """{"command":"git diff"}""", chat = "chat-2", id = "5")), "session rules are per chat")
        broker.revokeRule(broker.rules().single().id)
        assertNull(broker.onRequest(req("Bash", """{"command":"git diff"}""", id = "6")))
    }

    @Test
    fun `deny wins, expiry, persistent rules and broad persistent allow refused`() = runBlocking {
        broker.addRule(rule("Bash", MatcherKind.ANY_INPUT, null, DecisionKind.ALLOW, expires = 5000))
        broker.addRule(rule("Bash", MatcherKind.COMMAND_PREFIX, "curl", DecisionKind.DENY))
        assertEquals(DecisionKind.DENY, broker.onRequest(req("Bash", """{"command":"curl x"}""", id = "1"))?.kind)
        assertEquals(DecisionKind.ALLOW, broker.onRequest(req("Bash", """{"command":"ls"}""", id = "2"))?.kind)
        now = 6000
        assertNull(broker.onRequest(req("Bash", """{"command":"ls"}""", id = "3")), "expired rule no longer applies")
        assertFailsWith<IllegalArgumentException> { broker.addRule(rule("Bash", MatcherKind.ANY_INPUT, null, scope = RuleScope.PERSISTENT, chat = null)) }
        broker.addRule(rule("WebFetch", MatcherKind.ANY_INPUT, null, DecisionKind.DENY, scope = RuleScope.PERSISTENT, chat = null))
        assertEquals(DecisionSource.PERSISTENT_RULE, broker.onRequest(req("WebFetch", """{"url":"http://x"}""", id = "4"))?.source)
    }

    @Test
    fun `cancel, timeout and transport loss void waiting cards`() = runBlocking {
        broker.onRequest(req("Bash", """{"command":"id"}""", id = "1", run = "r1"))
        broker.onRequest(req("Bash", """{"command":"id"}""", id = "2", run = "r1"))
        broker.onResolvedRemotely("2", false, "timeout")
        broker.dropRun("r1", DecisionSource.CANCELLED)
        assertTrue(broker.pending().isEmpty())
        assertFalse(broker.decide("1", DecisionKind.ALLOW), "late click after Stop is ignored")
        assertTrue(sent.isEmpty(), "nothing is auto-allowed")
    }
}

class DatabaseTest {
    private fun chat(id: String) = Chat(id, "t", "claude-code", null, "sonnet", "/ws/$id", 1, 1)

    @Test
    fun `migration, CRUD, restart, cascade and interrupted recovery`() {
        val file = Files.createTempDirectory("db").resolve("history.db")
        Database.open(file).use { db ->
            assertEquals(Database.SCHEMA_VERSION, db.schemaVersion())
            db.insertChat(chat("c1"))
            db.updateChat(chat("c1").copy(cliSessionId = "sess", title = "Renamed"))
            db.upsertMessage(Message("m1", "c1", Role.USER, "hello", MessageStatus.SENT, "run", 1))
            db.upsertMessage(Message("m2", "c1", Role.ASSISTANT, "partial", MessageStatus.STREAMING, "run", 2))
            db.insertAttachment("a1", "m1", "{}", "attachments/x", "h")
            db.upsertToolEvent("c1", "run", "t1", null, "Bash", "WAITING_PERMISSION", null)
            db.logDecision("c1", "run", "req", "Bash", "ALLOW", "USER_ONCE", null, "ls")
        }
        Database.open(file).use { db ->
            assertEquals("sess", db.chat("c1")?.cliSessionId)
            db.markInterrupted()
            assertEquals(listOf(MessageStatus.INTERRUPTED, MessageStatus.INTERRUPTED), db.messages("c1").map { it.status })
            assertEquals("CANCELLED", db.toolEventStatus("run", "t1"))
            assertEquals("partial", db.messages("c1")[1].content, "partial text kept")
            assertEquals(1, db.chats("hello").size, "search finds message text")
            assertEquals(0, db.chats("100%_").size)
            db.deleteChat("c1")
            assertTrue(db.messages("c1").isEmpty())
            assertTrue(db.attachmentsFor("m1").isEmpty())
            assertTrue(db.decisions().isEmpty(), "cascade removes the chat's decision log")
        }
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun `history off keeps data in memory only and persistent rules round-trip`() {
        Database.open(null).use { db ->
            db.insertChat(chat("c1"))
            assertNotNull(db.chat("c1"))
            val r = rule("Read", MatcherKind.PATH_PREFIX, "/a b", DecisionKind.DENY, chat = null, scope = RuleScope.PERSISTENT)
            db.saveRule(r)
            assertEquals(listOf(r), db.loadRules())
            db.deleteRule(r.id)
            assertTrue(db.loadRules().isEmpty())
        }
    }
}

class AttachmentServiceTest {
    private val root: Path = Files.createTempDirectory("wsroot")
    private var settings = Settings()
    private val ws = WorkspaceService({ root }, { settings.maxWorkspaceBytes })
    private val svc = AttachmentService({ settings }, ws)
    private val chatId = "11111111-2222-3333-4444-555555555555"

    private fun http(body: ByteArray, headers: String = "Content-Type: application/json") =
        ("HTTP/1.1 200 OK\r\n$headers\r\nSet-Cookie: sid=SECRET\r\n\r\n").toByteArray(Charsets.ISO_8859_1) + body

    private fun snap(inScope: Boolean = true, resp: ByteArray? = http("""{"token":"T0K","ok":1}""".toByteArray())) = HttpSnapshot(
        "Proxy", "https://app.test/api/v1/data.json?x=1", "GET", 200,
        "GET /api/v1/data.json?x=1 HTTP/1.1\r\nHost: app.test\r\nAuthorization: Bearer ABC\r\n\r\n".toByteArray(), resp, inScope,
    )

    @Test
    fun `out of scope is blocked until scope is configured`() {
        val e = assertFailsWith<AgentException> { svc.attachHttp(chatId, snap(inScope = false), HttpPart.BOTH) }
        assertEquals(ErrorCode.PERMISSION_DENIED, e.code)
        settings = settings.copy(requireBurpScope = false)
        assertEquals(false, svc.attachHttp(chatId, snap(inScope = false), HttpPart.BOTH).inScope)
    }

    @Test
    fun `pair is redacted, stored as prepared copy, burp bytes untouched`() {
        val s = snap()
        val before = s.request.copyOf()
        val m = svc.attachHttp(chatId, s, HttpPart.BOTH)
        val text = Files.readString(root.resolve(chatId).resolve(m.relativePath))
        assertFalse(text.contains("ABC") || text.contains("SECRET") || text.contains("T0K"))
        assertTrue(text.contains("===== RESPONSE =====") && text.contains("\"ok\":1"))
        assertTrue(m.redacted && m.redactions >= 3)
        assertContentEquals(before, s.request)
        assertEquals(64, m.sha256.length)
        assertNotNull(svc.inlineText(chatId, m, 256 * 1024))
        assertFalse(Files.exists(root.resolve(chatId).resolve("attachments/originals")), "originals not kept by default")
    }

    @Test
    fun `gzip body decoded with cap, binary not presented as text`() {
        val gz = ByteArrayOutputStream().also { GZIPOutputStream(it).use { g -> g.write("var a=1;".toByteArray()) } }.toByteArray()
        val m = svc.attachHttp(chatId, snap(resp = http(gz, "Content-Type: application/javascript\r\nContent-Encoding: gzip")), HttpPart.RESPONSE_BODY)
        assertTrue(m.relativePath.endsWith(".js"))
        assertEquals("var a=1;", Files.readString(root.resolve(chatId).resolve(m.relativePath)))
        settings = settings.copy(maxDecompressedBytes = 4)
        assertEquals(ErrorCode.WORKSPACE_LIMIT, assertFailsWith<AgentException> { svc.attachHttp(chatId, snap(resp = http(gz, "Content-Encoding: gzip")), HttpPart.RESPONSE_BODY) }.code)
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0, 0, 1)
        val b = svc.attachHttp(chatId, snap(resp = http(png, "Content-Type: image/png")), HttpPart.RESPONSE_BODY)
        assertTrue(b.binary)
        assertNull(svc.inlineText(chatId, b, 1 shl 20))
    }

    @Test
    fun `large local js becomes a referenced artifact and the original is unchanged`() {
        val src = Files.createTempFile("app.bundle", ".js")
        val content = buildString { repeat(20_000) { append("function f$it(){return 'https://api.test/v$it'};\n") } }
        Files.writeString(src, content)
        val m = svc.attachLocalFile(chatId, src)
        assertTrue(m.size > 64 * 1024)
        assertNull(svc.inlineText(chatId, m, 256 * 1024), "too large to inline: passed by path")
        assertEquals(content, Files.readString(src))
        assertEquals(content, Files.readString(root.resolve(chatId).resolve(m.relativePath)))
        assertFalse(m.binary)
        settings = settings.copy(maxFileBytes = 1024)
        assertEquals(ErrorCode.WORKSPACE_LIMIT, assertFailsWith<AgentException> { svc.attachLocalFile(chatId, src) }.code)
        settings = Settings(maxWorkspaceBytes = 1000)
        assertEquals(ErrorCode.WORKSPACE_LIMIT, assertFailsWith<AgentException> { svc.attachLocalFile(chatId, src) }.code)
    }

    @Test
    fun `workspace preview refuses binary and traversal, export copies`() {
        val dir = ws.dirFor(chatId)
        Files.write(dir.resolve("artifacts/x.bin"), byteArrayOf(0, 1, 2))
        Files.writeString(dir.resolve("reports/r.md"), "# report")
        assertTrue(ws.preview(chatId, "artifacts/x.bin").startsWith("[binary"))
        assertEquals("# report", ws.preview(chatId, "reports/r.md"))
        assertFailsWith<IllegalArgumentException> { ws.preview(chatId, "../../etc/passwd") }
        val out = Files.createTempFile("exp", ".md")
        ws.export(chatId, "reports/r.md", out)
        assertEquals("# report", Files.readString(out))
        assertTrue(ws.tree(chatId).any { it.relativePath == "reports/r.md" })
    }
}
