package com.ondersec.burpai.domain

/**
 * Builds the visible assistant text of one run from streaming deltas and final per-message texts.
 * A final text for a messageId replaces the deltas received for it, so nothing is shown twice.
 * Subagent text (parentToolUseId != null) is not part of the main reply.
 */
class StreamAssembler {
    private val order = mutableListOf<String>()
    private val parts = HashMap<String, StringBuilder>()
    private val finalized = HashSet<String>()
    private var anon = 0

    private fun key(messageId: String?): String = messageId ?: "anon-${anon}"

    @Synchronized
    fun delta(messageId: String?, parentToolUseId: String?, text: String) {
        if (parentToolUseId != null) return
        val k = key(messageId)
        if (k in finalized) return
        parts.getOrPut(k) { order += k; StringBuilder() }.append(text)
    }

    @Synchronized
    fun final(messageId: String?, parentToolUseId: String?, text: String) {
        if (parentToolUseId != null) return
        val k = key(messageId)
        val sb = parts.getOrPut(k) { order += k; StringBuilder() }
        if (k in finalized) {
            // Several text blocks in one message: each final block is appended once.
            sb.append("\n\n").append(text)
        } else {
            sb.setLength(0)
            sb.append(text)
            finalized += k
        }
        if (messageId == null) anon++
    }

    @Synchronized
    fun text(): String = order.mapNotNull { parts[it]?.toString()?.takeIf(String::isNotEmpty) }.joinToString("\n\n")
}
