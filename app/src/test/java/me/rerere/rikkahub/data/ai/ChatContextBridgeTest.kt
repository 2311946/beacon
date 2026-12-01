package me.rerere.rikkahub.data.ai

import kotlinx.datetime.toKotlinLocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.data.model.GroupChat
import me.rerere.rikkahub.data.model.GroupChatDefaults
import me.rerere.rikkahub.data.model.normalizeChatContextCount
import org.junit.Assert.*
import org.junit.Test

class ChatContextBridgeTest {
    private fun message(index: Int, text: String = "消息$index") = UIMessage.user(text)
        .copy(createdAt = java.time.LocalDateTime.of(2026, 11, 1, 9, 30)
            .plusMinutes(index.toLong()).toKotlinLocalDateTime())

    @Test fun recentMessagesAreSortedAndLimitedAcrossConversations() {
        val messages = (1..8).map { message(it) }
        assertEquals(messages.takeLast(5), recentBridgeMessages(messages.reversed(), 5))
        assertEquals(messages.takeLast(1), recentBridgeMessages(messages, 1))
    }

    @Test fun groupHistoryInjectionRequiresKeywordUnlessForced() {
        assertFalse(shouldInjectGroupChatHistory("今天吃什么", forceInjection = false))
        assertTrue(shouldInjectGroupChatHistory("说说群里发生了什么", forceInjection = false))
        assertTrue(shouldInjectGroupChatHistory("今天吃什么", forceInjection = true))
        assertTrue(shouldInjectGroupChatHistory("今天问问裴洵", forceInjection = false))
        assertTrue(shouldInjectGroupChatHistory("看看小组动态", forceInjection = false, extraKeywords = listOf("小组")))
    }

    @Test fun groupHistoryInjectionUsesBoundedRecentMessageCount() {
        assertEquals(25, GROUP_CHAT_HISTORY_INJECTION_LIMIT)
    }

    @Test fun recentMessagesCanReturnFiftyWithoutTheOldTenMessageCap() {
        val messages = (1..60).map { message(it) }
        listOf(11 to 11, 49 to 49, 50 to 50, 51 to 50, Int.MAX_VALUE to 50).forEach { (count, expectedSize) ->
            val recent = recentBridgeMessages(messages.reversed(), count)
            assertEquals(expectedSize, recent.size)
            assertEquals(messages.takeLast(expectedSize), recent)
        }
    }

    @Test fun recentSourcedMessagesCanReturnFiftyAcrossConversationsWithoutTheOldCap() {
        val messages = (1..60).map { message(it) }
        val first = me.rerere.rikkahub.data.model.Conversation.ofId(kotlin.uuid.Uuid.random())
            .copy(title = "私聊一").updateCurrentMessages(messages.take(30).reversed())
        val second = me.rerere.rikkahub.data.model.Conversation.ofId(kotlin.uuid.Uuid.random())
            .copy(title = "私聊二").updateCurrentMessages(messages.drop(30).reversed())
        val expected = messages.mapIndexed { index, message ->
            val source = if (index < 30) first else second
            SourcedBridgeMessage(source.id, source.title, message)
        }
        listOf(11 to 11, 49 to 49, 50 to 50, 51 to 50, Int.MAX_VALUE to 50).forEach { (count, expectedSize) ->
            val recent = recentSourcedBridgeMessages(listOf(second, first), count)
            assertEquals(expectedSize, recent.size)
            assertEquals(expected.takeLast(expectedSize), recent)
        }
    }

    @Test fun internalMessagesAreFilteredBeforeCounting() {
        val real = message(1)
        val synthetic = message(2).copy(isSynthetic = true)
        val checkpoint = message(3).copy(isContextCheckpoint = true)
        val event = message(4).copy(parts = listOf(UIMessagePart.Text("唤醒内部提示", buildJsonObject {
            put("beacon_event", "autonomous_wakeup")
        })))
        assertEquals(listOf(real), recentBridgeMessages(listOf(real, synthetic, checkpoint, event, UIMessage.system("秘密")), 5))
    }

    @Test fun emptyTextAndDuplicateMessagesDoNotUseQuota() {
        val real = message(1)
        assertEquals(listOf(real), recentBridgeMessages(listOf(real, real, message(2, "  ")), 5))
    }

    @Test fun assistantTextIsIncludedWithoutReasoning() {
        val assistant = UIMessage.assistant("回复")
        assertEquals("回复", bridgeMessageText(assistant))
    }

    @Test fun countMigrationDefaultsAndOverridesAreBounded() {
        assertEquals(5, GroupChatDefaults().groupPrivateChatContextCount)
        assertEquals(5, GroupChatDefaults().privateGroupChatContextCount)
        assertEquals(5, normalizeChatContextCount(0))
        assertEquals(5, normalizeChatContextCount(-1))
        listOf(1, 10, 11, 20, 49, 50).forEach { count ->
            assertEquals(count, normalizeChatContextCount(count))
        }
        listOf(51, Int.MAX_VALUE).forEach { count ->
            assertEquals(50, normalizeChatContextCount(count))
        }
        val defaults = GroupChatDefaults(groupPrivateChatContextCount = 7, privateGroupChatContextCount = 3)
        val group = GroupChat(groupPrivateChatContextCountOverride = 8)
        assertEquals(8, group.resolved(defaults).groupPrivateChatContextCount)
        assertEquals(3, group.resolved(defaults).privateGroupChatContextCount)
        assertEquals(7, GroupChat().resolved(defaults).groupPrivateChatContextCount)
    }

