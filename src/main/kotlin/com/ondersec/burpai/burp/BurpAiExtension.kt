package com.ondersec.burpai.burp

import burp.api.montoya.BurpExtension
import burp.api.montoya.MontoyaApi
import burp.api.montoya.http.message.HttpRequestResponse
import burp.api.montoya.ui.contextmenu.ContextMenuEvent
import burp.api.montoya.ui.contextmenu.ContextMenuItemsProvider
import com.ondersec.burpai.application.AttachmentService
import com.ondersec.burpai.application.ChatService
import com.ondersec.burpai.application.HttpPart
import com.ondersec.burpai.application.HttpSnapshot
import com.ondersec.burpai.application.WorkspaceService
import com.ondersec.burpai.domain.ScopeChecker
import com.ondersec.burpai.provider.AdapterInstaller
import com.ondersec.burpai.provider.AdapterProvider
import com.ondersec.burpai.provider.ProcessSupervisor
import com.ondersec.burpai.provider.ProviderKind
import com.ondersec.burpai.storage.Database
import com.ondersec.burpai.storage.SettingsStore
import com.ondersec.burpai.ui.MainPanel
import java.awt.Component
import java.nio.file.Path
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/** Composition root (manual DI). Registers the suite tab, the context menu and the unload handler. */
class BurpAiExtension : BurpExtension {
    override fun initialize(api: MontoyaApi) {
        api.extension().setName("AI")
        val store = SettingsStore(SettingsStore.defaultHome())
        val home = store.home
        val db = Database.open(if (store.current.historyEnabled) home.resolve("history.db") else null)
        val supervisor = ProcessSupervisor()
        val providers = ProviderKind.entries.associate { it.id to AdapterProvider({ store.current }, home, it, supervisor) }
        val provider = providers.getValue(ProviderKind.CLAUDE.id)
        val installer = AdapterInstaller(supervisor)
        // Default adapter location is refreshed from the JAR; a user-chosen directory is left alone.
        if (store.current.adapterDir.isBlank()) runCatching { installer.extract(provider.adapterDir()) }
            .onFailure { api.logging().logToError("Adapter extraction failed: ${it.message}") }
        val workspace = WorkspaceService(
            root = { store.current.workspaceRoot.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: home.resolve("workspaces") },
            maxWorkspaceBytes = { store.current.maxWorkspaceBytes },
            locate = { id -> db.chat(id)?.workspace?.let { Path.of(it) } },
        )
        val attachments = AttachmentService({ store.current }, workspace)
        val chats = ChatService(db, providers, workspace, attachments, { store.current })
        val scope = ScopeChecker { url -> api.scope().isInScope(url) }

        var panel: MainPanel? = null
        SwingUtilities.invokeAndWait {
            panel = MainPanel(chats, store, workspace, providers, installer, db, scope)
            // No applyThemeToComponent: it swaps our list/combo cell renderers for toString() ones; Burp's LaF applies anyway.
            api.userInterface().registerSuiteTab("AI", panel)
        }
        api.userInterface().registerContextMenuItemsProvider(ContextMenu(chats) { panel!! })
        api.extension().registerUnloadingHandler {
            // Stops the run, denies pending approvals, kills owned processes, drops session rules.
            chats.shutdown()
            runCatching { db.close() }
        }
        api.logging().logToOutput("AI loaded. Data dir: $home (history ${if (store.current.historyEnabled) "on" else "off"}).")
    }
}

/** AI context menu for Proxy, Repeater, Logger and any other tool that provides HTTP messages. */
class ContextMenu(private val chats: ChatService, private val panel: () -> MainPanel) : ContextMenuItemsProvider {
    override fun provideMenuItems(event: ContextMenuEvent): List<Component> {
        val items = selected(event)
        if (items.isEmpty()) return emptyList()
        val source = event.toolType().toolName()
        val hasResponse = items.any { it.hasResponse() }
        val menu = JMenu("AI")
        fun item(label: String, enabled: Boolean = true, action: () -> Unit) = menu.add(JMenuItem(label).apply { isEnabled = enabled; addActionListener { action() } })
        item("Attach request + response to current chat") { attach(items, source, HttpPart.BOTH, newChat = false) }
        item("Attach to new chat") { attach(items, source, HttpPart.BOTH, newChat = true) }
        item("Attach request only") { attach(items, source, HttpPart.REQUEST, newChat = false) }
        item("Attach response only", hasResponse) { attach(items.filter { it.hasResponse() }, source, HttpPart.RESPONSE, newChat = false) }
        item("Attach response body as file", hasResponse) { attach(items.filter { it.hasResponse() }, source, HttpPart.RESPONSE_BODY, newChat = false) }
        item("Analyze with custom prompt…") {
            val prompt = JOptionPane.showInputDialog(panel(), "Prompt (goes into the draft; nothing is sent until you press Send):", "Analyze with AI", JOptionPane.PLAIN_MESSAGE) ?: return@item
            attach(items, source, HttpPart.BOTH, newChat = false, prompt = prompt)
        }
        return listOf(menu)
    }

    /** Message editor selection first, else the selected rows (multiple selection supported). */
    private fun selected(event: ContextMenuEvent): List<HttpRequestResponse> =
        event.messageEditorRequestResponse().map { listOf(it.requestResponse()) }.orElseGet { event.selectedRequestResponses() }.filterNotNull()

    private fun attach(items: List<HttpRequestResponse>, source: String, part: HttpPart, newChat: Boolean, prompt: String? = null) {
        // Immutable snapshots taken now, on the calling thread; Burp's messages are not modified.
        val snaps = items.map { snapshot(it, source) }
        val p = panel()
        Thread({
            try {
                val chatId = p.targetChat(newChat)
                chats.addHttpToDraft(chatId, snaps, part)
                prompt?.takeIf { it.isNotBlank() }?.let { chats.appendDraftText(chatId, it) }
                p.focusComposer()
            } catch (e: Exception) {
                SwingUtilities.invokeLater { JOptionPane.showMessageDialog(p, e.message, "AI: not attached", JOptionPane.WARNING_MESSAGE) }
            }
        }, "ai-attach-http").apply { isDaemon = true; start() }
    }

    private fun snapshot(rr: HttpRequestResponse, source: String): HttpSnapshot {
        val req = rr.request()
        val resp = if (rr.hasResponse()) rr.response() else null
        return HttpSnapshot(
            sourceTool = source, url = req.url(), method = req.method(), status = resp?.statusCode()?.toInt(),
            request = req.toByteArray().getBytes(), response = resp?.toByteArray()?.getBytes(), inScope = req.isInScope(),
        )
    }
}
