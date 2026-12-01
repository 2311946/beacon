package me.rerere.common.util

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

object DiagnosticRedactor {
    private const val MASK = "██"
    private val sensitiveNames = listOf(
        "authorization", "bearer", "apikey", "cookie", "password", "passwd", "token", "secret", "credential",
    )
    private val percentEncoded = Regex("(?:%[0-9a-fA-F]{2})++")
    private val unicodeEscape = Regex("\\\\u([0-9a-fA-F]{4})")
    private val escapedPunctuation = Regex("\\\\([\\\\\"/])")
    private const val FIELD = "(?:[a-z0-9_-]*(?:authorization|bearer|api[-_]?key|cookie|password|passwd|token|secret|credential)[a-z0-9_-]*|key)"
    private val quotedValueStart = Regex(
        """(?i)((?:["']\b$FIELD["']|\b$FIELD)\s*[:=]\s*)["']""",
    )
    private val unquotedValue = Regex(
        """(?im)(\b$FIELD\b["']?\s*[:=]\s*)(?!["'])([^\r\n,;&<>}\]]+)""",
    )
    private val cookieLine = Regex("""(?im)(\b(?:set-cookie|cookie)\s*:\s*)[^\r\n]+""")
    private val authScheme = Regex("""(?i)\b(Bearer|Basic)[\s+]+[^\s"',;<>}\]]+""")

    fun isSensitiveHeader(name: String): Boolean {
        val normalized = name.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
        return normalized == "key" || sensitiveNames.any { it in normalized }
    }

    fun redact(text: String, secrets: Collection<String> = emptyList()): String = try {
        redactUnchecked(text, secrets)
    } catch (_: Exception) {
        MASK
    }

    private fun redactUnchecked(text: String, secrets: Collection<String>): String {
        // 先还原常见回显编码，再脱敏；整个过程不截断，避免截断秘密后无法匹配。
        val literals = secrets.flatMap { secret ->
            val decoded = decodeEcho(secret).trim().removeSurrounding("\"").removeSurrounding("'")
            val escaped = decoded.replace("\\", "\\\\").replace("\"", "\\\"")
            listOf(
                secret, decoded, decoded.replace(" ", "+"), escaped, escaped.replace("/", "\\/"),
                URLEncoder.encode(decoded, StandardCharsets.UTF_8.name()),
            )
        }.filter { it.isNotBlank() && it != MASK }.distinct().sortedByDescending { it.length }
        // 单次字面替换也覆盖短密钥，不依赖词边界或密钥格式。
        val literalPattern = literals.takeIf { it.isNotEmpty() }
            ?.let { values -> Regex(values.joinToString("|") { Regex.escape(it) }) }
        fun sanitize(value: String): String {
            // 必须先替换完整秘密，避免字段规则在 &、; 等处分割秘密后泄漏尾部。
            val literalsRedacted = literalPattern?.replace(value, MASK) ?: value
            val fieldsRedacted = redactFields(literalsRedacted)
            return literalPattern?.replace(fieldsRedacted, MASK) ?: fieldsRedacted
        }
        var result = text
        repeat(3) {
            result = sanitize(result)
            result = decodePercent(result)
            result = sanitize(result)
            result = unicodeEscape.replace(result) { it.groupValues[1].toInt(16).toChar().toString() }
            result = sanitize(result)
            result = escapedPunctuation.replace(result) { it.groupValues[1] }
        }
        return sanitize(result)
    }

    fun headers(headers: Map<String, String>): Map<String, String> = try {
        redactHeaders(headers)
    } catch (_: Exception) {
        try {
            headers.keys.associateWith { MASK }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun redactHeaders(headers: Map<String, String>): Map<String, String> {
        val secrets = headers.filterKeys(::isSensitiveHeader).flatMap { (name, value) ->
            buildList {
                add(value)
                if (name.contains("authorization", ignoreCase = true)) {
                    value.split(Regex("\\s+"), limit = 2).getOrNull(1)?.trim()?.let(::add)
                }
                if (name.contains("cookie", ignoreCase = true)) {
                    value.split(';').forEach { add(it.substringAfter('=', "").trim()) }
                }
            }
        }
        return headers.mapValues { (name, value) ->
            if (isSensitiveHeader(name)) MASK else redact(value, secrets)
        }
    }

    private fun redactQuotedValues(text: String): String = buildString {
        var cursor = 0
        while (cursor < text.length) {
            val match = quotedValueStart.find(text, cursor) ?: break
            append(text, cursor, match.range.first)
            append(match.groupValues[1])
            append('"').append(MASK).append('"')
            val quote = text[match.range.last]
            var end = match.range.last + 1
            // 迭代跳过转义字符；未闭合的敏感值也屏蔽到末尾。
            while (end < text.length) {
                val char = text[end++]
                if (char == '\\' && end < text.length) {
                    end++
                } else if (char == quote) {
                    break
                }
            }
            cursor = end
        }
        append(text, cursor, text.length)
    }

    private fun redactFields(text: String): String {
        var result = redactQuotedValues(text)
        result = cookieLine.replace(result) { "${it.groupValues[1]}$MASK" }
        result = unquotedValue.replace(result) { "${it.groupValues[1]}$MASK" }
        return authScheme.replace(result) { "${it.groupValues[1]} $MASK" }
    }

    private fun decodePercent(text: String): String = percentEncoded.replace(text) { match ->
        URLDecoder.decode(match.value, StandardCharsets.UTF_8.name())
    }

    private fun decodeEcho(text: String): String {
        var decoded = text
        repeat(3) {
            decoded = decodePercent(decoded)
            decoded = unicodeEscape.replace(decoded) { it.groupValues[1].toInt(16).toChar().toString() }
            decoded = escapedPunctuation.replace(decoded) { it.groupValues[1] }
        }
        return decoded
    }
}
