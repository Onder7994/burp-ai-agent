package com.ondersec.burpai.application

import com.ondersec.burpai.domain.AgentException
import com.ondersec.burpai.domain.AttachmentKind
import com.ondersec.burpai.domain.AttachmentMeta
import com.ondersec.burpai.domain.ErrorCode
import com.ondersec.burpai.security.PathSafety
import com.ondersec.burpai.security.Redactor
import com.ondersec.burpai.storage.Settings
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/** Immutable copy of a Burp message taken at the moment of the user action. Burp's objects are never modified. */
class HttpSnapshot(
    val sourceTool: String,
    val url: String,
    val method: String,
    val status: Int?,
    val request: ByteArray,
    val response: ByteArray?,
    val inScope: Boolean,
    val timestamp: Long = System.currentTimeMillis(),
)

enum class HttpPart { REQUEST, RESPONSE, BOTH, RESPONSE_BODY }

/**
 * Turns Burp messages and local files into prepared, redacted workspace files. Only prepared
 * copies are stored by default. Attachments are data, never configuration or instructions.
 */
class AttachmentService(private val settings: () -> Settings, private val workspace: WorkspaceService) {

    fun attachHttp(chatId: String, snap: HttpSnapshot, part: HttpPart): AttachmentMeta {
        val s = settings()
        if (s.requireBurpScope && !snap.inScope) throw AgentException(
            ErrorCode.PERMISSION_DENIED,
            "${snap.url} is outside Burp's target scope. Add it to the scope (Target → Scope) or change the scope requirement in Settings.",
        )
        if ((part == HttpPart.RESPONSE || part == HttpPart.RESPONSE_BODY) && snap.response == null) {
            throw AgentException(ErrorCode.PERMISSION_DENIED, "The selected item has no response")
        }
        val dir = workspace.dirFor(chatId)
        val redactor = Redactor(s.maskHeaders, s.maskParams)
        val id = UUID.randomUUID().toString()
        val notes = mutableListOf<String>()
        var redactions = 0
        var binary = false

        fun prepareMessage(raw: ByteArray, label: String): String {
            val msg = HttpMessageParts.parse(raw)
            val body = decodeBody(msg, s.maxDecompressedBytes, notes)
            val bodyText = if (ContentSniffer.binaryMime(msg.header("content-type")) || ContentSniffer.looksBinary(body)) {
                binary = true
                val binName = "${id.take(8)}-$label.body.bin"
                writeFile(dir, binName, body)
                notes += "$label body is binary (${body.size} B), saved unredacted as attachments/$binName"
                "[binary body: ${body.size} bytes, see attachments/$binName]"
            } else String(body, msg.charset())
            val r = redactor.redactHttp(msg.headText + "\r\n\r\n" + bodyText)
            redactions += r.count
            return r.text
        }

        val text: String
        val kind: AttachmentKind
        val ext: String
        when (part) {
            HttpPart.REQUEST -> { text = prepareMessage(snap.request, "request"); kind = AttachmentKind.HTTP_REQUEST; ext = "http.txt" }
            HttpPart.RESPONSE -> { text = prepareMessage(snap.response!!, "response"); kind = AttachmentKind.HTTP_RESPONSE; ext = "http.txt" }
            HttpPart.BOTH -> {
                val req = prepareMessage(snap.request, "request")
                val resp = snap.response?.let { prepareMessage(it, "response") }
                text = "===== REQUEST =====\r\n$req" + (resp?.let { "\r\n\r\n===== RESPONSE =====\r\n$it" } ?: "\r\n\r\n===== RESPONSE =====\r\n[no response]")
                kind = AttachmentKind.HTTP_PAIR; ext = "http.txt"
            }
            HttpPart.RESPONSE_BODY -> {
                val msg = HttpMessageParts.parse(snap.response!!)
                val body = decodeBody(msg, s.maxDecompressedBytes, notes)
                val mime = msg.header("content-type")
                kind = AttachmentKind.RESPONSE_BODY
                if (ContentSniffer.binaryMime(mime) || ContentSniffer.looksBinary(body)) {
                    binary = true
                    ext = "bin"
                    text = ""
                    notes += "Binary body stored unredacted"
                    return finish(dir, id, kind, snap, mime ?: "application/octet-stream", "${baseName(snap.url)}.$ext", body, redactions, true, notes)
                }
                val r = redactor.redactBody(String(body, msg.charset()))
                redactions += r.count
                text = r.text
                ext = extensionFor(mime, snap.url)
            }
        }
        if (s.keepOriginals) {
            writeFile(dir, "originals/${id.take(8)}-request.raw", snap.request)
            snap.response?.let { writeFile(dir, "originals/${id.take(8)}-response.raw", it) }
            notes += "Unredacted originals kept in attachments/originals/ (user setting)"
        }
        val mime = if (part == HttpPart.RESPONSE_BODY) HttpMessageParts.parse(snap.response!!).header("content-type") ?: "text/plain" else "message/http"
        return finish(dir, id, kind, snap, mime, "${baseName(snap.url)}.$ext", text.toByteArray(Charsets.UTF_8), redactions, binary, notes)
    }

