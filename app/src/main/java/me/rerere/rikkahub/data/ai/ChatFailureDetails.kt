package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.HttpFailureDetails
import me.rerere.common.util.DiagnosticRedactor
import java.util.Collections
import java.util.IdentityHashMap

/** 只附加本地脱敏详情，不参与分类、重试或 AI 诊断输入，不保存请求正文。 */
data class ChatFailureDetails(
    val http: HttpFailureDetails?,
    val providerName: String,
    val modelName: String,
) {
    fun displayText(): String = buildString {
        appendLine("HTTP 状态码：${http?.statusCode ?: "未知／无 HTTP 响应"}")
        appendLine("请求 ID：${http?.requestId ?: "未提供"}")
        appendLine("提供商：$providerName")
        appendLine("模型（配置）：$modelName")
        appendLine("请求体大小：${http?.requestBodyBytes?.let { "$it 字节" } ?: "未知"}")
        appendLine("响应体（已脱敏，最多前 500 字）：")
        append(http?.responsePreview?.takeIf { it.isNotEmpty() } ?: "未取得响应体")
    }
}

internal fun chatFailureDetails(error: Throwable, provider: ProviderSetting, model: Model): ChatFailureDetails {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    var http: HttpFailureDetails? = null
    var status: Int? = null
    while (current != null && seen.add(current)) {
        if (current is HttpException) {
            if (status == null) status = current.statusCode
            if (current.diagnostics != null) {
                http = current.diagnostics
                break
            }
        }
        current = current.cause
    }
    // 名称同样属于用户可配置文本，不能假定其中没有误填的凭据。
    val secrets = buildList {
        if (provider is ProviderSetting.ApiKey) addAll(provider.apiKey.split(Regex("[\\s,]+")))
        if (provider is ProviderSetting.Account) {
            provider.credential?.let { add(it.accessToken); it.refreshToken?.let(::add) }
        }
        (provider.customHeaders + model.customHeaders).forEach { header ->
            if (DiagnosticRedactor.isSensitiveHeader(header.name)) {
                add(header.value)
                if (header.name.contains("cookie", true)) {
                    header.value.split(';').forEach { add(it.substringAfter('=', "").trim().trim('"')) }
                }
                if (header.name.contains("authorization", true)) {
                    header.value.split(Regex("\\s+"), limit = 2).getOrNull(1)?.let(::add)
                }
            }
        }
    }
    fun safe(text: String): String {
        val value = DiagnosticRedactor.redact(text, secrets)
        return value.substring(0, value.offsetByCodePoints(0, minOf(500, value.codePointCount(0, value.length))))
    }
    return ChatFailureDetails(
        http = (http ?: status?.let { HttpFailureDetails(it, null, null, null) })?.let {
            it.copy(responsePreview = it.responsePreview?.let(::safe), requestId = it.requestId?.let(::safe))
        },
        providerName = safe(provider.name),
        modelName = safe(if (model.displayName.isBlank()) model.modelId else "${model.displayName} (${model.modelId})"),
    )
}
