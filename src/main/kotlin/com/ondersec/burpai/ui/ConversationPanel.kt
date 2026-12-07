package com.ondersec.burpai.ui

import com.ondersec.burpai.application.ChatService
import com.ondersec.burpai.application.WorkspaceService
import com.ondersec.burpai.domain.AgentException
import com.ondersec.burpai.domain.ChatMode
import com.ondersec.burpai.domain.Message
import com.ondersec.burpai.domain.PermissionRequest
import com.ondersec.burpai.domain.Role
import com.ondersec.burpai.domain.RunState
import com.ondersec.burpai.domain.ScopeChecker
import com.ondersec.burpai.storage.SettingsStore
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Rectangle
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Centre column: message timeline, pending permission cards for this chat, composer. */
class ConversationPanel(
    private val chats: ChatService,
    private val settingsStore: SettingsStore,
    private val workspace: WorkspaceService,
    private val scope: ScopeChecker,
    private val mode: () -> ChatMode,
) : JPanel(BorderLayout()) {

    private class TrackingPanel : JPanel(), Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = 24
        override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) = r.height - 24
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }

    var chatId: String? = null
        private set
    private val title = JLabel(" ")
    private val timeline = TrackingPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val scroll = JScrollPane(timeline).apply { verticalScrollBar.unitIncrement = 24; border = null }
    private val permissionArea = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val chipBar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2))
    private val input = JTextArea(4, 40).apply { lineWrap = true; wrapStyleWord = true }
    private val sendBtn = JButton("Send")
    private val stopBtn = JButton("Stop")
    private val retryBtn = JButton("Retry")
    private val attachBtn = JButton("Attach file…")
    private val views = HashMap<String, java.awt.Component>()
    private val pendingUpdates = LinkedHashMap<String, Message>()
    private val coalesce = Timer(80) { flushUpdates() }.apply { isRepeats = false }
    private var loadingDraft = false

    init {
        title.border = BorderFactory.createEmptyBorder(4, 8, 4, 8)
        Ui.bold(title)
        add(title, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)

        val composer = JPanel(BorderLayout())
        composer.add(permissionArea, BorderLayout.NORTH)
        val mid = JPanel(BorderLayout())
        mid.add(chipBar, BorderLayout.NORTH)
        mid.add(JScrollPane(input).apply { preferredSize = Dimension(200, 90) }, BorderLayout.CENTER)
        composer.add(mid, BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 2))
        listOf(attachBtn, retryBtn, stopBtn, sendBtn).forEach(buttons::add)
        composer.add(buttons, BorderLayout.SOUTH)
        add(composer, BorderLayout.SOUTH)

        input.toolTipText = "Enter/Shift+Enter behaviour is set in Settings"
        input.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode != KeyEvent.VK_ENTER) return
                val enterSends = settingsStore.current.enterSends
                val send = if (enterSends) !e.isShiftDown && !e.isControlDown else e.isControlDown
                if (send) { e.consume(); send() } else if (enterSends && e.isShiftDown) { e.consume(); input.insert("\n", input.caretPosition) }
            }
        })
        input.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = saveDraft()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = saveDraft()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = saveDraft()
        })
        sendBtn.addActionListener { send() }
        stopBtn.addActionListener { chats.stop() }
        retryBtn.addActionListener { retry() }
        attachBtn.addActionListener { attachFile() }
        refreshButtons()
    }

    private fun saveDraft() { if (!loadingDraft) chatId?.let { chats.setDraftText(it, input.text) } }

    fun showChat(id: String?) {
        chatId = id
        reload()
        reloadDraft()
        refreshButtons()
    }

    fun reload() {
        val id = chatId
        timeline.removeAll()
        views.clear()
        title.text = id?.let { chats.chat(it)?.title } ?: "No chat selected — create one with “+ New chat”"
        if (id != null) for (m in chats.messages(id)) addView(m)
        timeline.add(Box.createVerticalGlue())
        timeline.revalidate()
        timeline.repaint()
        scrollToBottom()
    }

    private fun addView(m: Message) {
        val v: java.awt.Component = when (m.role) {
            Role.TOOL -> ToolCardView(m)
            else -> MessageView(m, if (m.role == Role.USER) chats.attachmentsOf(m.id) else emptyList())
        }
        views[m.id] = v
        timeline.add(v)
    }

    /** Streaming and card updates are coalesced and applied in batches on the EDT. */
    fun messageUpdated(m: Message) {
        if (m.chatId != chatId) return
        pendingUpdates[m.id] = m
        if (!coalesce.isRunning) coalesce.start()
    }

    private fun flushUpdates() {
        val atBottom = isAtBottom()
        val batch = pendingUpdates.values.toList()
        pendingUpdates.clear()
        var structural = false
        for (m in batch) {
            when (val v = views[m.id]) {
                is MessageView -> v.update(m)
                is ToolCardView -> v.update(m)
                null -> structural = true
            }
        }
        if (structural) { reload(); return }
        timeline.revalidate()
        if (atBottom) scrollToBottom()
    }

    private fun isAtBottom(): Boolean {
        val sb = scroll.verticalScrollBar
        return sb.value + sb.visibleAmount >= sb.maximum - 40
    }

    private fun scrollToBottom() = SwingUtilities.invokeLater {
        timeline.revalidate()
        SwingUtilities.invokeLater { scroll.verticalScrollBar.value = scroll.verticalScrollBar.maximum }
    }

    fun messagesChanged(id: String) {
        if (id != chatId) return
        val atBottom = isAtBottom()
        val pos = scroll.verticalScrollBar.value
        reload()
        // Autoscroll only when the user was already at the end of the history.
        if (!atBottom) SwingUtilities.invokeLater { SwingUtilities.invokeLater { scroll.verticalScrollBar.value = pos } }
    }

    fun showPending(pending: List<PermissionRequest>) {
        permissionArea.removeAll()
        pending.filter { it.chatId == chatId }.forEach { permissionArea.add(PermissionCardView(it, chats, scope)) }
        permissionArea.revalidate()
        permissionArea.repaint()
        revalidate()
    }

    fun reloadDraft() {
        val id = chatId
        loadingDraft = true
        input.text = id?.let { chats.draft(it).text } ?: ""
        loadingDraft = false
        chipBar.removeAll()
        if (id != null) {
            val atts = chats.draft(id).attachments
            atts.forEach { a ->
                chipBar.add(AttachmentChip(a, onPreview = { AttachmentPreview.show(this, id, a, workspace) }, onRemove = { chats.removeDraftAttachment(id, a.id) }))
            }
            if (atts.isNotEmpty()) chipBar.add(JLabel("Prepared copies only. Nothing is sent before Send.").apply { foreground = Ui.dim() })
        }
        chipBar.revalidate()
        chipBar.repaint()
    }

    fun refreshButtons() {
        val state = chats.runState
        val running = state in setOf(RunState.STARTING, RunState.RUNNING, RunState.WAITING_PERMISSION, RunState.CANCELLING)
        val has = chatId != null
        sendBtn.isEnabled = has && !running
        retryBtn.isEnabled = has && !running
        attachBtn.isEnabled = has
        stopBtn.isEnabled = running && state != RunState.CANCELLING
        input.isEnabled = has
    }

    private fun send() {
        val id = chatId ?: return
        if (chats.runState.let { it == RunState.STARTING || it == RunState.RUNNING || it == RunState.WAITING_PERMISSION || it == RunState.CANCELLING }) return
        val draft = chats.draft(id)
        if (input.text.isBlank() && draft.attachments.isEmpty()) return
        if (!confirmDataTransfer(draft.attachments)) return
        try {
            chats.send(id, input.text, mode())
        } catch (e: AgentException) {
            JOptionPane.showMessageDialog(this, e.message, e.code.name, JOptionPane.WARNING_MESSAGE)
        }
    }

    /** Shown before the first send ever and before any send with attachments. */
    private fun confirmDataTransfer(atts: List<com.ondersec.burpai.domain.AttachmentMeta>): Boolean {
        val s = settingsStore.current
        if (!s.dataWarningAccepted) {
            val msg = """
                Messages, attachments and anything the agent reads with tools (files, command output)
                are sent to the model provider by the AI CLI. Credential masking is best effort and
                cannot find every secret (for example keys inside JavaScript bundles).
                Only use this for systems you are authorized to test.
            """.trimIndent()
            val r = JOptionPane.showConfirmDialog(this, msg, "Data leaves this machine", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE)
            if (r != JOptionPane.OK_OPTION) return false
            settingsStore.update { it.copy(dataWarningAccepted = true) }
        }
        if (atts.isEmpty()) return true
        val tabs = JTabbedPane()
        atts.forEach { a ->
            val text = com.ondersec.burpai.application.PromptBuilder.describe(a) + "\n\n" + (a.notes.joinToString("\n")) + "\n\n" +
                workspace.preview(chatId!!, a.relativePath, 4096)
            tabs.addTab(a.displayName.take(24), JScrollPane(Ui.textArea(text)).apply { preferredSize = Dimension(640, 300) })
        }
        val panel = JPanel(BorderLayout()).apply {
            add(Ui.note("${atts.size} attachment(s) will be referenced in the prompt; small ones are inlined.\nThe agent may read the files and send their content to the provider."), BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
        }
        return JOptionPane.showConfirmDialog(this, panel, "Send attachments?", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION
    }

    private fun retry() {
        val id = chatId ?: return
        val r = JOptionPane.showConfirmDialog(
            this, "Retry re-sends your last message. Tool actions from the previous attempt may run again (duplicate side effects).",
            "Retry", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
        )
        if (r != JOptionPane.OK_OPTION) return
        try { chats.retry(id, mode()) } catch (e: AgentException) { JOptionPane.showMessageDialog(this, e.message) }
    }

    private fun attachFile() {
        val id = chatId ?: return
        val fc = JFileChooser().apply { isMultiSelectionEnabled = true; dialogTitle = "Attach local files (copied into the chat workspace)" }
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val files = fc.selectedFiles.toList()
        Thread({
            for (f in files) {
                try {
                    chats.addFileToDraft(id, f.toPath())
                } catch (e: Exception) {
                    SwingUtilities.invokeLater { JOptionPane.showMessageDialog(this, "${f.name}: ${e.message}", "Attachment rejected", JOptionPane.WARNING_MESSAGE) }
                }
            }
        }, "ai-attach").apply { isDaemon = true; start() }
    }

    fun focusComposer() = input.requestFocusInWindow()
}

object AttachmentPreview {
    fun show(parent: java.awt.Component, chatId: String, a: com.ondersec.burpai.domain.AttachmentMeta, ws: WorkspaceService) {
        val text = com.ondersec.burpai.application.PromptBuilder.describe(a) + "\n" + a.notes.joinToString("\n") + "\n\n" + ws.preview(chatId, a.relativePath)
        val area = Ui.textArea(text)
        JOptionPane.showMessageDialog(parent, JScrollPane(area).apply { preferredSize = Dimension(760, 480) }, "Prepared attachment: ${a.relativePath}", JOptionPane.PLAIN_MESSAGE)
    }
}