    private fun finish(
        dir: Path, id: String, kind: AttachmentKind, snap: HttpSnapshot, mime: String, name: String,
        bytes: ByteArray, redactions: Int, binary: Boolean, notes: List<String>,
    ): AttachmentMeta {
        val fileName = "${id.take(8)}-${PathSafety.safeFileName(name)}"
        writeFile(dir, fileName, bytes)
        return AttachmentMeta(
            id = id, kind = kind, sourceTool = snap.sourceTool, displayName = "${snap.method} ${snap.url}".take(120), method = snap.method,
            url = snap.url, status = snap.status, timestamp = snap.timestamp, mime = mime, size = bytes.size.toLong(), sha256 = sha256(bytes),
            inScope = snap.inScope, redacted = true, redactions = redactions, binary = binary, relativePath = "attachments/$fileName", notes = notes,
        )
    }

    /** Copies a user-selected local file into the workspace; the original is only read. */
    fun attachLocalFile(chatId: String, source: Path): AttachmentMeta {
        val s = settings()
        require(Files.isRegularFile(source)) { "Not a regular file: $source" }
        val size = Files.size(source)
        if (size > s.maxFileBytes) throw AgentException(
            ErrorCode.WORKSPACE_LIMIT, "File is ${WorkspaceService.human(size)}; the limit is ${WorkspaceService.human(s.maxFileBytes)}",
        )
        val dir = workspace.dirFor(chatId)
        workspace.ensureCapacity(dir, size)
        val id = UUID.randomUUID().toString()
        val fileName = "${id.take(8)}-${PathSafety.safeFileName(source.fileName.toString())}"
        val target = PathSafety.resolveInside(dir, "attachments/$fileName")
        val md = MessageDigest.getInstance("SHA-256")
        val sample = ByteArray(8192)
        var sampleLen = 0
        Files.newInputStream(source).use { input ->
            Files.newOutputStream(target).use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > s.maxFileBytes) throw AgentException(ErrorCode.WORKSPACE_LIMIT, "File grew beyond the limit while copying")
                    if (sampleLen < sample.size) { val k = minOf(n, sample.size - sampleLen); System.arraycopy(buf, 0, sample, sampleLen, k); sampleLen += k }
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
        }
        PathSafety.restrictFile(target)
        val binary = ContentSniffer.looksBinary(sample.copyOf(sampleLen))
        return AttachmentMeta(
            id = id, kind = AttachmentKind.LOCAL_FILE, sourceTool = "Local file", displayName = source.fileName.toString(), timestamp = System.currentTimeMillis(),
            mime = Files.probeContentType(source) ?: if (binary) "application/octet-stream" else "text/plain", size = size,
            sha256 = md.digest().joinToString("") { "%02x".format(it) }, redacted = false, binary = binary, relativePath = "attachments/$fileName",
            notes = listOf("Local file copied as-is (not redacted). Secrets inside it are sent if the agent reads it."),
        )
    }

    /** Inline text for the prompt if within limits, else null (the agent gets a path reference). */
    fun inlineText(chatId: String, meta: AttachmentMeta, budgetLeft: Int): String? {
        val limit = minOf(settings().inlinePartLimit, budgetLeft)
        if (meta.binary || meta.size > limit) return null
        val p = PathSafety.resolveInside(workspace.dirFor(chatId), meta.relativePath)
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return null
        return Files.readString(p)
    }

    private fun writeFile(dir: Path, name: String, bytes: ByteArray) {
        workspace.ensureCapacity(dir, bytes.size.toLong())
        PathSafety.atomicWrite(PathSafety.resolveInside(dir, "attachments/$name"), bytes)
    }

    private fun decodeBody(msg: HttpMessageParts, limit: Long, notes: MutableList<String>): ByteArray {
        val enc = msg.header("content-encoding")?.lowercase()?.trim() ?: return msg.body
        val stream: (InputStream) -> InputStream = when (enc) {
            "gzip", "x-gzip" -> ::GZIPInputStream
            "deflate" -> ::InflaterInputStream
            "identity", "" -> return msg.body
            else -> { notes += "Content-Encoding '$enc' not decoded"; return msg.body }
        }
        return try {
            stream(msg.body.inputStream()).use { readCapped(it, limit) }
        } catch (e: AgentException) {
            throw e
        } catch (_: Exception) {
            notes += "Content-Encoding '$enc' could not be decoded; raw body kept"
            msg.body
        }
    }

    companion object {
        fun readCapped(input: InputStream, limit: Long): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > limit) throw AgentException(ErrorCode.WORKSPACE_LIMIT, "Decompressed body exceeds ${WorkspaceService.human(limit)}")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        fun baseName(url: String): String {
            val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?').substringBefore('#')
            val last = path.trimEnd('/').substringAfterLast('/')
            return PathSafety.safeFileName(last.ifEmpty { url.substringAfter("://").substringBefore('/').substringBefore(':') }, "http")
        }

        fun extensionFor(mime: String?, url: String): String {
            val m = mime?.lowercase() ?: ""
            return when {
                "javascript" in m || "ecmascript" in m -> "js"
                "json" in m -> "json"
                // Saved as text so it is never opened as an active page.
                "html" in m -> "html.txt"
                "css" in m -> "css"
                "xml" in m -> "xml"
                else -> url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "txt").takeIf { Regex("[a-z0-9]{1,5}").matches(it) && it != "html" && it != "htm" } ?: "txt"
            }
        }
    }
}

