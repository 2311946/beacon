package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.HttpFailureDetails
import org.junit.Assert.*
import org.junit.Test

class ChatFailureDetailsTest {
    @Test
    fun `包装异常保留原始详情并脱敏提供商模型且不改变分类`() {
        val http = HttpException("原始错误", 403, HttpFailureDetails(403, "permission denied short-key", "req-short-key", 1234))
        val failure = IllegalStateException("wrapper", http)
        val before = classifyApiFailure(failure)
        val details = chatFailureDetails(failure, ProviderSetting.OpenAI(name = "服务short-key", apiKey = "short-key"), Model(modelId = "model", displayName = "short-key"))
        val text = details.displayText()
        assertTrue(text.contains("403"))
        assertTrue(text.contains("1234 字节"))
        assertTrue(text.contains("permission denied"))
        assertTrue(text.contains("req-██"))
        assertTrue(text.contains("模型（配置）"))
        assertFalse(text.contains("short-key"))
        assertEquals(before, classifyApiFailure(failure))
        assertEquals("原始错误", http.message)
    }

    @Test
    fun `名称误填单个Cookie值也不能进入展示与复制`() {
        val provider = ProviderSetting.OpenAI(name = "供应商-cookie-secret", customHeaders = listOf(me.rerere.ai.provider.CustomHeader("Cookie", "sid=cookie-secret; theme=light")))
        val details = chatFailureDetails(HttpException("error", 403), provider, Model(modelId = "cookie-secret"))
        assertFalse(details.displayText().contains("cookie-secret"))
        assertTrue(details.displayText().contains("██"))
    }

    @Test
    fun `没有HTTP响应不冒充状态码响应体或请求大小`() {
        val details = chatFailureDetails(java.net.SocketTimeoutException("秘密不可展示"), ProviderSetting.OpenAI(), Model(modelId = "model"))
        assertNull(details.http)
        assertFalse(details.displayText().contains("秘密不可展示"))
        assertTrue(details.displayText().contains("未知／无 HTTP 响应"))
        assertTrue(details.displayText().contains("未取得响应体"))
    }

    @Test
    fun `旧HTTP异常仍保留状态但不把异常message冒充完整响应`() {
        val details = chatFailureDetails(HttpException("只解析后的message", 400), ProviderSetting.OpenAI(), Model())
        assertEquals(400, details.http?.statusCode)
        assertNull(details.http?.responsePreview)
        assertNull(details.http?.requestBodyBytes)
        assertFalse(details.displayText().contains("只解析后的message"))
    }

    @Test
    fun `详情限制为500Unicode字符不切断emoji`() {
        val details = chatFailureDetails(HttpException("原文", 500, HttpFailureDetails(500, "😀".repeat(600), null, null)), ProviderSetting.OpenAI(), Model())
        val preview = details.http!!.responsePreview!!
        assertEquals(500, preview.codePointCount(0, preview.length))
        assertEquals("😀".repeat(500), preview)
    }
}
