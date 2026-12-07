package com.ondersec.burpai.application

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import com.ondersec.burpai.domain.AgentException
import com.ondersec.burpai.domain.AiEvent
import com.ondersec.burpai.domain.AiProvider
import com.ondersec.burpai.domain.AiRequest
import com.ondersec.burpai.domain.AttachmentMeta
import com.ondersec.burpai.domain.Chat
import com.ondersec.burpai.domain.ChatMode
import com.ondersec.burpai.domain.DecisionKind
import com.ondersec.burpai.domain.DecisionSource
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.domain.Message
import com.ondersec.burpai.domain.MessageStatus
import com.ondersec.burpai.domain.PermissionDecision
import com.ondersec.burpai.domain.PermissionRequest
import com.ondersec.burpai.domain.Role
import com.ondersec.burpai.domain.RunState
import com.ondersec.burpai.domain.RunStateMachine
import com.ondersec.burpai.domain.StreamAssembler
import com.ondersec.burpai.domain.ToolCard
import com.ondersec.burpai.domain.ToolStatus
import com.ondersec.burpai.security.Sanitizer
import com.ondersec.burpai.storage.Database
import com.ondersec.burpai.storage.Settings
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Chats, drafts and the single active run (one generation globally). Events always belong
 * to the run's chat, whichever chat the UI shows. No Swing here: the UI listens and marshals to the EDT.
 */
