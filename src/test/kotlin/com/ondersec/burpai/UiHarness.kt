package com.ondersec.burpai

import kotlinx.serialization.json.Json
import com.ondersec.burpai.application.AttachmentService
import com.ondersec.burpai.application.ChatService
import com.ondersec.burpai.application.HttpPart
import com.ondersec.burpai.application.HttpSnapshot
import com.ondersec.burpai.application.WorkspaceService
import com.ondersec.burpai.domain.Message
import com.ondersec.burpai.domain.MessageStatus
import com.ondersec.burpai.domain.Role
import com.ondersec.burpai.domain.ScopeChecker
import com.ondersec.burpai.domain.ToolCard
import com.ondersec.burpai.domain.ToolStatus
import com.ondersec.burpai.provider.AdapterInstaller
import com.ondersec.burpai.provider.AdapterProvider
import com.ondersec.burpai.storage.Database
import com.ondersec.burpai.storage.SettingsStore
import com.ondersec.burpai.ui.MainPanel
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities

/**
 * Manual UI check outside Burp (no Montoya, no model request): `./gradlew uiHarness -Pshot=/path.png`.
 * Renders the real MainPanel with sample history and writes a screenshot.
 */
fun main(args: Array<String>) {
    val home = Files.createTempDirectory("burp-claude-ui")
    val store = SettingsStore(home)
    store.update { it.copy(adapterDir = Path.of("adapter").toAbsolutePath().toString(), dataWarningAccepted = true) }
    val db = Database.open(home.resolve("history.db"))
    val providers = com.ondersec.burpai.provider.ProviderKind.entries.associate { it.id to AdapterProvider({ store.current }, home, it) }
    val ws = WorkspaceService({ home.resolve("workspaces") }, { store.current.maxWorkspaceBytes }, { id -> db.chat(id)?.workspace?.let { Path.of(it) } })
    val chats = ChatService(db, providers, ws, AttachmentService({ store.current }, ws), { store.current })
    val chat = chats.createChat("JS review")
    val json = Json
    val t = System.currentTimeMillis()
    db.upsertMessage(Message("u1", chat.id, Role.USER, "Analyze the attached bundle for API endpoints", MessageStatus.SENT, "r", t))
    db.upsertMessage(Message("t1", chat.id, Role.TOOL, json.encodeToString(ToolCard.serializer(), ToolCard("tu1", "Read", ToolStatus.COMPLETED, "{\n  \"file_path\": \"attachments/app.bundle.js\"\n}", "1\tfunction a(){...}", decision = "allow (user once)", startedAt = t, finishedAt = t + 300)), MessageStatus.COMPLETE, "r", t + 1))
    db.upsertMessage(Message("t2", chat.id, Role.TOOL, json.encodeToString(ToolCard.serializer(), ToolCard("tu2", "Bash", ToolStatus.DENIED, "{\n  \"command\": \"curl https://api.test\"\n}", decision = "deny (user deny)", startedAt = t)), MessageStatus.COMPLETE, "r", t + 2))
    db.upsertMessage(Message("a1", chat.id, Role.ASSISTANT, """
        Found **3 endpoints**:

        | Method | Path |
        |---|---|
        | GET | /api/v1/users |
        | POST | /api/v1/login |

        ```js
        fetch("/api/v1/users", {headers: {Authorization: token}})
        ```
        <script>alert(1)</script> ![x](http://evil/img.png) [link](http://evil/)
    """.trimIndent(), MessageStatus.COMPLETE, "r", t + 3))
    // Long reply ending in a wrapped paragraph: its last line must be visible when scrolled to the bottom.
    db.upsertMessage(Message("a2", chat.id, Role.ASSISTANT, (1..14).joinToString("\n") { "- item $it with `code-$it` and some text" } +
        "\n\n" + "A long closing paragraph that has to wrap over several lines of the conversation column. ".repeat(6) + "LAST-LINE-MARKER",
        MessageStatus.COMPLETE, "r", t + 4))
    chats.addHttpToDraft(chat.id, listOf(HttpSnapshot("Proxy", "https://app.test/static/app.js", "GET", 200, "GET /static/app.js HTTP/1.1\r\nHost: app.test\r\n\r\n".toByteArray(), "HTTP/1.1 200 OK\r\nContent-Type: application/javascript\r\n\r\nvar a=1;".toByteArray(), true)), HttpPart.BOTH)
    chats.setDraftText(chat.id, "What does this script do?")
    lateinit var f: JFrame
    SwingUtilities.invokeAndWait {
        f = JFrame("Claude AI harness")
        f.contentPane = MainPanel(chats, store, ws, providers, AdapterInstaller(), db, ScopeChecker { true })
        f.setSize(1400, 860)
        f.setLocation(0, 0)
        f.defaultCloseOperation = JFrame.EXIT_ON_CLOSE
        f.isVisible = true
    }
    val shot = args.firstOrNull() ?: return
    Thread.sleep(6000)
    // Paint the component tree directly (screen capture is blocked on some Wayland sessions).
    SwingUtilities.invokeAndWait {
        val c = f.contentPane
        val img = java.awt.image.BufferedImage(c.width, c.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        c.paint(g)
        g.dispose()
        ImageIO.write(img, "png", Path.of(shot).toFile())
    }
    println("screenshot: $shot")
    chats.shutdown()
    System.exit(0)
}
