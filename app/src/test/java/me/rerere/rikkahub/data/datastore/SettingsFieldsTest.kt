package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.descriptors.elementNames
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.asr.ASRProviderSetting
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.normalizeMemoryRetrievalTopK
import me.rerere.rikkahub.data.model.AssistantStatus
import me.rerere.rikkahub.data.model.GroupChat
import me.rerere.rikkahub.data.model.GroupChatDefaults
import me.rerere.rikkahub.data.model.AutonomousWakeupSettings
import me.rerere.rikkahub.data.model.MemoryEmbeddingSettings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.BuiltInChatTheme
import me.rerere.rikkahub.ui.theme.appearance
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.uuid.Uuid

class SettingsFieldsTest {
    @Test
    fun deletedBuiltInAssistantsStayDeletedAfterNormalizationAndReload() {
        val kept = DEFAULT_ASSISTANTS.first()
        val settings = Settings(assistants = listOf(kept), assistantId = Uuid.random())
        val normalized = settings.normalized()
        assertEquals(listOf(kept.id), normalized.assistants.map { it.id })
        assertEquals(kept.id, normalized.assistantId)
        val preferences = mutablePreferencesOf().apply { putSettings(normalized) }
        assertEquals(normalized, preferences.toSettings().normalized())
    }

    @Test
    fun removingCurrentAssistantFallsBackWithoutChangingRemainingMemorySettings() {
        val first = Assistant(name = "待删除")
        val kept = Assistant(name = "保留", enableMemory = true, memoryRetrievalTopK = 12)
        val original = Settings(assistants = listOf(first, kept), assistantId = first.id)
        val removed = original.withAssistantRemoved(first.id).normalized()
        assertEquals(listOf(kept), removed.assistants)
        assertEquals(kept.id, removed.assistantId)
        assertEquals(original.memoryEmbedding, removed.memoryEmbedding)
        assertEquals(removed, removed.withAssistantRemoved(kept.id))
        assertEquals(removed, removed.withAssistantRemoved(first.id))
    }

    @Test
    fun emptyAssistantListRestoresDefaultsAndValidSelection() {
        val normalized = Settings(assistants = emptyList(), assistantId = Uuid.random()).normalized()
        assertEquals(DEFAULT_ASSISTANTS.map { it.id }, normalized.assistants.map { it.id })
        assertEquals(normalized.assistants.first().id, normalized.assistantId)
    }

    @Test
    fun `stored favorite models are filtered and deduplicated in first occurrence order`() {
        val first = Model(id = id(101))
        val second = Model(id = id(102))
        val missing = id(103)
        val settings = Settings(
            providers = listOf(ProviderSetting.OpenAI(models = listOf(first, second))),
            favoriteModels = listOf(missing, second.id, first.id, second.id, missing, first.id),
        )
        val preferences = mutablePreferencesOf().apply { putSettings(settings) }

        val restored = preferences.toSettings().normalized()

        assertEquals(listOf(second.id, first.id), restored.favoriteModels)
        assertEquals(restored, restored.normalized())
    }

    @Test
    fun `normalizing updated favorites removes duplicates without changing reordered or empty favorites`() {
        val first = Model(id = id(101))
        val second = Model(id = id(102))
        val third = Model(id = id(103))
        val settings = Settings(
            providers = listOf(ProviderSetting.OpenAI(models = listOf(first, second, third))),
            favoriteModels = listOf(third.id, first.id, second.id),
        )

        assertEquals(settings.favoriteModels, settings.normalized().favoriteModels)
        val updated = settings.copy(favoriteModels = settings.favoriteModels + first.id + third.id)
        assertEquals(settings.favoriteModels, updated.normalized().favoriteModels)
        assertEquals(emptyList<Uuid>(), settings.copy(favoriteModels = emptyList()).normalized().favoriteModels)
    }

    @Test
    fun `新助手和缺少授权字段的旧 JSON 默认禁止 AI 修改设置`() {
        assertFalse(Assistant().allowAiModifySettings)
        assertFalse(JsonInstant.decodeFromString<Assistant>("{}").allowAiModifySettings)
        val legacy = JsonInstant.decodeFromString<Assistant>(
            """{"name":"已有助手","enableMemory":true,"enableCalendar":true}"""
        )
        assertFalse(legacy.allowAiModifySettings)
        assertEquals("已有助手", legacy.name)
        assertEquals(true, legacy.enableMemory)
        assertEquals(true, legacy.enableCalendar)
    }

    @Test
    fun `旧 Preferences 助手 JSON 缺少授权字段时保持关闭`() {
        val preferences = mutablePreferencesOf(
            SettingsStore.ASSISTANTS to """[{"id":"00000000-0000-0000-0000-000000000020","name":"旧助手","enableMemory":true}]"""
        )
        val restored = preferences.toSettings()
        val assistant = restored.assistants.single()
        assertEquals(id(20), assistant.id)
        assertEquals("旧助手", assistant.name)
        assertEquals(true, assistant.enableMemory)
        assertFalse(assistant.allowAiModifySettings)

        preferences.putSettings(restored)
        assertEquals(restored.assistants, preferences.toSettings().assistants)
        assertFalse(preferences.toSettings().assistants.single().allowAiModifySettings)
    }

