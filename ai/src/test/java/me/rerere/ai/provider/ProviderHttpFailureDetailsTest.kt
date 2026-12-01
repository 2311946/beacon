package me.rerere.ai.provider

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.google.InteractionsAPI
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.internal.http.RealResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderHttpFailureDetailsTest {
    private enum class Api { CHAT_COMPLETIONS, RESPONSES, CLAUDE, GOOGLE, INTERACTIONS }

    private val params = TextGenerationParams(Model(modelId = "test-model"))
    private val messages = listOf(UIMessage.user("不得持久化的完整请求消息"))
    private val finalBody = "最终😀"
    private val errorMessage = "echo final-secret url-secret q7"
    private val rawBody = """{"error":{"message":"$errorMessage"}}"""

    @Test
    fun `五种非流式HTTP路径附带诊断且保留原消息和状态`() = runBlocking {
        for (api in Api.entries) {
            for (status in listOf(400, 401, 403, 429, 503)) {
                var calls = 0
                val client = client(status, rawBody) { calls++ }
                val failure = runCatching {
                    withTimeout(5_000) { generate(api, client) }
                }.exceptionOrNull()
                assertTrue("$api $status: $failure", failure is HttpException)
                val exception = failure as HttpException
                assertEquals("Failed to get response: $status $rawBody", exception.message)
                checkDetails(exception, status, rawBody.replace(errorMessage, "echo ██ ██ ██"))
                assertEquals(1, calls)
            }
        }
    }

    @Test
    fun `五种SSE失败finally包装复用原body并保留错误解析消息`() = runBlocking {
        for (api in Api.entries) {
            var calls = 0
            val failure = runCatching {
                withTimeout(5_000) { stream(api, client(429, rawBody) { calls++ }).toList() }
            }.exceptionOrNull()
            assertTrue("$api: $failure", failure is HttpException)
            val exception = failure as HttpException
            assertEquals(errorMessage, exception.message)
            checkDetails(exception, 429, rawBody.replace(errorMessage, "echo ██ ██ ██"))
            assertEquals(1, calls)
        }
    }

    @Test
    fun `五种SSE非JSON失败仍附带脱敏诊断且不改变各自回退消息`() = runBlocking {
        val body = "<html>final-secret url-secret q7</html>"
        for (api in Api.entries) {
            val failure = runCatching {
                withTimeout(5_000) { stream(api, client(502, body)).toList() }
            }.exceptionOrNull()
            assertTrue("$api: $failure", failure is HttpException)
            val exception = failure as HttpException
            checkDetails(exception, 502, "<html>██ ██ ██</html>")
            if (api in listOf(Api.RESPONSES, Api.CLAUDE, Api.INTERACTIONS)) {
                assertEquals("Unknown error: 502", exception.message)
            } else {
                // ChatCompletions/Google 原先保留 JSON 解析器异常，不改为统一回退消息。
                val originalParserFailure = runCatching {
                    json.parseToJsonElement(body)
                }.exceptionOrNull()
                assertNotNull(originalParserFailure)
                assertEquals(originalParserFailure?.message, exception.message)
            }
        }
    }

    @Test
    fun `五种长引用HTTP失败保留原异常且SSE正常关闭不挂起`() = runBlocking {
        val message = "原HTTP失败"
        val body = "{\"error\":{\"message\":\"$message\"},\"token\":\"" + "\\\"".repeat(50_000) + "\"}"
        val expectedPreview = "{\"error\":{\"message\":\"$message\"},\"token\":\"██\"}"
        for (api in Api.entries) {
            var calls = 0
            val nonStreamingFailure = runCatching {
                withTimeout(5_000) { generate(api, client(429, body) { calls++ }) }
            }.exceptionOrNull()
            assertTrue("$api: ${nonStreamingFailure?.javaClass?.name}", nonStreamingFailure is HttpException)
            val httpFailure = nonStreamingFailure as HttpException
            assertEquals("Failed to get response: 429 $body", httpFailure.message)
            checkDetails(httpFailure, 429, expectedPreview)
            val streamingFailure = runCatching {
                withTimeout(5_000) { stream(api, client(429, body) { calls++ }).toList() }
            }.exceptionOrNull()
            assertTrue("$api: ${streamingFailure?.javaClass?.name}", streamingFailure is HttpException)
            val sseFailure = streamingFailure as HttpException
            assertEquals(message, sseFailure.message)
            checkDetails(sseFailure, 429, expectedPreview)
            assertEquals(2, calls)
        }
    }

    private fun checkDetails(exception: HttpException, status: Int, preview: String) {
        assertEquals(status, exception.statusCode)
        val details = exception.diagnostics
        assertNotNull(details)
        assertEquals(status, details!!.statusCode)
        assertEquals(preview, details.responsePreview)
        assertEquals("trace-██-██-██", details.requestId)
        assertEquals(finalBody.toByteArray(Charsets.UTF_8).size.toLong(), details.requestBodyBytes)
        listOf("final-secret", "url-secret", "q7", "不得持久化").forEach {
            assertFalse(details.toString(), details.toString().contains(it))
        }
    }

    private fun client(status: Int, body: String, onCall: () -> Unit = {}): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            onCall()
            // 模拟最终实际请求被拦截器替换，诊断不可误用最初构造的请求。
            val finalRequest = chain.request().newBuilder()
                .url(chain.request().url.newBuilder().addQueryParameter("key", "url-secret").build())
                .header("Authorization", "Bearer final-secret")
                .header("x-api-key", "q7")
                .post(finalBody.toRequestBody())
                .build()
            Response.Builder()
                .request(finalRequest)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("Failure")
                .header("Content-Type", "application/json")
                .header("X-ReQuEsT-ID", "trace-final-secret-url-secret-q7")
                .body(RealResponseBody("application/json", body.toByteArray(Charsets.UTF_8).size.toLong(), Buffer().writeUtf8(body)))
                .build()
        }
        .build()

    private suspend fun generate(api: Api, client: OkHttpClient) {
        when (api) {
            Api.CHAT_COMPLETIONS -> ChatCompletionsAPI(client, KeyRoulette.default(), diagnosticMode = true)
                .generateText(ProviderSetting.OpenAI(apiKey = "initial-secret"), messages, params)
            Api.RESPONSES -> ResponseAPI(client, diagnosticMode = true)
                .generateText(ProviderSetting.OpenAI(apiKey = "initial-secret"), messages, params)
            Api.CLAUDE -> ClaudeProvider(client, diagnosticMode = true)
                .generateText(ProviderSetting.Claude(apiKey = "initial-secret"), messages, params)
            Api.GOOGLE -> GoogleProvider(client, diagnosticMode = true)
                .generateText(ProviderSetting.Google(apiKey = "initial-secret"), messages, params)
            Api.INTERACTIONS -> InteractionsAPI(client, diagnosticMode = true)
                .generateText(ProviderSetting.Google(), messages, params)
        }
    }

    private suspend fun stream(api: Api, client: OkHttpClient): Flow<StreamChunk> = when (api) {
        Api.CHAT_COMPLETIONS -> ChatCompletionsAPI(client, KeyRoulette.default(), diagnosticMode = true)
            .streamText(ProviderSetting.OpenAI(apiKey = "initial-secret"), messages, params)
        Api.RESPONSES -> ResponseAPI(client, diagnosticMode = true)
            .streamText(ProviderSetting.OpenAI(apiKey = "initial-secret"), messages, params)
        Api.CLAUDE -> ClaudeProvider(client, diagnosticMode = true)
            .streamText(ProviderSetting.Claude(apiKey = "initial-secret"), messages, params)
        Api.GOOGLE -> GoogleProvider(client, diagnosticMode = true)
            .streamText(ProviderSetting.Google(apiKey = "initial-secret"), messages, params)
        Api.INTERACTIONS -> InteractionsAPI(client, diagnosticMode = true)
            .streamText(ProviderSetting.Google(), messages, params)
    }
}
