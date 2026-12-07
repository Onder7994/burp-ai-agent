package com.ondersec.burpai.ui

import kotlinx.serialization.json.Json
import com.ondersec.burpai.application.ChatService
import com.ondersec.burpai.application.PermissionBroker
import com.ondersec.burpai.application.RuleMatcher
import com.ondersec.burpai.application.WorkspaceService
import com.ondersec.burpai.domain.AttachmentMeta
import com.ondersec.burpai.domain.DecisionKind
import com.ondersec.burpai.domain.Message
import com.ondersec.burpai.domain.MessageStatus
import com.ondersec.burpai.domain.PermissionRequest
import com.ondersec.burpai.domain.Role
import com.ondersec.burpai.domain.ScopeChecker
import com.ondersec.burpai.domain.ToolCard
import com.ondersec.burpai.domain.ToolStatus
import com.ondersec.burpai.security.Sanitizer
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.JToggleButton
import javax.swing.UIManager

internal object Ui {
    val time = SimpleDateFormat("HH:mm:ss")
    fun fg(key: String = "Label.foreground"): Color = UIManager.getColor(key) ?: Color.BLACK
    fun dim(): Color = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
    fun line(): Color = UIManager.getColor("Separator.foreground") ?: Color.GRAY
    fun warn(): Color = Color(0xD9, 0x82, 0x1E)
    fun bold(c: JLabel) = c.apply { font = font.deriveFont(Font.BOLD) }
    fun card(c: javax.swing.JComponent, color: Color = line()) {
        c.border = BorderFactory.createCompoundBorder(
            BorderFactory.createEmptyBorder(4, 4, 4, 4),
            BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 3, 0, 0, color), BorderFactory.createEmptyBorder(4, 8, 4, 4)),
        )
    }

    fun textArea(text: String, mono: Boolean = true) = JTextArea(text).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = !mono
        isOpaque = false
        if (mono) font = Font(Font.MONOSPACED, Font.PLAIN, UIManager.getFont("Label.font")?.size ?: 13)
    }

    /** Multi-line plain label. Burp disables Swing's `<html>` rendering, so no HTML labels anywhere. */
    fun note(text: String, italic: Boolean = false) = textArea(text, mono = false).apply {
        lineWrap = false
        isFocusable = false
        font = UIManager.getFont("Label.font")?.let { if (italic) it.deriveFont(Font.ITALIC) else it } ?: font
    }
}

/** User / Assistant / System message bubble. */
class MessageView(message: Message, private val attachments: List<AttachmentMeta>) : JPanel(BorderLayout()) {
    private val header = JLabel()
    private val body = MarkdownView()
    var message: Message = message
        private set

    init {
        isOpaque = false
        alignmentX = LEFT_ALIGNMENT
        Ui.bold(header)
        add(header, BorderLayout.NORTH)
        val center = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
        body.alignmentX = LEFT_ALIGNMENT
        center.add(body)
        if (attachments.isNotEmpty()) {
            val chips = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply { isOpaque = false; alignmentX = LEFT_ALIGNMENT }
            attachments.forEach { a -> chips.add(JLabel("📎 ${a.relativePath}").apply { toolTipText = com.ondersec.burpai.application.PromptBuilder.describe(a) }) }
            center.add(chips)
        }
        add(center, BorderLayout.CENTER)
        Ui.card(this, when (message.role) { Role.USER -> Color(0x3C, 0x78, 0xD8); Role.ASSISTANT -> Color(0xD9, 0x77, 0x57); else -> Ui.warn() })
        update(message)
    }