    @Test
    fun `AI 修改设置授权 true false 经 Preferences 往返且助手互相隔离`() {
        val first = Assistant(name = "第一个助手", allowAiModifySettings = true)
        val second = Assistant(name = "第二个助手", allowAiModifySettings = false)
        val selected = SAMPLE.copy(assistantId = second.id, assistants = listOf(first, second))
        val preferences = mutablePreferencesOf().apply { putSettings(selected) }
        var restored = preferences.toSettings()
        assertEquals(selected, restored)
        assertEquals(listOf(true, false), restored.assistants.map { it.allowAiModifySettings })

        listOf(second.id to true, first.id to false, second.id to false, first.id to true).forEach { (id, allowed) ->
            val unchanged = restored.assistants.single { it.id != id }
            val updated = restored.copy(assistants = restored.assistants.map {
                if (it.id == id) it.copy(allowAiModifySettings = allowed) else it
            })
            preferences.putSettings(updated, persisted = restored)
            restored = preferences.toSettings()
            assertEquals(updated, restored)
            assertEquals(allowed, restored.assistants.single { it.id == id }.allowAiModifySettings)
            assertEquals(unchanged, restored.assistants.single { it.id != id })
            assertEquals(second.id, restored.assistantId)
        }
    }

    @Test
    fun `calendar is opt in and persists independently per assistant`() {
        assertFalse(Assistant().enableCalendar)
        assertFalse(JsonInstant.decodeFromString<Assistant>("{}").enableCalendar)
        val enabled = Assistant(name = "开启日历", enableCalendar = true)
        val disabled = Assistant(name = "默认关闭")
        val selected = SAMPLE.copy(assistants = listOf(enabled, disabled))
        val preferences = mutablePreferencesOf().apply { putSettings(selected) }
        val restored = preferences.toSettings()
        assertEquals(selected.assistants, restored.assistants)

        val turnedOff = restored.copy(assistants = restored.assistants.map {
            if (it.id == enabled.id) it.copy(enableCalendar = false) else it
        })
        preferences.putSettings(turnedOff, persisted = restored)
        assertEquals(turnedOff.assistants, preferences.toSettings().assistants)
        assertEquals(disabled, preferences.toSettings().assistants.last())
    }

    @Test
    fun `新助手和缺少活动记录字段的旧 JSON 默认开启记录`() {
        assertEquals(true, Assistant().enableActivityRecording)
        assertEquals(true, JsonInstant.decodeFromString<Assistant>("{}").enableActivityRecording)
        val legacy = JsonInstant.decodeFromString<Assistant>(
            """{"name":"已有助手","enableCalendar":true,"allowAiModifySettings":false}"""
        )
        assertEquals(true, legacy.enableActivityRecording)
        assertEquals("已有助手", legacy.name)
        assertEquals(true, legacy.enableCalendar)
        assertFalse(legacy.allowAiModifySettings)

        val preferences = mutablePreferencesOf(
            SettingsStore.ASSISTANTS to """[{"id":"00000000-0000-0000-0000-000000000020","name":"旧助手"}]"""
        )
        assertEquals(true, preferences.toSettings().assistants.single().enableActivityRecording)
    }

    @Test
    fun `活动记录关闭经 JSON 和 Preferences 设置序列化往返保持不变`() {
        val disabled = Assistant(name = "关闭记录", enableCalendar = true, enableActivityRecording = false)
        val enabled = Assistant(name = "保留记录")
        assertEquals(disabled, JsonInstant.decodeFromString<Assistant>(JsonInstant.encodeToString(disabled)))
        val settings = SAMPLE.copy(assistantId = disabled.id, assistants = listOf(disabled, enabled))
        val preferences = mutablePreferencesOf().apply { putSettings(settings) }
        val restored = preferences.toSettings()
        assertEquals(settings, restored)
        assertEquals(listOf(false, true), restored.assistants.map { it.enableActivityRecording })

        val reenabled = restored.copy(assistants = listOf(disabled.copy(enableActivityRecording = true), enabled))
        preferences.putSettings(reenabled, persisted = restored)
        assertEquals(reenabled, preferences.toSettings())
        preferences.putSettings(restored, persisted = reenabled)
        assertEquals(restored, preferences.toSettings())
        assertFalse(preferences.toSettings().assistants.first().enableActivityRecording)
    }

    @Test
    fun `memory retrieval top k defaults to six for new and legacy assistants`() {
        assertEquals(6, Assistant().memoryRetrievalTopK)
        assertEquals(6, JsonInstant.decodeFromString<Assistant>("{}").memoryRetrievalTopK)
        val legacy = JsonInstant.decodeFromString<Assistant>("""{"name":"已有助手","useGlobalMemory":true}""")
        assertEquals(6, legacy.memoryRetrievalTopK)
        assertEquals(true, legacy.useGlobalMemory)
    }