class ChatService(
    private val db: Database,
    /** By provider id (Chat.provider), e.g. "claude-code", "codex". */
    private val providers: Map<String, AiProvider>,
    private val workspace: WorkspaceService,
    private val attachments: AttachmentService,
    private val settings: () -> Settings,
    private val sanitizer: Sanitizer = Sanitizer(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Listener {
        fun chatsChanged() {}
        fun messagesChanged(chatId: String) {}
        fun messageUpdated(message: Message) {}
        fun runStateChanged(state: RunState, chatId: String?) {}
        fun draftChanged(chatId: String) {}
        fun notice(chatId: String?, text: String, error: ErrorCode? = null) {}
    }

    data class Draft(val text: String = "", val attachments: List<AttachmentMeta> = emptyList())

    private class ActiveRun(val runId: String, val chatId: String, val mode: ChatMode, val provider: AiProvider) {
        val machine = RunStateMachine(RunState.IDLE).also { it.moveTo(RunState.STARTING) }
        var segment: Message? = null
        var assembler = StreamAssembler()
        val cards = LinkedHashMap<String, Message>()
        val pendingByTool = HashMap<String, String>()
        var job: Job? = null
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val drafts = HashMap<String, Draft>()

    @Volatile
    private var active: ActiveRun? = null

    val broker = PermissionBroker(db, send = { req, d -> onBrokerDecision(req, d) }, clock = clock)

    init {
        db.markInterrupted()
    }

    fun addListener(l: Listener) { listeners += l }
    private fun fire(f: (Listener) -> Unit) = listeners.forEach { runCatching { f(it) } }

    val runState: RunState get() = active?.machine?.state ?: RunState.IDLE
    val activeChatId: String? get() = active?.chatId

    // ---------------- chats ----------------

    fun chats(search: String? = null): List<Chat> = db.chats(search)
    fun chat(id: String): Chat? = db.chat(id)
    fun messages(chatId: String): List<Message> = db.messages(chatId)
    fun attachmentsOf(messageId: String): List<AttachmentMeta> =
        db.attachmentsFor(messageId).mapNotNull { runCatching { json.decodeFromString(AttachmentMeta.serializer(), it) }.getOrNull() }

    private fun providerOf(chat: Chat): AiProvider = providers[chat.provider] ?: providers.values.first()

    fun createChat(title: String = "New chat", provider: String = settings().provider, model: String = settings().model): Chat {
        val id = UUID.randomUUID().toString()
        val dir = workspace.dirFor(id)
        val now = clock()
        val chat = Chat(id, title, provider, null, model, dir.toString(), now, now)
        db.insertChat(chat)
        fire { it.chatsChanged() }
        return chat
    }

    fun renameChat(id: String, title: String) {
        val c = db.chat(id) ?: return
        db.updateChat(c.copy(title = title.trim().take(200).ifEmpty { c.title }, updatedAt = clock()))
        fire { it.chatsChanged() }
    }

    fun setChatModel(id: String, model: String) {
        val c = db.chat(id) ?: return
        db.updateChat(c.copy(model = model, updatedAt = c.updatedAt))
    }

    /** Switches the chat's agent. Its CLI session belongs to the old agent, so the next message starts a new one. */
    fun setChatProvider(id: String, provider: String, model: String) {
        if (active?.chatId == id) throw AgentException(ErrorCode.PROCESS_FAILED, "Stop the active run first")
        val c = db.chat(id) ?: return
        if (c.provider == provider) return
        db.updateChat(c.copy(provider = provider, cliSessionId = null, model = model, updatedAt = clock()))
        fire { it.chatsChanged() }
    }

    /** Deletes history rows; the workspace only on separate confirmation. CLI-side history is not touched. */
    fun deleteChat(id: String, deleteWorkspace: Boolean) {
        if (active?.chatId == id) throw AgentException(ErrorCode.PROCESS_FAILED, "Stop the active run first")
        db.deleteChat(id)
        drafts.remove(id)
        db.putSetting("draft:$id", null)
        if (deleteWorkspace) workspace.delete(id)
        fire { it.chatsChanged() }
    }

    // ---------------- drafts ----------------

    @Synchronized
    fun draft(chatId: String): Draft = drafts.getOrPut(chatId) {
        val text = db.getSetting("draft:$chatId") ?: ""
        val atts = db.getSetting("draftatt:$chatId")?.let { runCatching { json.decodeFromString(ListSerializer(AttachmentMeta.serializer()), it) }.getOrNull() } ?: emptyList()
        Draft(text, atts)
    }

    @Synchronized
    fun setDraftText(chatId: String, text: String) {
        drafts[chatId] = draft(chatId).copy(text = text)
        db.putSetting("draft:$chatId", text)
    }

    @Synchronized
    private fun setDraftAttachments(chatId: String, list: List<AttachmentMeta>) {
        drafts[chatId] = draft(chatId).copy(attachments = list)
        db.putSetting("draftatt:$chatId", json.encodeToString(ListSerializer(AttachmentMeta.serializer()), list))
        fire { it.draftChanged(chatId) }
    }

    /** Adds to the draft only; nothing is sent to the model until Send. */
    fun addHttpToDraft(chatId: String, snaps: List<HttpSnapshot>, part: HttpPart): List<AttachmentMeta> {
        val current = draft(chatId).attachments
        if (current.size + snaps.size > settings().maxAttachments) throw AgentException(
            ErrorCode.WORKSPACE_LIMIT, "At most ${settings().maxAttachments} attachments per message",
        )
        val added = snaps.map { attachments.attachHttp(chatId, it, part) }
        setDraftAttachments(chatId, current + added)
        return added
    }

    fun addFileToDraft(chatId: String, file: java.nio.file.Path): AttachmentMeta {
        val current = draft(chatId).attachments
        if (current.size + 1 > settings().maxAttachments) throw AgentException(ErrorCode.WORKSPACE_LIMIT, "At most ${settings().maxAttachments} attachments per message")
        val meta = attachments.attachLocalFile(chatId, file)
        setDraftAttachments(chatId, current + meta)
        return meta
    }

    fun removeDraftAttachment(chatId: String, id: String) = setDraftAttachments(chatId, draft(chatId).attachments.filterNot { it.id == id })

    fun appendDraftText(chatId: String, text: String) {
        val cur = draft(chatId).text
        setDraftText(chatId, if (cur.isBlank()) text else "$cur\n\n$text")
        fire { it.draftChanged(chatId) }
    }

    // ---------------- runs ----------------

    /** Sends the draft (or [textOverride]). Fails if another run is active. */
    @Synchronized
    fun send(chatId: String, textOverride: String? = null, mode: ChatMode = ChatMode.AGENT, retry: Boolean = false) {
        if (active != null) throw AgentException(ErrorCode.PROCESS_FAILED, "Another generation is running. Stop it first.")
        val chat = db.chat(chatId) ?: throw AgentException(ErrorCode.STORAGE_ERROR, "Chat not found")
        val d = draft(chatId)
        val text = (textOverride ?: d.text).trim()
        val atts = if (retry) lastUserAttachments(chatId) else d.attachments
        if (text.isEmpty() && atts.isEmpty()) return
        val now = clock()
        val runId = UUID.randomUUID().toString()

        // Prompt: inline small prepared attachments within the total budget, reference the rest.
        var budget = settings().inlineTotalLimit
        val parts = atts.map { m ->
            val inline = attachments.inlineText(chatId, m, budget)
            if (inline != null) budget -= inline.length
            m to inline
        }
        val prompt = PromptBuilder.build(text.ifEmpty { "Analyze the attached material." }, parts)

        if (!retry) {
            val userMsg = Message(UUID.randomUUID().toString(), chatId, Role.USER, text, MessageStatus.SENT, runId, now)
            db.upsertMessage(userMsg)
            atts.forEach { db.insertAttachment(it.id, userMsg.id, json.encodeToString(AttachmentMeta.serializer(), it), it.relativePath, it.sha256) }
            setDraftText(chatId, "")
            setDraftAttachments(chatId, emptyList())
        }
        val title = if (chat.title == "New chat" && text.isNotEmpty()) autoTitle(text) else chat.title
        db.updateChat(chat.copy(title = title, updatedAt = now))
        fire { it.chatsChanged(); it.messagesChanged(chatId) }

        val run = ActiveRun(runId, chatId, mode, providerOf(chat))
        active = run
        fire { it.runStateChanged(RunState.STARTING, chatId) }
        val request = AiRequest(runId, chatId, prompt, chat.workspace, chat.model, chat.cliSessionId, mode)
        run.job = scope.launch {
            try {
                run.provider.events(request).collect { ev -> handle(run, ev) }
            } catch (e: Exception) {
                handle(run, AiEvent.Failed(runId, ErrorCode.PROCESS_FAILED, e.message ?: "Run failed"))
            } finally {
                if (!run.machine.state.let { it == RunState.COMPLETED || it == RunState.FAILED || it == RunState.CANCELLED }) {
                    handle(run, AiEvent.Failed(runId, ErrorCode.TRANSPORT_LOST, "Run ended unexpectedly"))
                }
            }
        }
    }

    private fun lastUserAttachments(chatId: String): List<AttachmentMeta> =
        db.messages(chatId).lastOrNull { it.role == Role.USER }?.let { attachmentsOf(it.id) } ?: emptyList()

    /** Manual retry of the last user message (the caller warns about possible duplicate side effects). */
    fun retry(chatId: String, mode: ChatMode) {
        val last = db.messages(chatId).lastOrNull { it.role == Role.USER } ?: return
        send(chatId, textOverride = last.content, mode = mode, retry = true)
    }

    /** Stop: cancels waiting permissions and the processes owned by the run. Completed external actions are not undone. */
    fun stop() {
        val run = active ?: return
        if (!run.machine.moveTo(RunState.CANCELLING)) return
        fire { it.runStateChanged(RunState.CANCELLING, run.chatId) }
        broker.dropRun(run.runId, DecisionSource.CANCELLED)
        scope.launch { run.provider.cancel(run.runId) }
    }

    /** Called from the UI; the answer is written off the EDT. */
    fun decide(requestId: String, kind: DecisionKind, rule: PermissionBroker.RuleDraft? = null) {
        scope.launch {
            try {
                broker.decide(requestId, kind, rule)
            } catch (e: Exception) {
                fire { it.notice(activeChatId, e.message ?: "Decision failed", ErrorCode.PERMISSION_DENIED) }
            }
        }
    }

    private suspend fun onBrokerDecision(req: PermissionRequest, d: PermissionDecision) {
        db.logDecision(req.chatId, req.runId, req.requestId, req.toolName, d.kind.name, d.source.name, d.ruleId, sanitizer.preview(req.input, 1000))
        val run = active
        // Run gone: its adapter already denied everything.
        run?.takeIf { it.runId == req.runId }?.provider?.decidePermission(req.runId, req.requestId, d)
        if (run != null && run.runId == req.runId) synchronized(this) {
            req.toolUseId?.let { updateCard(run, it) { c -> c.copy(decision = "${d.kind.name.lowercase()} (${d.source.name.lowercase().replace('_', ' ')})") } }
        }
    }

    @Synchronized
    private fun handle(run: ActiveRun, ev: AiEvent) {
        if (active !== run) return
        when (ev) {
            is AiEvent.SessionStarted -> {
                run.machine.moveTo(RunState.RUNNING)
                db.chat(run.chatId)?.let { c -> if (c.cliSessionId != ev.sessionId) db.updateChat(c.copy(cliSessionId = ev.sessionId, updatedAt = clock())) }
                fire { it.runStateChanged(run.machine.state, run.chatId) }
            }
            is AiEvent.TextDelta -> { run.assembler.delta(ev.messageId, ev.parentToolUseId, ev.text); publishSegment(run) }
            is AiEvent.AssistantText -> { run.assembler.final(ev.messageId, ev.parentToolUseId, ev.text); publishSegment(run, persist = true) }
            is AiEvent.ToolStarted -> {
                closeSegment(run, MessageStatus.COMPLETE)
                val existing = run.cards[ev.toolUseId]
                if (existing == null) addCard(run, ev.toolUseId, ev.name, sanitizer.preview(ev.input), ev.parentToolUseId, ToolStatus.REQUESTED)
            }
            is AiEvent.PermissionRequested -> {
                val req = ev.request
                val toolId = req.toolUseId ?: "req-${req.requestId}"
                if (run.cards[toolId] == null) {
                    closeSegment(run, MessageStatus.COMPLETE)
                    addCard(run, toolId, req.toolName, sanitizer.preview(req.input), null, ToolStatus.WAITING_PERMISSION)
                } else updateCard(run, toolId) { it.copy(status = ToolStatus.WAITING_PERMISSION) }
                run.pendingByTool[req.requestId] = toolId
                if (run.machine.moveTo(RunState.WAITING_PERMISSION)) fire { it.runStateChanged(RunState.WAITING_PERMISSION, run.chatId) }
                scope.launch { broker.onRequest(req) }
            }
            is AiEvent.PermissionResolved -> {
                broker.onResolvedRemotely(ev.requestId, ev.allowed, ev.reason)
                val toolId = run.pendingByTool.remove(ev.requestId) ?: ev.toolUseId
                toolId?.let { id ->
                    updateCard(run, id) { c ->
                        val decision = c.decision ?: if (ev.allowed) "allow" else "deny (${ev.reason})"
                        c.copy(status = if (ev.allowed) ToolStatus.RUNNING else ToolStatus.DENIED, decision = decision)
                    }
                }
                if (broker.pending().none { it.runId == run.runId } && run.machine.state == RunState.WAITING_PERMISSION) {
                    run.machine.moveTo(RunState.RUNNING)
                    fire { it.runStateChanged(RunState.RUNNING, run.chatId) }
                }
            }
            is AiEvent.ToolResult -> updateCard(run, ev.toolUseId) { c ->
                val st = when {
                    c.status == ToolStatus.DENIED -> ToolStatus.DENIED
                    ev.isError -> ToolStatus.ERROR
                    else -> ToolStatus.COMPLETED
                }
                c.copy(status = st, result = sanitizer.text(ev.content, 4000), finishedAt = clock())
            }
            is AiEvent.Status -> if (ev.code != "RATE_LIMIT_INFO") fire { it.notice(run.chatId, "${ev.code}: ${ev.message}") }
            is AiEvent.Completed -> finish(run, RunState.COMPLETED, MessageStatus.COMPLETE, null, ev.sessionId)
            is AiEvent.Failed -> finish(run, RunState.FAILED, MessageStatus.FAILED, ev, ev.sessionId)
            is AiEvent.Cancelled -> finish(run, RunState.CANCELLED, MessageStatus.CANCELLED, null, ev.sessionId)
            is AiEvent.Unknown -> Unit
        }
    }

    private fun publishSegment(run: ActiveRun, persist: Boolean = false) {
        val text = run.assembler.text()
        if (text.isEmpty()) return
        val seg = run.segment ?: Message(UUID.randomUUID().toString(), run.chatId, Role.ASSISTANT, "", MessageStatus.STREAMING, run.runId, clock()).also {
            run.segment = it
            db.upsertMessage(it)
            fire { l -> l.messagesChanged(run.chatId) }
        }
        val updated = seg.copy(content = text)
        run.segment = updated
        if (persist) db.upsertMessage(updated)
        fire { it.messageUpdated(updated) }
    }

    private fun closeSegment(run: ActiveRun, status: MessageStatus) {
        val seg = run.segment ?: return
        val text = run.assembler.text()
        val done = seg.copy(content = text, status = if (text.isEmpty() && status == MessageStatus.COMPLETE) MessageStatus.COMPLETE else status)
        db.upsertMessage(done)
        fire { it.messageUpdated(done) }
        run.segment = null
        run.assembler = StreamAssembler()
    }

    private fun addCard(run: ActiveRun, toolUseId: String, name: String, preview: String, parent: String?, status: ToolStatus) {
        val card = ToolCard(toolUseId, name, status, preview, parentToolUseId = parent, startedAt = clock())
        val msg = Message(UUID.randomUUID().toString(), run.chatId, Role.TOOL, json.encodeToString(ToolCard.serializer(), card), MessageStatus.STREAMING, run.runId, clock())
        run.cards[toolUseId] = msg
        db.upsertMessage(msg)
        db.upsertToolEvent(run.chatId, run.runId, toolUseId, parent, name, status.name, preview.take(500))
        fire { it.messagesChanged(run.chatId) }
    }

    private fun updateCard(run: ActiveRun, toolUseId: String, f: (ToolCard) -> ToolCard) {
        val msg = run.cards[toolUseId] ?: return
        val card = f(json.decodeFromString(ToolCard.serializer(), msg.content))
        val terminal = card.status in setOf(ToolStatus.COMPLETED, ToolStatus.ERROR, ToolStatus.DENIED, ToolStatus.CANCELLED)
        val updated = msg.copy(content = json.encodeToString(ToolCard.serializer(), card), status = if (terminal) MessageStatus.COMPLETE else MessageStatus.STREAMING)
        run.cards[toolUseId] = updated
        db.upsertMessage(updated)
        db.upsertToolEvent(run.chatId, run.runId, toolUseId, card.parentToolUseId, card.name, card.status.name, card.result?.take(500))
        fire { it.messageUpdated(updated) }
    }

    private fun finish(run: ActiveRun, state: RunState, msgStatus: MessageStatus, failure: AiEvent.Failed?, sessionId: String?) {
        if (state == RunState.CANCELLED && run.machine.state != RunState.CANCELLING) run.machine.moveTo(RunState.CANCELLING)
        if (state == RunState.COMPLETED && run.machine.state == RunState.WAITING_PERMISSION) run.machine.moveTo(RunState.RUNNING)
        if (!run.machine.moveTo(state)) {
            // e.g. completed arriving while cancelling: the run still ends.
            if (run.machine.state == RunState.CANCELLING) run.machine.moveTo(RunState.CANCELLED) else run.machine.moveTo(RunState.FAILED)
        }
        sessionId?.let { sid -> db.chat(run.chatId)?.let { c -> if (c.cliSessionId != sid) db.updateChat(c.copy(cliSessionId = sid, updatedAt = clock())) } }
        broker.dropRun(run.runId, if (state == RunState.CANCELLED) DecisionSource.CANCELLED else DecisionSource.TRANSPORT_LOST)
        // Partial text is kept on cancel or failure.
        closeSegment(run, msgStatus)
        run.cards.keys.toList().forEach { id ->
            updateCard(run, id) { c -> if (c.status in setOf(ToolStatus.REQUESTED, ToolStatus.WAITING_PERMISSION, ToolStatus.RUNNING)) c.copy(status = ToolStatus.CANCELLED, finishedAt = clock()) else c }
        }
        if (failure != null) {
            val text = "**${failure.code}** — ${explain(failure.code)}\n\n${sanitizer.text(failure.message, 600)}"
            if (failure.code == ErrorCode.SESSION_NOT_FOUND) db.chat(run.chatId)?.let { db.updateChat(it.copy(cliSessionId = null)) }
            db.upsertMessage(Message(UUID.randomUUID().toString(), run.chatId, Role.SYSTEM, text, MessageStatus.FAILED, run.runId, clock()))
            fire { it.notice(run.chatId, "Run failed: ${failure.code}", failure.code) }
        }
        val finalState = run.machine.state
        active = null
        fire { it.runStateChanged(finalState, run.chatId); it.messagesChanged(run.chatId); it.chatsChanged() }
    }

    fun shutdown() {
        stop()
        providers.values.forEach { it.shutdown() }
        broker.clearSessionRules()
        scope.cancel()
    }

    companion object {
        fun autoTitle(text: String): String {
            val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "Chat"
            return if (line.length > 48) line.take(47).trimEnd() + "…" else line
        }

        fun explain(code: ErrorCode): String = when (code) {
            ErrorCode.CLI_NOT_FOUND -> "The provider CLI was not found. Set the path in Settings."
            ErrorCode.CLI_INCOMPATIBLE -> "The installed provider CLI version is not supported."
            ErrorCode.AUTH_REQUIRED -> "The provider CLI is not logged in. Log in with it in a terminal."
            ErrorCode.RATE_LIMIT -> "Usage or rate limit reached. Not retried automatically."
            ErrorCode.NETWORK -> "Network error reaching the provider."
            ErrorCode.PERMISSION_DENIED -> "Denied by policy or by the user."
            ErrorCode.PERMISSION_TIMEOUT -> "No decision was made in time; the action was denied."
            ErrorCode.TRANSPORT_LOST -> "Connection to the adapter was lost; pending actions were denied."
            ErrorCode.SESSION_NOT_FOUND -> "The CLI session could not be resumed; the next message starts a new session."
            ErrorCode.MALFORMED_OUTPUT -> "Unexpected output from the adapter."
            ErrorCode.PROCESS_FAILED -> "The provider CLI process failed."
            ErrorCode.WORKSPACE_LIMIT -> "A workspace or file size limit was exceeded."
            ErrorCode.STORAGE_ERROR -> "Local storage error."
            ErrorCode.ADAPTER_NOT_INSTALLED -> "The local SDK adapter is not installed. Use Settings → Install adapter."
        }
    }
}