    fun update(m: Message) {
        message = m
        val who = when (m.role) { Role.USER -> "You"; Role.ASSISTANT -> "AI"; Role.SYSTEM -> "Error"; Role.TOOL -> "Tool" }
        val state = when (m.status) {
            MessageStatus.STREAMING -> " · streaming…"
            MessageStatus.CANCELLED -> " · stopped (partial)"
            MessageStatus.INTERRUPTED -> " · interrupted"
            MessageStatus.FAILED -> " · failed"
            else -> ""
        }
        header.text = "$who  ${Ui.time.format(Date(m.createdAt))}$state"
        if (m.role == Role.USER) body.setMarkdown(m.content.replace("\n", "  \n")) else body.setMarkdown(m.content)
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

/** Tool call card: name (any, including unknown future tools), safe argument preview, state, result. */
class ToolCardView(message: Message) : JPanel(BorderLayout()) {
    private val json = Json { ignoreUnknownKeys = true }
    private val title = JLabel()
    private val details = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false; isVisible = false }
    private val toggle = JToggleButton("Details")
    var message: Message = message
        private set

    init {
        isOpaque = false
        alignmentX = LEFT_ALIGNMENT
        val top = JPanel(BorderLayout()).apply { isOpaque = false }
        top.add(title, BorderLayout.CENTER)
        top.add(toggle, BorderLayout.EAST)
        toggle.addActionListener { details.isVisible = toggle.isSelected; revalidate() }
        add(top, BorderLayout.NORTH)
        add(details, BorderLayout.CENTER)
        update(message)
    }

    fun update(m: Message) {
        message = m
        val c = runCatching { json.decodeFromString(ToolCard.serializer(), m.content) }.getOrNull() ?: return
        val dur = c.finishedAt?.let { " · ${(it - c.startedAt) / 1000.0}s" } ?: ""
        val nested = if (c.parentToolUseId != null) " · subagent" else ""
        title.text = "Tool: ${c.name}  [${c.status.name.lowercase().replace('_', ' ')}]$nested$dur" + (c.decision?.let { "  · $it" } ?: "")
        Ui.card(this, when (c.status) {
            ToolStatus.COMPLETED -> Color(0x4C, 0xAF, 0x50)
            ToolStatus.ERROR, ToolStatus.DENIED -> Color(0xE5, 0x39, 0x35)
            ToolStatus.WAITING_PERMISSION -> Ui.warn()
            else -> Ui.line()
        })
        details.removeAll()
        details.add(JLabel("Arguments (masked, bounded):").apply { alignmentX = LEFT_ALIGNMENT })
        details.add(Ui.textArea(c.inputPreview).apply { alignmentX = LEFT_ALIGNMENT })
        c.result?.let {
            details.add(JLabel("Result:").apply { alignmentX = LEFT_ALIGNMENT })
            details.add(Ui.textArea(it).apply { alignmentX = LEFT_ALIGNMENT })
        }
        revalidate()
        repaint()
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

/** Pending permission request: real parameters, provenance and three explicit actions. */
class PermissionCardView(
    private val req: PermissionRequest,
    private val chats: ChatService,
    private val scope: ScopeChecker,
    private val sanitizer: Sanitizer = Sanitizer(),
) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        alignmentX = LEFT_ALIGNMENT
        Ui.card(this, Ui.warn())
        val info = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
        fun row(text: String, bold: Boolean = false) = info.add(JLabel(text).apply { alignmentX = LEFT_ALIGNMENT; if (bold) Ui.bold(this) })
        row("Permission required: ${req.toolName}", bold = true)
        row("Working directory: ${req.cwd ?: "unknown"}")
        req.agentId?.let { row("Requested inside subagent: ${req.agentType ?: "agent"} ($it)") }
        req.mcpServer?.let { row("MCP server: $it (source: ${req.mcpSource ?: "unknown"}) — server text is untrusted") }
        req.decisionReason?.let { row("CLI reason: ${it.take(200)}") }
        urlsIn(req).forEach { u -> row("Target: $u — ${if (runCatching { scope.isInScope(u) }.getOrDefault(false)) "in Burp scope" else "NOT in Burp scope"}") }
        row("Allowing runs the shown call; effects of the program it starts are not individually checked.")
        val args = Ui.textArea(sanitizer.preview(req.input, 20_000)).apply { alignmentX = LEFT_ALIGNMENT }
        val argsScroll = javax.swing.JScrollPane(args).apply {
            alignmentX = LEFT_ALIGNMENT
            preferredSize = Dimension(200, minOf(220, args.preferredSize.height + 8))
            maximumSize = Dimension(Int.MAX_VALUE, 240)
        }
        info.add(argsScroll)
        add(info, BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply { isOpaque = false }
        buttons.add(JButton("Allow once").apply {
            mnemonic = 'A'.code
            toolTipText = "Allow only this call with exactly these arguments"
            addActionListener { isEnabled = false; chats.decide(req.requestId, DecisionKind.ALLOW) }
        })
        buttons.add(JButton("Session rule…").apply {
            toolTipText = "Create a narrow rule for similar calls in this chat"
            addActionListener {
                val r = SessionRuleDialog.show(this@PermissionCardView, req) ?: return@addActionListener
                chats.decide(req.requestId, r.first, r.second)
            }
        })
        buttons.add(JButton("Deny").apply {
            mnemonic = 'D'.code
            addActionListener { isEnabled = false; chats.decide(req.requestId, DecisionKind.DENY) }
        })
        add(buttons, BorderLayout.SOUTH)
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

    companion object {
        private val urlRe = Regex("https?://[^\\s\"'<>`]+")
        fun urlsIn(req: PermissionRequest): List<String> = urlRe.findAll(req.input?.toString() ?: "").map { it.value }.distinct().take(5).toList()
    }
}

/** Builds a narrow rule from the request: narrowest option first; broad options are labelled. */
object SessionRuleDialog {
    fun show(parent: java.awt.Component, req: PermissionRequest): Pair<DecisionKind, PermissionBroker.RuleDraft>? {
        val options = RuleMatcher.suggestions(req)
        val group = javax.swing.ButtonGroup()
        val panel = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
        panel.add(JLabel("Rule for tool \"${req.toolName}\" in this chat:"))
        val radios = options.map { (kind, value) ->
            val label = when (kind) {
                com.ondersec.burpai.domain.MatcherKind.EXACT_INPUT -> "Only this exact input (narrowest)"
                com.ondersec.burpai.domain.MatcherKind.PATH_PREFIX -> "Paths under: $value"
                com.ondersec.burpai.domain.MatcherKind.COMMAND_PREFIX -> "Commands starting with \"$value\" (no shell operators)"
                com.ondersec.burpai.domain.MatcherKind.ANY_INPUT -> "ANY input for ${req.toolName} (broad)"
            }
            javax.swing.JRadioButton(label).also { group.add(it); panel.add(it) } to (kind to value)
        }
        radios.first().first.isSelected = true
        val valueField = javax.swing.JTextField(30)
        panel.add(JLabel("Edit prefix/path (optional, for path/command rules):"))
        panel.add(valueField)
        val decision = javax.swing.JComboBox(arrayOf("Allow", "Deny"))
        val ttl = javax.swing.JComboBox(arrayOf("Until Burp unload", "15 minutes", "1 hour"))
        val persistent = javax.swing.JCheckBox("Make persistent (survives restart; asks again for confirmation)")
        panel.add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(JLabel("Decision:")); add(decision); add(JLabel("Expires:")); add(ttl) })
        panel.add(persistent)
        val ok = javax.swing.JOptionPane.showConfirmDialog(parent, panel, "Session rule", javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.PLAIN_MESSAGE)
        if (ok != javax.swing.JOptionPane.OK_OPTION) return null
        val (kind, suggested) = radios.first { it.first.isSelected }.second
        val value = if (kind == com.ondersec.burpai.domain.MatcherKind.PATH_PREFIX || kind == com.ondersec.burpai.domain.MatcherKind.COMMAND_PREFIX) valueField.text.trim().ifEmpty { suggested } else suggested
        val d = if (decision.selectedIndex == 0) DecisionKind.ALLOW else DecisionKind.DENY
        var scope = com.ondersec.burpai.domain.RuleScope.SESSION
        if (persistent.isSelected) {
            if (kind == com.ondersec.burpai.domain.MatcherKind.ANY_INPUT && d == DecisionKind.ALLOW) {
                javax.swing.JOptionPane.showMessageDialog(parent, "Persistent allow rules for ANY input are not allowed. Choose a narrower rule.")
                return null
            }
            val c = javax.swing.JOptionPane.showConfirmDialog(parent, "Save a PERSISTENT ${d.name} rule for ${req.toolName}?\nIt applies to all chats until you revoke it in Permissions.", "Confirm persistent rule", javax.swing.JOptionPane.YES_NO_OPTION, javax.swing.JOptionPane.WARNING_MESSAGE)
            if (c != javax.swing.JOptionPane.YES_OPTION) return null
            scope = com.ondersec.burpai.domain.RuleScope.PERSISTENT
        }
        val ttlMs = when (ttl.selectedIndex) { 1 -> 15 * 60_000L; 2 -> 60 * 60_000L; else -> null }
        return d to PermissionBroker.RuleDraft(scope, kind, value, if (scope == com.ondersec.burpai.domain.RuleScope.PERSISTENT) null else ttlMs)
    }
}

/** Chip in the composer for a draft attachment with preview and removal. */
class AttachmentChip(meta: AttachmentMeta, onPreview: () -> Unit, onRemove: () -> Unit) : JPanel(FlowLayout(FlowLayout.LEFT, 2, 0)) {
    init {
        border = BorderFactory.createLineBorder(Ui.line())
        val scopeMark = when (meta.inScope) { true -> " ✓scope"; false -> " ✗scope"; null -> "" }
        add(JLabel("${meta.displayName.take(40)} (${WorkspaceService.human(meta.size)})$scopeMark").apply {
            toolTipText = com.ondersec.burpai.application.PromptBuilder.describe(meta)
        })
        add(JButton("Preview").apply { margin = java.awt.Insets(0, 4, 0, 4); addActionListener { onPreview() } })
        add(JButton("✕").apply { margin = java.awt.Insets(0, 4, 0, 4); toolTipText = "Remove from draft"; addActionListener { onRemove() } })
    }
}
