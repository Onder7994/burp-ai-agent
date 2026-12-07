package com.ondersec.burpai.provider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.ondersec.burpai.domain.AiEvent
import com.ondersec.burpai.domain.AiProvider
import com.ondersec.burpai.domain.AiRequest
import com.ondersec.burpai.domain.ChatMode
import com.ondersec.burpai.domain.DecisionKind
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.domain.ModelOption
import com.ondersec.burpai.domain.PermissionDecision
import com.ondersec.burpai.domain.ProviderStatus
import com.ondersec.burpai.storage.Settings
import java.io.BufferedWriter
import java.io.File
import java.io.InputStream
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The agent CLIs the extension can drive. [id] is stored per chat. */
enum class ProviderKind(val id: String, val title: String, val cli: String, val script: String, val minCli: String, val login: String) {
    /** Claude Code through the official Agent SDK (adapter.mjs; needs `npm ci`). */
    CLAUDE("claude-code", "Claude Code", "claude", "adapter.mjs", "2.1.259", "claude"),
    /** Codex through `codex app-server` (codex-adapter.mjs; no npm dependencies). */
    CODEX("codex", "Codex", "codex", "codex-adapter.mjs", "0.170.0", "codex login");

    fun cliPath(s: Settings) = if (this == CODEX) s.codexCliPath else s.cliPath
    fun defaultModel(s: Settings) = if (this == CODEX) s.codexModel else s.model

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: CLAUDE
    }
}

/**
 * An agent CLI behind a local adapter script (JSONL over stdin/stdout, same protocol for every [kind]).
 * One adapter process per run; the run's CLI session is resumed by its explicit session ID.
 */