    @Test fun groupHistoryLimitUsesDefaultsOverridesAndActualSpeakerWithoutAffectingPrivateChat() {
        val owner = me.rerere.rikkahub.data.model.Assistant(contextMessageLimit = 12)
        val speaker = me.rerere.rikkahub.data.model.Assistant(contextMessageLimit = 35)
        val conversation = me.rerere.rikkahub.data.model.Conversation.ofId(kotlin.uuid.Uuid.random())
            .copy(assistantId = owner.id, config = me.rerere.rikkahub.data.model.ConversationConfig(isGroupChat = true))
        val group = GroupChat(conversationId = conversation.id)
        val settings = me.rerere.rikkahub.data.datastore.Settings(
            assistants = listOf(owner, speaker), groupChats = listOf(group),
            groupChatDefaults = GroupChatDefaults(groupMessageContextLimit = 60),
        )
        assertEquals(60, settings.requestContextMessageLimit(conversation, speaker))
        val overridden = settings.copy(groupChats = listOf(group.copy(groupMessageContextLimitOverride = 90)))
        assertEquals(90, overridden.requestContextMessageLimit(conversation, speaker))
        val following = settings.copy(groupChats = listOf(group.copy(groupMessageContextLimitOverride = 0)))
        assertEquals(35, following.requestContextMessageLimit(conversation, speaker))
        assertEquals(12, following.requestContextMessageLimit(conversation, owner))
        assertEquals(0, following.requestContextMessageLimit(conversation, speaker.copy(contextMessageLimit = 0)))
        assertEquals(35, settings.requestContextMessageLimit(conversation.copy(config = null), speaker))
        assertEquals(35, settings.requestContextMessageLimit(conversation.copy(config = me.rerere.rikkahub.data.model.ConversationConfig()), speaker))
        assertEquals(60, settings.copy(groupChats = emptyList()).requestContextMessageLimit(conversation, speaker))
        assertEquals(200, settings.copy(groupChatDefaults = GroupChatDefaults(groupMessageContextLimit = Int.MAX_VALUE))
            .requestContextMessageLimit(conversation, speaker))
    }

    @Test fun groupHistoryClippingKeepsSummaryAndDoesNotClipBridgeOrMutateHistory() {
        val summary = message(1, "本群总结").copy(isContextCheckpoint = true, isSynthetic = true)
        val history = listOf(summary) + (2..10).map { message(it) }
        val original = history.toList()
        val clipped = history.limitContext(3)
        assertEquals(summary, clipped.first())
        assertTrue(clipped.drop(1).size in 1..3)
        assertEquals(history.last(), clipped.last())
        val bridge = createTurnUserContext("时间", "独立私聊背景")
        assertEquals("时间\n独立私聊背景", (clipped + bridge).last().toText())
        assertEquals(original, history)
        assertEquals(history, history.limitContext(0))
    }

    @Test fun turnContextIsUserAndLeavesHistoricalPrefixUntouched() {
        val history = listOf(UIMessage.system("固定系统"), message(1), UIMessage.assistant("回复"))
        val context = createTurnUserContext("[当前时间：2026年11月8日 周日 09:30]", "[群聊中的最近对话]\n[甲]: 你好")
        assertEquals(me.rerere.ai.core.MessageRole.USER, context.role)
        assertTrue(context.isSynthetic)
        assertTrue(context.toText().startsWith("[当前时间："))
        assertTrue(context.toText().contains("[群聊中的最近对话]"))
        val first = history + context
        val next = history + createTurnUserContext("[当前时间：2026年11月8日 周日 10:30]", "新上下文")
        assertEquals(first.take(history.size), next.take(history.size))
        assertNotEquals(first.last().toText(), next.last().toText())
    }

    @Test fun forkMessagesKeepTheirOwnConversationSourceAndExcludeSummaries() {
        val shared = message(1)
        val source = me.rerere.rikkahub.data.model.Conversation.ofId(kotlin.uuid.Uuid.random())
            .copy(title = "私聊一").updateCurrentMessages(listOf(shared))
        val fork = source.copy(id = kotlin.uuid.Uuid.random(), title = "复制私聊")
            .updateCurrentMessages(listOf(shared, message(2).copy(isContextCheckpoint = true)))
        val recent = recentSourcedBridgeMessages(listOf(source, fork), 5)
        assertEquals(2, recent.size)
        assertEquals(setOf(source.id, fork.id), recent.map { it.conversationId }.toSet())
        assertTrue(recent.all { it.message.id == shared.id })
        recent.forEach { assertEquals(if (it.conversationId == source.id) "私聊一" else "复制私聊", it.conversationTitle) }
    }

    @Test fun currentTimeUsesExactChineseFormat() {
        assertEquals("[当前时间：2026年11月8日 周日 09:30]", formatCurrentChatTime(java.time.LocalDateTime.of(2026, 11, 8, 9, 30)))
        assertEquals("[当前时间：2026年11月9日 周一 00:05]", formatCurrentChatTime(java.time.LocalDateTime.of(2026, 11, 9, 0, 5)))
    }
}
