package com.ondersec.burpai.application

import com.ondersec.burpai.domain.AgentException
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.security.PathSafety
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** Per-chat workspace: the CLI's stable cwd and the home of attachments and results. */
class WorkspaceService(
    private val root: () -> Path,
    private val maxWorkspaceBytes: () -> Long,
    /** Existing chats keep the folder they were created in, even if the root setting changes later. */
    private val locate: (String) -> Path? = { null },
) {
    data class Node(val relativePath: String, val name: String, val directory: Boolean, val size: Long, val type: String, val modified: Long)

    fun dirFor(chatId: String): Path {
        require(Regex("[A-Za-z0-9-]{8,64}").matches(chatId)) { "Bad chat id" }
        val dir = PathSafety.createPrivateDirs(locate(chatId) ?: root().resolve(chatId))
        SUBDIRS.forEach { PathSafety.createPrivateDirs(dir.resolve(it)) }
        return dir
    }

    fun usedBytes(dir: Path): Long = if (!Files.exists(dir)) 0 else Files.walk(dir).use { s ->
        s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.mapToLong { runCatching { Files.size(it) }.getOrDefault(0) }.sum()
    }

    /** Checked before any write made by the extension; the AI CLI's own tool writes are not limited by this. */
    fun ensureCapacity(dir: Path, extra: Long) {
        val used = usedBytes(dir)
        if (used + extra > maxWorkspaceBytes()) throw AgentException(
            ErrorCode.WORKSPACE_LIMIT, "Workspace limit exceeded: ${human(used)} used + ${human(extra)} > ${human(maxWorkspaceBytes())}",
        )
    }

    fun tree(chatId: String): List<Node> {
        val dir = dirFor(chatId)
        return Files.walk(dir).use { s ->
            s.filter { it != dir && !Files.isSymbolicLink(it) }.map { p ->
                val dirFlag = p.isDirectory(LinkOption.NOFOLLOW_LINKS)
                Node(
                    dir.relativize(p).toString(), p.name, dirFlag, if (dirFlag) 0 else runCatching { Files.size(p) }.getOrDefault(0),
                    if (dirFlag) "dir" else typeOf(p), runCatching { Files.getLastModifiedTime(p).toMillis() }.getOrDefault(0),
                )
            }.toList()
        }.sortedBy { it.relativePath }
    }

    /** Text preview of a workspace file; binary files are reported, never rendered or executed. */
    fun preview(chatId: String, relative: String, maxBytes: Int = 256 * 1024): String {
        val p = PathSafety.resolveInside(dirFor(chatId), relative)
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return "[not a regular file]"
        val size = Files.size(p)
        val bytes = Files.newInputStream(p).use { it.readNBytes(maxBytes) }
        if (ContentSniffer.looksBinary(bytes)) return "[binary file, ${human(size)} — preview disabled]"
        val text = String(bytes, Charsets.UTF_8)
        return if (size > maxBytes) "$text\n…[preview truncated: ${human(size)} total]" else text
    }

    /** Explicit user action only. */
    fun export(chatId: String, relative: String, destination: Path) {
        val p = PathSafety.resolveInside(dirFor(chatId), relative)
        require(Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) { "Not a regular file" }
        Files.copy(p, destination, StandardCopyOption.REPLACE_EXISTING)
    }

    fun delete(chatId: String) {
        val dir = locate(chatId) ?: root().resolve(chatId)
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }

    companion object {
        val SUBDIRS = listOf("attachments", "scripts", "artifacts", "reports")

        fun human(b: Long): String = when {
            b >= 1L shl 30 -> "%.1f GiB".format(b / (1L shl 30).toDouble())
            b >= 1L shl 20 -> "%.1f MiB".format(b / (1L shl 20).toDouble())
            b >= 1L shl 10 -> "%.1f KiB".format(b / 1024.0)
            else -> "$b B"
        }

        fun typeOf(p: Path): String = p.name.substringAfterLast('.', "").lowercase().ifEmpty { "file" }
    }
}

object ContentSniffer {
    /** NUL bytes or a high share of control bytes in the sample means binary. */
    fun looksBinary(sample: ByteArray): Boolean {
        if (sample.isEmpty()) return false
        val n = minOf(sample.size, 8192)
        var ctrl = 0
        for (i in 0 until n) {
            val b = sample[i].toInt() and 0xff
            if (b == 0) return true
            if (b < 0x09 || (b in 0x0e..0x1f)) ctrl++
        }
        if (ctrl * 10 > n) return true
        // Invalid UTF-8 heuristic: decoding must not produce many replacement chars.
        val decoded = String(sample, 0, n, Charsets.UTF_8)
        return decoded.count { it == '�' } * 20 > decoded.length
    }

    private val binaryMime = Regex("^(image|audio|video|font)/|application/(octet-stream|zip|gzip|pdf|x-protobuf|wasm|vnd\\.)")

    fun binaryMime(mime: String?): Boolean = mime != null && binaryMime.containsMatchIn(mime.lowercase()) && !mime.contains("svg")
}