    @Test
    fun `memory retrieval top k persists per assistant independently of memory library`() {
        val personal = Assistant(name = "个人库助手", enableMemory = true, memoryRetrievalTopK = 3)
        val global = Assistant(name = "全局库助手", useGlobalMemory = true, memoryRetrievalTopK = 12)
        val selected = SAMPLE.copy(assistants = listOf(personal, global))
        val preferences = mutablePreferencesOf().apply { putSettings(selected) }
        val restored = preferences.toSettings()
        assertEquals(selected.assistants, restored.assistants)
        assertEquals(personal, JsonInstant.decodeFromString<Assistant>(JsonInstant.encodeToString(personal)))

        val switched = restored.copy(assistants = listOf(
            personal.copy(useGlobalMemory = true),
            global.copy(useGlobalMemory = false),
        ))
        preferences.putSettings(switched, persisted = restored)
        val switchedAssistants = preferences.toSettings().assistants
        assertEquals(listOf(3, 12), switchedAssistants.map { it.memoryRetrievalTopK })
        assertEquals(switched.assistants, switchedAssistants)

        val updated = switched.copy(assistants = switchedAssistants.map {
            if (it.id == personal.id) it.copy(memoryRetrievalTopK = 20) else it
        })
        preferences.putSettings(updated, persisted = switched)
        assertEquals(updated.assistants, preferences.toSettings().assistants)
        assertEquals(global.copy(useGlobalMemory = false), preferences.toSettings().assistants.last())
    }

    @Test
    fun `automatic compression defaults are enabled and persist`() {
        assertEquals(true, Settings().enableAutoCompress)
        assertEquals(0.8f, Settings().autoCompressThreshold)
        assertEquals(128_000, Settings().autoCompressContextCap)
        assertEquals(true, emptyPreferences().toSettings().enableAutoCompress)
        assertEquals(0.8f, emptyPreferences().toSettings().autoCompressThreshold)
        assertEquals(128_000, emptyPreferences().toSettings().autoCompressContextCap)

        val settings = SAMPLE.copy(
            enableAutoCompress = false,
            autoCompressThreshold = 0.65f,
            autoCompressContextCap = 256_000,
        )
        val preferences = mutablePreferencesOf().apply { putSettings(settings) }
        assertEquals(settings, preferences.toSettings())
    }

    @Test
    fun `compression model defaults to following the assistant model`() {
        assertEquals(null, Settings().compressionModelId)
        assertEquals(null, emptyPreferences().toSettings().compressionModelId)

        val settings = SAMPLE.copy(compressionModelId = id(32))
        val preferences = mutablePreferencesOf().apply { putSettings(settings) }
        assertEquals(id(32), preferences.toSettings().compressionModelId)
        assertEquals(settings, preferences.toSettings())
    }

    @Test
    fun `automatic compression threshold and context cap are normalized to safe ranges`() {
        assertEquals(AUTO_COMPRESS_THRESHOLD_RANGE.start, Settings(autoCompressThreshold = 0.1f).normalized().autoCompressThreshold)
        assertEquals(AUTO_COMPRESS_THRESHOLD_RANGE.endInclusive, Settings(autoCompressThreshold = 1.0f).normalized().autoCompressThreshold)
        assertEquals(AUTO_COMPRESS_CONTEXT_CAP_MIN, Settings(autoCompressContextCap = 1).normalized().autoCompressContextCap)
        assertEquals(AUTO_COMPRESS_CONTEXT_CAP_MAX, Settings(autoCompressContextCap = Int.MAX_VALUE).normalized().autoCompressContextCap)
        assertEquals(0.8f, Settings(autoCompressThreshold = 0.8f).normalized().autoCompressThreshold)
        assertEquals(128_000, Settings(autoCompressContextCap = 128_000).normalized().autoCompressContextCap)
    }

    @Test
    fun `automatic compression trigger uses model window and reference cap`() {
        assertEquals(12_800, autoCompressTriggerTokens(16_000, 0.8f, 128_000))
        assertEquals(102_400, autoCompressTriggerTokens(128_000, 0.8f, 128_000))
        assertEquals(102_400, autoCompressTriggerTokens(1_000_000, 0.8f, 128_000))
        assertEquals(102_400, autoCompressTriggerTokens(null, 0.8f, 128_000))
    }

    @Test
    fun `memory embedding defaults are opt in for legacy and new settings`() {
        val defaults = MemoryEmbeddingSettings()
        assertFalse(defaults.enabled)
        assertEquals("https://api.openai.com/v1/embeddings", defaults.endpoint)
        assertEquals("", defaults.apiKey)
        assertEquals("text-embedding-3-small", defaults.model)
        assertEquals(0.6, defaults.semanticWeight, 0.0)
        assertEquals(defaults, Settings().memoryEmbedding)
        assertEquals(defaults, JsonInstant.decodeFromString<Settings>("{}").memoryEmbedding)
        assertEquals(defaults, JsonInstant.decodeFromString<MemoryEmbeddingSettings>("{}"))
        assertFalse(emptyPreferences().toSettings().memoryEmbedding.enabled)
    }

