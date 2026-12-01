package me.rerere.rikkahub.data.ai

import java.io.IOException
import java.util.concurrent.TimeUnit
import me.rerere.common.android.Logging
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RequestLoggingInterceptorTest {
    private val credentials = listOf(
        "first-auth", "second-auth", "proxy-value", "first-cookie", "second-cookie",
        "first-api", "second-api", "google-value", "custom-value", "query-value", "a+b/c=?"
    )

    @Before
    fun setUp() {
        Logging.clear()
        Logging.setRequestLoggingEnabled(true)
    }

    @After
    fun tearDown() {
        Logging.setRequestLoggingEnabled(false)
        Logging.clear()
    }

    @Test
    fun `内存日志敏感头及URL正文响应头回显全部脱敏但请求不变`() {
        val request = request()
        val chain = TestChain(request) { response(it) }
        val result = RequestLoggingInterceptor().intercept(chain)
        assertSame(request, chain.proceeded)
        assertSame(chain.response, result)
        assertEquals("Bearer first-auth", request.headers.values("Authorization").first())
        assertEquals("query-value", request.url.queryParameter("client_secret"))
        val log = Logging.getRequestLogs().single()
        assertNoCredentials(log.toString())
        listOf("Authorization", "Proxy-Authorization", "Cookie", "x-api-key", "api-key", "x-goog-api-key", "X-Custom-Credential")
            .forEach { assertEquals(it, "██", log.requestHeaders[it]) }
        assertEquals("application/json", log.requestHeaders["Accept"])
        assertEquals("request-safe-id", log.responseHeaders["X-Request-ID"])
        assertEquals("██", log.responseHeaders["Set-Cookie"])
        assertEquals("██", log.responseHeaders["X-Response-Secret"])
        assertFalse(log.responseHeaders.toString().contains("response-only-value"))
        assertTrue(log.url.contains("model=public-model"))
        assertTrue(log.requestBody!!.contains("safe-payload"))
        assertEquals("response body remains unread", result.body.string())
    }

    @Test
    fun `异常message包括裸令牌和编码回显脱敏且原异常原样抛出`() {
        val request = request()
        val failure = IOException("failed ${credentials.joinToString(" ")} a%2Bb%2Fc%3D%3F")
        try {
            RequestLoggingInterceptor().intercept(TestChain(request) { throw failure })
            throw AssertionError("应抛出原异常")
        } catch (actual: IOException) {
            assertSame(failure, actual)
        }
        val log = Logging.getRequestLogs().single()
        assertNoCredentials(log.toString())
        assertFalse(log.error!!.contains("a%2Bb"))
        assertTrue(log.error!!.startsWith("failed"))
    }

    @Test
    fun `oneShot及duplex不因任一种日志额外消费`() {
        listOf(true to false, false to true).forEach { (oneShot, duplex) ->
            listOf<Interceptor>(RequestLoggingInterceptor(), RedactingHttpLoggingInterceptor { }).forEach { interceptor ->
                val body = CountingBody(oneShot, duplex)
                val request = Request.Builder().url("https://example.test/").post(body).build()
                interceptor.intercept(TestChain(request) {
                    assertEquals(0, body.writes)
                    body.writeTo(okio.Buffer())
                    response(it)
                })
                assertEquals(1, body.writes)
                Logging.getRequestLogs().forEach { assertNull(it.requestBody) }
                Logging.clear()
            }
        }
    }

    @Test
    fun `日志序列化失败不会阻止请求发送`() {
        val request = Request.Builder().url("https://example.test/").post(object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun writeTo(sink: BufferedSink) { throw IOException("不可用于日志") }
        }).build()
        val chain = TestChain(request) { response(it) }
        RequestLoggingInterceptor().intercept(chain)
        assertSame(request, chain.proceeded)
        assertNull(Logging.getRequestLogs().single().requestBody)
    }

    @Test
    fun `关闭内存日志不读取body也不写日志`() {
        Logging.setRequestLoggingEnabled(false)
        val body = CountingBody(false, false)
        val request = Request.Builder().url("https://example.test/").post(body).build()
        RequestLoggingInterceptor().intercept(TestChain(request) { response(it) })
        assertEquals(0, body.writes)
        assertTrue(Logging.getRequestLogs().isEmpty())
    }

    @Test
    fun `HEADERS日志动态敏感名字及响应独有敏感头被屏蔽并保留实用信息`() {
        val lines = mutableListOf<String>()
        val request = request()
        val chain = TestChain(request) { response(it) }
        RedactingHttpLoggingInterceptor(HttpLoggingInterceptor.Logger { lines.add(it) }).intercept(chain)
        val output = lines.joinToString("\n")
        assertNoCredentials(output)
        assertFalse(output, output.contains("response-only-value"))
        assertFalse(output, output.contains("response-cookie"))
        assertTrue(output, output.contains("Accept: application/json"))
        assertTrue(output, output.contains("X-Request-ID: request-safe-id"))
        assertTrue(output, output.contains("model=public-model"))
        assertTrue(output, output.contains("200"))
        assertFalse(output, output.contains("safe-payload"))
        assertFalse(output, output.contains("response body remains unread"))
        assertSame(request, chain.proceeded)
    }

    @Test
    fun `HEADERS异常日志同样屏蔽请求秘密且不吞异常`() {
        val lines = mutableListOf<String>()
        val failure = IOException("failed ${credentials.joinToString(" ")}")
        try {
            RedactingHttpLoggingInterceptor { lines.add(it) }
                .intercept(TestChain(request()) { throw failure })
            throw AssertionError("应抛出原异常")
        } catch (actual: IOException) {
            assertSame(failure, actual)
        }
        assertNoCredentials(lines.joinToString("\n"))
    }

    @Test
    fun `HEADERS请求级名单不串到后续请求`() {
        val lines = mutableListOf<String>()
        val interceptor = RedactingHttpLoggingInterceptor { lines.add(it) }
        interceptor.intercept(TestChain(request()) { response(it) })
        lines.clear()
        val request = Request.Builder().url("https://example.test/?model=public-model")
            .header("X-Trace", "first-auth").build()
        interceptor.intercept(TestChain(request) { response(it) })
        assertTrue(lines.joinToString("\n").contains("X-Trace: first-auth"))
    }

    @Test
    fun `大小写重复敏感头与重复敏感query的全部值都用于精确脱敏`() {
        val request = Request.Builder()
            .url("https://example.test/?CuStOm_ToKeN=query-one&CuStOm_ToKeN=query-two&access_token=Bearer%20query-bearer")
            .addHeader("aUtHoRiZaTiOn", "Bearer auth-one")
            .addHeader("aUtHoRiZaTiOn", "Bearer auth-two")
            .addHeader("cOoKiE", "sid=cookie-one")
            .addHeader("cOoKiE", "sid=cookie-two")
            .addHeader("X-Api-Key", "a+b/c=?")
            .build()
        val redactor = RequestLogRedactor(request)
        val secrets = listOf("query-one", "query-two", "query-bearer", "auth-one", "auth-two", "cookie-one", "cookie-two", "a+b/c=?")
        val safe = redactor.redact(secrets.joinToString(" ") + " a%252Bb%252Fc%253D%253F")
        secrets.forEach { assertFalse(safe, safe.contains(it)) }
        assertFalse(safe, safe.contains("a%"))
        assertEquals("██", redactor.headers(request.headers)["aUtHoRiZaTiOn"])
        val responseHeaders = okhttp3.Headers.Builder()
            .add("Set-Cookie", "sid=response-one").add("Set-Cookie", "sid=response-two")
            .add("X-Echo", "response-one response-two").build()
        val safeHeaders = redactor.headers(responseHeaders)
        assertEquals("██", safeHeaders["Set-Cookie"])
        assertEquals("██ ██", safeHeaders["X-Echo"])
    }

    @Test
    fun `HEADERS响应状态描述及Location回显请求秘密也脱敏`() {
        val lines = mutableListOf<String>()
        RedactingHttpLoggingInterceptor { lines.add(it) }.intercept(TestChain(request()) {
            response(it).newBuilder().message("echo first-auth first-cookie query-value")
                .header("Location", "https://example.test/first-auth?echo=first-cookie&model=public-model")
                .build()
        })
        assertNoCredentials(lines.joinToString("\n"))
        assertTrue(lines.joinToString("\n").contains("model=public-model"))
    }

    @Test
    fun `响应独有Cookie值在HEADERS跨头状态及Location中全部屏蔽`() {
        val lines = mutableListOf<String>()
        RedactingHttpLoggingInterceptor { lines.add(it) }.intercept(TestChain(request()) {
            response(it).newBuilder().message("echo response-only-cookie")
                .header("Set-Cookie", "sid=response-only-cookie; Secure")
                .header("X-Echo", "response-only-cookie")
                .header("Location", "https://example.test/response-only-cookie")
                .build()
        })
        assertFalse(lines.joinToString("\n").contains("response-only-cookie"))
        assertTrue(lines.joinToString("\n").contains("200"))
    }

    @Test
    fun `任一种日志写入失败不影响成功响应或原网络异常`() {
        val interceptors = listOf<Interceptor>(
            RequestLoggingInterceptor { throw IllegalStateException("日志失败") },
            RedactingHttpLoggingInterceptor { throw IllegalStateException("日志失败") },
        )
        for (interceptor in interceptors) {
            val chain = TestChain(request()) { response(it) }
            assertSame(interceptor.intercept(chain), chain.response)
            val failure = IOException("original network error")
            try {
                interceptor.intercept(TestChain(request()) { throw failure })
                throw AssertionError("应抛原异常")
            } catch (actual: IOException) {
                assertSame(failure, actual)
            }
        }
    }

    private fun request(): Request = Request.Builder()
        .url("https://example.test/first-auth?client_secret=query-value&api%2Dkey=a%2Bb%2Fc%3D%3F&model=public-model&echo=first-cookie")
        .addHeader("Authorization", "Bearer first-auth")
        .addHeader("Authorization", "Bearer second-auth")
        .header("Proxy-Authorization", "Basic proxy-value")
        .header("Cookie", "sid=first-cookie; session=second-cookie")
        .header("x-api-key", "first-api")
        .header("api-key", "second-api")
        .header("x-goog-api-key", "google-value")
        .header("X-Custom-Credential", "custom-value")
        .header("Accept", "application/json")
        .header("X-Echo", credentials.joinToString(" "))
        .post(("safe-payload " + credentials.joinToString(" ")).toRequestBody())
        .build()

    private fun response(request: Request): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .header("Set-Cookie", "sid=response-cookie; Secure")
        .header("X-Response-Secret", "response-only-value")
        .header("X-Echo", credentials.joinToString(" "))
        .header("X-Request-ID", "request-safe-id")
        .body("response body remains unread".toResponseBody()).build()

    private fun assertNoCredentials(text: String) {
        credentials.forEach { assertFalse("日志不应包含 $it: $text", text.contains(it)) }
    }

    private class CountingBody(private val oneShot: Boolean, private val duplex: Boolean) : RequestBody() {
        var writes = 0
        override fun contentType(): MediaType? = null
        override fun isOneShot(): Boolean = oneShot
        override fun isDuplex(): Boolean = duplex
        override fun writeTo(sink: BufferedSink) { writes++ }
    }

    private class TestChain(
        private val request: Request,
        private val proceed: (Request) -> Response
    ) : Interceptor.Chain by unusedChain() {
        companion object {
            private fun unusedChain(): Interceptor.Chain = java.lang.reflect.Proxy.newProxyInstance(
                Interceptor.Chain::class.java.classLoader,
                arrayOf(Interceptor.Chain::class.java)
            ) { _, method, _ -> error("测试不使用 ${method.name}") } as Interceptor.Chain
        }

        var proceeded: Request? = null
        var response: Response? = null
        override fun request(): Request = request
        override fun proceed(request: Request): Response {
            proceeded = request
            return proceed.invoke(request).also { response = it }
        }
        override fun connection(): Connection? = null
        override fun call(): Call = error("测试不发起网络请求")
        override fun connectTimeoutMillis(): Int = 0
        override fun readTimeoutMillis(): Int = 0
        override fun writeTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}