/** Minimal raw HTTP/1 message split; header bytes decoded as ISO-8859-1 as on the wire. */
class HttpMessageParts(val headText: String, val body: ByteArray) {
    private val headers: List<Pair<String, String>> = headText.split(Regex("\r?\n")).drop(1).mapNotNull { line ->
        val i = line.indexOf(':')
        if (i <= 0) null else line.substring(0, i).trim().lowercase() to line.substring(i + 1).trim()
    }

    fun header(name: String): String? = headers.firstOrNull { it.first == name.lowercase() }?.second

    fun charset(): Charset {
        val cs = header("content-type")?.let { Regex("charset=\"?([A-Za-z0-9._-]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
        return cs?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
    }

    companion object {
        fun parse(raw: ByteArray): HttpMessageParts {
            var i = 0
            while (i < raw.size - 1) {
                if (raw[i] == '\n'.code.toByte() && raw[i + 1] == '\n'.code.toByte()) return HttpMessageParts(String(raw, 0, i, Charsets.ISO_8859_1).trimEnd('\r'), raw.copyOfRange(i + 2, raw.size))
                if (i < raw.size - 3 && raw[i] == '\r'.code.toByte() && raw[i + 1] == '\n'.code.toByte() && raw[i + 2] == '\r'.code.toByte() && raw[i + 3] == '\n'.code.toByte()) {
                    return HttpMessageParts(String(raw, 0, i, Charsets.ISO_8859_1), raw.copyOfRange(i + 4, raw.size))
                }
                i++
            }
            return HttpMessageParts(String(raw, Charsets.ISO_8859_1), ByteArray(0))
        }
    }
}