    @Test
    fun `memory embedding settings persist and hide the api key in toString`() {
        val settings = SAMPLE.copy(
            memoryEmbedding = MemoryEmbeddingSettings(
                enabled = true,
                endpoint = "https://example.com/v1/embeddings",
                apiKey = "secret-key",
                model = "custom-model",
                semanticWeight = 0.75,
            )
        )
        val preferences = mutablePreferencesOf().apply { putSettings(settings) }

        assertEquals(settings, preferences.toSettings())
        assertFalse(settings.memoryEmbedding.toString().contains("secret-key"))
        assertFalse(preferences.toSettings().toString().contains("secret-key"))
    }

    @Test
    fun `memory retrieval top k input is normalized to one through twenty`() {
        listOf(Int.MIN_VALUE, -1, 0).forEach { value ->
            assertEquals(1, normalizeMemoryRetrievalTopK(value))
        }
        (1..20).forEach { value ->
            assertEquals(value, normalizeMemoryRetrievalTopK(value))
        }
        listOf(21, 100, Int.MAX_VALUE).forEach { value ->
            assertEquals(20, normalizeMemoryRetrievalTopK(value))
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `every settings property has exactly one field`() {
        val properties = Settings.serializer().descriptor.elementNames.sorted()

        assertEquals(properties, SETTINGS_FIELDS.map { it.property.name }.sorted())
    }

    @Test
    fun `settings survive a round trip through preferences`() {
        // 样本里和默认值相同的字段测不出读写是否对得上
        val defaults = emptyPreferences().toSettings()
        assertEquals(
            emptyList<String>(),
            SETTINGS_FIELDS.filterNot { it.changed(defaults, SAMPLE) }.map { it.property.name },
        )

        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }

        assertEquals(SAMPLE, preferences.toSettings())
    }

    @Test
    fun `assistant status preserves manual priority and restores auto after clearing`() {
        val key = id(20).toString()
        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }
        val restored = preferences.toSettings()
        assertEquals("想你了🥺", restored.assistantStatuses.getValue(key).displayText)
        val auto = restored.copy(assistantStatuses = restored.assistantStatuses +
            (key to restored.assistantStatuses.getValue(key).copy(manualText = null)))
        preferences.putSettings(auto, persisted = restored)
        assertEquals("刚说过早安☀️", preferences.toSettings().assistantStatuses.getValue(key).displayText)
        assertEquals(emptyMap<String, AssistantStatus>(), emptyPreferences().toSettings().assistantStatuses)
        val legacy = JsonInstant.decodeFromString<Settings>("""{"assistantId":"00000000-0000-0000-0000-000000000020"}""")
        assertEquals(emptyMap<String, AssistantStatus>(), legacy.assistantStatuses)
    }

    @Test
    fun `legacy and unknown theme selections fall back to classic`() {
        val legacy = JsonInstant.decodeFromString<DisplaySetting>("""{"userNickname":"existing"}""")
        assertEquals("classic", legacy.chatThemeId)
        assertEquals(BuiltInChatTheme.CLASSIC, BuiltInChatTheme.fromId("removed-theme"))
        assertEquals(null, BuiltInChatTheme.CLASSIC.appearance().colorScheme)
        assertEquals(emptyList<Color>(), BuiltInChatTheme.CLASSIC.appearance().userBubbleColors)
    }

    @Test
    fun `theme selection persists without changing classic preferences or assistant data`() {
        val original = SAMPLE.copy(dynamicColor = true)
        val selected = original.copy(displaySetting = original.displaySetting.copy(chatThemeId = "kuromi"))
        val preferences = mutablePreferencesOf().apply { putSettings(selected) }
        val restored = preferences.toSettings()
        assertEquals("kuromi", restored.displaySetting.chatThemeId)
        assertEquals(original.displaySetting, restored.displaySetting.copy(chatThemeId = original.displaySetting.chatThemeId))
        assertEquals(original, restored.copy(displaySetting = original.displaySetting))
        val classic = restored.copy(displaySetting = restored.displaySetting.copy(chatThemeId = "classic"))
        preferences.putSettings(classic, persisted = restored)
        assertEquals("classic", preferences.toSettings().displaySetting.chatThemeId)
        assertEquals(true, preferences.toSettings().dynamicColor)
    }

    @Test
    fun `kuromi appearance uses specified palette and rounded bubbles`() {
        val theme = BuiltInChatTheme.KUROMI.appearance()
        assertEquals(listOf(Color(0xFF2D1B4E), Color(0xFF4A2875)), theme.userBubbleColors)
        assertEquals(Color(0xFF1A1A2E), theme.assistantBubbleColor)
        assertEquals(Color(0xFFB388FF), theme.assistantBubbleBorder)
        assertEquals(Color(0xFF0D0D1A), theme.backgroundColor)
        assertEquals(Color(0xFF1E1E2E), theme.inputColor)
        assertEquals(Color.White, theme.textColor)
        assertEquals(Color(0xFFFFB6C1), theme.secondaryTextColor)
        assertEquals(16.dp, theme.bubbleCorner)
        assertEquals(true, theme.forceAssistantBubble)
        assertEquals(Color(0xFFB388FF), theme.colorScheme?.primary)
        assertEquals(Color(0xFFFF69B4), theme.colorScheme?.secondary)
    }

