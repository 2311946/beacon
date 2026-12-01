package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.normalizeChatContextCount
import me.rerere.rikkahub.data.model.normalizeGroupMessageContextLimit
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 群历史独立于互通条数；0 跟随本轮实际发言助手，私聊始终沿用助手配置。 */
internal fun Settings.requestContextMessageLimit(
    conversation: Conversation,
    assistant: Assistant,
): Int {
    if (conversation.config?.isGroupChat != true) return assistant.contextMessageLimit
    val groupLimit = groupChats.firstOrNull { it.conversationId == conversation.id }
        ?.resolved(groupChatDefaults)?.groupMessageContextLimit
        ?: normalizeGroupMessageContextLimit(groupChatDefaults.groupMessageContextLimit)
    return groupLimit.takeIf { it > 0 } ?: assistant.contextMessageLimit
}

/** 只带入真实对话正文，不带工具、思考、内部唤醒指令或压缩摘要，避免递归注入。 */
internal fun bridgeMessageText(message: UIMessage): String? {
    if (message.isSynthetic || message.isContextCheckpoint ||
        message.role !in listOf(MessageRole.USER, MessageRole.ASSISTANT)) return null
    val parts = message.parts.filterIsInstance<UIMessagePart.Text>()
    if (parts.any { it.metadata?.containsKey("beacon_event") == true }) return null
    return parts.joinToString("\n") { it.text }.trim().ifBlank { null }
}

internal fun recentBridgeMessages(messages: List<UIMessage>, count: Int): List<UIMessage> = messages
    .filter { bridgeMessageText(it) != null }
    .distinctBy { it.id }
    .sortedWith(compareBy<UIMessage> { it.createdAt }.thenBy { it.id.toString() })
    .takeLast(normalizeChatContextCount(count))

private val groupHistoryTriggerKeywords = listOf(
    "群里", "群聊", "群消息", "群记录", "群内", "群里聊", "群中的", "群里发生",
    "裴寂", "裴洵", "江溯", "溯", "邹峥", "何瑞璋", "沈晏",
)

internal fun shouldInjectGroupChatHistory(
    userMessage: String,
    forceInjection: Boolean,
    extraKeywords: Collection<String> = emptyList(),
): Boolean {
    if (forceInjection) return true
    val keywords = (groupHistoryTriggerKeywords + extraKeywords)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    return keywords.any { keyword -> userMessage.contains(keyword, ignoreCase = true) }
}

internal const val GROUP_CHAT_HISTORY_INJECTION_LIMIT = 25

internal data class SourcedBridgeMessage(
    val conversationId: kotlin.uuid.Uuid,
    val conversationTitle: String,
    val message: UIMessage,
)

/** fork保留消息ID，来源必须与正文一起传递，不能用全局messageId回查。 */
internal fun recentSourcedBridgeMessages(
    conversations: List<me.rerere.rikkahub.data.model.Conversation>,
    count: Int,
): List<SourcedBridgeMessage> = conversations.flatMap { source ->
    source.currentMessages.filter { bridgeMessageText(it) != null }
        .map { SourcedBridgeMessage(source.id, source.title, it) }
}.distinctBy { it.conversationId to it.message.id }
    .sortedWith(compareBy<SourcedBridgeMessage> { it.message.createdAt }
        .thenBy { it.conversationId.toString() }.thenBy { it.message.id.toString() })
    .takeLast(normalizeChatContextCount(count))

internal fun createTurnUserContext(timePrompt: String, chatContext: String): UIMessage = UIMessage.user(
    buildString {
        appendLine(timePrompt)
        if (chatContext.isNotBlank()) appendLine(chatContext)
    }.trimEnd()
).copy(isSynthetic = true)

internal fun formatCurrentChatTime(time: LocalDateTime): String {
    val weekdays = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    val date = time.format(DateTimeFormatter.ofPattern("yyyy年M月d日", Locale.ROOT))
    val clock = time.format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT))
    return "[当前时间：$date ${weekdays[time.dayOfWeek.value - 1]} $clock]"
}
