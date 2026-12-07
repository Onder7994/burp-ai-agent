package com.ondersec.burpai.security

/**
 * Best-effort masking of credentials in HTTP text. It does not and cannot find every secret
 * (JS bundles and other bodies may still contain keys).
 */
class Redactor(
    headerNames: Collection<String> = DEFAULT_HEADERS,
    paramNames: Collection<String> = DEFAULT_PARAMS,
) {
    private val headers = headerNames.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    private val params = paramNames.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    data class Result(val text: String, val count: Int)

    /** Redacts a full HTTP message (start line, headers, body). */
    fun redactHttp(message: String): Result {
        val sep = Regex("\r?\n\r?\n").find(message)
        val head = if (sep != null) message.substring(0, sep.range.first) else message
        val body = if (sep != null) message.substring(sep.range.last + 1) else ""
        var count = 0
        val lines = head.split(Regex("\r?\n")).mapIndexed { i, line ->
            if (i == 0) {
                val r = redactQueryString(line); count += r.count; r.text
            } else {
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().lowercase() in headers) {
                    count++
                    line.substring(0, colon + 1) + " " + MASK
                } else line
            }
        }
        val b = if (sep != null) redactBody(body) else Result("", 0)
        count += b.count
        val nl = if (message.contains("\r\n")) "\r\n" else "\n"
        return Result(if (sep != null) lines.joinToString(nl) + nl + nl + b.text else lines.joinToString(nl), count)
    }

    /** Masks configured keys in query strings, form bodies and JSON bodies. */
    fun redactBody(body: String): Result {
        if (params.isEmpty() || body.isEmpty()) return Result(body, 0)
        var count = 0
        val keyAlt = params.joinToString("|") { Regex.escape(it) }
        // JSON: "key": "value" / "key": 123
        val json = Regex("(\"(?i:$keyAlt)\"\\s*:\\s*)(\"(?:\\\\.|[^\"\\\\])*\"|-?\\d[\\d.eE+-]*|true|false)")
        var out = json.replace(body) { m -> count++; m.groupValues[1] + "\"" + MASK + "\"" }
        // form / query: key=value
        val form = Regex("(?<=^|[&?\\s;])((?i:$keyAlt))=([^&\\s;#]*)")
        out = form.replace(out) { m -> if (m.groupValues[2].isEmpty()) m.value else { count++; m.groupValues[1] + "=" + MASK } }
        return Result(out, count)
    }

    fun redactQueryString(line: String): Result = redactBody(line)

    companion object {
        const val MASK = "[REDACTED]"
        val DEFAULT_HEADERS = listOf(
            "Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie", "X-API-Key", "X-Api-Token",
            "X-Auth-Token", "X-CSRF-Token", "X-XSRF-Token", "X-Amz-Security-Token", "Api-Key",
        )
        val DEFAULT_PARAMS = listOf(
            "password", "passwd", "pwd", "secret", "token", "access_token", "refresh_token", "id_token",
            "api_key", "apikey", "client_secret", "session", "sessionid", "auth", "jwt", "otp",
        )
    }
}