    @Test
    fun `novel message style is opt in and persists independently of theme`() {
        val legacy = JsonInstant.decodeFromString<DisplaySetting>("""{"userNickname":"existing"}""")
        assertFalse(legacy.enableNovelMessageStyle)
        assertFalse(emptyPreferences().toSettings().displaySetting.enableNovelMessageStyle)
        val selected = SAMPLE.copy(displaySetting = SAMPLE.displaySetting.copy(
            chatThemeId = "kuromi", enableNovelMessageStyle = true,
        ))
        val preferences = mutablePreferencesOf().apply { putSettings(selected) }
        val restored = preferences.toSettings()
        assertEquals(selected, restored)
        val disabled = restored.copy(displaySetting = restored.displaySetting.copy(enableNovelMessageStyle = false))
        preferences.putSettings(disabled, persisted = restored)
        assertFalse(preferences.toSettings().displaySetting.enableNovelMessageStyle)
        assertEquals("kuromi", preferences.toSettings().displaySetting.chatThemeId)
        assertEquals(SAMPLE.assistants, restored.assistants)
    }

    @Test
    fun `paragraph bubbles default off and persist with novel style and theme`() {
        val legacy = JsonInstant.decodeFromString<DisplaySetting>("""{"userNickname":"existing"}""")
        assertFalse(legacy.splitAssistantBubbleByParagraph)
        assertFalse(emptyPreferences().toSettings().displaySetting.splitAssistantBubbleByParagraph)
        val original = SAMPLE.copy(displaySetting = SAMPLE.displaySetting.copy(
            chatThemeId = "kuromi", enableNovelMessageStyle = true,
            showAssistantBubble = false, splitAssistantBubbleByParagraph = true,
        ))
        val preferences = mutablePreferencesOf().apply { putSettings(original) }
        val restored = preferences.toSettings()
        assertEquals(original, restored)
        assertEquals(true, BuiltInChatTheme.fromId(restored.displaySetting.chatThemeId).appearance().forceAssistantBubble)
        val disabled = restored.copy(displaySetting = restored.displaySetting.copy(splitAssistantBubbleByParagraph = false))
        preferences.putSettings(disabled, persisted = restored)
        assertEquals(disabled, preferences.toSettings())
        assertEquals(true, preferences.toSettings().displaySetting.enableNovelMessageStyle)
        assertEquals(restored.assistants, preferences.toSettings().assistants)
    }

    @Test
    fun `legacy display settings fall back to global call voice`() {
        val restored = JsonInstant.decodeFromString<DisplaySetting>("""{"userNickname":"existing"}""")
        assertEquals(null, restored.voiceCallTtsProvider)
        assertEquals("existing", restored.userNickname)
    }

    @Test
    fun `independent call voice persists without changing global voice`() {
        val provider = me.rerere.tts.provider.TTSProviderSetting.OpenAI(voice = "nova")
        val settings = SAMPLE.copy(displaySetting = SAMPLE.displaySetting.copy(voiceCallTtsProvider = provider))
        val preferences = mutablePreferencesOf().apply { putSettings(settings) }
        val restored = preferences.toSettings()
        assertEquals(provider, restored.displaySetting.voiceCallTtsProvider)
        assertEquals(SAMPLE.ttsProviders, restored.ttsProviders)
        assertEquals(SAMPLE.selectedTTSProviderId, restored.selectedTTSProviderId)
        preferences.putSettings(restored.copy(displaySetting = restored.displaySetting.copy(voiceCallTtsProvider = null)), persisted = restored)
        assertEquals(null, preferences.toSettings().displaySetting.voiceCallTtsProvider)
    }

    // 这里的 key 名和取值就是用户盘上的格式，改动它们等于丢掉已有的设置
    @Test
    fun `stored format stays compatible with existing data`() {
        val stored = mutablePreferencesOf().apply { putSettings(SAMPLE) }.asMap().mapKeys { it.key.name }

        assertEquals(STORED_KEYS, stored.keys)
        assertEquals(false, stored["dynamic_color"])
        assertEquals(9090, stored["web_server_port"])
        assertEquals(1.5f, stored["default_tts_playback_speed"])
        assertEquals("title", stored["title_prompt"])
        assertEquals("00000000-0000-0000-0000-000000000001", stored["chat_model"])
        assertEquals("LOW", stored["fast_model_reasoning_level"])
        assertEquals("""[{"id":"00000000-0000-0000-0000-000000000007","name":"tag"}]""", stored["assistant_tags"])
        assertEquals("""{"resultSize":3}""", stored["search_common"])
    }

