package com.ondersec.burpai.ui

import com.ondersec.burpai.application.ChatService
import com.ondersec.burpai.application.WorkspaceService
import com.ondersec.burpai.domain.Chat
import com.ondersec.burpai.storage.Database
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.Date
import javax.swing.BorderFactory
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/** Left column: chats with search, sorting, rename and delete. */
class ChatListPanel(private val chats: ChatService, private val onSelect: (String?) -> Unit) : JPanel(BorderLayout()) {
    private val model = DefaultListModel<Chat>()
    // Track viewport width so long titles are elided ("…") instead of adding a horizontal scrollbar.
    private val list = object : JList<Chat>(model) { override fun getScrollableTracksViewportWidth() = true }
    private val search = JTextField()
    private val sort = JComboBox(arrayOf("Recent", "Title"))
    private var suppress = false

    init {
        preferredSize = Dimension(220, 400)
        val top = JPanel(BorderLayout(2, 2))
        top.add(JButton("+ New chat").apply { addActionListener { newChat() } }, BorderLayout.NORTH)
        search.toolTipText = "Search titles and messages"
        search.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = refresh()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = refresh()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = refresh()
        })
        top.add(search, BorderLayout.CENTER)
        top.add(sort, BorderLayout.SOUTH)
        sort.addActionListener { refresh() }
        add(top, BorderLayout.NORTH)
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = object : ListCellRenderer<Chat> {
            private val title = JLabel()
            private val meta = JLabel()
            private val cell = JPanel(BorderLayout()).apply {
                border = BorderFactory.createEmptyBorder(3, 6, 3, 6)
                add(title, BorderLayout.NORTH)
                add(meta, BorderLayout.SOUTH)
            }
            override fun getListCellRendererComponent(l: JList<out Chat>, c: Chat, i: Int, sel: Boolean, focus: Boolean): Component {
                title.text = (if (chats.activeChatId == c.id) "● " else "") + c.title
                meta.text = "${Ui.time.format(Date(c.updatedAt))} · ${c.model}"
                meta.font = l.font.deriveFont(l.font.size2D - 1f)
                cell.background = if (sel) l.selectionBackground else l.background
                title.foreground = if (sel) l.selectionForeground else l.foreground
                meta.foreground = if (sel) l.selectionForeground else Ui.dim()
                cell.toolTipText = c.title
                return cell
            }
        }
        list.addListSelectionListener { if (!it.valueIsAdjusting && !suppress) onSelect(list.selectedValue?.id) }
        list.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)
        })
        add(JScrollPane(list), BorderLayout.CENTER)
    }

    private fun popup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val idx = list.locationToIndex(e.point).takeIf { it >= 0 } ?: return
        list.selectedIndex = idx
        val chat = model[idx]
        JPopupMenu().apply {
            add(JMenuItem("Rename…").apply { addActionListener { rename(chat) } })
            add(JMenuItem("Delete…").apply { addActionListener { delete(chat) } })
        }.show(list, e.x, e.y)
    }

    fun newChat() {
        val c = chats.createChat()
        refresh()
        select(c.id)
    }

    private fun rename(c: Chat) {
        val t = JOptionPane.showInputDialog(this, "Chat title:", c.title) ?: return
        chats.renameChat(c.id, t)
    }

    private fun delete(c: Chat) {
        if (JOptionPane.showConfirmDialog(this, "Delete chat \"${c.title}\" and its local history?", "Delete chat", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        val ws = JOptionPane.showConfirmDialog(
            this, "Also delete the workspace folder with attachments and results?\n${c.workspace}\n\nThe AI CLI's own session history, backups and provider-side data are not deleted.",
            "Delete workspace", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE,
        ) == JOptionPane.YES_OPTION
        try { chats.deleteChat(c.id, ws) } catch (e: Exception) { JOptionPane.showMessageDialog(this, e.message) }
    }

    fun refresh() {
        val selected = list.selectedValue?.id
        var items = chats.chats(search.text)
        if (sort.selectedIndex == 1) items = items.sortedBy { it.title.lowercase() }
        suppress = true
        model.clear()
        items.forEach(model::addElement)
        val idx = items.indexOfFirst { it.id == selected }
        if (idx >= 0) list.selectedIndex = idx
        suppress = false
        if (selected != null && idx < 0 && search.text.isEmpty()) onSelect(null)
    }

    fun select(id: String) {
        val idx = (0 until model.size()).firstOrNull { model[it].id == id } ?: return
        list.selectedIndex = idx
    }

    fun selectedId(): String? = list.selectedValue?.id
}

/** Right column: workspace tree with text preview and export, plus the decision log. */
class WorkspacePanel(private val workspace: WorkspaceService, private val db: Database) : JPanel(BorderLayout()) {
    private var chatId: String? = null
    private val root = DefaultMutableTreeNode("workspace")
    private val tree = JTree(DefaultTreeModel(root, true))
    private val preview = Ui.textArea("")
    private val info = JLabel(" ")
    private val log = DefaultTableModel(arrayOf("Time", "Tool", "Decision", "Source", "Arguments (masked)"), 0)

    init {
        preferredSize = Dimension(300, 400)
        val tabs = JTabbedPane()
        val wsPanel = JPanel(BorderLayout())
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 2, 2))
        bar.add(JButton("Refresh").apply { addActionListener { refresh() } })
        bar.add(JButton("Export…").apply { addActionListener { export() } })
        wsPanel.add(bar, BorderLayout.NORTH)
        wsPanel.add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(tree), JScrollPane(preview)).apply { resizeWeight = 0.5 }, BorderLayout.CENTER)
        wsPanel.add(info, BorderLayout.SOUTH)
        tree.addTreeSelectionListener { showSelected() }
        tabs.addTab("Workspace", wsPanel)
        val logPanel = JPanel(BorderLayout())
        logPanel.add(JButton("Refresh").apply { addActionListener { refreshLog() } }, BorderLayout.NORTH)
        logPanel.add(JScrollPane(JTable(log).apply { setDefaultEditor(Any::class.java, null) }), BorderLayout.CENTER)
        tabs.addTab("Decisions", logPanel)
        add(tabs, BorderLayout.CENTER)
    }

    fun showChat(id: String?) { chatId = id; refresh() }

    private data class Item(val node: WorkspaceService.Node) {
        override fun toString() = if (node.directory) node.name + "/" else "${node.name}  (${WorkspaceService.human(node.size)}, ${node.type})"
    }

    fun refresh() {
        root.removeAllChildren()
        val id = chatId
        if (id != null) {
            val byPath = HashMap<String, DefaultMutableTreeNode>()
            runCatching { workspace.tree(id) }.getOrDefault(emptyList()).forEach { n ->
                val node = DefaultMutableTreeNode(Item(n), n.directory)
                byPath[n.relativePath] = node
                val parent = n.relativePath.substringBeforeLast('/', "").let { if (it.isEmpty()) root else byPath[it] ?: root }
                parent.add(node)
            }
        }
        (tree.model as DefaultTreeModel).reload()
        for (i in 0 until tree.rowCount) tree.expandRow(i)
        refreshLog()
    }

    private fun refreshLog() {
        log.rowCount = 0
        db.decisions(200).forEach { d -> log.addRow(arrayOf(Ui.time.format(Date(d.createdAt)), d.toolName, d.decision, d.source, d.summary?.replace('\n', ' ')?.take(200))) }
    }

    private fun selectedItem(): WorkspaceService.Node? = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Item)?.node

    private fun showSelected() {
        val n = selectedItem() ?: return
        val id = chatId ?: return
        if (n.directory) { preview.text = ""; info.text = n.relativePath; return }
        info.text = "${n.relativePath} · ${WorkspaceService.human(n.size)} · ${n.type}"
        // Read off the EDT: files can be large.
        Thread({
            val text = runCatching { workspace.preview(id, n.relativePath) }.getOrElse { "[${it.message}]" }
            javax.swing.SwingUtilities.invokeLater { preview.text = text; preview.caretPosition = 0 }
        }, "ai-preview").apply { isDaemon = true; start() }
    }

    private fun export() {
        val n = selectedItem() ?: return
        val id = chatId ?: return
        if (n.directory) return
        val fc = JFileChooser().apply { selectedFile = java.io.File(n.name) }
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        runCatching { workspace.export(id, n.relativePath, fc.selectedFile.toPath()) }.onFailure { JOptionPane.showMessageDialog(this, it.message) }
    }
}
