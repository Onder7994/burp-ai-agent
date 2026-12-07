package com.ondersec.burpai.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.ondersec.burpai.domain.MatcherKind
import com.ondersec.burpai.domain.PermissionRequest
import com.ondersec.burpai.domain.PermissionRule
import com.ondersec.burpai.security.PathSafety
import java.security.MessageDigest

/** Pure rule matching. No fixed list of tools: names are compared verbatim. */
object RuleMatcher {
    /** Characters that let one shell command line run something other than its prefix. */
    private val shellControl = Regex("[;&|`<>\\n\\r]|\\$\\(|\\$\\{")
    private val pathKeys = listOf("file_path", "path", "notebook_path", "directory")

    fun matches(rule: PermissionRule, req: PermissionRequest, now: Long): Boolean {
        if (rule.expiresAt != null && rule.expiresAt <= now) return false
        if (rule.chatId != null && rule.chatId != req.chatId) return false
        if (rule.toolName != req.toolName) return false
        return when (rule.matcher) {
            MatcherKind.ANY_INPUT -> true
            MatcherKind.EXACT_INPUT -> rule.value == inputHash(req.input)
            MatcherKind.PATH_PREFIX -> {
                val dir = rule.value ?: return false
                val path = targetPath(req.input) ?: return false
                PathSafety.isUnder(path, dir, req.cwd)
            }
            MatcherKind.COMMAND_PREFIX -> {
                val prefix = rule.value ?: return false
                val cmd = command(req.input) ?: return false
                isSafePrefixMatch(cmd, prefix)
            }
        }
    }

    fun isSafePrefixMatch(command: String, prefix: String): Boolean {
        val c = command.trim()
        val p = prefix.trim()
        if (p.isEmpty() || shellControl.containsMatchIn(c)) return false
        return c == p || c.startsWith("$p ")
    }

    fun command(input: JsonElement?): String? = (input as? JsonObject)?.get("command")?.let { (it as? JsonPrimitive)?.contentOrNull }

    fun targetPath(input: JsonElement?): String? {
        val obj = input as? JsonObject ?: return null
        return pathKeys.firstNotNullOfOrNull { k -> (obj[k] as? JsonPrimitive)?.takeIf { it.isString }?.content }
    }

    /** Canonical (sorted keys) SHA-256 of a tool input; only compared with hashes computed here. */
    fun inputHash(input: JsonElement?): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(canonical(input ?: JsonNull).toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun canonical(e: JsonElement): String = when (e) {
        is JsonObject -> e.keys.sorted().joinToString(",", "{", "}") { k -> JsonPrimitive(k).toString() + ":" + canonical(e.getValue(k)) }
        is JsonArray -> e.joinToString(",", "[", "]") { canonical(it) }
        else -> e.toString()
    }

    /** Suggested narrow rules for a request, narrowest first. ANY_INPUT is always last and labelled broad. */
    fun suggestions(req: PermissionRequest): List<Pair<MatcherKind, String?>> {
        val out = mutableListOf<Pair<MatcherKind, String?>>(MatcherKind.EXACT_INPUT to inputHash(req.input))
        targetPath(req.input)?.let { p ->
            val abs = java.nio.file.Path.of(p).let { if (!it.isAbsolute && req.cwd != null) java.nio.file.Path.of(req.cwd).resolve(it) else it }.normalize()
            abs.parent?.let { out += MatcherKind.PATH_PREFIX to it.toString() }
        }
        command(req.input)?.let { cmd ->
            val first = cmd.trim().split(Regex("\\s+")).firstOrNull()
            if (first != null && !shellControl.containsMatchIn(cmd)) out += MatcherKind.COMMAND_PREFIX to first
        }
        out += MatcherKind.ANY_INPUT to null
        return out
    }
}
