package com.ondersec.burpai.security

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Produces bounded, credential-masked summaries for cards, logs and the decision log. */
class Sanitizer(private val redactor: Redactor = Redactor()) {
    private val pretty = Json { prettyPrint = true }

    fun preview(input: JsonElement?, max: Int = 4000): String {
        if (input == null) return ""
        val raw = if (input is JsonPrimitive && input.isString) input.content else pretty.encodeToString(JsonElement.serializer(), input)
        return truncate(redactor.redactBody(maskAuthHeaders(raw)).text, max)
    }

    fun text(s: String, max: Int = 2000): String = truncate(redactor.redactBody(maskAuthHeaders(s)).text, max)

    private fun maskAuthHeaders(s: String): String =
        Regex("(?im)^(\\s*\"?(?:authorization|cookie|set-cookie|x-api-key|proxy-authorization)\"?\\s*[:=]\\s*).+$")
            .replace(s) { it.groupValues[1] + Redactor.MASK }
            .replace(Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}")) { it.groupValues[1] + Redactor.MASK }

    companion object {
        fun truncate(s: String, max: Int): String = if (s.length <= max) s else s.take(max) + "\n…[${s.length - max} more chars]"
    }
}