    @Test
    fun `missing keys read as first launch values`() {
        val settings = emptyPreferences().toSettings()

        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.chatModelId)
        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.fastModelId)
        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.translateModeId)
        assertEquals(DEFAULT_MODE_INJECTIONS, settings.modeInjections)
        assertEquals(DEFAULT_ASSISTANT_ID, settings.assistantId)
        assertEquals(DEFAULT_SYSTEM_TTS_ID, settings.selectedTTSProviderId)
        assertEquals(null, settings.selectedASRProviderId)
        assertEquals(null, settings.memoryModelId)
        assertEquals(MemoryEmbeddingSettings(), settings.memoryEmbedding)
        assertEquals(true, settings.dynamicColor)
        assertEquals(8080, settings.webServerPort)
    }

    @Test
    fun `unknown reasoning level reads as auto`() {
        val preferences = mutablePreferencesOf(SettingsStore.FAST_MODEL_REASONING_LEVEL to "REMOVED_LEVEL")

        assertEquals(ReasoningLevel.AUTO, preferences.toSettings().fastModelReasoningLevel)
    }

    @Test
    fun `clearing the asr provider removes its key`() {
        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }

        preferences.putSettings(SAMPLE.copy(selectedASRProviderId = null), persisted = SAMPLE)

        assertFalse(SettingsStore.SELECTED_ASR_PROVIDER in preferences)
        assertEquals(null, preferences.toSettings().selectedASRProviderId)
    }

    @Test
    fun `legacy group values migrate to overrides and reset survives serialization`() {
        val legacy = JsonInstant.decodeFromString<GroupChat>(
            """{"autoChatRounds":6,"autoModeDelay":8,"singleChatContextCount":9,"activationStrategy":"LIST"}"""
        )
        assertEquals(6, legacy.autoChatRoundsOverride)
        assertEquals(8, legacy.autoModeDelayOverride)
        val reset = legacy.copy(autoChatRoundsOverride = null, autoModeDelayOverride = null)
        val restored = JsonInstant.decodeFromString<GroupChat>(JsonInstant.encodeToString(reset))
        val defaults = GroupChatDefaults(autoChatRounds = 3, autoModeDelay = 4)
        assertEquals(3, restored.resolved(defaults).autoChatRounds)
        assertEquals(4, restored.resolved(defaults).autoModeDelay)
        assertEquals(9, restored.resolved(defaults).groupPrivateChatContextCount)
        assertEquals(9, restored.resolved(defaults).privateGroupChatContextCount)
        assertEquals(0, restored.resolved(defaults).groupMessageContextLimit)
    }

    @Test
    fun `群上下文三字段经 Preferences 往返并逐项更新互不覆盖`() {
        val inherited = GroupChat(id = id(41), name = "继承全局")
        val explicit = GroupChat(id = id(42), name = "独立覆盖",
            groupPrivateChatContextCountOverride = 2, privateGroupChatContextCountOverride = 9,
            groupMessageContextLimitOverride = 0)
        val selected = SAMPLE.copy(groupChats = listOf(inherited, explicit),
            groupChatDefaults = GroupChatDefaults(groupPrivateChatContextCount = 7,
                privateGroupChatContextCount = 3, groupMessageContextLimit = 120))
        val preferences = mutablePreferencesOf().apply { putSettings(selected) }
        var restored = preferences.toSettings()
        assertEquals(selected, restored)
        assertEquals(selected.groupChatDefaults, restored.groupChats.first().resolved(restored.groupChatDefaults))
        assertEquals(0, restored.groupChats.last().resolved(restored.groupChatDefaults).groupMessageContextLimit)

        listOf(
            explicit.copy(groupPrivateChatContextCountOverride = 4),
            explicit.copy(privateGroupChatContextCountOverride = 6),
            explicit.copy(groupMessageContextLimitOverride = 180),
            explicit.copy(groupPrivateChatContextCountOverride = null),
            explicit.copy(privateGroupChatContextCountOverride = null),
            explicit.copy(groupMessageContextLimitOverride = null),
        ).forEach { group ->
            val updated = restored.copy(groupChats = listOf(inherited, group))
            preferences.putSettings(updated, persisted = restored)
            restored = preferences.toSettings()
            assertEquals(updated, restored)
            assertEquals(inherited, restored.groupChats.first())
            assertEquals(selected.groupChatDefaults, restored.groupChatDefaults)
        }
        listOf(
            selected.groupChatDefaults.copy(groupPrivateChatContextCount = 10),
            selected.groupChatDefaults.copy(privateGroupChatContextCount = 1),
            selected.groupChatDefaults.copy(groupMessageContextLimit = 0),
        ).forEach { defaults ->
            val updated = restored.copy(groupChatDefaults = defaults)
            preferences.putSettings(updated, persisted = restored)
            restored = preferences.toSettings()
            assertEquals(updated, restored)
            assertEquals(defaults, restored.groupChats.first().resolved(defaults))
        }
    }

    @Test
    fun `双向互通五十条经 Preferences 增量保存和整份重写保持不变`() {
        val inherited = GroupChat(id = id(41), name = "继承全局")
        val explicit = GroupChat(id = id(42), name = "独立覆盖",
            groupPrivateChatContextCountOverride = 3, privateGroupChatContextCountOverride = 7)
        val initial = SAMPLE.copy(groupChats = listOf(inherited, explicit))
        val preferences = mutablePreferencesOf().apply { putSettings(initial) }
        val persisted = preferences.toSettings()
        val updated = persisted.copy(
            groupChatDefaults = persisted.groupChatDefaults.copy(
                groupPrivateChatContextCount = 50, privateGroupChatContextCount = 50),
            groupChats = listOf(inherited, explicit.copy(
                groupPrivateChatContextCountOverride = 50, privateGroupChatContextCountOverride = 50)),
        )
        preferences.putSettings(updated, persisted = persisted)
        val restored = preferences.toSettings()
        assertEquals(updated, restored)
        preferences.putSettings(restored)
        val rewritten = preferences.toSettings()
        assertEquals(updated.groupChatDefaults, rewritten.groupChatDefaults)
        assertEquals(updated.groupChats, rewritten.groupChats)
        listOf(restored, rewritten).forEach { settings ->
            assertEquals(50, settings.groupChatDefaults.groupPrivateChatContextCount)
            assertEquals(50, settings.groupChatDefaults.privateGroupChatContextCount)
            settings.groupChats.forEach { group ->
                val resolved = group.resolved(settings.groupChatDefaults)
                assertEquals(50, resolved.groupPrivateChatContextCount)
                assertEquals(50, resolved.privateGroupChatContextCount)
            }
        }
    }

    @Test
    fun `旧 Preferences 上下文迁移并重置继承后保存不复活旧覆盖`() {
        val preferences = mutablePreferencesOf(
            SettingsStore.GROUP_CHATS to """[{"id":"00000000-0000-0000-0000-000000000040","singleChatContextCount":9},{"id":"00000000-0000-0000-0000-000000000041","singleChatContextCount":9,"singleChatContextCountOverride":3},{"id":"00000000-0000-0000-0000-000000000042","singleChatContextCount":9,"singleChatContextCountOverride":null}]""",
            SettingsStore.GROUP_CHAT_DEFAULTS to """{"singleChatContextCount":7}""",
        )
        val migrated = preferences.toSettings()
        assertEquals(7, migrated.groupChatDefaults.groupPrivateChatContextCount)
        assertEquals(7, migrated.groupChatDefaults.privateGroupChatContextCount)
        assertEquals(0, migrated.groupChatDefaults.groupMessageContextLimit)
        assertEquals(listOf(9, 3, null), migrated.groupChats.map { it.groupPrivateChatContextCountOverride })
        assertEquals(listOf(9, 3, null), migrated.groupChats.map { it.privateGroupChatContextCountOverride })
        assertEquals(migrated.groupChatDefaults.copy(legacySingleChatContextCount = null),
            migrated.groupChats.last().resolved(migrated.groupChatDefaults))
        val reset = migrated.copy(groupChats = migrated.groupChats.map { it.copy(
            groupPrivateChatContextCountOverride = null, privateGroupChatContextCountOverride = null,
            groupMessageContextLimitOverride = null) }, groupChatDefaults = migrated.groupChatDefaults.copy(
            groupPrivateChatContextCount = 2, privateGroupChatContextCount = 8, groupMessageContextLimit = 150))
        preferences.putSettings(reset, persisted = migrated)
        val restored = preferences.toSettings()
        assertEquals(reset, restored)
        restored.groupChats.forEach { group ->
            assertEquals(9, group.legacySingleChatContextCount)
            assertEquals(restored.groupChatDefaults.copy(legacySingleChatContextCount = null),
                group.resolved(restored.groupChatDefaults))
        }
        preferences.putSettings(restored)
        // 整份重写会序列化内置提供商，重解码后其运行时描述实例不参与本测试的群配置断言。
        val fullyRewritten = preferences.toSettings()
        assertEquals(restored.groupChats, fullyRewritten.groupChats)
        assertEquals(restored.groupChatDefaults, fullyRewritten.groupChatDefaults)
        val changed = fullyRewritten.copy(groupChatDefaults = fullyRewritten.groupChatDefaults.copy(
            groupPrivateChatContextCount = 6, privateGroupChatContextCount = 4, groupMessageContextLimit = 0))
        preferences.putSettings(changed, persisted = fullyRewritten)
        val reloaded = preferences.toSettings()
        assertEquals(changed, reloaded)
        reloaded.groupChats.forEach {
            assertEquals(changed.groupChatDefaults.copy(legacySingleChatContextCount = null),
                it.resolved(reloaded.groupChatDefaults))
        }
    }

    @Test
    fun `new group follows current defaults unless overridden`() {
        val group = GroupChat()
        assertEquals(7, group.resolved(GroupChatDefaults(autoChatRounds = 7)).autoChatRounds)
        assertEquals(2, group.copy(autoChatRoundsOverride = 2)
            .resolved(GroupChatDefaults(autoChatRounds = 7)).autoChatRounds)
    }

    @Test
    fun `only changed fields are written`() {
        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }
        // 盘上的值故意和已落盘的那份不一致：没变的字段如果也被重写，它就会变回去
        preferences[SettingsStore.TITLE_PROMPT] = "on disk"

        preferences.putSettings(SAMPLE.copy(themeId = "changed"), persisted = SAMPLE)

        assertEquals("changed", preferences[SettingsStore.THEME_ID])
        assertEquals("on disk", preferences[SettingsStore.TITLE_PROMPT])
    }
}

