package me.rerere.ai.util

import me.rerere.common.util.DiagnosticRedactor
import okhttp3.Response

data class HttpFailureDetails(
    val statusCode: Int?,
    val responsePreview: String?,
    val requestId: String?,
    val requestBodyBytes: Long?,
) {
    companion object {
        private const val MASK = "██"
        private val requestIdHeaders = listOf(
            "x-request-id", "request-id", "x-correlation-id", "x-amzn-requestid", "cf-ray",
            "x-amz-request-id", "x-goog-request-id",
        )

        fun fromResponse(response: Response, rawBody: String?): HttpFailureDetails {
            val request = response.request
            // 只在构造期间保留凭据值，不保存请求、请求全文或秘密集合。
            val secrets = diagnosticOrDefault<Collection<String>?>(null) {
                buildList {
                    for (headers in listOf(request.headers, response.headers)) {
                        for ((name, value) in headers) {
                            if (DiagnosticRedactor.isSensitiveHeader(name)) {
                                add(value)
                                if (name.contains("authorization", ignoreCase = true)) {
                                    value.split(Regex("\\s+"), limit = 2).getOrNull(1)?.trim()?.let(::add)
                                }
                                if (name.contains("cookie", ignoreCase = true)) {
                                    value.split(';').forEach { add(it.substringAfter('=', "").trim()) }
                                }
                            }
                        }
                    }
                    add(request.url.username)
                    add(request.url.password)
                    for (index in 0 until request.url.querySize) {
                        if (DiagnosticRedactor.isSensitiveHeader(request.url.queryParameterName(index))) {
                            request.url.queryParameterValue(index)?.let(::add)
                        }
                    }
                }
            }
            fun preview(value: String): String = diagnosticOrDefault(MASK) {
                // 收集凭据失败时不能继续输出可能含有未知秘密的诊断。
                val redacted = if (secrets == null) MASK else DiagnosticRedactor.redact(value, secrets)
                val count = redacted.codePointCount(0, redacted.length)
                if (count <= 500) redacted else redacted.substring(0, redacted.offsetByCodePoints(0, 500))
            }
            return HttpFailureDetails(
                statusCode = response.code,
                responsePreview = rawBody?.let(::preview),
                requestId = diagnosticOrDefault<String?>(MASK) {
                    requestIdHeaders.firstNotNullOfOrNull { name ->
                        response.header(name)?.takeIf { it.isNotBlank() }
                    }?.let(::preview)
                },
                // 不调用 writeTo，即使 one-shot/duplex 的长度未知也不重新发送或缓冲。
                requestBodyBytes = diagnosticOrDefault(null) { request.body?.contentLength()?.takeIf { it >= 0 } },
            )
        }

        private inline fun <T> diagnosticOrDefault(fallback: T, block: () -> T): T = try {
            block()
        } catch (_: Exception) {
            fallback
        }
    }
}