class AdapterProvider(
    private val settings: () -> Settings,
    private val home: Path,
    val kind: ProviderKind = ProviderKind.CLAUDE,
    private val supervisor: ProcessSupervisor = ProcessSupervisor(),
    /** Extra adapter env (tests point the adapter at a fake SDK). */
    private val extraEnv: Map<String, String> = emptyMap(),
) : AiProvider {

    private class RunHandle(val process: Process, val writer: BufferedWriter, val cancelRequested: AtomicBoolean = AtomicBoolean(false)) {
        @Synchronized
        fun write(line: String): Boolean = try {
            writer.write(line); writer.write("\n"); writer.flush(); true
        } catch (_: Exception) {
            false
        }
    }

    private val runs = ConcurrentHashMap<String, RunHandle>()

    fun adapterDir(s: Settings = settings()): Path = if (s.adapterDir.isNotBlank()) Path.of(s.adapterDir) else home.resolve("adapter")

    private fun pathEnv(s: Settings, vararg exes: String?): String {
        val dirs = exes.filterNotNull().mapNotNull { File(it).parent } + s.extraPath.split(File.pathSeparator).filter { it.isNotBlank() }
        return (dirs + (System.getenv("PATH") ?: "")).distinct().joinToString(File.pathSeparator)
    }

    /** CLI picked by the last check when no path is set: GUI-launched Burp often has an old system CLI first on PATH. */
    @Volatile private var autoCli: String? = null

    fun locateCli(s: Settings = settings()): String? =
        if (kind.cliPath(s).isBlank()) autoCli?.takeIf { File(it).canExecute() } ?: ProcessSupervisor.locate("", kind.cli, pathEnv(s))
        else ProcessSupervisor.locate(kind.cliPath(s), kind.cli, pathEnv(s))
    fun locateNode(s: Settings = settings()) = ProcessSupervisor.locate(s.nodePath, "node", pathEnv(s))

    fun sdkVersion(dir: Path = adapterDir()): String? {
        if (kind == ProviderKind.CODEX) return null
        val pkg = dir.resolve("node_modules/@anthropic-ai/claude-agent-sdk/package.json")
        if (!Files.isRegularFile(pkg)) return null
        return runCatching { (Json.parseToJsonElement(Files.readString(pkg)) as JsonObject)["version"]?.let { (it as JsonPrimitive).contentOrNull } }.getOrNull()
    }

    /** Adapter script present and, for Claude, its SDK installed (tests inject a fake SDK via [extraEnv]). */
    private fun adapterReady(dir: Path) =
        Files.isRegularFile(dir.resolve(kind.script)) && (kind == ProviderKind.CODEX || extraEnv.isNotEmpty() || sdkVersion(dir) != null)

    override suspend fun checkAvailability(): ProviderStatus {
        val s = settings()
        val problems = mutableListOf<Pair<ErrorCode, String>>()
        val node = locateNode(s)
        val cliVersions = (if (kind.cliPath(s).isNotBlank()) listOfNotNull(locateCli(s)) else ProcessSupervisor.locateAll(kind.cli, pathEnv(s)))
            .asSequence().map { it to Regex("(\\d+)\\.(\\d+)\\.(\\d+)").find(supervisor.runShort(listOf(it, "--version"), mapOf("PATH" to pathEnv(s, it, node))).stdout)?.value }
        // First compatible CLI in search order, else the first one found (to report why it is unusable).
        val (cli, foundVersion) = cliVersions.firstOrNull { (_, v) -> v != null && versionAtLeast(v, kind.minCli) } ?: cliVersions.firstOrNull() ?: (null to null)
        if (kind.cliPath(s).isBlank()) autoCli = cli
        val env = mapOf("PATH" to pathEnv(s, cli, node))
        var cliVersion: String? = null
        var loggedIn: Boolean? = null
        var authMethod: String? = null
        var subscription: String? = null
        if (cli == null) problems += ErrorCode.CLI_NOT_FOUND to "${kind.title} CLI not found. Set its path in Settings."
        else {
            cliVersion = foundVersion
            if (cliVersion == null) problems += ErrorCode.CLI_INCOMPATIBLE to "Cannot read the version of $cli."
            else if (!versionAtLeast(cliVersion, kind.minCli)) problems += ErrorCode.CLI_INCOMPATIBLE to "CLI $cliVersion ($cli) is older than the minimum ${kind.minCli}. Update it or set a newer CLI path in Settings."
            // `claude auth status` / `codex login status` read local credentials only: no model request, nothing billed.
            if (kind == ProviderKind.CODEX) {
                val a = supervisor.runShort(listOf(cli, "login", "status"), env)
                val text = (a.stdout + "\n" + a.stderr).lineSequence().firstOrNull { it.contains("logged in", ignoreCase = true) }?.trim()
                loggedIn = when {
                    text == null -> null
                    text.startsWith("Not logged in", ignoreCase = true) -> false
                    else -> a.exit == 0
                }
                authMethod = text?.substringAfter("using ", "")?.ifBlank { null }
            } else {
                val a = supervisor.runShort(listOf(cli, "auth", "status"), env)
                runCatching { Json.parseToJsonElement(a.stdout) as JsonObject }.getOrNull()?.let { o ->
                    loggedIn = (o["loggedIn"] as? JsonPrimitive)?.booleanOrNull
                    authMethod = (o["authMethod"] as? JsonPrimitive)?.contentOrNull
                    subscription = (o["subscriptionType"] as? JsonPrimitive)?.contentOrNull
                }
            }
            if (loggedIn == false) problems += ErrorCode.AUTH_REQUIRED to "${kind.title} is not logged in. Run `${kind.login}` in a terminal and log in."
        }
        var nodeVersion: String? = null
        if (node == null) problems += ErrorCode.ADAPTER_NOT_INSTALLED to "Node.js (>= 18) not found. Set its path in Settings."
        else {
            nodeVersion = supervisor.runShort(listOf(node, "--version"), env).stdout.trim().ifEmpty { null }
            val major = nodeVersion?.removePrefix("v")?.substringBefore('.')?.toIntOrNull()
            if (major == null || major < 18) problems += ErrorCode.ADAPTER_NOT_INSTALLED to "Node.js >= 18 required (found ${nodeVersion ?: "unknown"})."
        }
        val dir = adapterDir(s)
        val sdk = sdkVersion(dir)
        val installed = adapterReady(dir)
        if (!installed) problems += ErrorCode.ADAPTER_NOT_INSTALLED to
            if (kind == ProviderKind.CODEX) "${kind.script} is missing in $dir." else "SDK adapter dependencies are not installed in $dir."
        val bwrap = ProcessSupervisor.locate("", "bwrap", System.getenv("PATH") ?: "") != null
        return ProviderStatus(cli, cliVersion, loggedIn, authMethod, subscription, node, nodeVersion, dir.toString(), installed, sdk, bwrap, problems)
    }

    /** Asks the SDK for the CLI's model list (aliases + pinned versions). No prompt is sent, nothing is billed. */
    override suspend fun listModels(): List<ModelOption> = withContext(Dispatchers.IO) {
        val s = settings()
        val cli = locateCli(s) ?: throw IllegalStateException("${kind.title} CLI not found")
        val node = locateNode(s) ?: throw IllegalStateException("Node.js not found")
        val dir = adapterDir(s)
        check(adapterReady(dir)) { "SDK adapter is not installed" }
        val process = supervisor.start(listOf(node, dir.resolve(kind.script).toString()), dir, mapOf("PATH" to pathEnv(s, cli, node)) + extraEnv)
        val handle = RunHandle(process, BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8)))
        Thread({ drain(process.errorStream, BoundedTail(STDERR_KEEP)) }, "${kind.cli}-models-stderr").apply { isDaemon = true; start() }
        val result = java.util.concurrent.CompletableFuture<EventMapper.Frame.Models>()
        Thread({
            val mapper = EventMapper("models", "")
            runCatching {
                LineReader(process.inputStream, MAX_LINE).forEach { line ->
                    when (val f = line?.let(mapper::map)) {
                        is EventMapper.Frame.Ready -> handle.write(buildJsonObject {
                            put("type", "models")
                            put("options", buildJsonObject { put("cliPath", cli); put("path", pathEnv(s, cli, node)) })
                        }.toString())
                        is EventMapper.Frame.Models -> { result.complete(f); handle.write("""{"type":"shutdown"}""") }
                        else -> Unit
                    }
                }
            }
            result.completeExceptionally(IllegalStateException("Adapter exited without a model list"))
        }, "${kind.cli}-models-stdout").apply { isDaemon = true; start() }
        try {
            val f = result.get(MODELS_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (f.models.isEmpty() && f.code != null) throw IllegalStateException("${f.code}: ${f.message}")
            f.models
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } finally {
            if (!process.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) supervisor.terminate(process)
        }
    }

    fun startCommand(request: AiRequest, s: Settings, cli: String): String = buildJsonObject {
        put("type", "start")
        put("runId", request.runId)
        put("prompt", request.prompt)
        put("options", buildJsonObject {
            put("cwd", request.cwd)
            put("cliPath", cli)
            put("model", request.model)
            request.resumeSessionId?.let { put("resume", it) }
            put("mode", if (request.mode == ChatMode.ASK_ONLY) "ask" else "agent")
            put("permissionTimeoutMs", s.permissionTimeoutSec * 1000L)
            put("path", pathEnv(s, cli, locateNode(s)))
            putJsonArray("settingSources") { s.settingSources.forEach { add(it) } }
            put("codexUserConfig", s.codexUserConfig)
            put("strictMcpConfig", s.strictMcpConfig)
            loadMcpServers(s)?.let { put("mcpServers", it) }
            putJsonArray("pluginDirs") { s.pluginDirs.forEach { add(it) } }
            putJsonArray("disallowedTools") { s.disallowedTools.forEach { add(it) } }
            put("skills", s.enableSkills)
            put("sandbox", s.sandbox)
        })
    }.toString()

    /** Reads `mcpServers` from the MCP config file the user explicitly selected as trusted. */
    private fun loadMcpServers(s: Settings): JsonObject? {
        if (s.mcpConfigPath.isBlank()) return null
        val o = Json.parseToJsonElement(Files.readString(Path.of(s.mcpConfigPath))) as? JsonObject ?: return null
        return (o["mcpServers"] as? JsonObject) ?: o
    }

    override fun events(request: AiRequest): Flow<AiEvent> = callbackFlow {
        val s = settings()
        val cli = locateCli(s)
        val node = locateNode(s)
        val dir = adapterDir(s)
        val fail: (ErrorCode, String) -> Unit = { c, m -> trySend(AiEvent.Failed(request.runId, c, m)); close() }
        when {
            cli == null -> { fail(ErrorCode.CLI_NOT_FOUND, "${kind.title} CLI not found"); awaitClose(); return@callbackFlow }
            node == null -> { fail(ErrorCode.ADAPTER_NOT_INSTALLED, "Node.js not found"); awaitClose(); return@callbackFlow }
            !adapterReady(dir) -> {
                fail(ErrorCode.ADAPTER_NOT_INSTALLED, "SDK adapter is not installed"); awaitClose(); return@callbackFlow
            }
        }
        val start = try { startCommand(request, s, cli!!) } catch (e: Exception) {
            fail(ErrorCode.PROCESS_FAILED, "Cannot read MCP config: ${e.message}"); awaitClose(); return@callbackFlow
        }
        val process = try {
            supervisor.start(listOf(node!!, dir.resolve(kind.script).toString()), dir, mapOf("PATH" to pathEnv(s, cli, node)) + extraEnv)
        } catch (e: Exception) {
            fail(ErrorCode.PROCESS_FAILED, "Cannot start adapter: ${e.message}"); awaitClose(); return@callbackFlow
        }
        val handle = RunHandle(process, BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8)))
        runs[request.runId] = handle
        val mapper = EventMapper(request.runId, request.chatId)
        val stderr = BoundedTail(STDERR_KEEP)
        val terminalSent = AtomicBoolean(false)

        Thread({ drain(process.errorStream, stderr) }, "${kind.cli}-adapter-stderr").apply { isDaemon = true; start() }
        Thread({
            try {
                LineReader(process.inputStream, MAX_LINE).forEach { line ->
                    if (line == null) {
                        trySendBlocking(AiEvent.Status(request.runId, ErrorCode.MALFORMED_OUTPUT.name, "Oversized adapter line dropped"))
                        return@forEach
                    }
                    when (val f = mapper.map(line)) {
                        is EventMapper.Frame.Ready -> if (!handle.write(start)) fail(ErrorCode.TRANSPORT_LOST, "Cannot write to adapter")
                        is EventMapper.Frame.Fatal -> { terminalSent.set(true); trySendBlocking(AiEvent.Failed(request.runId, f.code, f.message)) }
                        is EventMapper.Frame.Event -> {
                            if (f.event.terminal) {
                                if (!terminalSent.compareAndSet(false, true)) return@forEach
                                // Run is over: let the adapter exit.
                                handle.write("""{"type":"shutdown"}""")
                            }
                            trySendBlocking(f.event)
                        }
                        is EventMapper.Frame.Idle, is EventMapper.Frame.Probe, is EventMapper.Frame.Models -> Unit
                    }
                }
            } catch (_: Exception) {
                // stream closed
            }
            val exit = runCatching { process.waitFor() }.getOrDefault(-1)
            if (terminalSent.compareAndSet(false, true)) {
                if (handle.cancelRequested.get()) trySendBlocking(AiEvent.Cancelled(request.runId, null))
                else trySendBlocking(AiEvent.Failed(request.runId, ErrorCode.TRANSPORT_LOST, "Adapter exited (code $exit) without finishing the run. ${stderr.summary()}"))
            }
            close()
        }, "${kind.cli}-adapter-stdout").apply { isDaemon = true; start() }

        val timeout = Thread({
            try {
                Thread.sleep(s.generationTimeoutSec * 1000L)
                if (process.isAlive && !terminalSent.get()) {
                    if (terminalSent.compareAndSet(false, true)) trySendBlocking(AiEvent.Failed(request.runId, ErrorCode.PROCESS_FAILED, "Generation timed out after ${s.generationTimeoutSec}s"))
                    supervisor.terminate(process)
                }
            } catch (_: InterruptedException) { }
        }, "${kind.cli}-adapter-timeout").apply { isDaemon = true; start() }

        awaitClose {
            timeout.interrupt()
            runs.remove(request.runId)
            if (process.isAlive) Thread({ supervisor.terminate(process) }, "${kind.cli}-adapter-reaper").apply { isDaemon = true; start() }
        }
    }

    override suspend fun decidePermission(runId: String, requestId: String, decision: PermissionDecision) {
        val h = runs[runId] ?: return // run gone: the adapter already denied everything
        h.write(buildJsonObject {
            put("type", "permission_response")
            put("runId", runId)
            put("requestId", requestId)
            put("decision", if (decision.kind == DecisionKind.ALLOW) "allow" else "deny")
            decision.message?.let { put("message", it) }
        }.toString())
    }

    override suspend fun cancel(runId: String) {
        val h = runs[runId] ?: return
        h.cancelRequested.set(true)
        h.write("""{"type":"cancel","runId":${JsonPrimitive(runId)}}""")
        // Escalate if the adapter does not stop on its own.
        Thread({
            if (!h.process.waitFor(CANCEL_GRACE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) supervisor.terminate(h.process)
        }, "${kind.cli}-adapter-cancel").apply { isDaemon = true; start() }
    }

    override fun shutdown() {
        runs.values.forEach { it.cancelRequested.set(true); it.write("""{"type":"shutdown"}""") }
        supervisor.terminateAll()
        runs.clear()
    }

    fun liveProcesses() = supervisor.liveCount()

    /** Keeps only the tail of stderr; its content is never written to Burp's log. */
    class BoundedTail(private val max: Int) {
        private val sb = StringBuilder()
        var total = 0L
            private set

        @Synchronized
        fun add(s: String) {
            total += s.length
            sb.append(s)
            if (sb.length > max) sb.delete(0, sb.length - max)
        }

        @Synchronized
        fun summary(): String = if (total == 0L) "" else "stderr: $total chars"
    }

    private fun drain(input: InputStream, tail: BoundedTail) {
        val buf = ByteArray(8192)
        input.use { while (true) { val n = it.read(buf); if (n < 0) break; tail.add(String(buf, 0, n, Charsets.UTF_8)) } }
    }

    /** UTF-8 lines with a length cap; an oversized line yields one null and is skipped. */
    class LineReader(private val input: InputStream, private val maxBytes: Int) {
        fun forEach(f: (String?) -> Unit) {
            val buf = java.io.ByteArrayOutputStream()
            var oversized = false
            val chunk = ByteArray(16384)
            input.use {
                while (true) {
                    val n = it.read(chunk)
                    if (n < 0) break
                    for (i in 0 until n) {
                        val b = chunk[i]
                        if (b == '\n'.code.toByte()) {
                            if (oversized) f(null) else f(buf.toString(Charsets.UTF_8).trimEnd('\r'))
                            buf.reset(); oversized = false
                        } else if (!oversized) {
                            if (buf.size() >= maxBytes) { oversized = true; buf.reset() } else buf.write(b.toInt())
                        }
                    }
                }
            }
            if (buf.size() > 0 && !oversized) f(buf.toString(Charsets.UTF_8))
        }
    }

    companion object {
        const val MAX_LINE = 8 * 1024 * 1024
        const val STDERR_KEEP = 16 * 1024
        const val CANCEL_GRACE_MS = 5000L
        const val MODELS_TIMEOUT_MS = 30_000L

        fun versionAtLeast(v: String, min: String): Boolean {
            val a = v.split('.').map { it.toIntOrNull() ?: 0 }
            val b = min.split('.').map { it.toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return true
        }
    }
}
