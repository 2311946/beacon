package me.rerere.ai.util

import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import okio.BufferedSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpFailureDetailsTest {
    @Test
    fun `请求头与URL query凭据用于精确屏蔽回显和请求ID`() {
        val request = Request.Builder()
            .url("https://example.test/fail?key=a%2Bb%2Fc%3D%3F&access_token=url-secret&mode=safe")
            .header("aUtHoRiZaTiOn", "Bearer header-secret")
            .header("X-API-KEY", "q7")
            .header("Cookie", "sid=cookie-secret; auth=another-cookie")
            .post("中文😀".toRequestBody())
            .build()
        val response = response(request).newBuilder()
            .header("X-ReQuEsT-Id", "trace-header-secret-q7-url-secret")
            .build()
        val details = HttpFailureDetails.fromResponse(
            response,
            "echo header-secret q7 a%2Bb%2Fc%3D%3F url-secret cookie-secret another-cookie",
        )
        assertEquals(429, details.statusCode)
        assertEquals("echo ██ ██ ██ ██ ██ ██", details.responsePreview)
        assertEquals("trace-██-██-██", details.requestId)
        assertEquals("中文😀".toByteArray(Charsets.UTF_8).size.toLong(), details.requestBodyBytes)
        listOf("header-secret", "url-secret", "q7", "cookie-secret", "another-cookie").forEach {
            assertFalse(details.toString(), details.toString().contains(it))
        }
    }

    @Test
    fun `请求ID只从白名单提取并对每一种头脱敏`() {
        val request = Request.Builder().url("https://example.test/").header("x-api-key", "id-secret").build()
        listOf("x-request-id", "request-id", "x-correlation-id", "x-amzn-requestid", "cf-ray", "x-amz-request-id", "x-goog-request-id").forEach { name ->
            val response = response(request).newBuilder().header(name.uppercase(), "trace-id-secret").build()
            assertEquals(name, "trace-██", HttpFailureDetails.fromResponse(response, null).requestId)
        }
        assertNull(HttpFailureDetails.fromResponse(
            response(request).newBuilder().header("X-Untrusted-Request-ID", "ignored").build(), null,
        ).requestId)
        val priority = response(request).newBuilder().header("X-Request-ID", "first").header("CF-Ray", "second").build()
        assertEquals("first", HttpFailureDetails.fromResponse(priority, null).requestId)
    }

    @Test
    fun `先脱敏完整秘密再按500个Unicode码点截断且不切断emoji`() {
        val secret = "sensitive-key-long-enough-to-cross-boundary"
        val request = Request.Builder().url("https://example.test/").header("x-api-key", secret).build()
        val prefix = "中😀".repeat(249)
        val details = HttpFailureDetails.fromResponse(response(request), prefix + secret + "尾巴".repeat(50))
        val preview = requireNotNull(details.responsePreview)
        assertEquals(prefix + "██", preview)
        assertEquals(500, preview.codePointCount(0, preview.length))
        assertFalse(preview.contains("sensitive"))
        val emoji = HttpFailureDetails.fromResponse(response(request), "中".repeat(499) + "😀尾")
        assertEquals("中".repeat(499) + "😀", emoji.responsePreview)
        assertEquals(501, emoji.responsePreview!!.length)
    }

    @Test
    fun `工厂不读响应流且不重写一次性请求体`() {
        val requestBody = object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = -1
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) = error("不得重写请求体")
        }
        val responseBody = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = -1
            override fun source(): BufferedSource = error("不得读取响应流")
        }
        val request = Request.Builder().url("https://example.test/").post(requestBody).build()
        val details = HttpFailureDetails.fromResponse(response(request).newBuilder().body(responseBody).build(), "already read")
        assertEquals("already read", details.responsePreview)
        assertNull(details.requestBodyBytes)
        val missing = HttpFailureDetails.fromResponse(response(Request.Builder().url("https://example.test/").build()), null)
        assertNull(missing.requestBodyBytes)
        assertNull(missing.responsePreview)
    }

    @Test
    fun `获取长度失败不替换原异常且旧构造默认无诊断`() {
        val requestBody = object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = error("长度不可用")
            override fun writeTo(sink: BufferedSink) = error("不得重写请求体")
        }
        val request = Request.Builder().url("https://example.test/").post(requestBody).build()
        val details = HttpFailureDetails.fromResponse(response(request), "safe")
        val exception = HttpException("original message", 429, details)
        assertEquals("original message", exception.message)
        assertEquals(429, exception.statusCode)
        assertTrue(exception.diagnostics === details)
        assertNull(details.requestBodyBytes)
        assertNull(HttpException("old").diagnostics)
    }

    @Test
    fun `响应敏感头和URL用户名密码的编码回显也屏蔽`() {
        val request = Request.Builder().url("https://user%2Bname:p%40ssword@example.test/").build()
        val response = response(request).newBuilder()
            .addHeader("Set-Cookie", "sid=response-cookie; Path=/; HttpOnly")
            .addHeader("sEt-CoOkIe", "auth=second-cookie; Secure")
            .header("X-API-Key", "response-key")
            .header("Proxy-Authorization", "Basic response-auth")
            .header("X-Request-ID", "trace-response-cookie-second-cookie-response-key-response-auth-user+name-p@ssword")
            .build()
        val details = HttpFailureDetails.fromResponse(
            response,
            "echo response-cookie second-cookie response-key response-auth user%2Bname p%40ssword user+name p@ssword",
        )
        assertEquals("echo ██ ██ ██ ██ ██ ██ ██ ██", details.responsePreview)
        assertEquals("trace-██-██-██-██-██-██", details.requestId)
        assertEquals(429, details.statusCode)
    }

    @Test
    fun `十万字符引用值与五千个token不会覆盖原HTTP异常或阻止close`() {
        val secrets = (0 until 5_000).map { "secret-${it.toString().padStart(4, '0')}-end" }
        val request = Request.Builder().url("https://example.test/")
            .header("Cookie", secrets.joinToString(";") { "sid=$it" }).build()
        val rawBody = "{\"token\":\"" + "\\\"".repeat(50_000) + "\",\"error\":\"original failure\"}"
        val buffer = okio.Buffer().writeUtf8(rawBody)
        var closed = false
        val source = object : okio.ForwardingSource(buffer) {
            override fun close() {
                closed = true
                super.close()
            }
        }
        val responseBody = object : ResponseBody() {
            private val buffered = source.buffer()
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = -1
            override fun source(): BufferedSource = buffered
        }
        val response = response(request).newBuilder()
            .header("X-Request-ID", secrets.joinToString(" "))
            .body(responseBody).build()
        val original = HttpException("original failure", 429)
        val failure = try {
            response.use {
                throw HttpException(original.message!!, original.statusCode, HttpFailureDetails.fromResponse(it, rawBody))
            }
        } catch (failure: HttpException) {
            failure
        }
        assertTrue(closed)
        assertEquals(original.message, failure.message)
        assertEquals(original.statusCode, failure.statusCode)
        assertEquals("{\"token\":\"██\",\"error\":\"original failure\"}", failure.diagnostics!!.responsePreview)
        assertEquals(List(5_000) { "██" }.joinToString(" ").take(500), failure.diagnostics!!.requestId)
        assertEquals(500, failure.diagnostics!!.requestId!!.length)
    }

    @Test
    fun `长度诊断失败保留其他字段但VirtualMachineError继续传播`() {
        fun request(failure: Throwable): Request = Request.Builder().url("https://example.test/")
            .post(object : RequestBody() {
                override fun contentType(): MediaType? = null
                override fun contentLength(): Long = throw failure
                override fun writeTo(sink: BufferedSink) = error("不得重写请求体")
            }).build()
        val details = HttpFailureDetails.fromResponse(
            response(request(IllegalStateException("长度不可用"))).newBuilder().header("X-Request-ID", "trace-safe").build(),
            "safe preview",
        )
        assertEquals(429, details.statusCode)
        assertEquals("safe preview", details.responsePreview)
        assertEquals("trace-safe", details.requestId)
        assertNull(details.requestBodyBytes)
        val fatal = object : VirtualMachineError("模拟致命错误") {}
        try {
            HttpFailureDetails.fromResponse(response(request(fatal)), "safe")
            throw AssertionError("应传播VirtualMachineError")
        } catch (failure: VirtualMachineError) {
            assertTrue(failure === fatal)
        }
    }

    private fun response(request: Request): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(429)
        .message("Too Many Requests")
        .body("unconsumed".toResponseBody())
        .build()
}
