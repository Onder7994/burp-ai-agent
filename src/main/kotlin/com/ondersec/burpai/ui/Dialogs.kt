package com.ondersec.burpai.ui

import com.ondersec.burpai.application.ChatService
import com.ondersec.burpai.domain.DecisionKind
import com.ondersec.burpai.domain.MatcherKind
import com.ondersec.burpai.domain.PermissionRule
import com.ondersec.burpai.domain.ProviderStatus
import com.ondersec.burpai.domain.RuleScope
import com.ondersec.burpai.provider.AdapterInstaller
import com.ondersec.burpai.provider.AdapterProvider
import com.ondersec.burpai.provider.ProviderKind
import com.ondersec.burpai.storage.Settings
import com.ondersec.burpai.storage.SettingsStore
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.io.File
import java.util.Date
import java.util.UUID
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.table.DefaultTableModel

/** Rules: view, revoke, expiry; add explicit deny rules. */
class PermissionsDialog(owner: Component, private val chats: ChatService) : JDialog(SwingUtilities.getWindowAncestor(owner), "Permissions", ModalityType.MODELESS) {
    private val model = DefaultTableModel(arrayOf("Scope", "Decision", "Rule", "Chat", "Expires", "id"), 0)
    private val table = JTable(model).apply { setDefaultEditor(Any::class.java, null) }

    init {
        val p = JPanel(BorderLayout(4, 4))
        p.add(Ui.note("Default policy: every tool call asks (reads, MCP and subagents included). Rules below only narrow that.\n" +
            "Deny rules win over allow rules. Organization/CLI deny rules cannot be overridden here. Revocation applies to the next call."), BorderLayout.NORTH)
        table.removeColumn(table.columnModel.getColumn(5))
        p.add(JScrollPane(table), BorderLayout.CENTER)
        val bar = JPanel(FlowLayout(FlowLayout.LEFT))
        bar.add(JButton("Revoke selected").apply { addActionListener { revoke() } })
        bar.add(JButton("Add deny rule…").apply { addActionListener { addDeny() } })
        bar.add(JButton("Refresh").apply { addActionListener { refresh() } })
        bar.add(JButton("Close").apply { addActionListener { dispose() } })
        p.add(bar, BorderLayout.SOUTH)
        contentPane = p
        size = Dimension(820, 380)
        setLocationRelativeTo(owner)
        refresh()
    }

    fun refresh() {
        model.rowCount = 0
        chats.broker.rules().forEach { r: PermissionRule ->
            model.addRow(arrayOf(r.scope.name.lowercase(), r.decision.name, r.describe(), r.chatId?.take(8) ?: "all", r.expiresAt?.let { Ui.time.format(Date(it)) } ?: "unload/never", r.id))
        }
    }

    private fun revoke() {
        val rows = table.selectedRows.map { table.convertRowIndexToModel(it) }
        rows.map { model.getValueAt(it, 5) as String }.forEach(chats.broker::revokeRule)
        refresh()
    }

