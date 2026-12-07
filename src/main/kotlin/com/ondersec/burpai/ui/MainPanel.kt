package com.ondersec.burpai.ui

import com.ondersec.burpai.application.ChatService
import com.ondersec.burpai.application.PermissionBroker
import com.ondersec.burpai.application.WorkspaceService
import com.ondersec.burpai.domain.ChatMode
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.domain.Message
import com.ondersec.burpai.domain.ModelCatalog
import com.ondersec.burpai.domain.ModelOption
import com.ondersec.burpai.domain.PermissionDecision
import com.ondersec.burpai.domain.PermissionRequest
import com.ondersec.burpai.domain.RunState
import com.ondersec.burpai.domain.ScopeChecker
import com.ondersec.burpai.provider.AdapterInstaller
import com.ondersec.burpai.provider.AdapterProvider
import com.ondersec.burpai.provider.ProviderKind
import com.ondersec.burpai.storage.Database
import com.ondersec.burpai.storage.SettingsStore
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.DefaultListCellRenderer
import javax.swing.JComboBox
import javax.swing.JList
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.JToggleButton
import javax.swing.SwingUtilities

/** The "AI" suite tab: chats | conversation | collapsible Workspace/Tools. */
class MainPanel(
    private val chats: ChatService,
    private val store: SettingsStore,
    private val workspace: WorkspaceService,
    private val providers: Map<String, AdapterProvider>,
    private val installer: AdapterInstaller,
    db: Database,
    scope: ScopeChecker,
) : JPanel(BorderLayout()) {
    private val status = JLabel("Checking CLI…")
    private val agent = JComboBox(ProviderKind.entries.map { it.title }.toTypedArray()).apply {
        toolTipText = "Agent CLI for this chat. Switching starts a new agent session (earlier messages are not sent to it)."
    }
    /** Model lists per provider id, filled after a successful check. */
    private val modelsBy = HashMap<String, List<ModelOption>>()
    private val kind: ProviderKind get() = ProviderKind.of(conversation.chatId?.let { chats.chat(it)?.provider } ?: store.current.provider)
    private val provider: AdapterProvider get() = providers.getValue(kind.id)
    private val models: List<ModelOption> get() = modelsBy[kind.id] ?: ModelCatalog.fallback(kind.id)
    private val family = JComboBox<String>()
    private val version = JComboBox<ModelOption>().apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>?, v: Any?, i: Int, sel: Boolean, f: Boolean) =
                super.getListCellRendererComponent(l, (v as? ModelOption)?.let(ModelCatalog::label) ?: v, i, sel, f)
        }
        toolTipText = "latest = alias that follows the newest version; or pin a specific version"
    }
    private var filling = false
    private val mode = JComboBox(arrayOf("Agent", "Ask-only (no tools)"))
    private val runLabel = JLabel(" ")
    private val pendingBtn = JButton().apply { isVisible = false }
    private val conversation = ConversationPanel(chats, store, workspace, scope) { if (mode.selectedIndex == 1) ChatMode.ASK_ONLY else ChatMode.AGENT }
    private val side = WorkspacePanel(workspace, db)
    private val chatList = ChatListPanel(chats) { id -> select(id) }
    private val sideToggle = JToggleButton("Workspace / Tools", true)
    private val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, conversation, side).apply { resizeWeight = 1.0 }
    private var permissionsDialog: PermissionsDialog? = null
    /** Provider id the status label currently describes. Declared before init: select() sets it. */
    private var checkedKind: String? = null

    init {
        val top = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2))
        top.add(Ui.bold(JLabel("AI")))
        top.add(status)
        top.add(JLabel("Agent:")); top.add(agent)
        top.add(JLabel("Model:")); top.add(family); top.add(version)
        top.add(mode)
        mode.toolTipText = "Agent: tools behind the permission policy. Ask-only: no tools at all (not the same as the Ask policy)."
        top.add(runLabel)
        top.add(pendingBtn)
        top.add(JButton("Permissions").apply { addActionListener { openPermissions() } })
        top.add(JButton("Settings").apply { addActionListener { SettingsDialog(this@MainPanel, store, providers, installer) { checkCli() }.isVisible = true } })
        top.add(JButton("Check CLI").apply { addActionListener { checkCli() } })
        top.add(sideToggle)
        add(top, BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, chatList, split).apply { resizeWeight = 0.0 }, BorderLayout.CENTER)
        sideToggle.addActionListener { side.isVisible = sideToggle.isSelected; split.resetToPreferredSizes(); split.revalidate() }
        family.addActionListener {
            if (filling) return@addActionListener
            val name = family.selectedItem as? String ?: return@addActionListener
            fillVersions(ModelCatalog.families(models).firstOrNull { it.name == name }?.versions.orEmpty(), null)
            storeModel()
        }
        version.addActionListener { if (!filling) storeModel() }
        agent.addActionListener { if (!filling) switchAgent(ProviderKind.entries[agent.selectedIndex]) }
        showModel(kind.defaultModel(store.current))
        pendingBtn.addActionListener { chats.broker.pending().firstOrNull()?.let { chatList.select(it.chatId) } }

        chats.addListener(object : ChatService.Listener {
            override fun chatsChanged() = edt { chatList.refresh() }
            override fun messagesChanged(chatId: String) = edt { conversation.messagesChanged(chatId); if (chatId == conversation.chatId) side.refresh() }
            override fun messageUpdated(message: Message) = edt { conversation.messageUpdated(message) }
            override fun runStateChanged(state: RunState, chatId: String?) = edt { showRun(state, chatId) }
            override fun draftChanged(chatId: String) = edt { if (chatId == conversation.chatId) conversation.reloadDraft() }
            override fun notice(chatId: String?, text: String, error: ErrorCode?) = edt { runLabel.text = text.take(120) }
        })
        chats.broker.addListener(object : PermissionBroker.Listener {
            override fun pendingChanged(pending: List<PermissionRequest>) = edt { showPending(pending) }
            override fun decided(request: PermissionRequest, decision: PermissionDecision) = Unit
            override fun rulesChanged() = edt { permissionsDialog?.refresh() }
        })
        chatList.refresh()
        val first = chats.chats().firstOrNull()?.id ?: newChat().id
        chatList.refresh()
        chatList.select(first)
        if (checkedKind == null) checkCli()
    }

    private fun edt(f: () -> Unit) = if (SwingUtilities.isEventDispatchThread()) f() else SwingUtilities.invokeLater(f)

    private fun select(id: String?) {
        conversation.showChat(id)
        side.showChat(id)
        val shown = kind
        filling = true
        agent.selectedIndex = shown.ordinal
        filling = false
        id?.let { chats.chat(it)?.model }?.let(::showModel)
        conversation.showPending(chats.broker.pending())
        if (shown.id != checkedKind) checkCli()
    }

    private fun newChat() = ProviderKind.of(store.current.provider).let { k -> chats.createChat(provider = k.id, model = k.defaultModel(store.current)) }

    private fun switchAgent(k: ProviderKind) {
        val id = conversation.chatId ?: return
        val chat = chats.chat(id) ?: return
        if (chat.provider == k.id) return
        val ok = chat.cliSessionId == null || javax.swing.JOptionPane.showConfirmDialog(
            this, "Switch this chat to ${k.title}?\nA new ${k.title} session starts; earlier messages are not sent to it.", "Switch agent", javax.swing.JOptionPane.OK_CANCEL_OPTION,
        ) == javax.swing.JOptionPane.OK_OPTION
        try {
            if (ok) chats.setChatProvider(id, k.id, k.defaultModel(store.current))
        } catch (e: Exception) {
            runLabel.text = e.message ?: "Cannot switch agent"
        }
        select(id)
    }

    private fun storeModel() {
        val m = (version.selectedItem as? ModelOption)?.value ?: return
        conversation.chatId?.let { if (chats.chat(it)?.model != m) chats.setChatModel(it, m) }
    }

    private fun fillVersions(list: List<ModelOption>, selected: String?) {
        filling = true
        version.removeAllItems(); list.forEach(version::addItem)
        version.selectedItem = list.firstOrNull { it.value == selected } ?: list.firstOrNull()
        filling = false
    }

    /** Shows a stored model value as family + version (unknown ids stay selectable as-is). */
    private fun showModel(value: String) {
        val (name, versions) = ModelCatalog.locate(value, models)
        filling = true
        family.removeAllItems()
        (ModelCatalog.families(models).map { it.name } + name).distinct().forEach(family::addItem)
        family.selectedItem = name
        filling = false
        fillVersions(versions, value)
    }

    private fun loadModels(p: AdapterProvider) = Thread({
        val list = runCatching { kotlinx.coroutines.runBlocking { p.listModels() } }.getOrNull()
        if (!list.isNullOrEmpty()) edt {
            modelsBy[p.kind.id] = list
            if (p.kind == kind) showModel(conversation.chatId?.let { chats.chat(it)?.model } ?: kind.defaultModel(store.current))
        }
    }, "ai-models").apply { isDaemon = true; start() }

    /** Pending approvals stay visible in the top bar even when another chat is shown. */
    private fun showPending(pending: List<PermissionRequest>) {
        conversation.showPending(pending)
        pendingBtn.isVisible = pending.isNotEmpty()
        val elsewhere = pending.any { it.chatId != conversation.chatId }
        pendingBtn.text = "⚠ ${pending.size} permission(s) pending" + if (elsewhere) " (other chat)" else ""
    }

    private fun showRun(state: RunState, chatId: String?) {
        val name = chatId?.let { chats.chat(it)?.title }?.take(30) ?: ""
        runLabel.text = when (state) {
            RunState.STARTING -> "Starting… ($name)"
            RunState.RUNNING -> "Running ($name)"
            RunState.WAITING_PERMISSION -> "Waiting for permission ($name)"
            RunState.CANCELLING -> "Stopping…"
            RunState.CANCELLED -> "Stopped"
            RunState.FAILED -> "Failed"
            RunState.COMPLETED -> "Done"
            RunState.IDLE -> " "
        }
        conversation.refreshButtons()
        chatList.repaint()
        if (state == RunState.COMPLETED || state == RunState.FAILED || state == RunState.CANCELLED) side.refresh()
    }

    private fun openPermissions() {
        val d = permissionsDialog?.takeIf { it.isDisplayable } ?: PermissionsDialog(this, chats).also { permissionsDialog = it }
        d.refresh()
        d.isVisible = true
    }

    /** Checks the CLI of the shown chat's agent. */
    fun checkCli() {
        val p = provider
        checkedKind = p.kind.id
        status.text = "Checking ${p.kind.title}…"
        Thread({
            val st = runCatching { kotlinx.coroutines.runBlocking { p.checkAvailability() } }.getOrNull()
            edt {
                if (checkedKind != p.kind.id) return@edt // another agent was selected meanwhile
                status.text = when {
                    st == null -> "${p.kind.title}: check failed"
                    st.ready -> "${p.kind.title} ready ${st.cliVersion} · ${st.authMethod ?: "auth ?"}" + (st.sdkVersion?.let { " · SDK $it" } ?: "")
                    else -> "⚠ ${st.problems.first().second.take(90)}"
                }
                if (st?.ready == true) loadModels(p)
                status.toolTipText = st?.let { SettingsDialog.describe(p.kind, it, store.current, p.liveProcesses()).replace("\n", " · ") }
            }
        }, "ai-check").apply { isDaemon = true; start() }
    }

    /** Used by the context menu: attaches to the shown chat, or a new one. */
    fun targetChat(newChat: Boolean): String {
        val id = if (newChat || conversation.chatId == null) newChat().id else conversation.chatId!!
        edt { chatList.refresh(); chatList.select(id) }
        return id
    }

    fun focusComposer() = edt { conversation.focusComposer() }
}
