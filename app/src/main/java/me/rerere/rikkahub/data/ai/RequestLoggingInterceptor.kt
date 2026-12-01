package me.rerere.rikkahub.data.ai

import me.rerere.common.android.LogEntry
import me.rerere.common.android.Logging
import me.rerere.common.util.DiagnosticRedactor
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import okio.Buffer

class RequestLoggingInterceptor(
    private val logger: (LogEntry.RequestLog) -> Unit = { Logging.logRequest(it) }
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (!runCatching { Logging.isRequestLoggingEnabled() }.getOrDefault(false)) {
            return chain.proceed(chain.request())
        }

        val request = chain.request()
        val startTime = System.currentTimeMillis()
        val redactor = SafeRequestLogRedactor { RequestLogRedactor(request, it) }
        val requestBody = runCatching {
            request.body?.let { body ->
                // 流式或一次性请求体只能由网络层消费，日志不能额外 writeTo。
                if (body.isOneShot() || body.isDuplex()) return@let null
                val buffer = Buffer()
                body.writeTo(buffer)
                redactor.redact(buffer.readUtf8())
            }
        }.getOrNull()

        val response = try {
            chain.proceed(request)
        } catch (e: Exception) {
            runCatching {
                logger(
                    LogEntry.RequestLog(
                        tag = "HTTP",
                        url = redactor.redact(request.url.toString()),
                        method = request.method,
                        requestHeaders = redactor.headers(request.headers),
                        requestBody = requestBody,
                        error = e.message?.let(redactor::redact)
                    )
                )
            }
            throw e
        }

        runCatching {
            redactor.withResponseHeaders(response.headers)
            logger(
                LogEntry.RequestLog(
                    tag = "HTTP",
                    url = redactor.redact(request.url.toString()),
                    method = request.method,
                    requestHeaders = redactor.headers(request.headers),
                    requestBody = requestBody?.let(redactor::redact),
                    responseCode = response.code,
                    responseHeaders = redactor.headers(response.headers),
                    durationMs = System.currentTimeMillis() - startTime
                )
            )
        }

        return response
    }
}

internal class RequestLogRedactor(request: Request, responseHeaders: Headers? = null) {
    private val secrets = buildList {
        request.headers.forEach { (name, value) -> addSensitiveValue(name, value) }
        request.url.queryParameterNames.forEach { name ->
            request.url.queryParameterValues(name).filterNotNull().forEach { value ->
                addSensitiveValue(name, value)
            }
        }
        add(request.url.username)
        add(request.url.password)
        responseHeaders?.forEach { (name, value) -> addSensitiveValue(name, value) }
    }

    fun redact(text: String): String = DiagnosticRedactor.redact(text, secrets)

    fun headers(headers: Headers): Map<String, String> {
        val headerSecrets = buildList {
            addAll(secrets)
            headers.forEach { (name, value) -> addSensitiveValue(name, value) }
        }
        val values = headers.names().associateWith { headers[it].orEmpty() }
        return DiagnosticRedactor.headers(values).mapValues { (_, value) ->
            DiagnosticRedactor.redact(value, headerSecrets)
        }
    }

    private fun MutableList<String>.addSensitiveValue(name: String, value: String) {
        if (!DiagnosticRedactor.isSensitiveHeader(name)) return
        add(value)
        val authParts = value.trim().split(Regex("\\s+"), limit = 2)
        if (name.contains("authorization", ignoreCase = true) ||
            authParts.first().equals("Bearer", ignoreCase = true) ||
            authParts.first().equals("Basic", ignoreCase = true)
        ) {
            authParts.getOrNull(1)?.let(::add)
        }
        if (name.contains("cookie", ignoreCase = true)) {
            value.split(';').forEach { add(it.substringAfter('=', "").trim().trim('"')) }
        }
    }
}

internal class SafeRequestLogRedactor(private val create: (Headers?) -> RequestLogRedactor) {
    private var redactor = runCatching { create(null) }.getOrNull()

    fun withResponseHeaders(headers: Headers) {
        // 收集失败后保持关闭，不能退回仅有请求秘密的名单。
        if (redactor != null) {
            redactor = runCatching { create(headers) }.getOrNull()
        }
    }

    fun redact(text: String): String = runCatching {
        redactor?.redact(text)
    }.onFailure { redactor = null }.getOrNull() ?: "██"

    fun headers(headers: Headers): Map<String, String> = runCatching {
        redactor?.headers(headers)
    }.onFailure { redactor = null }.getOrNull() ?: mapOf("██" to "██")
}

internal class RedactingHttpLoggingInterceptor(
    private val logger: HttpLoggingInterceptor.Logger = HttpLoggingInterceptor.Logger.DEFAULT
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val redactor = SafeRequestLogRedactor { RequestLogRedactor(request, it) }
        // 每请求独立配置，避免并发请求共享可变脱敏名单或秘密。
        val interceptor = runCatching {
            HttpLoggingInterceptor { line ->
                runCatching {
                    val name = line.substringBefore(':', missingDelimiterValue = "")
                    val isHeader = name.isNotEmpty() && name.all {
                        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~"
                    }
                    val safeLine = if (isHeader && DiagnosticRedactor.isSensitiveHeader(name)) {
                        "$name: ██"
                    } else {
                        line
                    }
                    logger.log(redactor.redact(safeLine))
                }
            }.apply {
                listOf(
                    "Authorization", "Proxy-Authorization", "x-api-key", "api-key",
                    "Cookie", "Set-Cookie", "x-goog-api-key"
                ).forEach(::redactHeader)
                request.headers.names().filter(DiagnosticRedactor::isSensitiveHeader)
                    .forEach(::redactHeader)
                redactQueryParams(*request.url.queryParameterNames
                    .filter(DiagnosticRedactor::isSensitiveHeader).toTypedArray())
                level = HttpLoggingInterceptor.Level.HEADERS
            }
        }.getOrNull() ?: return chain.proceed(request)
        return interceptor.intercept(object : Interceptor.Chain by chain {
            override fun proceed(request: Request): Response {
                val response = chain.proceed(request)
                redactor.withResponseHeaders(response.headers)
                return response
            }
        })
    }
}