    private fun addDeny() {
        val tool = JTextField(18)
        val kind = JComboBox(arrayOf(MatcherKind.ANY_INPUT, MatcherKind.COMMAND_PREFIX, MatcherKind.PATH_PREFIX))
        val value = JTextField(24)
        val persistent = JCheckBox("Persistent")
        val form = JPanel(GridBagLayout())
        Forms.row(form, 0, "Tool name (exact, e.g. Bash, WebFetch, mcp__srv__tool):", tool)
        Forms.row(form, 1, "Match:", kind)
        Forms.row(form, 2, "Prefix / directory:", value)
        Forms.row(form, 3, "", persistent)
        if (JOptionPane.showConfirmDialog(this, form, "Add deny rule", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION || tool.text.isBlank()) return
        chats.broker.addRule(
            PermissionRule(
                UUID.randomUUID().toString(), if (persistent.isSelected) RuleScope.PERSISTENT else RuleScope.SESSION, tool.text.trim(),
                kind.selectedItem as MatcherKind, value.text.trim().ifEmpty { null }, DecisionKind.DENY, null, System.currentTimeMillis(), null,
            ),
        )
        refresh()
    }
}

internal object Forms {
    fun row(p: JPanel, y: Int, label: String, field: JComponent) {
        val c = GridBagConstraints().apply { gridy = y; insets = Insets(2, 4, 2, 4); anchor = GridBagConstraints.WEST }
        p.add(JLabel(label), c.apply { gridx = 0; weightx = 0.0; fill = GridBagConstraints.NONE })
        p.add(field, GridBagConstraints().apply { gridy = y; gridx = 1; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(2, 4, 2, 4) })
    }
}

/** Settings and diagnostics. Lists what is actually available, not a promise to support any plugin. */
class SettingsDialog(
    owner: Component,
    private val store: SettingsStore,
    private val providers: Map<String, AdapterProvider>,
    private val installer: AdapterInstaller,
    private val onChanged: () -> Unit,
) : JDialog(SwingUtilities.getWindowAncestor(owner), "AI settings", ModalityType.APPLICATION_MODAL) {
    private val s = store.current
    private val provider = providers.getValue(ProviderKind.CLAUDE.id)
    private val defaultAgent = JComboBox(ProviderKind.entries.map { it.title }.toTypedArray()).apply { selectedIndex = ProviderKind.of(s.provider).ordinal }
    private val cliPath = JTextField(s.cliPath, 30)
    private val codexCliPath = JTextField(s.codexCliPath, 30)
    private val codexModel = JTextField(s.codexModel, 30)
    private val nodePath = JTextField(s.nodePath, 30)
    private val adapterDir = JTextField(s.adapterDir, 30)
    private val extraPath = JTextField(s.extraPath, 30)
    private val workspaceRoot = JTextField(s.workspaceRoot, 30)
    private val model = JComboBox(arrayOf("sonnet", "opus", "haiku", "fable")).apply { isEditable = true; selectedItem = s.model }
    private val inlinePart = spinner(s.inlinePartLimit / 1024, 1, 1024)
    private val inlineTotal = spinner(s.inlineTotalLimit / 1024, 1, 4096)
    private val maxAtt = spinner(s.maxAttachments, 1, 50)
    private val maxFile = spinner((s.maxFileBytes shr 20).toInt(), 1, 2048)
    private val maxWs = spinner((s.maxWorkspaceBytes shr 20).toInt(), 10, 20480)
    private val permTimeout = spinner(s.permissionTimeoutSec, 10, 86400)
    private val genTimeout = spinner(s.generationTimeoutSec, 30, 86400)
    private val enterSends = JCheckBox("Enter sends (Shift+Enter = newline). Off: Ctrl+Enter sends", s.enterSends)
    private val history = JCheckBox("Keep local history (SQLite, not encrypted). Does not affect the AI CLI's own history. Applies after reload.", s.historyEnabled)
    private val maskHeaders = JTextField(s.maskHeaders.joinToString(", "), 30)
    private val maskParams = JTextField(s.maskParams.joinToString(", "), 30)
    private val requireScope = JCheckBox("Block HTTP attachments outside Burp's target scope", s.requireBurpScope)
    private val keepOriginals = JCheckBox("Also keep unredacted originals (risk: secrets on disk)", s.keepOriginals)
    private val srcUser = JCheckBox("user (~/.claude/settings.json: your rules, hooks, plugins)", "user" in s.settingSources)
    private val srcProject = JCheckBox("project (.claude/ in the chat workspace)", "project" in s.settingSources)
    private val srcLocal = JCheckBox("local (.claude/settings.local.json in the workspace)", "local" in s.settingSources)
    private val strictMcp = JCheckBox("Only MCP servers from the trusted file below (strict)", s.strictMcpConfig)
    private val codexUserConfig = JCheckBox("Load hooks, plugins and apps from ~/.codex/config.toml", s.codexUserConfig)
    private val mcpConfig = JTextField(s.mcpConfigPath, 30)
    private val pluginDirs = JTextField(s.pluginDirs.joinToString(File.pathSeparator), 30)
    private val skills = JCheckBox("Enable discovered Skills", s.enableSkills)
    private val sandbox = JCheckBox("Request the CLI sandbox for Bash (needs bubblewrap on Linux)", s.sandbox)
    private val disallowed = JTextField(s.disallowedTools.joinToString(", "), 30)
    private val diag = Ui.textArea("Press “Check CLI” to run diagnostics (no model request is made).")

    init {
        val tabs = JTabbedPane()
        tabs.addTab("Provider", form(
            "Agent for new chats:" to defaultAgent,
            "Claude Code CLI path (empty = PATH):" to cliPath, "Claude default model:" to model,
            "Codex CLI path (empty = PATH):" to codexCliPath, "Codex default model (default = ~/.codex/config.toml):" to codexModel,
            "Node.js path (empty = PATH/nvm):" to nodePath,
            "Adapter dir (empty = ~/.ondersec-burpai/adapter):" to adapterDir, "Extra PATH entries:" to extraPath,
            "Workspace root (empty = ~/.ondersec-burpai/workspaces; new chats):" to workspaceRoot,
        ))
        tabs.addTab("Limits", form(
            "Inline part limit (KiB):" to inlinePart, "Inline total limit (KiB):" to inlineTotal, "Attachments per message:" to maxAtt,
            "File limit (MiB):" to maxFile, "Workspace limit (MiB):" to maxWs, "Permission timeout (s):" to permTimeout, "Generation timeout (s):" to genTimeout,
        ))
        tabs.addTab("Data", form(
            "" to enterSends, "" to history, "Masked headers:" to maskHeaders, "Masked params/JSON keys:" to maskParams, "" to requireScope, "" to keepOriginals,
        ))
        tabs.addTab("Trusted config", form(
            "" to section("Both agents"),
            "" to strictMcp, "Trusted MCP config (JSON with mcpServers):" to mcpConfig,
            "" to section("Claude Code"),
            "Setting sources:" to srcUser, "" to srcProject, "" to srcLocal,
            "Plugin dirs (${File.pathSeparator}-separated):" to pluginDirs, "" to skills, "" to sandbox, "Always-denied tools (CLI disallowedTools):" to disallowed,
            "" to section("Codex"),
            "" to codexUserConfig,
            "" to Ui.note("Always applied: ~/.codex/AGENTS.md and the model/profile settings of config.toml.\nWeb search is always off. MCP servers of config.toml follow \"strict\" above.", italic = true),
            "" to Ui.note("User/project settings can contain hooks and plugins whose side effects\nthis UI does not control. They are off by default; enable only sources you have\nreviewed. Analysed files are never used as configuration.", italic = true),
        ))
        val diagPanel = JPanel(BorderLayout())
        val diagBar = JPanel(FlowLayout(FlowLayout.LEFT))
        diagBar.add(JButton("Check CLI").apply { addActionListener { runCheck() } })
        diagBar.add(JButton("Install adapter…").apply { addActionListener { install() } })
        diagPanel.add(diagBar, BorderLayout.NORTH)
        diagPanel.add(JScrollPane(diag), BorderLayout.CENTER)
        tabs.addTab("Diagnostics", diagPanel)
        val root = JPanel(BorderLayout())
        root.add(tabs, BorderLayout.CENTER)
        val bar = JPanel(FlowLayout(FlowLayout.RIGHT))
        bar.add(JButton("Save").apply { addActionListener { save(); dispose() } })
        bar.add(JButton("Cancel").apply { addActionListener { dispose() } })
        root.add(bar, BorderLayout.SOUTH)
        contentPane = root
        size = Dimension(860, 560)
        setLocationRelativeTo(owner)
    }

    private fun section(title: String) = Ui.bold(JLabel(title)).apply { border = javax.swing.BorderFactory.createEmptyBorder(8, 0, 0, 0) }

    private fun spinner(v: Int, min: Int, max: Int) = JSpinner(SpinnerNumberModel(v.coerceIn(min, max), min, max, 1))
    private fun JSpinner.int() = (value as Number).toInt()
    private fun list(t: JTextField, sep: String = ",") = t.text.split(sep).map { it.trim() }.filter { it.isNotEmpty() }

    private fun form(vararg rows: Pair<String, JComponent>): JComponent {
        val p = JPanel(GridBagLayout())
        rows.forEachIndexed { i, (l, f) -> Forms.row(p, i, l, f) }
        Forms.row(p, rows.size, "", JPanel().apply { preferredSize = Dimension(1, 1) })
        return JScrollPane(JPanel(BorderLayout()).apply { add(p, BorderLayout.NORTH) })
    }

    private fun save() {
        store.update {
            it.copy(
                provider = ProviderKind.entries[defaultAgent.selectedIndex].id,
                codexCliPath = codexCliPath.text.trim(), codexModel = codexModel.text.trim().ifEmpty { "default" },
                cliPath = cliPath.text.trim(), nodePath = nodePath.text.trim(), adapterDir = adapterDir.text.trim(), extraPath = extraPath.text.trim(), workspaceRoot = workspaceRoot.text.trim(),
                model = (model.selectedItem as? String)?.trim()?.ifEmpty { null } ?: "sonnet",
                inlinePartLimit = inlinePart.int() * 1024, inlineTotalLimit = inlineTotal.int() * 1024, maxAttachments = maxAtt.int(),
                maxFileBytes = maxFile.int().toLong() shl 20, maxWorkspaceBytes = maxWs.int().toLong() shl 20,
                permissionTimeoutSec = permTimeout.int(), generationTimeoutSec = genTimeout.int(), enterSends = enterSends.isSelected,
                historyEnabled = history.isSelected, maskHeaders = list(maskHeaders), maskParams = list(maskParams), requireBurpScope = requireScope.isSelected,
                keepOriginals = keepOriginals.isSelected,
                settingSources = listOfNotNull("user".takeIf { srcUser.isSelected }, "project".takeIf { srcProject.isSelected }, "local".takeIf { srcLocal.isSelected }),
                codexUserConfig = codexUserConfig.isSelected,
                strictMcpConfig = strictMcp.isSelected, mcpConfigPath = mcpConfig.text.trim(), pluginDirs = list(pluginDirs, File.pathSeparator),
                enableSkills = skills.isSelected, sandbox = sandbox.isSelected, disallowedTools = list(disallowed),
            )
        }
        onChanged()
    }

    private fun runCheck() {
        save()
        diag.text = "Checking…"
        Thread({
            val text = providers.values.joinToString("\n") { p -> describe(p.kind, kotlinx.coroutines.runBlocking { p.checkAvailability() }, store.current, p.liveProcesses()) }
            SwingUtilities.invokeLater { diag.text = text }
        }, "ai-check").apply { isDaemon = true; start() }
    }

    private fun install() {
        save()
        val node = provider.locateNode() ?: return JOptionPane.showMessageDialog(this, "Node.js not found. Set its path first.")
        val dir = provider.adapterDir()
        installer.extract(dir)
        val cmd = installer.installCommand(node)
        val msg = """
            This runs in $dir:
              ${cmd.joinToString(" ")}
            It downloads the official @anthropic-ai/claude-agent-sdk (pinned in package-lock.json, ~70 MB with
            its dependencies) from the npm registry. Install scripts are disabled; the bundled native CLI is
            skipped because your installed Claude Code CLI is used. Nothing else is installed.
        """.trimIndent()
        if (JOptionPane.showConfirmDialog(this, msg, "Install SDK adapter", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        diag.text = "Installing…"
        Thread({
            val path = listOf(File(node).parent, System.getenv("PATH") ?: "").joinToString(File.pathSeparator)
            val r = installer.install(dir, node, path)
            SwingUtilities.invokeLater { diag.text = "npm exit ${r.exit}\n${r.stdout.takeLast(4000)}\n${r.stderr.takeLast(2000)}"; onChanged() }
        }, "ai-install").apply { isDaemon = true; start() }
    }

    companion object {
        fun describe(kind: ProviderKind, st: ProviderStatus, s: Settings, live: Int): String = buildString {
            appendLine("== ${kind.title}")
            appendLine("Provider CLI: ${st.cliPath ?: "not found"}  version ${st.cliVersion ?: "?"} (minimum ${kind.minCli})")
            appendLine("Authentication: ${when (st.loggedIn) { true -> "logged in"; false -> "NOT logged in"; null -> "unknown" }}  method=${st.authMethod ?: "?"} plan=${st.subscription ?: "?"}")
            appendLine("Node.js: ${st.nodePath ?: "not found"} ${st.nodeVersion ?: ""}")
            if (kind == ProviderKind.CODEX) {
                appendLine("Adapter: ${st.adapterDir}/${kind.script}  present=${st.adapterInstalled} (no npm dependencies)")
                appendLine("Transport: local adapter (stdin/stdout JSONL, no ports) → codex app-server (JSON-RPC over stdio)")
                appendLine("Approvals: policy untrusted, read-only sandbox; commands (except Codex's known-safe reads), file changes and sandbox escalations ask in Burp. Web search off.")
                appendLine("User config: ${if (s.codexUserConfig) "hooks/plugins/apps from ~/.codex allowed" else "hooks, plugins and apps off"}; MCP servers from config.toml: ${if (s.strictMcpConfig) "disabled" else "loaded"}")
            } else {
                appendLine("Adapter: ${st.adapterDir}  installed=${st.adapterInstalled}  Agent SDK ${st.sdkVersion ?: "-"}")
                appendLine("Transport: local SDK adapter (stdin/stdout JSONL, no ports); per-call approval via PreToolUse hook + canUseTool")
                appendLine("Permission mode: default (never bypass). Background tasks disabled so every call stays inside the run.")
                appendLine("Isolation: ${if (s.sandbox) "sandbox requested" else "none"} (bubblewrap ${if (st.sandboxAvailable) "found" else "not found"}). The chat cwd is not a sandbox.")
                appendLine("Setting sources: ${s.settingSources.ifEmpty { listOf("none") }.joinToString()}; strict MCP: ${s.strictMcpConfig}; MCP config: ${s.mcpConfigPath.ifEmpty { "none" }}")
                appendLine("Plugins: ${s.pluginDirs.ifEmpty { listOf("none") }.joinToString()}; skills: ${s.enableSkills}")
            }
            appendLine("Live adapter processes: $live")
            appendLine()
            if (st.problems.isEmpty()) appendLine("Status: READY") else st.problems.forEach { (c, m) -> appendLine("PROBLEM $c: $m") }
        }
    }
}
