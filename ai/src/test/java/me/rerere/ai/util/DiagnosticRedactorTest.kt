package me.rerere.ai.util

import me.rerere.common.util.DiagnosticRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticRedactorTest {
    @Test
    fun `敏感头忽略大小写且其他头中的回显也脱敏`() {
        val names = listOf("aUtHoRiZaTiOn", "X-API-Key", "x-goog-api-key", "Set-Cookie", "PASSWORD", "access_token", "Client-Secret")
        names.forEach { assertTrue(it, DiagnosticRedactor.isSensitiveHeader(it)) }
        assertFalse(DiagnosticRedactor.isSensitiveHeader("X-Request-ID"))
        val input = linkedMapOf(
            "aUtHoRiZaTiOn" to "Bearer short-key",
            "Cookie" to "sid=cookie-value; auth=second-value",
            "Set-Cookie" to "sid=response-cookie; HttpOnly",
            "X-API-Key" to "q7",
            "X-Request-ID" to "echo-short-key-q7-cookie-value-second-value-response-cookie",
            "Content-Type" to "application/json",
        )
        val output = DiagnosticRedactor.headers(input)
        names.take(1).forEach { assertEquals("██", output[it]) }
        assertEquals("██", output["Cookie"])
        assertEquals("██", output["Set-Cookie"])
        assertEquals("██", output["X-API-Key"])
        assertEquals("echo-██-██-██-██-██", output["X-Request-ID"])
        assertEquals("application/json", output["Content-Type"])
        assertEquals("q7", input["X-API-Key"])
    }

    @Test
    fun `带引号的认证头秘密去引号回显也脱敏`() {
        assertEquals("echo=██", DiagnosticRedactor.redact("echo=a+b", listOf("\"a+b\"")))
        assertEquals("██", DiagnosticRedactor.headers(mapOf("X-API-Key" to "\"response-secret\"", "X-Echo" to "response-secret"))["X-Echo"])
    }

    @Test
    fun `已知完整秘密含字段分隔符时不泄漏尾部`() {
        for (secret in listOf("leftABC&rightXYZ", "leftABC;rightXYZ", "leftABC,rightXYZ")) {
            val output = DiagnosticRedactor.redact("api-key=$secret", listOf(secret))
            assertEquals("api-key=██", output)
            assertFalse(output.contains("rightXYZ"))
        }
        assertEquals("api-key=██", DiagnosticRedactor.redact("api-key=leftABC%26rightXYZ", listOf("leftABC&rightXYZ")))
    }

    @Test
    fun `JSON字段和鉴权头不依赖请求秘密也能屏蔽`() {
        val text = """{"error":{"Authorization":"Bearer json-value","api_key":"json-key","x-api-key":"xkey","password":"pw","refresh_token":"refresh","client_secret":"secret-value","cookie":"sid=a; other=b"}}"""
        val output = DiagnosticRedactor.redact(text)
        listOf("json-value", "json-key", "xkey", "pw", "refresh\"", "secret-value", "sid=a", "other=b").forEach {
            assertFalse(output, output.contains(it))
        }
        assertEquals("Bearer ██", DiagnosticRedactor.redact("Bearer bare-value"))
        assertEquals("Bearer ██", DiagnosticRedactor.redact("Bearer%20encoded-value"))
        assertEquals("Bearer ██", DiagnosticRedactor.redact("Bearer+form-value"))
        val headers = DiagnosticRedactor.redact("Authorization: Basic dXNlcjpwYXNz\nCookie: sid=aaa; other=bbb\nrequest-id: safe")
        listOf("dXNlcjpwYXNz", "aaa", "bbb").forEach { assertFalse(headers, headers.contains(it)) }
        assertTrue(headers.contains("request-id: safe"))
    }

    @Test
    fun `精确替换短密钥和正则特殊字符且不破坏替换掩码`() {
        assertEquals("prefix██suffix ██ ██", DiagnosticRedactor.redact("prefixq7suffix a+b/=? z", listOf("q7", "a+b/=?", "z")))
        assertEquals("██", DiagnosticRedactor.redact("a", listOf("a")))
    }

    @Test
    fun `URL和JSON编码凭据与转义字段会被屏蔽`() {
        val output = DiagnosticRedactor.redact(
            "echo=a%2Bb%2Fc%3D%3F; echo=a%252Bb%252Fc%253D%253F; echo=a+b/c=?; " +
                "echo=a+b\\/c=?; echo=\\u0061+b/c=?; echo=a+b%2fc%3d%3f",
            listOf("a+b/c=?"),
        )
        assertEquals("echo=██; echo=██; echo=██; echo=██; echo=██; echo=██", output)
        val fields = DiagnosticRedactor.redact(
            "api%5Fkey%3Dunknown%26ok%3Dyes " +
                "{\\\"password\\\":\\\"hidden\\\"} " +
                "{\"to\\u006ben\":\"unicode-value\"}",
        )
        listOf("unknown", "hidden", "unicode-value").forEach { assertFalse(fields, fields.contains(it)) }
        assertTrue(fields.contains("ok=yes"))
        assertEquals("██", DiagnosticRedactor.redact("two+words", listOf("two words")))
    }

    @Test
    fun `十万字符引号与反斜杠和未闭合值不会耗尽调用栈`() {
        for (quote in listOf('"', '\'')) {
            for (value in listOf("x".repeat(100_000), "\\\\".repeat(50_000), "\\$quote".repeat(50_000))) {
                val field = "${quote}token$quote:$quote$value$quote"
                assertEquals("${quote}token$quote:\"██\"", DiagnosticRedactor.redact(field))
                assertEquals("${quote}token$quote:\"██\"", DiagnosticRedactor.redact(field.dropLast(1)))
                assertEquals("\"██\"", DiagnosticRedactor.headers(mapOf("X-Trace" to "token=$quote$value$quote"))["X-Trace"]?.substringAfter('='))
            }
        }
        assertEquals("\"".repeat(100_000), DiagnosticRedactor.redact("\"".repeat(100_000)))
        assertEquals("\\".repeat(12_500), DiagnosticRedactor.redact("\\".repeat(100_000)))
        assertEquals("token=\"██\"", DiagnosticRedactor.redact("token=\"" + "%61".repeat(100_000) + "\""))
        assertEquals("a".repeat(100_000), DiagnosticRedactor.redact("%61".repeat(100_000)))
        val longSecret = "x".repeat(100_000)
        assertEquals("echo ██", DiagnosticRedactor.redact("echo $longSecret", listOf(longSecret)))
    }

    @Test
    fun `五千个秘密与五千个token字段不递归且全部脱敏`() {
        val secrets = (0 until 5_000).map { "value-${it.toString().padStart(4, '0')}-end" }
        assertEquals(List(5_000) { "██" }.joinToString(" "), DiagnosticRedactor.redact(secrets.joinToString(" "), secrets))
        val fields = secrets.joinToString(",") { "\"token\":\"$it\"" }
        assertEquals(List(5_000) { "\"token\":\"██\"" }.joinToString(","), DiagnosticRedactor.redact(fields))
        assertEquals("██", DiagnosticRedactor.headers(mapOf("X-API-Key" to secrets.joinToString(" ")))["X-API-Key"])
    }

    @Test
    fun `脱敏异常整段降级且headers不回退到原值`() {
        val secrets = object : AbstractCollection<String>() {
            override val size: Int = 1
            override fun iterator(): Iterator<String> = throw IllegalStateException("秘密不可用")
        }
        assertEquals("██", DiagnosticRedactor.redact("原文secret不得返回", secrets))
        val input = object : Map<String, String> by mapOf("X-Trace" to "secret") {
            override val entries: Set<Map.Entry<String, String>>
                get() = throw IllegalStateException("头不可用")
        }
        assertEquals(mapOf("X-Trace" to "██"), DiagnosticRedactor.headers(input))
        val unreadable = object : Map<String, String> by input {
            override val keys: Set<String>
                get() = throw IllegalStateException("头名称也不可用")
        }
        assertTrue(DiagnosticRedactor.headers(unreadable).isEmpty())
    }

    @Test
    fun `公共入口不吞VirtualMachineError`() {
        val fatal = object : VirtualMachineError("模拟致命错误") {}
        val secrets = object : AbstractCollection<String>() {
            override val size: Int = 1
            override fun iterator(): Iterator<String> = throw fatal
        }
        try {
            DiagnosticRedactor.redact("secret", secrets)
            throw AssertionError("应传播VirtualMachineError")
        } catch (failure: VirtualMachineError) {
            assertTrue(failure === fatal)
        }
        val headers = object : Map<String, String> by emptyMap() {
            override val entries: Set<Map.Entry<String, String>>
                get() = throw fatal
        }
        try {
            DiagnosticRedactor.headers(headers)
            throw AssertionError("应传播VirtualMachineError")
        } catch (failure: VirtualMachineError) {
            assertTrue(failure === fatal)
        }
    }

    @Test
    fun `JSON值内转义引号后的秘密也屏蔽`() {
        val output = DiagnosticRedactor.redact("""{"password":"before\"after"}""")
        assertFalse(output, output.contains("before"))
        assertFalse(output, output.contains("after"))
    }
}