private fun id(n: Int) = Uuid.parse("00000000-0000-0000-0000-%012d".format(n))

// 每个字段都取了和默认值不同的值
private val SAMPLE = Settings(
    dynamicColor = false,
    themeId = "custom",
    customThemes = listOf(CustomTheme(id = "theme", name = "Theme")),
    developerMode = true,
    displaySetting = DisplaySetting(userNickname = "me"),
    networkSetting = NetworkSetting(userAgent = "agent"),
    favoriteModels = listOf(id(30)),
    chatModelId = id(1),
    fastModelId = id(2),
    fastModelReasoningLevel = ReasoningLevel.LOW,
    memoryModelId = id(6),
    memoryModelReasoningLevel = ReasoningLevel.HIGH,
    imageGenerationModelId = id(3),
    enableAutoTitle = false,
    enableAutoCompress = false,
    autoCompressThreshold = 0.65f,
    autoCompressContextCap = 256_000,
    compressionModelId = id(32),
    titlePrompt = "title",
    translateModeId = id(4),
    translatePrompt = "translate",
    translateThinkingBudget = 1024,
    translateTargetLanguage = "ja",
    enableSuggestion = false,
    suggestionPrompt = "suggestion",
    ocrModelId = id(5),
    ocrPrompt = "ocr",
    assistantId = id(20),
    providers = listOf(ProviderSetting.OpenAI(
        id = id(31),
        name = "Provider",
        models = listOf(Model(id = id(32), modelId = "cheap-compressor", displayName = "Cheap Compressor")),
    )),
    assistants = listOf(Assistant(id = id(20), name = "Assistant")),
    assistantStatuses = mapOf(id(20).toString() to AssistantStatus("刚说过早安☀️", 1_000L, "想你了🥺")),
    groupChats = listOf(GroupChat(id = id(40), name = "Group", memberIds = listOf(id(20)))),
    groupChatDefaults = GroupChatDefaults(autoChatRounds = 4),
    autonomousWakeup = AutonomousWakeupSettings(enabled = true, assistantIds = setOf(id(20))),
    memoryEmbedding = MemoryEmbeddingSettings(enabled = true, semanticWeight = 0.75),
    assistantTags = listOf(Tag(id = id(7), name = "tag")),
    searchServices = listOf(
        SearchServiceOptions.BingLocalOptions(id = id(21)),
        SearchServiceOptions.BingLocalOptions(id = id(22)),
    ),
    searchCommonOptions = SearchCommonOptions(resultSize = 3),
    searchServiceSelected = 1,
    mcpServers = listOf(McpServerConfig.SseTransportServer(id = id(8), url = "https://example.com/sse")),
    webDavConfig = WebDavConfig(url = "https://dav.example.com"),
    s3Config = S3Config(bucket = "backup"),
    uploadS3Config = S3Config(bucket = "upload"),
    mediaGenerationProviders = listOf(MediaGenerationProviderSetting.OpenAI(id = id(9))),
    chatImageGeneration = me.rerere.rikkahub.data.model.ChatImageGenerationConfig(automatic = true),
    ttsProviders = DEFAULT_TTS_PROVIDERS.take(1),
    selectedTTSProviderId = id(10),
    defaultTTSPlaybackSpeed = 1.5f,
    asrProviders = listOf(ASRProviderSetting.OpenAIRealtime(id = id(11))),
    selectedASRProviderId = id(11),
    modeInjections = listOf(PromptInjection.ModeInjection(id = id(14), name = "mode")),
    lorebooks = listOf(Lorebook(id = id(12), name = "lorebook")),
    quickMessages = listOf(QuickMessage(id = id(13), title = "hi")),
    webServerEnabled = true,
    webServerPort = 9090,
    webServerJwtEnabled = true,
    webServerAccessPassword = "secret",
    webServerLocalhostOnly = true,
    backupReminderConfig = BackupReminderConfig(enabled = true),
    sponsorAlertDismissedAt = 7,
)

