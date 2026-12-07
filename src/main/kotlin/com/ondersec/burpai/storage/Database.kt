package com.ondersec.burpai.storage

import com.ondersec.burpai.application.PermissionBroker
import com.ondersec.burpai.domain.AgentException
import com.ondersec.burpai.domain.Chat
import com.ondersec.burpai.domain.DecisionKind
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.domain.MatcherKind
import com.ondersec.burpai.domain.Message
import com.ondersec.burpai.domain.MessageStatus
import com.ondersec.burpai.domain.PermissionRule
import com.ondersec.burpai.domain.Role
import com.ondersec.burpai.domain.RuleScope
import com.ondersec.burpai.security.PathSafety
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * SQLite storage (WAL, foreign keys, transactional migrations). Not encrypted.
 * With history disabled the same schema lives in memory and disappears on unload.
 */
class Database private constructor(private val conn: Connection) : PermissionBroker.RuleStore, AutoCloseable {

    companion object {
        const val SCHEMA_VERSION = 1

        fun open(file: Path?): Database {
            // The shaded driver is not visible to DriverManager's service loader under Burp's class loader.
            Class.forName("org.sqlite.JDBC")
            val url = if (file == null) "jdbc:sqlite::memory:" else {
                PathSafety.createPrivateDirs(file.parent)
                "jdbc:sqlite:${file.toAbsolutePath()}"
            }
            val conn = try {
                DriverManager.getConnection(url)
            } catch (e: Exception) {
                throw AgentException(ErrorCode.STORAGE_ERROR, "Cannot open history database: ${e.message}")
            }
            file?.let { PathSafety.restrictFile(it) }
            conn.createStatement().use { st ->
                if (file != null) st.execute("PRAGMA journal_mode=WAL")
                st.execute("PRAGMA foreign_keys=ON")
                st.execute("PRAGMA busy_timeout=5000")
            }
            return Database(conn).also { it.migrate() }
        }

        private val MIGRATIONS: List<List<String>> = listOf(
            listOf(
                """CREATE TABLE chats(id TEXT PRIMARY KEY, title TEXT NOT NULL, provider TEXT NOT NULL, cli_session_id TEXT,
                   model TEXT NOT NULL, workspace TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
                """CREATE TABLE messages(id TEXT PRIMARY KEY, chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
                   role TEXT NOT NULL, content TEXT NOT NULL, status TEXT NOT NULL, run_id TEXT, created_at INTEGER NOT NULL)""",
                "CREATE INDEX messages_chat ON messages(chat_id, created_at)",
                """CREATE TABLE attachments(id TEXT PRIMARY KEY, message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                   metadata_json TEXT NOT NULL, relative_path TEXT NOT NULL, hash TEXT NOT NULL)""",
                """CREATE TABLE tool_events(id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
                   run_id TEXT NOT NULL, tool_use_id TEXT, parent_id TEXT, name TEXT NOT NULL, status TEXT NOT NULL, sanitized_summary TEXT)""",
                """CREATE TABLE permission_decisions(id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id TEXT REFERENCES chats(id) ON DELETE CASCADE,
                   run_id TEXT NOT NULL, request_id TEXT NOT NULL, tool_name TEXT NOT NULL, decision TEXT NOT NULL, source TEXT NOT NULL,
                   rule_id TEXT, sanitized_summary TEXT, created_at INTEGER NOT NULL)""",
                """CREATE TABLE permission_rules(id TEXT PRIMARY KEY, scope TEXT NOT NULL, matcher TEXT NOT NULL, decision TEXT NOT NULL,
                   expires_at INTEGER, created_at INTEGER NOT NULL)""",
                "CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT)",
                "CREATE TABLE schema_version(version INTEGER NOT NULL)",
            ),
        )
    }

    @Synchronized
    fun schemaVersion(): Int = conn.createStatement().use { st ->
        val exists = st.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='schema_version'").use { it.next(); it.getInt(1) > 0 }
        if (!exists) 0 else st.executeQuery("SELECT coalesce(max(version),0) FROM schema_version").use { it.next(); it.getInt(1) }
    }

    @Synchronized
    private fun migrate() {
        val current = schemaVersion()
        for (v in current until MIGRATIONS.size) tx {
            conn.createStatement().use { st ->
                MIGRATIONS[v].forEach(st::execute)
                st.execute("DELETE FROM schema_version")
                st.execute("INSERT INTO schema_version(version) VALUES (${v + 1})")
            }
        }
    }

    private fun <T> tx(block: () -> T): T {
        conn.autoCommit = false
        try {
            val r = block()
            conn.commit()
            return r
        } catch (e: Exception) {
            conn.rollback()
            throw AgentException(ErrorCode.STORAGE_ERROR, "Database error: ${e.message}")
        } finally {
            conn.autoCommit = true
        }
    }

    private fun exec(sql: String, vararg args: Any?): Int = conn.prepareStatement(sql).use { ps ->
        args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
        ps.executeUpdate()
    }

    private fun <T> query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> = conn.prepareStatement(sql).use { ps ->
        args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
        ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
    }

    // ---- recovery ----

    /** After a crash: runs that were in flight are marked INTERRUPTED; their approvals are not resumed. */
    @Synchronized
    fun markInterrupted(): Int = exec(
        "UPDATE messages SET status=? WHERE status IN (?,?)",
        MessageStatus.INTERRUPTED.name, MessageStatus.STREAMING.name, MessageStatus.SENT.name,
    ) + exec("UPDATE tool_events SET status='CANCELLED' WHERE status IN ('REQUESTED','WAITING_PERMISSION','RUNNING')")

    // ---- chats ----

    @Synchronized
    fun insertChat(c: Chat) {
        exec(
            "INSERT INTO chats(id,title,provider,cli_session_id,model,workspace,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?)",
            c.id, c.title, c.provider, c.cliSessionId, c.model, c.workspace, c.createdAt, c.updatedAt,
        )
    }

    @Synchronized
    fun updateChat(c: Chat) {
        exec(
            "UPDATE chats SET title=?, provider=?, cli_session_id=?, model=?, updated_at=? WHERE id=?",
            c.title, c.provider, c.cliSessionId, c.model, c.updatedAt, c.id,
        )
    }

    @Synchronized
    fun deleteChat(id: String) = tx { exec("DELETE FROM chats WHERE id=?", id) }

    @Synchronized
    fun chat(id: String): Chat? = query("SELECT * FROM chats WHERE id=?", id, map = ::chatOf).firstOrNull()

    @Synchronized
    fun chats(search: String? = null): List<Chat> =
        if (search.isNullOrBlank()) query("SELECT * FROM chats ORDER BY updated_at DESC", map = ::chatOf)
        else query(
            """SELECT * FROM chats c WHERE c.title LIKE ? ESCAPE '\' OR EXISTS
               (SELECT 1 FROM messages m WHERE m.chat_id=c.id AND m.role IN ('USER','ASSISTANT') AND m.content LIKE ? ESCAPE '\')
               ORDER BY updated_at DESC""",
            like(search), like(search), map = ::chatOf,
        )

    private fun like(s: String) = "%" + s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    private fun chatOf(rs: ResultSet) = Chat(
        rs.getString("id"), rs.getString("title"), rs.getString("provider"), rs.getString("cli_session_id"),
        rs.getString("model"), rs.getString("workspace"), rs.getLong("created_at"), rs.getLong("updated_at"),
    )

    // ---- messages ----

    @Synchronized
    fun upsertMessage(m: Message) {
        exec(
            """INSERT INTO messages(id,chat_id,role,content,status,run_id,created_at) VALUES (?,?,?,?,?,?,?)
               ON CONFLICT(id) DO UPDATE SET content=excluded.content, status=excluded.status""",
            m.id, m.chatId, m.role.name, m.content, m.status.name, m.runId, m.createdAt,
        )
    }

    @Synchronized
    fun messages(chatId: String): List<Message> = query("SELECT * FROM messages WHERE chat_id=? ORDER BY created_at, rowid", chatId) { rs ->
        Message(
            rs.getString("id"), rs.getString("chat_id"), Role.valueOf(rs.getString("role")), rs.getString("content"),
            MessageStatus.valueOf(rs.getString("status")), rs.getString("run_id"), rs.getLong("created_at"),
        )
    }

    @Synchronized
    fun insertAttachment(id: String, messageId: String, metadataJson: String, relativePath: String, hash: String) {
        exec("INSERT INTO attachments(id,message_id,metadata_json,relative_path,hash) VALUES (?,?,?,?,?)", id, messageId, metadataJson, relativePath, hash)
    }

    @Synchronized
    fun attachmentsFor(messageId: String): List<String> = query("SELECT metadata_json FROM attachments WHERE message_id=?", messageId) { it.getString(1) }

    // ---- tool events & decisions ----

    @Synchronized
    fun upsertToolEvent(chatId: String, runId: String, toolUseId: String, parentId: String?, name: String, status: String, summary: String?) {
        val updated = exec("UPDATE tool_events SET status=?, sanitized_summary=coalesce(?, sanitized_summary) WHERE run_id=? AND tool_use_id=?", status, summary, runId, toolUseId)
        if (updated == 0) exec(
            "INSERT INTO tool_events(chat_id,run_id,tool_use_id,parent_id,name,status,sanitized_summary) VALUES (?,?,?,?,?,?,?)",
            chatId, runId, toolUseId, parentId, name, status, summary,
        )
    }

    @Synchronized
    fun toolEventStatus(runId: String, toolUseId: String): String? =
        query("SELECT status FROM tool_events WHERE run_id=? AND tool_use_id=?", runId, toolUseId) { it.getString(1) }.firstOrNull()

    @Synchronized
    fun logDecision(chatId: String?, runId: String, requestId: String, toolName: String, decision: String, source: String, ruleId: String?, summary: String?) {
        exec(
            "INSERT INTO permission_decisions(chat_id,run_id,request_id,tool_name,decision,source,rule_id,sanitized_summary,created_at) VALUES (?,?,?,?,?,?,?,?,?)",
            chatId, runId, requestId, toolName, decision, source, ruleId, summary, System.currentTimeMillis(),
        )
    }

    data class DecisionRow(val createdAt: Long, val runId: String, val requestId: String, val toolName: String, val decision: String, val source: String, val ruleId: String?, val summary: String?)

    @Synchronized
    fun decisions(limit: Int = 500): List<DecisionRow> = query("SELECT * FROM permission_decisions ORDER BY id DESC LIMIT ?", limit) { rs ->
        DecisionRow(rs.getLong("created_at"), rs.getString("run_id"), rs.getString("request_id"), rs.getString("tool_name"), rs.getString("decision"), rs.getString("source"), rs.getString("rule_id"), rs.getString("sanitized_summary"))
    }

    // ---- persistent permission rules (matcher column holds tool|kind|value) ----

    @Synchronized
    override fun loadRules(): List<PermissionRule> = query("SELECT * FROM permission_rules WHERE scope=?", RuleScope.PERSISTENT.name) { rs ->
        val parts = rs.getString("matcher").split('\u0000', limit = 3)
        PermissionRule(
            id = rs.getString("id"), scope = RuleScope.PERSISTENT, toolName = parts[0], matcher = MatcherKind.valueOf(parts[1]),
            value = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }, decision = DecisionKind.valueOf(rs.getString("decision")),
            chatId = null, createdAt = rs.getLong("created_at"), expiresAt = rs.getObject("expires_at")?.let { (it as Number).toLong() },
        )
    }

    @Synchronized
    override fun saveRule(rule: PermissionRule) {
        exec(
            "INSERT OR REPLACE INTO permission_rules(id,scope,matcher,decision,expires_at,created_at) VALUES (?,?,?,?,?,?)",
            rule.id, rule.scope.name, listOf(rule.toolName, rule.matcher.name, rule.value ?: "").joinToString("\u0000"),
            rule.decision.name, rule.expiresAt, rule.createdAt,
        )
    }

    @Synchronized
    override fun deleteRule(id: String) { exec("DELETE FROM permission_rules WHERE id=?", id) }

    // ---- key/value ----

    @Synchronized
    fun getSetting(key: String): String? = query("SELECT value FROM settings WHERE key=?", key) { it.getString(1) }.firstOrNull()

    @Synchronized
    fun putSetting(key: String, value: String?) { exec("INSERT OR REPLACE INTO settings(key,value) VALUES (?,?)", key, value) }

    @Synchronized
    override fun close() = conn.close()
}