private val STORED_KEYS = setOf(
    "dynamic_color",
    "theme_id",
    "custom_themes",
    "display_setting",
    "network_setting",
    "developer_mode",
    "favorite_models",
    "chat_model",
    "fast_model",
    "fast_model_reasoning_level",
    "memory_model",
    "memory_model_reasoning_level",
    "translate_model",
    "enable_suggestion",
    "enable_auto_title",
    "enable_auto_compress",
    "auto_compress_threshold",
    "auto_compress_context_cap",
    "compression_model",
    "image_generation_model",
    "title_prompt",
    "translation_prompt",
    "translate_thinking_budget",
    "translate_target_language",
    "suggestion_prompt",
    "ocr_model",
    "ocr_prompt",
    "providers",
    "select_assistant",
    "assistants",
    "assistant_statuses",
    "assistant_tags",
    "group_chats",
    "group_chat_defaults",
    "autonomous_wakeup",
    "memory_embedding",
    "search_services",
    "search_common",
    "search_selected",
    "mcp_servers",
    "webdav_config",
    "s3_config",
    "upload_s3_config",
    "media_generation_providers",
    "chat_image_generation",
    "tts_providers",
    "selected_tts_provider",
    "default_tts_playback_speed",
    "asr_providers",
    "selected_asr_provider",
    "web_server_enabled",
    "web_server_port",
    "web_server_jwt_enabled",
    "web_server_access_password",
    "web_server_localhost_only",
    "mode_injections",
    "lorebooks",
    "quick_messages",
    "backup_reminder_config",
    "sponsor_alert_dismissed_at",
)
